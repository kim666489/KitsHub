import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.io.IOException;
import java.security.KeyPair;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** ทดสอบ REST API, สิทธิ์, collaboration และ Git smart HTTP ด้วย Git CLI */
public final class KitsWebIntegrationTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("kitshub-web-test-");
        int port = availablePort();
        KitsWebServer web = null;
        try {
            KitsProtocol.UserStore users = new KitsProtocol.UserStore(root.resolve("data").resolve("users.db"));
            KeyPair aliceKeys = KitsProtocol.generateRsa();
            KeyPair bobKeys = KitsProtocol.generateRsa();
            users.add("alice", "alice-local-password", aliceKeys.getPublic());
            users.add("bob", "bob-local-password", bobKeys.getPublic());
            KitsRepositoryStore repositories = new KitsRepositoryStore(root.resolve("data").resolve("repositories"));
            KitsGitStore gitStore = new KitsGitStore(
                    root.resolve("data").resolve("git"), root.resolve("data").resolve("tmp"), 1024 * 1024);
            KitsCollaborationStore collaboration = new KitsCollaborationStore(root.resolve("data").resolve("collaboration"));
            KitsAuditLog audit = new KitsAuditLog(root.resolve("logs").resolve("audit.jsonl"));
            Files.createDirectories(root.resolve("web"));
            Files.copy(Path.of("web", "index.html"), root.resolve("web").resolve("index.html"));
            Json.JsonObject config = new Json.JsonObject()
                    .put("webHost", "127.0.0.1")
                    .put("webPort", port)
                    .put("webTlsEnabled", false)
                    .put("maxTransferBytes", 1024 * 1024);
            web = new KitsWebServer(root, config, users, repositories, gitStore, collaboration, audit);
            web.start();
            runCases(root, port, repositories, collaboration);
            System.out.println("KitsWebIntegrationTest: OK");
        } finally {
            if (web != null) web.close();
            deleteTree(root);
        }
    }

    private static void runCases(
            Path root, int port, KitsRepositoryStore repositories, KitsCollaborationStore collaboration)
            throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        String base = "http://127.0.0.1:" + port;
        HttpResponse<String> page = request(client, base + "/", "GET", null, null);
        check(page.statusCode() == 200 && page.body().contains("KitsHub"), "browser UI is served");
        HttpResponse<String> unauthenticated = request(client, base + "/api/repos", "GET", null, null);
        check(unauthenticated.statusCode() == 401, "API requires login");

        String alice = login(client, base, "alice", "alice-local-password");
        String bob = login(client, base, "bob", "bob-local-password");
        HttpResponse<String> created = request(client, base + "/api/repos", "POST", alice,
                "{\"name\":\"demo\",\"visibility\":\"private\"}");
        check(created.statusCode() == 201, "repository can be created through the browser API");
        check(Json.parse(created.body()) instanceof Json.JsonObject, "repository API returns JSON metadata");

        HttpResponse<String> bobRepos = request(client, base + "/api/repos", "GET", bob, null);
        check("[]".equals(bobRepos.body()), "private repositories are not listed for other users");
        String repoBase = base + "/api/repos/alice/demo";
        HttpResponse<String> shared = request(client, repoBase + "/collaborators/bob", "PUT", alice,
                "{\"role\":\"reader\"}");
        check(shared.statusCode() == 200, "owner can grant reader role");
        check(request(client, repoBase + "/issues", "GET", bob, null).statusCode() == 200,
                "readers can view issues");
        check(request(client, repoBase + "/issues", "POST", bob,
                "{\"title\":\"Denied\",\"body\":\"read-only\"}").statusCode() == 403,
                "readers cannot create issues");
        String gitUrl = "http://127.0.0.1:" + port + "/git/alice/demo.git";
        HttpResponse<String> privateGit = request(client,
                gitUrl + "/info/refs?service=git-upload-pack", "GET", null, null);
        check(privateGit.statusCode() == 401, "private Git repositories require authentication");

        request(client, repoBase + "/collaborators/bob", "PUT", alice, "{\"role\":\"writer\"}");
        HttpResponse<String> issue = request(client, repoBase + "/issues", "POST", bob,
                "{\"title\":\"First issue\",\"body\":\"Details\"}");
        check(issue.statusCode() == 201, "writers can create issues");
        HttpResponse<String> comment = request(client, repoBase + "/issues/1/comments", "POST", alice,
                "{\"body\":\"Acknowledged\"}");
        check(comment.statusCode() == 201, "repository collaborators can comment on issues");
        HttpResponse<String> pull = request(client, repoBase + "/pulls", "POST", bob,
                "{\"title\":\"Feature\",\"body\":\"Description\",\"sourceBranch\":\"feature\",\"targetBranch\":\"main\"}");
        check(pull.statusCode() == 201, "writers can create pull requests");
        long pullId = ((Json.JsonObject) Json.parse(pull.body())).getLong("id");
        HttpResponse<String> review = request(client, repoBase + "/pulls/" + pullId + "/reviews", "POST", alice,
                "{\"decision\":\"approve\",\"body\":\"\"}");
        check(review.statusCode() == 201, "owner can review pull requests");
        check(collaboration.listNotifications("bob").size() == 1, "review creates a notification");

        Path bobClone = root.resolve("bob-clone");
        String bobBasic = Base64.getEncoder().encodeToString("bob:bob-local-password".getBytes(StandardCharsets.UTF_8));
        runGit(root, "-c", "http.extraHeader=Authorization: Basic " + bobBasic,
                "clone", gitUrl, bobClone.toString());
        Files.writeString(bobClone.resolve("shared.txt"), "writer access");
        runGit(root, "-C", bobClone.toString(), "config", "user.name", "bob");
        runGit(root, "-C", bobClone.toString(), "config", "user.email", "bob@localhost");
        runGit(root, "-C", bobClone.toString(), "add", "shared.txt");
        runGit(root, "-C", bobClone.toString(), "commit", "-m", "Add shared file");
        runGit(root, "-c", "http.extraHeader=Authorization: Basic " + bobBasic,
                "-C", bobClone.toString(), "push", "origin", "HEAD:refs/heads/main");

        request(client, repoBase + "/visibility", "PUT", alice, "{\"visibility\":\"public\"}");
        Path clone = root.resolve("git-clone");
        runGit(root, "clone", gitUrl, clone.toString());
        Files.writeString(clone.resolve("hello.txt"), "Git smart HTTP");
        runGit(root, "-C", clone.toString(), "config", "user.name", "alice");
        runGit(root, "-C", clone.toString(), "config", "user.email", "alice@localhost");
        runGit(root, "-C", clone.toString(), "add", "hello.txt");
        runGit(root, "-C", clone.toString(), "commit", "-m", "Add hello");
        String basic = Base64.getEncoder().encodeToString("alice:alice-local-password".getBytes(StandardCharsets.UTF_8));
        runGit(root, "-c", "http.extraHeader=Authorization: Basic " + basic,
                "-C", clone.toString(), "push", "origin", "HEAD:refs/heads/main");
        check(repositories.canRead("bob", "alice", "demo"), "public visibility is persisted");
        check("Git smart HTTP".equals(runGit(root, "-C", clone.toString(), "show", "HEAD:hello.txt").trim()),
                "Git clone/push round trip preserves file content");
        HttpResponse<String> commits = request(client, repoBase + "/commits", "GET", alice, null);
        check(commits.statusCode() == 200 && ((Json.JsonArray) Json.parse(commits.body())).size() >= 2,
                "web API exposes Git commit history");
        HttpResponse<String> renamed = request(client, repoBase, "PATCH", alice, "{\"name\":\"renamed\"}");
        check(renamed.statusCode() == 200, "owner can rename repository");
        String renamedBase = base + "/api/repos/alice/renamed";
        check(((Json.JsonArray) Json.parse(request(
                client, renamedBase + "/issues", "GET", alice, null).body())).size() == 1,
                "issues move with repository rename");
        check(request(client, renamedBase, "DELETE", alice, null).statusCode() == 200,
                "owner can delete repository");

        Json.JsonObject externalConfig = new Json.JsonObject()
                .put("webHost", "0.0.0.0")
                .put("webPort", availablePort())
                .put("webTlsEnabled", false);
        KitsWebServer unsafeHttp = new KitsWebServer(root, externalConfig,
                new KitsProtocol.UserStore(root.resolve("data").resolve("users.db")),
                repositories, new KitsGitStore(root.resolve("data").resolve("git"),
                root.resolve("data").resolve("tmp"), 1024 * 1024), collaboration,
                new KitsAuditLog(root.resolve("logs").resolve("audit.jsonl")));
        try {
            unsafeHttp.start();
            throw new AssertionError("non-local plain HTTP binding must be refused");
        } catch (IOException expected) {
            check(expected.getMessage().contains("TLS is required"), "remote HTTP requires TLS");
        }

        for (int attempt = 0; attempt < 5; attempt++) {
            HttpResponse<String> denied = request(client, base + "/api/login", "POST", null,
                    "{\"username\":\"alice\",\"password\":\"wrong-password\"}");
            check(denied.statusCode() == 401, "bad login is rejected");
        }
        HttpResponse<String> throttled = request(client, base + "/api/login", "POST", null,
                "{\"username\":\"alice\",\"password\":\"alice-local-password\"}");
        check(throttled.statusCode() == 429, "repeated login failures are rate-limited");
    }

    private static String login(HttpClient client, String base, String username, String password) throws Exception {
        HttpResponse<String> response = request(client, base + "/api/login", "POST", null,
                Json.stringify(new Json.JsonObject().put("username", username).put("password", password)));
        check(response.statusCode() == 200, "user can log into browser");
        return ((Json.JsonObject) Json.parse(response.body())).getString("token");
    }

    private static HttpResponse<String> request(
            HttpClient client, String uri, String method, String token, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(uri));
        if (token != null) builder.header("Authorization", "Bearer " + token);
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else if (method.equals("POST") || method.equals("PUT")) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String runGit(Path cwd, String... args) throws Exception {
        List<String> command = new java.util.ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true);
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process process = builder.start();
        byte[] output;
        try (InputStream input = process.getInputStream(); ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            input.transferTo(buffer);
            output = buffer.toByteArray();
        }
        if (process.waitFor() != 0) throw new AssertionError(new String(output, StandardCharsets.UTF_8));
        return new String(output, StandardCharsets.UTF_8);
    }

    private static int availablePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                DosFileAttributeView dos = Files.getFileAttributeView(path, DosFileAttributeView.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (dos != null) dos.setReadOnly(false);
                Files.deleteIfExists(path);
            }
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
