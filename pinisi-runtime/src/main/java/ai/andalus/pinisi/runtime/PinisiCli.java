package ai.andalus.pinisi.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Command-line client for the Pinisi REST API. It is deliberately thin: it never touches an index itself, it only calls
 * the server, so it behaves identically against a local or remote runtime.
 *
 * <p>Exit codes: {@code 0} success, {@code 1} error (server error, unreachable, bad file), {@code 2} usage mistake,
 * {@code 3} an ingestion job finished without fully succeeding (partial, failed or cancelled).</p>
 *
 * <p>The token is read from {@code PINISI_API_TOKEN}, never from the command line. It is never sent over plain
 * {@code http} to a non-loopback host.</p>
 */
public final class PinisiCli {
    static final String USAGE = """
            Usage: pinisi [--url URL] [--json] <command>
              health
              collections list
              collections create --file FILE|-        create from a JSON definition (use - for stdin)
              collections get ID
              collections delete ID
              ingest COLLECTION ABSOLUTE_SERVER_PATH [--wait]
              jobs list | jobs get ID | jobs cancel ID
              search COLLECTION TEXT... [--limit N] [--offset N] [--filter KEY=VALUE]...
            Options:
              --url URL    server address (default: $PINISI_URL or http://127.0.0.1:8080)
              --json       print the raw JSON response instead of a summary
            Environment: PINISI_API_TOKEN holds the bearer token when the server requires one.
            Exit codes: 0 ok, 1 error, 2 usage, 3 ingestion finished without fully succeeding.""";

    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED");

    private final String baseUrl;
    private final String token;
    private final boolean rawJson;
    private final PrintStream out;
    private final PrintStream err;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private PinisiCli(String baseUrl, String token, boolean rawJson, PrintStream out, PrintStream err) {
        this.baseUrl = baseUrl;
        this.token = token;
        this.rawJson = rawJson;
        this.out = out;
        this.err = err;
    }

    private static final class UsageException extends RuntimeException {
        UsageException(String message) { super(message); }
    }

    private static final class CliException extends RuntimeException {
        CliException(String message) { super(message); }
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }

