import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Enumeration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.security.GeneralSecurityException;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import sqlog.SQLog;
import sqlog.SQLogError;

/** ให้บริการหน้าเว็บ, REST API และ Git smart HTTP บนพอร์ตแยก */
public final class KitsWebServer implements AutoCloseable {
    private static final long SESSION_HOURS = 12;
    private static final int MAX_API_BODY = 1 << 20;

    private final Path applicationRoot;
    private final Json.JsonObject config;
    private final KitsProtocol.UserStore users;
    private final KitsRepositoryStore repositories;
    private final KitsGitStore gitStore;
    private final KitsCollaborationStore collaboration;
    private final KitsAuditLog audit;
    private final Map<String, WebSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, LoginBucket> loginBuckets = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private HttpServer server;
    private ExecutorService executor;
    private boolean started;

    public KitsWebServer(
            Path applicationRoot, Json.JsonObject config, KitsProtocol.UserStore users,
            KitsRepositoryStore repositories, KitsGitStore gitStore,
            KitsCollaborationStore collaboration, KitsAuditLog audit) {
        this.applicationRoot = applicationRoot.toAbsolutePath().normalize();
        this.config = config;
        this.users = users;
        this.repositories = repositories;
        this.gitStore = gitStore;
        this.collaboration = collaboration;
        this.audit = audit;
    }

    public void start() throws IOException {
        String host = config.optString("webHost", "127.0.0.1");
        int port = config.optInt("webPort", 8080);
        boolean tlsEnabled = config.optBoolean("webTlsEnabled", false);
        if (!tlsEnabled && !InetAddress.getByName(host).isLoopbackAddress()) {
            throw new IOException("web TLS is required when binding outside localhost");
        }
        if (tlsEnabled) ensureTlsKeystore();
        InetSocketAddress address = new InetSocketAddress(host, port);
        if (tlsEnabled) {
            HttpsServer https = HttpsServer.create(address, 64);
            https.setHttpsConfigurator(new HttpsConfigurator(loadTlsContext()));
            server = https;
        } else {
            server = HttpServer.create(address, 64);
        }
        server.createContext("/git/", new KitsGitHttpHandler(
                gitStore.projectRoot(), configuredGitBackend(), repositories, users, audit,
                configuredTransferLimit()));
        server.createContext("/", this::handle);
        executor = Executors.newFixedThreadPool(Math.max(2, config.optInt("webThreads", 8)));
        server.setExecutor(executor);
        server.start();
        started = true;
        System.out.println("[Log] KitsHub web listening on " + (tlsEnabled ? "https" : "http")
                + "://" + host + ":" + port);
        logInfo("web.listen", (tlsEnabled ? "https" : "http") + "://" + host + ":" + port);
    }

    @Override
    public void close() {
        if (started) server.stop(1);
        started = false;
        if (executor != null) executor.shutdown();
        sessions.clear();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        try {
            if (path.equals("/") || path.equals("/index.html")) {
                serveIndex(exchange);
            } else if (path.startsWith("/api/")) {
                handleApi(exchange, path);
            } else {
                respondText(exchange, 404, "not found");
            }
        } catch (IllegalArgumentException e) {
            respondJson(exchange, 400, error(e.getMessage()));
        } catch (SecurityException e) {
            respondJson(exchange, 403, error(e.getMessage()));
        } catch (IOException e) {
            audit.record(currentActor(exchange), "web.request", "failed");
            respondJson(exchange, 500, error("request failed"));
        }
    }

