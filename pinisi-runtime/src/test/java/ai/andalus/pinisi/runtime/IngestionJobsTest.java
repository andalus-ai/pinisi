package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.core.IngestionService.Failure;
import ai.andalus.pinisi.core.IngestionService.Report;
import ai.andalus.pinisi.runtime.IngestionJobs.State;
import ai.andalus.pinisi.runtime.IngestionJobs.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class IngestionJobsTest {
    private final List<IngestionJobs> toClose = new ArrayList<>();
    private IngestionJobs jobs(int threads) { var j = new IngestionJobs(threads, Duration.ofSeconds(5)); toClose.add(j); return j; }
    @AfterEach void closeAll() { toClose.forEach(IngestionJobs::close); }

    /** Lambdas passed to Task may only throw IOException, so interruption is handled here. */
    private static void hold(CountDownLatch latch) {
        try { latch.await(30, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    private static void pause() {
        try { Thread.sleep(2); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static Report report(long failed, boolean complete, boolean cancelled) {
        return new Report(3, 3 - failed, 0, 0, 0, 0, failed, failed > 0 ? List.of(new Failure("k", "m")) : List.of(), complete, cancelled);
    }

    private static IngestionJobs.View await(IngestionJobs jobs, String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            var view = jobs.find(id).orElseThrow();
            if (view.state().terminal()) return view;
            Thread.sleep(5);
        }
        throw new AssertionError("job " + id + " did not finish: " + jobs.find(id));
    }

    @Test void outcomesMapToExplicitTerminalStates() throws Exception {
        var jobs = jobs(2);
        assertEquals(State.SUCCEEDED, await(jobs, jobs.submit("c", "ok", (cancelled, progress) -> report(0, true, false)).id()).state());
        assertEquals(State.PARTIAL, await(jobs, jobs.submit("c", "partial", (cancelled, progress) -> report(1, true, false)).id()).state());
        assertEquals(State.CANCELLED, await(jobs, jobs.submit("c", "cancelled", (cancelled, progress) -> report(0, false, true)).id()).state());
        var failed = await(jobs, jobs.submit("c", "failed", (cancelled, progress) -> { throw new IllegalStateException("boom"); }).id());
        assertEquals(State.FAILED, failed.state());
        assertEquals("IllegalStateException: boom", failed.error());
        assertNotNull(failed.finishedAt());
    }

    @Test void anIoFailureNeverCarriesItsMessageBecauseItUsuallyContainsAPath() throws Exception {
        var jobs = jobs(1);
        var view = await(jobs, jobs.submit("c", "s", (cancelled, progress) -> { throw new IOException("/var/lib/secret/dir: permission denied"); }).id());
        assertEquals(State.FAILED, view.state());
        assertFalse(view.error().contains("/var/lib"), view.error());
        assertTrue(view.error().contains("IOException"));
    }

    @Test void progressIsVisibleWhileTheJobRuns() throws Exception {
        var jobs = jobs(1);
        var reported = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var id = jobs.submit("c", "s", (cancelled, progress) -> {
            progress.accept(new ai.andalus.pinisi.core.IngestionService.Progress(5, 2, 1, 0, 0));
            reported.countDown();
            hold(release);
            return report(0, true, false);
        }).id();
        assertTrue(reported.await(10, TimeUnit.SECONDS));
        var running = jobs.find(id).orElseThrow();
        assertEquals(State.RUNNING, running.state());
        assertEquals(5, running.progress().discovered());
        assertEquals(2, running.progress().indexed());
        assertNotNull(running.startedAt());
        assertNull(running.finishedAt());
        release.countDown();
        assertEquals(State.SUCCEEDED, await(jobs, id).state());
    }

    @Test void theSameSourceCannotBeIngestedTwiceAtOnceButOthersCan() throws Exception {
        var jobs = jobs(4);
        var release = new CountDownLatch(1);
        Task blocked = (cancelled, progress) -> { hold(release); return report(0, true, false); };
        var first = jobs.submit("c", "dir", blocked);
        assertThrows(IngestionJobs.ConflictException.class, () -> jobs.submit("c", "dir", blocked));
        assertDoesNotThrow(() -> jobs.submit("c", "other-dir", blocked), "a different source is fine");
        assertDoesNotThrow(() -> jobs.submit("other-collection", "dir", blocked), "so is a different collection");
        release.countDown();
        await(jobs, first.id());
        assertDoesNotThrow(() -> jobs.submit("c", "dir", (cancelled, progress) -> report(0, true, false)), "once finished it can run again");
    }

    @Test void aFullQueueAppliesBackPressureInsteadOfGrowingWithoutBound() throws Exception {
        var jobs = jobs(1);
        var release = new CountDownLatch(1);
        Task blocked = (cancelled, progress) -> { hold(release); return report(0, true, false); };
        jobs.submit("c", "running", blocked);
        for (int i = 0; i < IngestionJobs.MAX_QUEUED; i++) jobs.submit("c", "queued-" + i, blocked);
        assertThrows(IngestionJobs.BusyException.class, () -> jobs.submit("c", "one-too-many", blocked));
        assertEquals(IngestionJobs.MAX_QUEUED + 1, jobs.list().size(), "the rejected job was not left behind");
        release.countDown();
    }

    @Test void aQueuedJobThatIsCancelledNeverRuns() throws Exception {
        var jobs = jobs(1);
        var release = new CountDownLatch(1);
        var ran = new AtomicInteger();
        jobs.submit("c", "running", (cancelled, progress) -> { hold(release); return report(0, true, false); });
        var queued = jobs.submit("c", "queued", (cancelled, progress) -> { ran.incrementAndGet(); return report(0, true, false); });
        assertEquals(State.QUEUED, jobs.find(queued.id()).orElseThrow().state());

        assertTrue(jobs.cancel(queued.id()).orElseThrow().cancelRequested());
        release.countDown();

        assertEquals(State.CANCELLED, await(jobs, queued.id()).state());
        assertEquals(0, ran.get(), "cancelled before it started: its work never executed");
    }

    @Test void cancellationReachesARunningTaskThroughItsSupplier() throws Exception {
        var jobs = jobs(1);
        var started = new CountDownLatch(1);
        var id = jobs.submit("c", "s", (cancelled, progress) -> {
            started.countDown();
            while (!cancelled.getAsBoolean()) pause();
            return report(0, false, true);
        }).id();
        assertTrue(started.await(10, TimeUnit.SECONDS));
        jobs.cancel(id);
        assertEquals(State.CANCELLED, await(jobs, id).state());
        assertTrue(jobs.cancel("no-such-job").isEmpty());
        assertTrue(jobs.cancel(id).isPresent(), "cancelling a finished job is a harmless no-op");
    }

    @Test void cancelAndAwaitWaitsForStopButGivesUpAtTheDeadline() throws Exception {
        var jobs = jobs(2);
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        jobs.submit("target", "a", (cancelled, progress) -> { started.countDown(); while (!cancelled.getAsBoolean()) pause(); return report(0, false, true); });
        jobs.submit("stubborn", "b", (cancelled, progress) -> { started.countDown(); hold(release); return report(0, true, false); });
        assertTrue(started.await(10, TimeUnit.SECONDS));

        assertTrue(jobs.cancelAndAwait("target", Duration.ofSeconds(10)), "a cooperative job stops");
        assertFalse(jobs.cancelAndAwait("stubborn", Duration.ofMillis(100)), "a job stuck in a long call is reported, not waited on forever");
        assertTrue(jobs.cancelAndAwait("nothing-running-here", Duration.ofMillis(10)));
        release.countDown();
    }

    @Test void onlyTheMostRecentFinishedJobsAreRetained() throws Exception {
        var jobs = jobs(2);
        for (int i = 0; i < IngestionJobs.MAX_RETAINED + 40; i++) {
            await(jobs, jobs.submit("c", "s-" + i, (cancelled, progress) -> report(0, true, false)).id());
        }
        var all = jobs.list();
        assertTrue(all.size() <= IngestionJobs.MAX_RETAINED + 1, "bounded memory: " + all.size());
        assertEquals("s-" + (IngestionJobs.MAX_RETAINED + 39), all.getFirst().source(), "newest first");
    }

    @Test void closingCancelsRunningWorkAndDrains() throws Exception {
        var jobs = new IngestionJobs(1, Duration.ofSeconds(10));
        var started = new CountDownLatch(1);
        var id = jobs.submit("c", "s", (cancelled, progress) -> {
            started.countDown();
            while (!cancelled.getAsBoolean()) pause();
            return report(0, false, true);
        }).id();
        assertTrue(started.await(10, TimeUnit.SECONDS));

        jobs.close();

        assertEquals(State.CANCELLED, jobs.find(id).orElseThrow().state(), "shutdown asked the job to stop and waited for it");
    }
}
