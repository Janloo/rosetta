package dev.rosetta.runtime.port.http;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.rosetta.runtime.core.ArtifactInvoker;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.diag.BackwardDataflowSlicer;
import dev.rosetta.runtime.diag.DagIndex;
import dev.rosetta.runtime.diag.ExecutionTraceBuffer;
import dev.rosetta.runtime.diag.PrivacyScrubber;
import dev.rosetta.runtime.diag.ReplayCapsule;
import dev.rosetta.runtime.diag.ReplayCapsuleRecorder;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;
import dev.rosetta.runtime.port.ClockPort;
import dev.rosetta.runtime.port.EvidenceVector;
import dev.rosetta.runtime.port.TracingPorts;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Project Loom Virtual-Thread HTTP server ({@code JvmHttp}) with zero {@code synchronized} blocks,
 * {@code 64 KiB} body guard ({@link LimitedInputStream}), pattern routing, {@code 204} empty-body
 * handling, and Dual-Channel Error Hygiene (emitting single-line {@link UnifiedDiagnosticEnvelope}
 * JSON to {@code diagnosticSink} strictly on {@code 5xx} / recorded faults).
 */
public final class LoomHttpServer implements AutoCloseable {

    public static final String ENV_SERVER_PORT = "SERVER_PORT";
    public static final String ENV_SERVER_ADDRESS = "SERVER_ADDRESS";
    public static final int DEFAULT_PORT = 8080;
    public static final int MAX_BODY_BYTES = 64 * 1024;

    public static final class BodyTooLargeException extends IOException {
        public BodyTooLargeException(int maxBytes) {
            super("Request body exceeds maximum allowed size of " + maxBytes + " bytes");
        }
    }

    /**
     * Bounded input stream enforcing the {@code 64 KiB} request payload ceiling.
     */
    public static final class LimitedInputStream extends FilterInputStream {
        private final int maxBytes;
        private int totalRead;

        public LimitedInputStream(InputStream in, int maxBytes) {
            super(Objects.requireNonNull(in, "in"));
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b != -1) {
                incrementAndCheck(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                incrementAndCheck(n);
            }
            return n;
        }

        private void incrementAndCheck(int delta) throws BodyTooLargeException {
            totalRead += delta;
            if (totalRead > maxBytes) {
                throw new BodyTooLargeException(maxBytes);
            }
        }
    }

    public record RouteRegistration(
            String method,
            String pathPattern,
            String artifactName,
            String artifactHash,
            ArtifactInvoker invoker
    ) {
        public RouteRegistration {
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(pathPattern, "pathPattern");
            Objects.requireNonNull(artifactName, "artifactName");
            Objects.requireNonNull(invoker, "invoker");
            method = method.toUpperCase(Locale.ROOT);
            artifactHash = (artifactHash == null || artifactHash.isBlank()) ? "h:unknown" : artifactHash;
        }
    }

    private record CompiledRoute(
            RouteRegistration registration,
            List<String> segments
    ) {
    }

    private final HttpServer server;
    private final ExecutorService virtualExecutor;
    private final EvidenceVector basePorts;
    private final List<CompiledRoute> routes;
    private final RouteRegistration fallbackRoute;
    private final DagIndex dagIndex;
    private final PrivacyScrubber scrubber;
    private final Consumer<String> diagnosticSink;
    private final Consumer<ReplayCapsule> capsuleSink;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private LoomHttpServer(
            int port,
            EvidenceVector basePorts,
            List<RouteRegistration> registrations,
            DagIndex dagIndex,
            PrivacyScrubber scrubber,
            Consumer<String> diagnosticSink,
            Consumer<ReplayCapsule> capsuleSink
    ) {
        this.basePorts = Objects.requireNonNull(basePorts, "basePorts");
        this.dagIndex = dagIndex == null ? DagIndex.empty() : dagIndex;
        this.scrubber = scrubber == null ? PrivacyScrubber.defaultInstance() : scrubber;
        this.diagnosticSink = diagnosticSink == null ? System.out::println : diagnosticSink;
        this.capsuleSink = capsuleSink;

        List<CompiledRoute> compiled = new ArrayList<>(registrations.size() + 1);
        boolean hasExplicitHealth = false;
        RouteRegistration registeredFallback = null;
        for (RouteRegistration reg : registrations) {
            if ("*".equals(reg.method()) && "*".equals(reg.pathPattern())) {
                registeredFallback = reg;
                continue;
            }
            if ("GET".equals(reg.method()) && "/health".equals(reg.pathPattern())) {
                hasExplicitHealth = true;
            }
            compiled.add(new CompiledRoute(reg, splitPathSegments(reg.pathPattern())));
        }
        this.fallbackRoute = registeredFallback;
        if (!hasExplicitHealth) {
            RouteRegistration defaultHealth = new RouteRegistration(
                    "GET",
                    "/health",
                    "System.Health",
                    "h:builtin",
                    (ports, trace, in) -> ports.http().reply(200, Map.of("status", "UP"))
            );
            compiled.add(0, new CompiledRoute(defaultHealth, List.of("health")));
        }
        // Sort by specificity: fewer {param} segments first so static routes (e.g. /api/articles/feed)
        // never get shadowed by parameterized routes (/api/articles/{slug}).
        compiled.sort(java.util.Comparator.comparingInt(LoomHttpServer::countParamSegments));
        this.routes = List.copyOf(compiled);

        try {
            String bindAddr = resolveAddressFromEnv();
            InetSocketAddress isa = (bindAddr == null || bindAddr.isBlank())
                    ? new InetSocketAddress(port)
                    : new InetSocketAddress(bindAddr, port);
            this.server = HttpServer.create(isa, 0);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed binding LoomHttpServer on port " + port, ex);
        }
        this.virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(this.virtualExecutor);
        this.server.createContext("/", this::handleExchange);
    }