    private void handleApi(HttpExchange exchange, String path) throws IOException {
        String method = exchange.getRequestMethod();
        if (path.equals("/api/login") && method.equals("POST")) {
            login(exchange);
            return;
        }
        String username = sessionUser(exchange);
        if (username == null) {
            respondJson(exchange, 401, error("login required"));
            return;
        }
        if (path.equals("/api/me") && method.equals("GET")) {
            WebSession session = sessions.get(bearerToken(exchange));
            respondJson(exchange, 200, new Json.JsonObject()
                    .put("username", username)
                    .put("expiresAt", session.expiresAt.toString()));
            return;
        }
        if (path.equals("/api/logout") && method.equals("POST")) {
            String token = bearerToken(exchange);
            if (token != null) sessions.remove(token);
            audit.record(username, "web.logout", "success");
            respondJson(exchange, 200, new Json.JsonObject().put("ok", true));
            return;
        }
        if (path.equals("/api/repos") && method.equals("GET")) {
            Json.JsonArray result = new Json.JsonArray();
            for (Json.JsonObject info : repositories.listAccessible(username)) result.add(info);
            respondJson(exchange, 200, result);
            return;
        }
        if (path.equals("/api/repos") && method.equals("POST")) {
            Json.JsonObject body = requestObject(exchange);
            String name = required(body, "name");
            String visibility = body.optString("visibility", "private");
            repositories.create(username, name);
            try {
                gitStore.create(username, name);
                repositories.setVisibility(username, repositories.resolve(username, name), visibility);
            } catch (IOException | IllegalArgumentException e) {
                gitStore.delete(username, name);
                repositories.delete(username, repositories.resolve(username, name));
                throw e;
            }
            audit.record(username, "repo.create", name);
            respondJson(exchange, 201, repositories.repositoryInfo(username, name));
            return;
        }
        if (path.equals("/api/notifications") && method.equals("GET")) {
            respondJson(exchange, 200, collaboration.listNotifications(username));
            return;
        }
        String[] parts = path.substring("/api/".length()).split("/");
        if (parts.length >= 3 && parts[0].equals("repos")) {
            handleRepositoryApi(exchange, username, method, parts);
            return;
        }
        respondJson(exchange, 404, error("endpoint not found"));
    }

