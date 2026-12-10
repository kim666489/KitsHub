import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** เชื่อม Git smart HTTP เข้ากับ git-http-backend ที่ติดตั้งมากับ Git for Windows */
public final class KitsGitHttpHandler implements HttpHandler {
    private final Path projectRoot;
    private final Path backend;
    private final KitsRepositoryStore repositories;
    private final KitsProtocol.UserStore users;
    private final KitsAuditLog audit;
    private final long maxRequestBytes;

    public KitsGitHttpHandler(
            Path projectRoot, Path configuredBackend, KitsRepositoryStore repositories,
            KitsProtocol.UserStore users, KitsAuditLog audit, long maxRequestBytes) throws IOException {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.backend = configuredBackend == null ? findBackend() : configuredBackend.toAbsolutePath().normalize();
        if (!Files.isRegularFile(this.backend)) throw new IOException("git-http-backend was not found: " + backend);
        this.repositories = repositories;
        this.users = users;
        this.audit = audit;
        this.maxRequestBytes = maxRequestBytes;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        try {
            if (!path.startsWith("/git/")) {
                respond(exchange, 404, "not found");
                return;
            }
            String[] parts = path.substring("/git/".length()).split("/", -1);
            if (parts.length < 2 || !parts[1].endsWith(".git")) {
                respond(exchange, 404, "repository not found");
                return;
            }
            String owner = parts[0];
            String repository = parts[1].substring(0, parts[1].length() - 4);
            if (!KitsProtocol.UserStore.validUsername(owner)
                    || !repository.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
                respond(exchange, 404, "repository not found");
                return;
            }
            if (!Files.isDirectory(projectRoot.resolve(owner).resolve(repository + ".git"))) {
                respond(exchange, 404, "repository not found");
                return;
            }
            String username = authenticateBasic(exchange.getRequestHeaders().getFirst("Authorization"));
            boolean writeRequest = isReceivePack(exchange.getRequestURI(), exchange.getRequestMethod());
            boolean allowed = writeRequest
                    ? username != null && repositories.canWrite(username, owner, repository)
                    : (username != null && repositories.canRead(username, owner, repository))
                        || repositories.isPublic(owner, repository);
            if (!allowed) {
                if (username == null) {
                    exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"KitsHub Git\"");
                    respond(exchange, 401, "authentication required");
                } else {
                    respond(exchange, 403, "repository access denied");
                }
                audit.record(username, writeRequest ? "git.push" : "git.fetch", "denied");
                return;
            }
            long declaredLength = parseContentLength(exchange.getRequestHeaders().getFirst("Content-Length"));
            if (declaredLength > maxRequestBytes) {
                respond(exchange, 413, "Git request exceeds configured transfer limit");
                return;
            }
            runBackend(exchange, owner, repository, username);
            audit.record(username, writeRequest ? "git.push" : "git.fetch", "completed");
        } catch (IllegalArgumentException e) {
            respond(exchange, 400, e.getMessage());
        } catch (IOException e) {
            audit.record("anonymous", "git.http", "failed");
            if (exchange.getResponseCode() == -1) respond(exchange, 502, "Git HTTP backend failed");
            else exchange.close();
            throw e;
        }
    }

    private String authenticateBasic(String authorization) throws IOException {
        if (authorization == null || !authorization.startsWith("Basic ")) return null;
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(authorization.substring("Basic ".length()).trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
        String credentials = new String(decoded, StandardCharsets.UTF_8);
        int separator = credentials.indexOf(':');
        if (separator <= 0) return null;
        String username = credentials.substring(0, separator);
        KitsProtocol.UserStore.User user = users.find(username);
        if (user == null || !users.checkPassword(user, credentials.substring(separator + 1))) return null;
        return username;
    }

    private void runBackend(HttpExchange exchange, String owner, String repository, String username)
            throws IOException {
        URI uri = exchange.getRequestURI();
        String pathInfo = uri.getPath().substring("/git".length());
        ProcessBuilder builder = new ProcessBuilder(backend.toString()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.put("GIT_PROJECT_ROOT", projectRoot.toString());
        env.put("GIT_HTTP_EXPORT_ALL", "1");
        env.put("PATH_INFO", pathInfo);
        env.put("QUERY_STRING", uri.getRawQuery() == null ? "" : uri.getRawQuery());
        env.put("REQUEST_METHOD", exchange.getRequestMethod());
        env.put("CONTENT_TYPE", valueOrEmpty(exchange.getRequestHeaders().getFirst("Content-Type")));
        env.put("CONTENT_LENGTH", valueOrEmpty(exchange.getRequestHeaders().getFirst("Content-Length")));
        env.put("GATEWAY_INTERFACE", "CGI/1.1");
        env.put("SERVER_PROTOCOL", exchange.getProtocol());
        env.put("SCRIPT_NAME", "/git");
        env.put("REQUEST_URI", uri.toString());
        env.put("REMOTE_ADDR", exchange.getRemoteAddress().getAddress().getHostAddress());
        env.put("REMOTE_PORT", Integer.toString(exchange.getRemoteAddress().getPort()));
        env.put("SERVER_NAME", exchange.getLocalAddress().getHostString());
        env.put("SERVER_PORT", Integer.toString(exchange.getLocalAddress().getPort()));
        String gitProtocol = exchange.getRequestHeaders().getFirst("Git-Protocol");
        if (gitProtocol != null) env.put("HTTP_GIT_PROTOCOL", gitProtocol);
        if (username != null) env.put("REMOTE_USER", username);

        Process process = builder.start();
        AtomicReference<IOException> inputFailure = new AtomicReference<>();
        Thread inputPump = new Thread(() -> copyRequestBody(exchange, process, inputFailure), "kitshub-git-request");
        inputPump.setDaemon(true);
        inputPump.start();

        try (InputStream output = process.getInputStream()) {
            byte[] cgiHeader = readCgiHeader(output);
            applyCgiHeaders(exchange, cgiHeader);
            long responseLength = contentLength(cgiHeader);
            exchange.sendResponseHeaders(statusCode(cgiHeader), responseLength);
            try (OutputStream response = exchange.getResponseBody()) {
                output.transferTo(response);
            }
        } finally {
            try {
                inputPump.join(TimeUnit.MINUTES.toMillis(2));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
                throw new IOException("interrupted while forwarding Git request", e);
            }
        }
        if (inputPump.isAlive()) {
            process.destroyForcibly();
            throw new IOException("Git request body forwarding timed out");
        }
        if (inputFailure.get() != null) throw inputFailure.get();
        try {
            if (!process.waitFor(2, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException("Git HTTP backend timed out");
            }
            if (process.exitValue() != 0) throw new IOException("Git HTTP backend exited with an error");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for Git HTTP backend", e);
        }
    }

    private void copyRequestBody(HttpExchange exchange, Process process, AtomicReference<IOException> failure) {
        try (InputStream request = exchange.getRequestBody(); OutputStream backendInput = process.getOutputStream()) {
            byte[] buffer = new byte[64 * 1024];
            long copied = 0;
            int count;
            while ((count = request.read(buffer)) != -1) {
                copied += count;
                if (copied > maxRequestBytes) throw new IOException("Git request exceeds configured transfer limit");
                backendInput.write(buffer, 0, count);
            }
        } catch (IOException e) {
            failure.set(e);
            process.destroyForcibly();
        }
    }

    private static byte[] readCgiHeader(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int lastFour = 0;
        int lastTwo = 0;
        for (int i = 0; i < 65_536; i++) {
            int value = input.read();
            if (value < 0) throw new IOException("Git HTTP backend returned incomplete headers");
            bytes.write(value);
            lastFour = ((lastFour << 8) | value) & 0xffffffff;
            lastTwo = ((lastTwo << 8) | value) & 0xffff;
            if (lastFour == 0x0d0a0d0a || lastTwo == 0x0a0a) return bytes.toByteArray();
        }
        throw new IOException("Git HTTP backend response headers are too large");
    }

    private static void applyCgiHeaders(HttpExchange exchange, byte[] headerBytes) throws IOException {
        String headers = new String(headerBytes, StandardCharsets.ISO_8859_1);
        for (String line : headers.split("\\r?\\n")) {
            int separator = line.indexOf(':');
            if (separator <= 0 || line.regionMatches(true, 0, "Status:", 0, 7)) continue;
            String name = line.substring(0, separator).trim();
            String value = line.substring(separator + 1).trim();
            if (name.equalsIgnoreCase("content-length") || name.equalsIgnoreCase("transfer-encoding")
                    || name.equalsIgnoreCase("connection")) continue;
            exchange.getResponseHeaders().set(name, value);
        }
    }

    private static int statusCode(byte[] headerBytes) {
        String headers = new String(headerBytes, StandardCharsets.ISO_8859_1);
        for (String line : headers.split("\\r?\\n")) {
            if (line.regionMatches(true, 0, "Status:", 0, 7)) {
                String[] parts = line.substring(7).trim().split("\\s+", 2);
                try {
                    return Integer.parseInt(parts[0]);
                } catch (NumberFormatException ignored) {
                    return 500;
                }
            }
        }
        return 200;
    }

    private static long contentLength(byte[] headerBytes) {
        String headers = new String(headerBytes, StandardCharsets.ISO_8859_1);
        for (String line : headers.split("\\r?\\n")) {
            if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                try {
                    return Long.parseLong(line.substring(15).trim());
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static boolean isReceivePack(URI uri, String method) {
        if (!method.equalsIgnoreCase("POST")) return false;
        String query = uri.getRawQuery();
        return uri.getPath().endsWith("/git-receive-pack")
                || (uri.getPath().endsWith("/info/refs") && query != null && query.contains("git-receive-pack"));
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }

    private static long parseContentLength(String value) throws IOException {
        if (value == null || value.isBlank()) return 0;
        try {
            long length = Long.parseLong(value);
            if (length < 0) throw new NumberFormatException();
            return length;
        } catch (NumberFormatException e) {
            throw new IOException("invalid Content-Length");
        }
    }

    private static void respond(HttpExchange exchange, int status, String message) throws IOException {
        byte[] body = message.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private static Path findBackend() throws IOException {
        Process process = new ProcessBuilder("git", "--exec-path").redirectErrorStream(true).start();
        byte[] output;
        try (InputStream input = process.getInputStream()) {
            output = input.readAllBytes();
        }
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("unable to locate Git executable directory");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while locating Git backend", e);
        }
        String executable = System.getProperty("os.name").toLowerCase().contains("win")
                ? "git-http-backend.exe" : "git-http-backend";
        return Path.of(new String(output, StandardCharsets.UTF_8).trim()).resolve(executable);
    }
}
