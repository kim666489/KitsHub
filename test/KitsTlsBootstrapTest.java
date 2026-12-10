import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import sqlog.SQLog;
import sqlog.SQLogError;

/** ตรวจการสร้าง config TLS อัตโนมัติและการเปิดเว็บ HTTPS */
public final class KitsTlsBootstrapTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("kitshub-tls-bootstrap-");
        KitsWebServer web = null;
        try {
            Path logs = root.resolve("logs");
            Files.createDirectories(logs);
            check(SQLog.loadLogs(logs) == SQLogError.SUCCESS, "SQLog initializes");

            int port;
            try (ServerSocket socket = new ServerSocket(0)) {
                port = socket.getLocalPort();
            }
            Json.JsonObject config = new Json.JsonObject()
                    .put("webHost", "0.0.0.0")
                    .put("webPort", port)
                    .put("webTlsEnabled", true)
                    .put("webKeyStore", "")
                    .put("webKeyStorePassword", "");
            KitsProtocol.UserStore users = new KitsProtocol.UserStore(root.resolve("data").resolve("users.db"));
            KitsRepositoryStore repositories =
                    new KitsRepositoryStore(root.resolve("data").resolve("repositories"));
            KitsGitStore gitStore = new KitsGitStore(
                    root.resolve("data").resolve("git"), root.resolve("data").resolve("tmp"), 1024 * 1024);
            KitsCollaborationStore collaboration =
                    new KitsCollaborationStore(root.resolve("data").resolve("collaboration"));
            KitsAuditLog audit = new KitsAuditLog(logs.resolve("audit.jsonl"));
            web = new KitsWebServer(root, config, users, repositories, gitStore, collaboration, audit);
            web.start();

            check(config.getString("webKeyStore").equals("config/web-keystore.p12"),
                    "TLS defaults to the generated application keystore");
            check(!config.getString("webKeyStorePassword").isBlank(),
                    "generated keystore password is persisted");
            check(Files.isRegularFile(root.resolve("config").resolve("web-keystore.p12")),
                    "TLS keystore is generated");
            check(Files.isRegularFile(root.resolve("config").resolve("config.json")),
                    "generated TLS config is persisted");

            SSLContext trustLocalCertificate = SSLContext.getInstance("TLS");
            trustLocalCertificate.init(null, new TrustManager[]{new X509TrustManager() {
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            }}, new SecureRandom());
            HttpClient client = HttpClient.newBuilder().sslContext(trustLocalCertificate).build();
            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder(URI.create("https://localhost:" + port + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            check(response.statusCode() == 404, "HTTPS listener completes TLS handshake");
            check(Files.readString(logs.resolve("main.log")).contains("web.listen"),
                    "web startup event is recorded with SQLog");
            System.out.println("KitsTlsBootstrapTest: OK");
        } finally {
            if (web != null) web.close();
            deleteTree(root);
        }
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