    private void handleRepositoryApi(HttpExchange exchange, String username, String method, String[] parts)
            throws IOException {
        KitsRepositoryStore.RepositoryRef ref = repositories.resolve(parts[1], parts[1] + "/" + parts[2]);
        if (parts.length == 3) {
            if (method.equals("GET")) {
                requireRead(username, ref);
                respondJson(exchange, 200, repositories.repositoryInfo(ref.owner, ref.name));
                return;
            }
            if (method.equals("PATCH")) {
                requireOwner(username, ref);
                Json.JsonObject body = requestObject(exchange);
                if (body.has("visibility")) {
                    repositories.setVisibility(username, ref, body.getString("visibility"));
                }
                if (body.has("name")) {
                    String newName = body.getString("name");
                    repositories.rename(username, ref, newName);
                    try {
                        gitStore.rename(ref.owner, ref.name, newName);
                        collaboration.renameRepository(ref.owner, ref.name, newName);
                    } catch (IOException e) {
                        KitsRepositoryStore.RepositoryRef renamed = repositories.resolve(username, newName);
                        try {
                            if (gitStore.exists(ref.owner, newName)) gitStore.rename(ref.owner, newName, ref.name);
                            repositories.rename(username, renamed, ref.name);
                        } catch (IOException rollbackError) {
                            e.addSuppressed(rollbackError);
                        }
                        throw e;
                    }
                    ref = repositories.resolve(username, newName);
                }
                audit.record(username, "repo.update", ref.id());
                respondJson(exchange, 200, repositories.repositoryInfo(ref.owner, ref.name));
                return;
            }
            if (method.equals("DELETE")) {
                requireOwner(username, ref);
                gitStore.delete(ref.owner, ref.name);
                collaboration.deleteRepository(ref.owner, ref.name);
                repositories.delete(username, ref);
                audit.record(username, "repo.delete", ref.id());
                respondJson(exchange, 200, new Json.JsonObject().put("ok", true));
                return;
            }
        }
        if (parts.length == 4 && parts[3].equals("visibility") && method.equals("PUT")) {
            requireOwner(username, ref);
            repositories.setVisibility(username, ref, required(requestObject(exchange), "visibility"));
            respondJson(exchange, 200, repositories.repositoryInfo(ref.owner, ref.name));
            return;
        }
        if (parts.length == 5 && parts[3].equals("collaborators")) {
            requireOwner(username, ref);
            String member = parts[4];
            if (method.equals("PUT")) {
                if (users.find(member) == null) throw new IllegalArgumentException("collaborator account not found");
                repositories.putCollaborator(username, ref, member, required(requestObject(exchange), "role"));
                respondJson(exchange, 200, repositories.repositoryInfo(ref.owner, ref.name));
                return;
            }
            if (method.equals("DELETE")) {
                repositories.removeCollaborator(username, ref, member);
                respondJson(exchange, 200, new Json.JsonObject().put("ok", true));
                return;
            }
        }
        requireRead(username, ref);
        if (parts.length == 4 && parts[3].equals("files") && method.equals("GET")) {
            Json.JsonArray files = new Json.JsonArray();
            for (String file : gitStore.listFiles(ref.owner, ref.name)) files.add(file);
            respondJson(exchange, 200, files);
            return;
        }
        if (parts.length == 4 && parts[3].equals("commits") && method.equals("GET")) {
            Json.JsonArray commits = new Json.JsonArray();
            for (Json.JsonObject commit : gitStore.listCommits(ref.owner, ref.name)) commits.add(commit);
            respondJson(exchange, 200, commits);
            return;
        }
        if (parts.length == 4 && parts[3].equals("issues")) {
            if (method.equals("GET")) {
                respondJson(exchange, 200, collaboration.listIssues(ref.owner, ref.name));
                return;
            }
            if (method.equals("POST")) {
                requireWrite(username, ref);
                Json.JsonObject body = requestObject(exchange);
                Json.JsonObject issue = collaboration.createIssue(
                        ref.owner, ref.name, username, required(body, "title"), body.optString("body", ""));
                notifyOwner(ref, username, "issue", "New issue: " + issue.getString("title"));
                respondJson(exchange, 201, issue);
                return;
            }
        }
        if (parts.length == 6 && parts[3].equals("issues") && parts[5].equals("comments")
                && method.equals("POST")) {
            requireWrite(username, ref);
            long issueId = parseId(parts[4]);
            Json.JsonObject comment = collaboration.addIssueComment(
                    ref.owner, ref.name, issueId, username, required(requestObject(exchange), "body"));
            respondJson(exchange, 201, comment);
            return;
        }
        if (parts.length == 4 && parts[3].equals("pulls")) {
            if (method.equals("GET")) {
                respondJson(exchange, 200, collaboration.listPullRequests(ref.owner, ref.name));
                return;
            }
            if (method.equals("POST")) {
                requireWrite(username, ref);
                Json.JsonObject body = requestObject(exchange);
                Json.JsonObject pull = collaboration.createPullRequest(
                        ref.owner, ref.name, username, required(body, "title"), body.optString("body", ""),
                        required(body, "sourceBranch"), required(body, "targetBranch"));
                notifyOwner(ref, username, "pull-request", "New pull request: " + pull.getString("title"));
                respondJson(exchange, 201, pull);
                return;
            }
        }
        if (parts.length == 6 && parts[3].equals("pulls") && parts[5].equals("reviews")
                && method.equals("POST")) {
            requireWrite(username, ref);
            long pullId = parseId(parts[4]);
            Json.JsonObject body = requestObject(exchange);
            Json.JsonObject review = collaboration.reviewPullRequest(
                    ref.owner, ref.name, pullId, username, body.optString("decision", "comment"),
                    body.optString("body", ""));
            for (Object value : collaboration.listPullRequests(ref.owner, ref.name)) {
                Json.JsonObject pull = (Json.JsonObject) value;
                if (pull.getLong("id") == pullId) {
                    collaboration.addNotification(pull.getString("author"), "review", ref.id(),
                            "New review on pull request: " + pull.getString("title"));
                    break;
                }
            }
            respondJson(exchange, 201, review);
            return;
        }
        respondJson(exchange, 404, error("endpoint not found"));
    }

