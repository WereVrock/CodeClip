package wv.codeclip.headless;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import wv.codeclip.modecontext.ModeContext;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;
import wv.codeclip.html.HtmlDirectory;

/**
 * In-process, loopback-only HTTP front end for HeadlessEngine.
 * One instance per running CodeClip; random port, random token.
 */
final class HeadlessServer {

    private static final int MAX_BODY_BYTES = 4_000_000;

    private static final String HELP = """
            Endpoints (plain-text responses; first line = status: OK, PARTIAL, ERR or CONFIRM <id>;
            the same status is also in the X-CodeClip-Status response header):
              GET  /list                    project files: path<TAB>size
              POST /read                    body: file names, comma or newline separated (bare names work if unique)
              POST /write?path=js/app.js    body: the COMPLETE new file content (creates or overwrites ONE file)
              POST /paste                   body: text with @@PATCH blocks and/or #@FileStart:/#@FileEnd blocks
              POST /reply                   body: <id> yes|no   (answers a CONFIRM question)
              POST /cancel                  discards the pending paste
              GET  /help

            Rules:
            - Paths are relative to the project root. No '..', no absolute paths, no hidden files/folders, no links.
            - Not accessible: .prtcl, .properties, buildinfo*, protocol/backup/checkpoint folders, script/executable types.
            - Nothing is executed. There are no commands for settings, projects, language, protocols or checkpoints.
            - @@Enable/@@Copy/@@Move/@@Delete are not available: use /list and /read instead.
            - /read returns LF line endings; existing CRLF files keep CRLF on write.
            - @@FIND must match exactly once. If only a whitespace-tolerant match exists you get CONFIRM <id>;
              nothing is written until every question is answered. A new /write or /paste discards a pending one.
            - HTTP 409 means the user changed project or mode in CodeClip; the user must restart Headless Access.
            - Max body size 4 MB.
            """;

    private final HeadlessEngine engine;
    private final HttpServer http;
    private final ExecutorService pool;
    private final Path rootReal;
    private final String token;
    private final byte[] tokenBytes;
    private final int port;
    private final Consumer<String> log;
    private final Runnable onChanged;

