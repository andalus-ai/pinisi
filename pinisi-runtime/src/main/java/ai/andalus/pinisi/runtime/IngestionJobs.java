package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.core.IngestionService;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Tracks long-running ingestion with explicit state, progress and cancellation.
 *
 * <p>Job records are held <em>in memory</em> and are lost on restart. That is safe because the work itself is
 * durable: ingestion checkpoints persist, so resubmitting the same ingestion after a restart resumes where it
 * stopped and re-embeds nothing that was already indexed. At most {@value #MAX_QUEUED} jobs wait in the queue
 * and the most recent {@value #MAX_RETAINED} finished jobs are kept for inspection.</p>
 */
final class IngestionJobs implements AutoCloseable {
    static final int MAX_QUEUED = 16;
    static final int MAX_RETAINED = 200;
    private static final System.Logger LOG = System.getLogger("pinisi.runtime.jobs");

    enum State {
        QUEUED, RUNNING,
        /** The whole source was processed and every object succeeded. */
        SUCCEEDED,
        /** The whole source was listed but some objects failed or were skipped because another writer held them; see the report. */
        PARTIAL,
        /** The job itself failed (for example the source could not be listed). */
        FAILED,
        CANCELLED;

        boolean terminal() { return this != QUEUED && this != RUNNING; }
    }

    @FunctionalInterface
    interface Task {
        IngestionService.Report run(BooleanSupplier cancelled, Consumer<IngestionService.Progress> progress) throws IOException;
    }

    static final class ConflictException extends RuntimeException {
        ConflictException(String message) { super(message); }
    }

    static final class BusyException extends RuntimeException {
        BusyException() { super("Too many ingestion jobs are queued; try again later"); }
    }

    /** A consistent, immutable view of a job for API responses. */
    record View(String id, String collectionId, String source, State state, boolean cancelRequested, Instant createdAt,
                Instant startedAt, Instant finishedAt, IngestionService.Progress progress,
                IngestionService.Report report, String error) { }

    private static final class Job {
        final String id = UUID.randomUUID().toString();
        final String collectionId;
        final String source;
        final Instant createdAt = Instant.now();
        volatile State state = State.QUEUED;
        volatile boolean cancelRequested;
        volatile Instant startedAt, finishedAt;
        volatile IngestionService.Progress progress = new IngestionService.Progress(0, 0, 0, 0, 0);
        volatile IngestionService.Report report;
        volatile String error;

        Job(String collectionId, String source) { this.collectionId = collectionId; this.source = source; }

        View view() {
            return new View(id, collectionId, source, state, cancelRequested, createdAt, startedAt, finishedAt, progress, report, error);
        }
    }

    private final List<Job> jobs = new ArrayList<>();
    private final ThreadPoolExecutor executor;
    private final Duration drain;
    private final Consumer<View> onFinished;

    IngestionJobs(int threads, Duration drain) { this(threads, drain, view -> { }); }

    /** @param onFinished called once per job when it reaches a terminal state (used for metrics) */
    IngestionJobs(int threads, Duration drain, Consumer<View> onFinished) {
        this.drain = drain;
        this.onFinished = onFinished;
        this.executor = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_QUEUED), runnable -> {
            Thread thread = new Thread(runnable, "pinisi-ingestion");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** @throws ConflictException if the same source is already being ingested into the collection
     *  @throws BusyException     if the queue is full */
    synchronized View submit(String collectionId, String source, Task task) {
        for (Job existing : jobs) {
            if (!existing.state.terminal() && existing.collectionId.equals(collectionId) && existing.source.equals(source)) {
                throw new ConflictException("This source is already being ingested into the collection (job " + existing.id + ")");
            }
        }
        Job job = new Job(collectionId, source);
        jobs.add(job);
        try {
            executor.execute(() -> run(job, task));
        } catch (RejectedExecutionException full) {
            jobs.remove(job);
            throw new BusyException();
        }
        evictOldFinished();
        return job.view();
    }

    private void run(Job job, Task task) {
        if (job.cancelRequested) {
            finish(job, State.CANCELLED, null, null);
            return;
        }
        job.startedAt = Instant.now();
        job.state = State.RUNNING;
        try {
            IngestionService.Report report = task.run(() -> job.cancelRequested, progress -> job.progress = progress);
            State end = report.cancelled() ? State.CANCELLED : report.succeeded() ? State.SUCCEEDED : State.PARTIAL;
            finish(job, end, report, null);
        } catch (IOException failure) {
            LOG.log(System.Logger.Level.WARNING, "Ingestion job " + job.id + " failed", failure);
            finish(job, State.FAILED, null, "The source could not be read (" + failure.getClass().getSimpleName() + ")");
        } catch (RuntimeException failure) {
            LOG.log(System.Logger.Level.WARNING, "Ingestion job " + job.id + " failed", failure);
            finish(job, State.FAILED, null, failure.getClass().getSimpleName()
                    + (failure.getMessage() == null ? "" : ": " + failure.getMessage()));
        }
    }

    private synchronized void finish(Job job, State state, IngestionService.Report report, String error) {
        job.report = report;
        job.error = error;
        job.finishedAt = Instant.now();
        // Observers (metrics) run before the terminal state is published, and reads of job state take this same lock, so a
        // client that sees a job finished is guaranteed to find the metrics already updated.
        try {
            onFinished.accept(new View(job.id, job.collectionId, job.source, state, job.cancelRequested, job.createdAt,
                    job.startedAt, job.finishedAt, job.progress, report, error));
        } catch (RuntimeException observerFailure) {
            LOG.log(System.Logger.Level.WARNING, "Job observer failed", observerFailure); // metrics must never break a job
        }
        job.state = state;
        notifyAll();
    }

    /** Number of active jobs per state, for gauges. */
    synchronized java.util.Map<String, Long> activeByState() {
        java.util.Map<String, Long> counts = new java.util.HashMap<>();
        for (Job job : jobs) if (!job.state.terminal()) counts.merge(job.state.name(), 1L, Long::sum);
        return counts;
    }

    private void evictOldFinished() {
        while (jobs.size() > MAX_RETAINED) {
            Optional<Job> oldest = jobs.stream().filter(j -> j.state.terminal()).min(Comparator.comparing(j -> j.createdAt));
            if (oldest.isEmpty()) return;
            jobs.remove(oldest.get());
        }
    }

    synchronized Optional<View> find(String id) {
        return jobs.stream().filter(j -> j.id.equals(id)).findFirst().map(Job::view);
    }

    synchronized List<View> list() {
        return jobs.stream().sorted(Comparator.comparing((Job j) -> j.createdAt).reversed()).map(Job::view).toList();
    }

    /** Requests cancellation. Returns empty if there is no such job; the view shows whether it was still active. */
    synchronized Optional<View> cancel(String id) {
        Optional<Job> job = jobs.stream().filter(j -> j.id.equals(id)).findFirst();
        job.filter(j -> !j.state.terminal()).ifPresent(j -> j.cancelRequested = true);
        return job.map(Job::view);
    }

    /** Cancels every active job of a collection and waits for them to stop. @return false if some are still running */
    synchronized boolean cancelAndAwait(String collectionId, Duration timeout) {
        List<Job> active = jobs.stream().filter(j -> !j.state.terminal() && j.collectionId.equals(collectionId)).toList();
        active.forEach(j -> j.cancelRequested = true);
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            while (active.stream().anyMatch(j -> !j.state.terminal())) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return false;
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override public void close() {
        List<Job> active;
        synchronized (this) {
            active = jobs.stream().filter(j -> !j.state.terminal()).toList();
            active.forEach(j -> j.cancelRequested = true);
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(drain.toMillis(), TimeUnit.MILLISECONDS)) executor.shutdownNow();
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