    private void login(HttpExchange exchange) throws IOException {
        Json.JsonObject body = requestObject(exchange);
        String username = required(body, "username");
        String password = required(body, "password");
        String remoteAddress = exchange.getRemoteAddress().getAddress().getHostAddress();
        LoginBucket bucket = loginBuckets.computeIfAbsent(remoteAddress, ignored -> new LoginBucket());
        if (bucket.blocked()) {
            audit.record(username, "web.login", "rate-limited");
            respondJson(exchange, 429, error("too many login attempts; try again in 15 minutes"));
            return;
        }
        KitsProtocol.UserStore.User user = users.find(username);
        if (user == null || !users.checkPassword(user, password)) {
            bucket.failed();
            audit.record(username, "web.login", "denied");
            respondJson(exchange, 401, error("invalid credentials"));
            return;
        }
        loginBuckets.remove(remoteAddress);
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(token, new WebSession(username, Instant.now().plus(SESSION_HOURS, ChronoUnit.HOURS)));
        audit.record(username, "web.login", "success");
        respondJson(exchange, 200, new Json.JsonObject()
                .put("token", token)
                .put("username", username)
                .put("expiresAt", sessions.get(token).expiresAt.toString()));
    }

    private void serveIndex(HttpExchange exchange) throws IOException {
        Path page = applicationRoot.resolve("web").resolve("index.html");
        if (!Files.isRegularFile(page)) {
            respondText(exchange, 404, "KitsHub web UI is missing");
            return;
        }
        byte[] content = Files.readAllBytes(page);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        applySecurityHeaders(exchange);
        exchange.sendResponseHeaders(200, content.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(content);
        }
    }