    public static Builder builder(EvidenceVector basePorts) {
        return new Builder(basePorts);
    }

    public static int resolvePortFromEnv() {
        String raw = System.getenv(ENV_SERVER_PORT);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_PORT;
        }
        return Integer.parseInt(raw.trim());
    }

    public static String resolveAddressFromEnv() {
        String raw = System.getenv(ENV_SERVER_ADDRESS);
        return (raw == null || raw.isBlank()) ? null : raw.trim();
    }

    public LoomHttpServer start() {
        server.start();
        return this;
    }

    public int boundPort() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            server.stop(0);
            virtualExecutor.close();
        }
    }

    private void handleExchange(HttpExchange exchange) {
        URI uri = exchange.getRequestURI();
        String rawPath = (uri == null || uri.getRawPath() == null || uri.getRawPath().isEmpty())
                ? "/"
                : uri.getRawPath();
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        ClockPort untracedClock = basePorts.clock() == null ? ClockPort.system() : basePorts.clock();
        HttpPort baseHttp = basePorts.http() == null ? new StandardHttpPort(untracedClock) : basePorts.http();
        HttpPort reqHttp = baseHttp.withRequestContext(rawPath, untracedClock);

        try {
            List<String> reqSegments;
            Map<String, String> queryParams;
            try {
                reqSegments = splitAndDecodeRequestSegments(rawPath);
                queryParams = parseQueryParams(uri == null ? null : uri.getRawQuery());
            } catch (IllegalArgumentException badUrl) {
                HttpOut badOut = reqHttp.fail(400, "BAD_REQUEST", "CONTRACT", "Malformed request URI", List.of());
                writeHttpOut(exchange, badOut);
                return;
            }

            MatchResult match = matchRoute(method, reqSegments);
            RouteRegistration reg;
            Map<String, String> matchedParams;
            if (match.route() == null) {
                if (!match.allowedMethods().isEmpty()) {
                    String allow = String.join(", ", match.allowedMethods());
                    HttpOut notAllowed = reqHttp
                            .fail(405, "BAD_REQUEST", "CONTRACT", "HTTP method not allowed", List.of())
                            .withHeader("Allow", allow);
                    writeHttpOut(exchange, notAllowed);
                    return;
                } else if (fallbackRoute != null) {
                    reg = fallbackRoute;
                    matchedParams = Map.of();
                } else {
                    HttpOut notFound = reqHttp.fail(404, "RECORD_NOT_FOUND", "NOT_FOUND", "Endpoint not found", List.of());
                    writeHttpOut(exchange, notFound);
                    return;
                }
            } else {
                reg = match.route().registration();
                matchedParams = match.pathParams();
            }

            byte[] rawBodyBytes;
            try {
                rawBodyBytes = readBoundedBody(exchange.getRequestBody(), MAX_BODY_BYTES);
            } catch (BodyTooLargeException tooLarge) {
                HttpOut payloadOut = reqHttp.fail(
                        413, "BAD_REQUEST", "CONTRACT", "Request payload exceeds 64 KiB limit", List.of());
                writeHttpOut(exchange, payloadOut);
                return;
            }

            String rawBody = rawBodyBytes.length == 0 ? "" : new String(rawBodyBytes, StandardCharsets.UTF_8);
            Map<String, String> reqHeaders = extractFirstHeaders(exchange.getRequestHeaders());
            HttpIngress ingress = new HttpIngress(method, rawPath, matchedParams, queryParams, rawBody, reqHeaders);

            ExecutionTraceBuffer trace = new ExecutionTraceBuffer();
            EvidenceVector requestPorts = TracingPorts.wrap(basePorts.withHttp(reqHttp), trace);

            HttpOut httpOut = invokeArtifactSafely(reg, requestPorts, reqHttp, trace, ingress);
            try {
                emitDiagnosticIfFault(reg, httpOut, trace, ingress);
                writeHttpOut(exchange, httpOut);
            } catch (RuntimeException serEx) {
                HttpOut safeFallback = reqHttp.fail(
                        500, "INTERNAL_ERROR", "INTERNAL", "Internal server error", List.of());
                writeHttpOut(exchange, safeFallback);
            }
        } catch (IOException ignored) {
            // Client disconnected mid-flight; do not emit stack trace noise
        } finally {
            exchange.close();
        }
    }

    private HttpOut invokeArtifactSafely(
            RouteRegistration reg,
            EvidenceVector requestPorts,
            HttpPort reqHttp,
            ExecutionTraceBuffer trace,
            HttpIngress ingress
    ) {
        try {
            Object rawResult = reg.invoker().invoke(requestPorts, trace, ingress);
            if (rawResult instanceof HttpOut out) {
                return out;
            }
            return reqHttp.reply(200, rawResult);
        } catch (OutOfMemoryError fatal) {
            throw fatal;
        } catch (Throwable unhandled) {
            String failNode = trace.currentNodeId();
            Map<String, Object> slice = BackwardDataflowSlicer.slice(
                    reg.artifactName(), failNode, dagIndex, trace, scrubber);
            ReplayCapsule capsule = ReplayCapsuleRecorder.recordFault(
                    reg.artifactName(), reg.artifactHash(), 0L, ingress, trace, dagIndex, scrubber);
            if (capsuleSink != null) {
                capsuleSink.accept(capsule);
            }
            UnifiedDiagnosticEnvelope bugEnv = new UnifiedDiagnosticEnvelope(
                    "PORT",
                    "BUG_INTERNAL",
                    reg.artifactName() + "#" + failNode,
                    Map.of("exception", unhandled.getClass().getSimpleName()),
                    slice,
                    List.of("handled_outcome", "unhandled_throwable"),
                    capsule.capsuleId(),
                    List.of("inspect_node", failNode)
            );
            return reqHttp.fail(500, "INTERNAL_ERROR", "INTERNAL", "Internal server error", List.of(), bugEnv);
        }
    }

    private void emitDiagnosticIfFault(
            RouteRegistration reg,
            HttpOut out,
            ExecutionTraceBuffer trace,
            HttpIngress ingress
    ) {
        UnifiedDiagnosticEnvelope diag = out.internalDiag();
        if (diag == null && out.status() >= 500) {
            ReplayCapsule capsule = ReplayCapsuleRecorder.recordFault(
                    reg.artifactName(), reg.artifactHash(), 0L, ingress, trace, dagIndex, scrubber);
            if (capsuleSink != null) {
                capsuleSink.accept(capsule);
            }
            diag = capsule.expectedDiagnostic();
        }
        if (diag != null) {
            diagnosticSink.accept(diag.toJsonLine());
        }
    }

    private static void writeHttpOut(HttpExchange exchange, HttpOut out) throws IOException {
        Headers respHeaders = exchange.getResponseHeaders();
        respHeaders.set("X-Content-Type-Options", "nosniff");
        for (Map.Entry<String, String> h : out.headers().entrySet()) {
            respHeaders.set(h.getKey(), h.getValue());
        }

        if (out.status() == 204 || out.body() == null) {
            exchange.sendResponseHeaders(out.status(), -1L);
            return;
        }

        byte[] payload = StrictJsonCodec.writeBytes(out.body());
        if (!respHeaders.containsKey("Content-Type")) {
            respHeaders.set("Content-Type", "application/json; charset=utf-8");
        }
        exchange.sendResponseHeaders(out.status(), payload.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(payload);
        }
    }

    private static byte[] readBoundedBody(InputStream rawIn, int maxBytes) throws IOException {
        if (rawIn == null) {
            return new byte[0];
        }
        try (LimitedInputStream in = new LimitedInputStream(rawIn, maxBytes);
             ByteArrayOutputStream baos = new ByteArrayOutputStream(256)) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        }
    }

    private record MatchResult(
            CompiledRoute route,
            Map<String, String> pathParams,
            Set<String> allowedMethods
    ) {
    }

    private MatchResult matchRoute(String method, List<String> reqSegments) {
        Set<String> allowedForPath = new LinkedHashSet<>();
        for (CompiledRoute candidate : routes) {
            Map<String, String> extracted = matchSegments(candidate.segments(), reqSegments);
            if (extracted != null) {
                if (candidate.registration().method().equals(method)) {
                    return new MatchResult(candidate, extracted, Set.of());
                }
                allowedForPath.add(candidate.registration().method());
            }
        }
        return new MatchResult(null, Map.of(), allowedForPath);
    }

    private static Map<String, String> matchSegments(List<String> patternSegs, List<String> reqSegs) {
        if (patternSegs.size() != reqSegs.size()) {
            return null;
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (int i = 0; i < patternSegs.size(); i++) {
            String pat = patternSegs.get(i);
            String req = reqSegs.get(i);
            if (pat.startsWith("{") && pat.endsWith("}") && pat.length() > 2) {
                String name = pat.substring(1, pat.length() - 1);
                if (req.isEmpty()) {
                    return null;
                }
                params.put(name, req);
            } else if (!pat.equals(req)) {
                return null;
            }
        }
        return Collections.unmodifiableMap(params);
    }

    private static int countParamSegments(CompiledRoute route) {
        int count = 0;
        for (String seg : route.segments()) {
            if (seg.startsWith("{") && seg.endsWith("}") && seg.length() > 2) {
                count++;
            }
        }
        return count;
    }

    private static List<String> splitPathSegments(String path) {
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return List.of();
        }
        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        if (trimmed.endsWith("/") && trimmed.length() > 1) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty()) {
            return List.of();
        }
        return List.of(trimmed.split("/", -1));
    }

    private static List<String> splitAndDecodeRequestSegments(String rawPath) {
        List<String> rawSegs = splitPathSegments(rawPath);
        if (rawSegs.isEmpty()) {
            return List.of();
        }
        List<String> decoded = new ArrayList<>(rawSegs.size());
        for (String seg : rawSegs) {
            decoded.add(URLDecoder.decode(seg, StandardCharsets.UTF_8));
        }
        return List.copyOf(decoded);
    }

    private static Map<String, String> parseQueryParams(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        String[] pairs = rawQuery.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            if (eq < 0) {
                out.put(URLDecoder.decode(pair, StandardCharsets.UTF_8), "");
            } else {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                out.put(k, v);
            }
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<String, String> extractFirstHeaders(Headers headers) {
        if (headers == null || headers.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>(headers.size());
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getValue() != null && !e.getValue().isEmpty()) {
                out.put(e.getKey(), e.getValue().get(0));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    public static final class Builder {
        private final EvidenceVector basePorts;
        private int port = resolvePortFromEnv();
        private final List<RouteRegistration> routes = new ArrayList<>();
        private DagIndex dagIndex = DagIndex.empty();
        private PrivacyScrubber scrubber = PrivacyScrubber.defaultInstance();
        private Consumer<String> diagnosticSink = System.out::println;
        private Consumer<ReplayCapsule> capsuleSink;

        private Builder(EvidenceVector basePorts) {
            this.basePorts = Objects.requireNonNull(basePorts, "basePorts");
        }

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder route(String method, String pathPattern, String artifactName, ArtifactInvoker invoker) {
            return route(method, pathPattern, artifactName, "h:0", invoker);
        }

        public Builder route(
                String method,
                String pathPattern,
                String artifactName,
                String artifactHash,
                ArtifactInvoker invoker
        ) {
            this.routes.add(new RouteRegistration(method, pathPattern, artifactName, artifactHash, invoker));
            return this;
        }

        public Builder routes(List<RouteRegistration> registrations) {
            this.routes.addAll(Objects.requireNonNull(registrations, "registrations"));
            return this;
        }

        public Builder dagIndex(DagIndex dagIndex) {
            this.dagIndex = Objects.requireNonNull(dagIndex, "dagIndex");
            return this;
        }

        public Builder scrubber(PrivacyScrubber scrubber) {
            this.scrubber = Objects.requireNonNull(scrubber, "scrubber");
            return this;
        }

        public Builder diagnosticSink(Consumer<String> diagnosticSink) {
            this.diagnosticSink = Objects.requireNonNull(diagnosticSink, "diagnosticSink");
            return this;
        }

        public Builder capsuleSink(Consumer<ReplayCapsule> capsuleSink) {
            this.capsuleSink = capsuleSink;
            return this;
        }

        public LoomHttpServer build() {
            return new LoomHttpServer(port, basePorts, routes, dagIndex, scrubber, diagnosticSink, capsuleSink);
        }
    }
}
