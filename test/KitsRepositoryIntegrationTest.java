import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.security.KeyPair;
import java.util.Comparator;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/** ทดสอบคำสั่ง repository จริงผ่านช่องทางเข้ารหัสของเซิร์ฟเวอร์ */
public final class KitsRepositoryIntegrationTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("kitshub-integration-test-");
        int port = findAvailablePort();
        int webPort = findAvailablePort();
        KitsServer server = new KitsServer();
        server.MainConfig = new Json.JsonObject()
                .put("serverHost", "0.0.0.0")
                .put("serverPort", port)
                .put("webHost", "127.0.0.1")
                .put("webPort", webPort)
                .put("webTlsEnabled", false);
        server.MotherPath = root;
        server.executor = Executors.newFixedThreadPool(2);
        AtomicReference<Throwable> serverFailure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.run();
            } catch (Throwable failure) {
                serverFailure.set(failure);
            }
        }, "kitshub-integration-server");
        serverThread.setDaemon(true);
        serverThread.start();

        try {
            waitForServer(root.resolve("config").resolve("server_public.key"), port, serverFailure);
            waitForLog(root.resolve("logs").resolve("main.log"), "0.0.0.0:" + port, serverFailure);
            runRepositoryCommands(root, port);
            System.out.println("KitsRepositoryIntegrationTest: OK");
        } finally {
            server.dispose();
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    DosFileAttributeView dos = Files.getFileAttributeView(
                            path, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                    if (dos != null) dos.setReadOnly(false);
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static void runRepositoryCommands(Path root, int port) throws Exception {
        var serverPublicKey = KitsProtocol.loadPublic(root.resolve("config").resolve("server_public.key"));
        KeyPair clientKeys = KitsProtocol.generateRsa();
        try (Socket socket = new Socket("127.0.0.1", port);
             KitsProtocol.Channel channel = new KitsProtocol.Channel(socket)) {
            KitsProtocol.clientRegister(channel, "alice", "local-test-password", serverPublicKey, clientKeys.getPublic());
        }

        try (KitsProtocol.Channel channel = login(port, serverPublicKey, clientKeys)) {
            channel.sendNormal("repo.create");
            channel.sendNormal("sample");
            check("OK".equals(channel.recvNormalString()), "repository creation succeeds");

            channel.sendNormal("repo.list");
            Json.JsonArray listed = (Json.JsonArray) Json.parse(channel.recvNormalString());
            check(listed.size() == 1
                    && "alice/sample".equals(listed.getJsonObject(0).getString("id")),
                    "accessible repository list is returned");

            channel.sendNormal("repo.put");
            channel.sendNormal("sample");
            channel.sendNormal("docs/note.txt");
            check("READY".equals(channel.recvNormalString()), "upload is prepared");
            byte[] content = "local KitsHub".getBytes(StandardCharsets.UTF_8);
            channel.sendBig(content);
            check(("OK " + content.length).equals(channel.recvNormalString()), "upload completes");

            channel.sendNormal("repo.files");
            channel.sendNormal("sample");
            check("[\"docs/note.txt\"]".equals(channel.recvNormalString()), "nested file is listed");

            channel.sendNormal("repo.get");
            channel.sendNormal("sample");
            channel.sendNormal("docs/note.txt");
            check(("READY " + content.length).equals(channel.recvNormalString()), "download is prepared");
            check(java.util.Arrays.equals(content, channel.recvBig(1024)), "download content matches upload");

            channel.sendNormal("repo.put");
            channel.sendNormal("sample");
            channel.sendNormal("../outside.txt");
            check(channel.recvNormalString().startsWith("ERR "), "path traversal is rejected by the server");

            channel.sendNormal("bye");
            check("bye".equals(channel.recvNormalString()), "session closes cleanly");
        }
    }

    private static KitsProtocol.Channel login(int port, java.security.PublicKey serverPublicKey, KeyPair clientKeys)
            throws Exception {
        Socket socket = new Socket("127.0.0.1", port);
        KitsProtocol.Channel channel = new KitsProtocol.Channel(socket);
        try {
            KitsProtocol.clientLogin(channel, "alice", "local-test-password", serverPublicKey, clientKeys.getPrivate());
            return channel;
        } catch (Exception e) {
            channel.close();
            throw e;
        }
    }

    private static int findAvailablePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void waitForServer(Path publicKey, int port, AtomicReference<Throwable> serverFailure)
            throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            Throwable failure = serverFailure.get();
            if (failure != null) throw new AssertionError("server failed to start", failure);
            if (Files.exists(publicKey)) {
                try (Socket ignored = new Socket("127.0.0.1", port)) {
                    return;
                } catch (IOException ignored) {
                    Thread.sleep(20);
                }
            } else {
                Thread.sleep(20);
            }
        }
        throw new AssertionError("server did not start listening");
    }

    private static void waitForLog(Path logFile, String expected, AtomicReference<Throwable> serverFailure)
            throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            Throwable failure = serverFailure.get();
            if (failure != null) throw new AssertionError("server failed to start", failure);
            if (Files.exists(logFile) && Files.readString(logFile).contains(expected)) return;
            Thread.sleep(20);
        }
        throw new AssertionError("SQLog did not record the LAN TCP bind address");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