    private SSLContext loadTlsContext() throws IOException {
        String keystorePath = config.optString("webKeyStore", "");
        String password = System.getenv("KITSHUB_WEB_KEYSTORE_PASSWORD");
        if (password == null || password.isBlank()) password = config.optString("webKeyStorePassword", "");
        if (keystorePath.isBlank() || password.isBlank()) {
            throw new IOException("TLS is enabled but webKeyStore or keystore password is missing");
        }
        try {
            KeyStore keyStore = KeyStore.getInstance(config.optString("webKeyStoreType", "PKCS12"));
            Path storePath = Path.of(keystorePath);
            if (!storePath.isAbsolute()) storePath = applicationRoot.resolve(storePath).normalize();
            try (InputStream input = Files.newInputStream(storePath)) {
                keyStore.load(input, password.toCharArray());
            }
            KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(keyStore, password.toCharArray());
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), null, null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IOException("unable to initialize web TLS", e);
        }
    }

    private void ensureTlsKeystore() throws IOException {
        String configuredPath = config.optString("webKeyStore", "");
        boolean configChanged = false;
        if (configuredPath.isBlank()) {
            configuredPath = "config/web-keystore.p12";
            config.put("webKeyStore", configuredPath);
            configChanged = true;
        }

        Path storePath = Path.of(configuredPath);
        if (!storePath.isAbsolute()) storePath = applicationRoot.resolve(storePath).normalize();
        String environmentPassword = System.getenv("KITSHUB_WEB_KEYSTORE_PASSWORD");
        String password = environmentPassword == null || environmentPassword.isBlank()
                ? config.optString("webKeyStorePassword", "") : environmentPassword;
        boolean storeExists = Files.isRegularFile(storePath);
        if (Files.exists(storePath) && !storeExists) {
            throw new IOException("TLS keystore path is not a regular file: " + storePath);
        }
        boolean generatedPassword = password.isBlank() && !storeExists;
        if (generatedPassword) password = generateKeystorePassword();
        if (storeExists && password.isBlank()) {
            throw new IOException("TLS keystore password is missing; set KITSHUB_WEB_KEYSTORE_PASSWORD");
        }

        if (!storeExists) {
            generateKeystore(storePath, password);
            System.out.println("[Log] Generated self-signed LAN TLS certificate: " + storePath);
            logInfo("web.tls", "Generated self-signed TLS keystore at " + storePath);
            if (environmentPassword == null || environmentPassword.isBlank()) {
                config.put("webKeyStorePassword", password);
                configChanged = true;
            }
        }

        if (configChanged) saveConfig();
    }

    private void generateKeystore(Path storePath, String password) throws IOException {
        Path parent = storePath.getParent();
        if (parent == null) throw new IOException("TLS keystore must have a parent directory");
        Files.createDirectories(parent);
        if (Files.isSymbolicLink(parent) || Files.isSymbolicLink(storePath)) {
            throw new IOException("TLS keystore path cannot use symbolic links");
        }

        Path temporary = Files.createTempFile(parent, ".kitshub-keystore-", ".p12");
        try {
            Files.delete(temporary);
            List<String> subjectAlternativeNames = new ArrayList<>();
            subjectAlternativeNames.add("DNS:localhost");
            subjectAlternativeNames.add("IP:127.0.0.1");
            try {
                Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
                if (interfaces != null) {
                    while (interfaces.hasMoreElements()) {
                        NetworkInterface networkInterface = interfaces.nextElement();
                        Enumeration<InetAddress> addresses = networkInterface.getInetAddresses();
                        while (addresses.hasMoreElements()) {
                            InetAddress address = addresses.nextElement();
                            if (address instanceof Inet4Address && !address.isLoopbackAddress()
                                    && !address.isLinkLocalAddress()) {
                                String san = "IP:" + address.getHostAddress();
                                if (!subjectAlternativeNames.contains(san)) subjectAlternativeNames.add(san);
                            }
                        }
                    }
                }
            } catch (SocketException e) {
                throw new IOException("unable to detect LAN addresses for TLS certificate", e);
            }

            List<String> command = List.of(
                    "keytool", "-genkeypair", "-noprompt",
                    "-alias", "kitshub",
                    "-keyalg", "RSA",
                    "-keysize", "2048",
                    "-validity", "3650",
                    "-storetype", "PKCS12",
                    "-keystore", temporary.toString(),
                    "-storepass:env", "KITSHUB_KEYSTORE_PASSWORD",
                    "-keypass:env", "KITSHUB_KEYSTORE_PASSWORD",
                    "-dname", "CN=KitsHub, OU=KitsHub, O=KitsHub, L=Local, ST=Local, C=TH",
                    "-ext", "SAN=" + String.join(",", subjectAlternativeNames));
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            builder.environment().put("KITSHUB_KEYSTORE_PASSWORD", password);
            Process process = builder.start();
            try {
                if (!process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    throw new IOException("keytool timed out while creating the TLS keystore");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
                throw new IOException("interrupted while creating the TLS keystore", e);
            }
            byte[] output;
            try (InputStream stream = process.getInputStream()) {
                output = stream.readAllBytes();
            }
            if (process.exitValue() != 0) {
                throw new IOException("keytool failed to create TLS keystore: "
                        + new String(output, StandardCharsets.UTF_8).trim());
            }
            try {
                Files.move(temporary, storePath, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, storePath);
            }
            setPrivatePermissions(storePath);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private String generateKeystorePassword() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void saveConfig() throws IOException {
        Path configPath = applicationRoot.resolve("config").resolve("config.json");
        Files.createDirectories(configPath.getParent());
        Path temporary = Files.createTempFile(configPath.getParent(), "config-", ".tmp");
        try {
            Files.writeString(temporary, config.toString(4), StandardCharsets.UTF_8);
            setPrivatePermissions(temporary);
            try {
                Files.move(temporary, configPath, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, configPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        setPrivatePermissions(configPath);
    }

    private static void setPrivatePermissions(Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions
                    .fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // Windows does not expose POSIX permission bits.
        }
    }

    private void logInfo(String action, String message) throws IOException {
        Path logDirectory = applicationRoot.resolve("logs");
        Files.createDirectories(logDirectory);
        SQLogError result = SQLog.logInfo(action, message);
        if (result == SQLogError.NOT_OPEN) {
            result = SQLog.loadLogs(logDirectory);
            if (result == SQLogError.SUCCESS) result = SQLog.logInfo(action, message);
        }
        if (result != SQLogError.SUCCESS) {
            throw new IOException("SQLog write failed: " + result);
        }
    }

    private Path configuredGitBackend() {
        String path = config.optString("gitHttpBackend", "");
        return path.isBlank() ? null : Path.of(path);
    }

    private long configuredTransferLimit() {
        Object value = config.opt("maxTransferBytes", 1L << 30);
        return value instanceof Number ? ((Number) value).longValue() : 1L << 30;
    }

    private void requireRead(String username, KitsRepositoryStore.RepositoryRef ref) throws IOException {
        if (!repositories.canRead(username, ref.owner, ref.name)) throw new SecurityException("repository access denied");
    }

    private void requireWrite(String username, KitsRepositoryStore.RepositoryRef ref) throws IOException {
        if (!repositories.canWrite(username, ref.owner, ref.name)) throw new SecurityException("repository write denied");
    }

    private void requireOwner(String username, KitsRepositoryStore.RepositoryRef ref) {
        if (!username.equals(ref.owner)) throw new SecurityException("only the repository owner can manage it");
    }

    private void notifyOwner(KitsRepositoryStore.RepositoryRef ref, String actor, String type, String message)
            throws IOException {
        if (!actor.equals(ref.owner)) {
            collaboration.addNotification(ref.owner, type, ref.id(), message);
        }
    }

    private Json.JsonObject requestObject(HttpExchange exchange) throws IOException {
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if (length != null && Long.parseLong(length) > MAX_API_BODY) {
            throw new IllegalArgumentException("request body is too large");
        }
        byte[] bytes;
        try (InputStream input = exchange.getRequestBody()) {
            bytes = input.readNBytes(MAX_API_BODY + 1);
        }
        if (bytes.length > MAX_API_BODY) throw new IllegalArgumentException("request body is too large");
        Object parsed;
        try {
            parsed = Json.parse(new String(bytes, StandardCharsets.UTF_8));
        } catch (Json.JsonParseException e) {
            throw new IllegalArgumentException("invalid JSON request body", e);
        }
        if (!(parsed instanceof Json.JsonObject)) throw new IllegalArgumentException("JSON object required");
        return (Json.JsonObject) parsed;
    }

    private String sessionUser(HttpExchange exchange) throws IOException {
        String token = bearerToken(exchange);
        if (token == null) return null;
        WebSession session = sessions.get(token);
        if (session == null) return null;
        if (!session.expiresAt.isAfter(Instant.now())) {
            sessions.remove(token);
            return null;
        }
        return session.username;
    }

    private static String bearerToken(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        return header != null && header.startsWith("Bearer ") ? header.substring(7).trim() : null;
    }

    private String currentActor(HttpExchange exchange) {
        String token = bearerToken(exchange);
        WebSession session = token == null ? null : sessions.get(token);
        return session == null ? "anonymous" : session.username;
    }

    private static long parseId(String text) {
        try {
            long id = Long.parseLong(text);
            if (id < 1) throw new NumberFormatException();
            return id;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid item id");
        }
    }

    private static String required(Json.JsonObject object, String key) {
        String value = object.optString(key, "");
        if (value.isBlank()) throw new IllegalArgumentException(key + " is required");
        return value;
    }

    private static Json.JsonObject error(String message) {
        return new Json.JsonObject().put("error", message == null ? "request failed" : message);
    }

    private static void respondJson(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        applySecurityHeaders(exchange);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static void respondText(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        applySecurityHeaders(exchange);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static final class WebSession {
        final String username;
        final Instant expiresAt;

        WebSession(String username, Instant expiresAt) {
            this.username = username;
            this.expiresAt = expiresAt;
        }
    }

    private static void applySecurityHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Content-Security-Policy",
                "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
                        + "object-src 'none'; base-uri 'none'; frame-ancestors 'none'");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        if (exchange instanceof com.sun.net.httpserver.HttpsExchange) {
            exchange.getResponseHeaders().set("Strict-Transport-Security", "max-age=31536000");
        }
    }

    private static final class LoginBucket {
        private static final int MAX_FAILURES = 5;
        private static final long WINDOW_MILLIS = 15 * 60 * 1000L;
        private int failures;
        private long resetAt;

        synchronized boolean blocked() {
            long now = System.currentTimeMillis();
            if (now >= resetAt) {
                failures = 0;
                resetAt = now + WINDOW_MILLIS;
            }
            return failures >= MAX_FAILURES;
        }

        synchronized void failed() {
            long now = System.currentTimeMillis();
            if (now >= resetAt) {
                failures = 0;
                resetAt = now + WINDOW_MILLIS;
            }
            failures++;
        }
    }
}