    private HeadlessServer(HttpServer http, Path rootReal, Consumer<String> log, Runnable onChanged) {
        byte[] rnd = new byte[24];
        new SecureRandom().nextBytes(rnd);
        this.token = Base64.getUrlEncoder().withoutPadding().encodeToString(rnd);
        this.tokenBytes = token.getBytes(StandardCharsets.UTF_8);
        this.http = http;
        this.rootReal = rootReal;
        this.log = log;
        this.onChanged = onChanged;
        this.port = http.getAddress().getPort();
        this.engine = new HeadlessEngine(new HeadlessPathGuard(rootReal));
        this.pool = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r, "codeclip-headless");
            t.setDaemon(true);
            return t;
        });
    }

    static Path validateRoot(File dir) throws IOException {
        if (dir == null || !dir.isDirectory()) {
            throw new IOException("The HTML directory does not exist.");
        }
        Path real = dir.toPath().toRealPath();
        if (real.getNameCount() < 2) {
            throw new IOException("The root is too shallow (drive root or top-level folder): " + real);
        }
        Path home = Path.of(System.getProperty("user.home")).toRealPath();
        if (home.startsWith(real)) {
            throw new IOException("The root is your home folder or one of its parents: " + real);
        }
        return real;
    }

    static HeadlessServer start(Path rootReal, Consumer<String> log, Runnable onChanged) throws IOException {
        HttpServer http = HttpServer.create(
                new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 8);
        HeadlessServer s = new HeadlessServer(http, rootReal, log, onChanged);
        http.createContext("/", s::handle);
        http.setExecutor(s.pool);
        http.start();
        return s;
    }

    void stop() {
        http.stop(0);
        pool.shutdownNow();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    Path root() {
        return rootReal;
    }

    String connectionInfo() {
        return """
                CodeClip headless access: one HTML project, this CodeClip instance only
                Base URL     : %s
                Token        : %s   (send as header  Authorization: Bearer <token>)
                Project root : %s   (all paths are relative to it)
                Valid only while this CodeClip window is open and Headless Access is ON.
                Port and token change every time it is started.

                """.formatted(baseUrl(), token, rootReal)
                + HELP
                + "\nExample:\n  curl -s -H \"Authorization: Bearer " + token + "\" " + baseUrl() + "/list\n";
    }

    // ------------------------------------------------------------------

    private void handle(HttpExchange ex) {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        try {
            if (!hostOk(ex.getRequestHeaders().getFirst("Host"))) {
                send(ex, 403, "ERR", "Bad Host header.");
                return;
            }
            if (ex.getRequestHeaders().containsKey("Origin")) {
                send(ex, 403, "ERR", "Browser (cross-origin) requests are not allowed.");
                return;
            }
            if (!tokenOk(ex.getRequestHeaders().getFirst("Authorization"))) {
                send(ex, 401, "ERR", "Missing or wrong token. Header must be: Authorization: Bearer <token>");
                return;
            }
            if (!projectUnchanged()) {
                send(ex, 409, "ERR", "The project or mode changed in CodeClip since Headless Access was started. "
                        + "Ask the user to stop and start Headless Access again.");
                return;
            }

            String shown = path;
            boolean writes = false;
            HeadlessEngine.Response r;
            switch (method + " " + path) {
                case "GET /help" -> r = HeadlessEngine.Response.ok(HELP);
                case "GET /list" -> r = run(engine::list);
                case "POST /read" -> {
                    String b = readBody(ex);
                    if (b == null) {
                        return;
                    }
                    String names = b.strip().replaceAll("\\s*\\R\\s*", ", ");
                    r = run(() -> engine.read(names));
                }
                case "POST /write" -> {
                    String p = queryParam(ex, "path");
                    if (p == null || p.isBlank()) {
                        send(ex, 400, "ERR", "Usage: POST /write?path=relative/file.ext with the full file content as body.");
                        return;
                    }
                    String b = readBody(ex);
                    if (b == null) {
                        return;
                    }
                    shown = "/write " + p.replaceAll("[\\r\\n]", " ");
                    writes = true;
                    r = run(() -> engine.write(p, b));
                }
                case "POST /paste" -> {
                    String b = readBody(ex);
                    if (b == null) {
                        return;
                    }
                    String text = b.replace("\r\n", "\n");
                    writes = true;
                    r = run(() -> engine.paste(text));
                }
                case "POST /reply" -> {
                    String b = readBody(ex);
                    if (b == null) {
                        return;
                    }
                    String a = b.strip();
                    writes = true;
                    r = run(() -> engine.reply(a));
                }
                case "POST /cancel" -> r = run(engine::cancel);
                default -> {
                    send(ex, 404, "ERR", "Unknown endpoint or method. GET /help lists them.");
                    return;
                }
            }

            String status = r.status();
            log.accept("Headless " + shown + " -> " + status);
            if (writes && (status.startsWith("OK") || status.startsWith("PARTIAL"))) {
                onChanged.run();
            }
            send(ex, 200, status, r.text());
        } catch (Throwable t) {
            try {
                send(ex, 500, "ERR", "Internal error: " + t);
            } catch (Throwable ignored) {
                // response already started
            }
        } finally {
            ex.close();
        }
    }

    private HeadlessEngine.Response run(Supplier<HeadlessEngine.Response> s) {
        synchronized (engine) {
            return s.get();
        }
    }

    private boolean hostOk(String host) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("127.0.0.1:" + port) || h.equals("localhost:" + port);
    }

    private boolean tokenOk(String header) {
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return false;
        }
        byte[] given = header.substring(7).strip().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(given, tokenBytes);
    }

    private boolean projectUnchanged() {
        try {
            return ModeContext.isHtmlMode()
                    && HtmlDirectory.isSet()
                    && HtmlDirectory.get().toPath().toRealPath().equals(rootReal);
        } catch (IOException e) {
            return false;
        }
    }

    private String readBody(HttpExchange ex) throws IOException {
        byte[] b = ex.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (b.length > MAX_BODY_BYTES) {
            send(ex, 413, "ERR", "Body is too large (limit 4 MB). Nothing was applied.");
            return null;
        }
        return new String(b, StandardCharsets.UTF_8);
    }

    private static String queryParam(HttpExchange ex, String name) {
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) {
            return null;
        }
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            if (k.equals(name)) {
                return URLDecoder.decode(eq < 0 ? "" : pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static void send(HttpExchange ex, int code, String status, String text) throws IOException {
        String body = status + "\n" + (text == null ? "" : text);
        if (!body.endsWith("\n")) {
            body += "\n";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("X-CodeClip-Status", status);
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}