    /** Runs a command and returns the process exit code. */
    public static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        try {
            String url = env.getOrDefault("PINISI_URL", "http://127.0.0.1:8080");
            boolean json = false;
            List<String> rest = new ArrayList<>();
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--url" -> {
                        if (++i >= args.length) throw new UsageException("--url needs a value");
                        url = args[i];
                    }
                    case "--json" -> json = true;
                    case "--help", "-h" -> { out.println(USAGE); return 0; }
                    default -> rest.add(args[i]);
                }
            }
            if (rest.isEmpty()) throw new UsageException("A command is required");
            String token = env.get(RuntimeConfig.TOKEN_ENV);
            PinisiCli cli = new PinisiCli(validateUrl(url, token), token == null || token.isEmpty() ? null : token, json, out, err);
            return cli.dispatch(rest);
        } catch (UsageException e) {
            err.println("error: " + e.getMessage());
            err.println(USAGE);
            return 2;
        } catch (CliException e) {
            err.println("error: " + e.getMessage());
            return 1;
        }
    }

    private static String validateUrl(String url, String token) {
        URI uri;
        try {
            uri = URI.create(url.endsWith("/") ? url.substring(0, url.length() - 1) : url);
        } catch (IllegalArgumentException e) {
            throw new UsageException("--url is not a valid URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if ((!scheme.equals("http") && !scheme.equals("https")) || uri.getHost() == null) {
            throw new UsageException("--url must be an http or https URL with a host");
        }
        if (scheme.equals("http") && token != null && !token.isEmpty() && !RuntimeConfig.isLoopback(uri.getHost())) {
            throw new CliException("Refusing to send the API token over plain http to " + uri.getHost() + "; use an https URL");
        }
        return uri.toString();
    }

    private int dispatch(List<String> args) {
        String command = args.getFirst();
        List<String> rest = args.subList(1, args.size());
        return switch (command) {
            case "health" -> { expect(rest, 0, "health"); yield show(call("GET", "/health", null), r -> "ok"); }
            case "collections" -> collections(rest);
            case "ingest" -> ingest(rest);
            case "jobs" -> jobs(rest);
            case "search" -> search(rest);
            default -> throw new UsageException("Unknown command \"" + command + "\"");
        };
    }

    // ---- commands ------------------------------------------------------------------------------

    private int collections(List<String> args) {
        if (args.isEmpty()) throw new UsageException("collections needs a subcommand: list, create, get or delete");
        String sub = args.getFirst();
        List<String> rest = args.subList(1, args.size());
        switch (sub) {
            case "list" -> {
                expect(rest, 0, "collections list");
                return show(call("GET", "/v1/collections", null), body -> {
                    StringBuilder sb = new StringBuilder();
                    for (Object item : (List<?>) body.get("collections")) {
                        Map<?, ?> c = (Map<?, ?>) item;
                        sb.append(c.get("id")).append("  ").append(c.get("name")).append("  [").append(c.get("indexedModalities")).append("]\n");
                    }
                    return sb.isEmpty() ? "(no collections)" : sb.toString().stripTrailing();
                });
            }
            case "create" -> {
                if (rest.size() != 2 || !rest.getFirst().equals("--file")) throw new UsageException("collections create needs --file FILE (or - for stdin)");
                return show(call("POST", "/v1/collections", readFile(rest.get(1))), body -> "created collection " + body.get("id"));
            }
            case "get" -> {
                expect(rest, 1, "collections get ID");
                return show(call("GET", "/v1/collections/" + encode(rest.getFirst()), null), body -> {
                    Map<?, ?> space = (Map<?, ?>) body.get("embeddingSpace");
                    return body.get("id") + "  " + body.get("name") + "\n  vectors: " + body.get("vectorCount")
                            + "\n  space:   " + space.get("id") + " (" + space.get("provider") + "/" + space.get("model") + ", "
                            + space.get("dimensions") + " dimensions, " + space.get("metric") + ")"
                            + "\n  indexes: " + body.get("indexedModalities");
                });
            }
            case "delete" -> {
                expect(rest, 1, "collections delete ID");
                return show(call("DELETE", "/v1/collections/" + encode(rest.getFirst()), null), body -> "deleted collection " + body.get("deleted"));
            }
            default -> throw new UsageException("Unknown collections subcommand \"" + sub + "\"");
        }
    }

    private int ingest(List<String> args) {
        boolean wait = false;
        List<String> positional = new ArrayList<>();
        for (String arg : args) {
            if (arg.equals("--wait")) wait = true;
            else if (arg.startsWith("--")) throw new UsageException("Unknown option " + arg);
            else positional.add(arg);
        }
        if (positional.size() != 2) throw new UsageException("ingest needs a collection and an absolute server path");
        Map<String, Object> request = Map.of("source", Map.of("type", "filesystem", "path", positional.get(1)));
        Map<String, Object> job = call("POST", "/v1/collections/" + encode(positional.getFirst()) + "/ingestions", Json.write(request));
        String id = (String) job.get("id");
        if (!wait) return show(job, body -> "started job " + id + " (check it with: pinisi jobs get " + id + ")");

        String lastLine = "";
        while (!TERMINAL.contains((String) job.get("state"))) {
            sleep(500);
            job = call("GET", "/v1/jobs/" + id, null);
            String line = progressLine(job);
            if (!rawJson && !line.equals(lastLine)) { err.println(line); lastLine = line; }
        }
        show(job, PinisiCli::jobSummary);
        return job.get("state").equals("SUCCEEDED") ? 0 : 3;
    }

    private int jobs(List<String> args) {
        if (args.isEmpty()) throw new UsageException("jobs needs a subcommand: list, get or cancel");
        String sub = args.getFirst();
        List<String> rest = args.subList(1, args.size());
        switch (sub) {
            case "list" -> {
                expect(rest, 0, "jobs list");
                return show(call("GET", "/v1/jobs", null), body -> {
                    StringBuilder sb = new StringBuilder();
                    for (Object item : (List<?>) body.get("jobs")) {
                        Map<?, ?> j = (Map<?, ?>) item;
                        sb.append(j.get("id")).append("  ").append(j.get("state")).append("  ").append(j.get("collectionId")).append("\n");
                    }
                    return sb.isEmpty() ? "(no jobs)" : sb.toString().stripTrailing();
                });
            }
            case "get" -> { expect(rest, 1, "jobs get ID"); return show(call("GET", "/v1/jobs/" + encode(rest.getFirst()), null), PinisiCli::jobSummary); }
            case "cancel" -> {
                expect(rest, 1, "jobs cancel ID");
                return show(call("DELETE", "/v1/jobs/" + encode(rest.getFirst()), null), body -> "cancellation requested for job " + body.get("id") + " (state " + body.get("state") + ")");
            }
            default -> throw new UsageException("Unknown jobs subcommand \"" + sub + "\"");
        }
    }

    private int search(List<String> args) {
        int limit = 10, offset = 0;
        Map<String, Object> filters = new LinkedHashMap<>();
        List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            switch (arg) {
                case "--limit" -> limit = number(args, ++i, "--limit");
                case "--offset" -> offset = number(args, ++i, "--offset");
                case "--filter" -> {
                    if (++i >= args.size() || !args.get(i).contains("=")) throw new UsageException("--filter needs KEY=VALUE");
                    String pair = args.get(i);
                    filters.put(pair.substring(0, pair.indexOf('=')), pair.substring(pair.indexOf('=') + 1));
                }
                default -> {
                    if (arg.startsWith("--")) throw new UsageException("Unknown option " + arg);
                    positional.add(arg);
                }
            }
        }
        if (positional.size() < 2) throw new UsageException("search needs a collection and some text");
        String text = String.join(" ", positional.subList(1, positional.size()));
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("text", text);
        request.put("limit", limit);
        request.put("offset", offset);
        if (!filters.isEmpty()) request.put("filters", filters);
        return show(call("POST", "/v1/collections/" + encode(positional.getFirst()) + "/search", Json.write(request)), body -> {
            StringBuilder sb = new StringBuilder();
            for (Object item : (List<?>) body.get("results")) {
                Map<?, ?> r = (Map<?, ?>) item;
                sb.append(String.format("%.3f  %s%n", ((Number) r.get("score")).doubleValue(), r.get("sourceKey")));
            }
            return sb.isEmpty() ? "(no results)" : sb.toString().stripTrailing();
        });
    }

    // ---- plumbing ------------------------------------------------------------------------------

    private int show(Map<String, Object> body, java.util.function.Function<Map<String, Object>, String> summary) {
        out.println(rawJson ? Json.writePretty(body) : summary.apply(body));
        return 0;
    }

    private static String jobSummary(Map<String, Object> job) {
        StringBuilder sb = new StringBuilder("job " + job.get("id") + "  " + job.get("state") + "  collection " + job.get("collectionId"));
        sb.append("\n  ").append(progressLine(job));
        if (job.get("error") != null) sb.append("\n  error: ").append(job.get("error"));
        Object report = job.get("report");
        if (report instanceof Map<?, ?> r) {
            if (r.get("contended") instanceof Number skipped && skipped.longValue() > 0) {
                sb.append("\n  skipped: ").append(skipped).append(" object(s) held by another writer; run the ingestion again once it has finished");
            }
            for (Object f : (List<?>) r.get("failures")) {
                Map<?, ?> failure = (Map<?, ?>) f;
                sb.append("\n  failed: ").append(failure.get("sourceKey")).append(" -> ").append(failure.get("message"));
            }
        }
        return sb.toString();
    }

    private static String progressLine(Map<String, Object> job) {
        Map<?, ?> p = (Map<?, ?>) job.get("progress");
        return "discovered=" + p.get("discovered") + " indexed=" + p.get("indexed") + " unchanged=" + p.get("unchanged")
                + " failed=" + p.get("failed") + " removed=" + p.get("removed");
    }

    private Map<String, Object> call(String method, String path, String jsonBody) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(120));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (jsonBody != null) request.header("Content-Type", "application/json");
        request.method(method, jsonBody == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        HttpResponse<String> response;
        try {
            response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new CliException("cannot reach " + baseUrl + " (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CliException("interrupted");
        }
        Map<String, Object> body;
        try {
            body = Json.parseObject(response.body());
        } catch (Json.JsonException notJson) {
            throw new CliException("the server answered HTTP " + response.statusCode() + " with something that is not JSON; is " + baseUrl + " a Pinisi server?");
        }
        if (response.statusCode() >= 400) {
            Object error = body.get("error");
            if (error instanceof Map<?, ?> e) throw new CliException(e.get("code") + ": " + e.get("message"));
            throw new CliException("HTTP " + response.statusCode());
        }
        return body;
    }

    private static String readFile(String file) {
        try {
            InputStream in = file.equals("-") ? System.in : Files.newInputStream(Path.of(file));
            try (in) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException | RuntimeException e) {
            throw new CliException("cannot read " + file);
        }
    }

    private static int number(List<String> args, int index, String flag) {
        if (index >= args.size()) throw new UsageException(flag + " needs a value");
        try {
            return Integer.parseInt(args.get(index));
        } catch (NumberFormatException e) {
            throw new UsageException(flag + " needs a number, got \"" + args.get(index) + "\"");
        }
    }

    private static void expect(List<String> rest, int count, String usage) {
        if (rest.size() != count) throw new UsageException("usage: pinisi " + usage);
    }

    private static String encode(String segment) { return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20"); }

    private static void sleep(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new CliException("interrupted"); }
    }
}
