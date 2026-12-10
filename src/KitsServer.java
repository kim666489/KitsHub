import sqlog.*;

import java.io.EOFException;
import java.io.OutputStream;
import java.net.*;
import java.nio.file.*;
import java.security.KeyPair;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class KitsServer {
    static volatile boolean Running = true;
    public ExecutorService executor = Executors.newFixedThreadPool(10);
    public Json.JsonObject MainConfig;
    public Path MotherPath;
    public SQLog sqlog;
    private KitsRepositoryStore repositories;
    private KitsGitStore gitStore;
    private KitsCollaborationStore collaboration;
    private KitsAuditLog audit;
    private KitsWebServer webServer;
    private long maxTransferBytes = MAX_UPLOAD;

    KeyPair serverKeys;
    KitsProtocol.UserStore users;

    static final long MAX_UPLOAD = 1L << 30; // 1 GB

    private static void writeLog(String level, String category, String message) {
        sqlog.SQLogError result = switch (level) {
            case "WARN" -> SQLog.logWarn(category, message);
            case "ERROR" -> SQLog.logError(category, message);
            case "DEBUG" -> SQLog.logDebug(category, message);
            default -> SQLog.logInfo(category, message);
        };
        if (result != SQLogError.SUCCESS) {
            System.err.println("[Error] SQLog write failed: " + result);
        }
        System.out.println("[" + level + "] " + message);
    }

    void ClientHandle(Socket socket) {
        String who = socket.getInetAddress() + ":" + socket.getPort();
        writeLog("INFO", "tcp.connection", "Client connect " + who);
        try (KitsProtocol.Channel ch = new KitsProtocol.Channel(socket)) {
            socket.setSoTimeout(30_000); // กัน handshake ค้าง

            while (true) {
                KitsProtocol.Plain f = ch.recvPlain();
                switch (f.op) {
                    case KitsProtocol.OP_PING:
                        writeLog("INFO", "tcp.ping", who + " ping");
                        ch.sendPlain(KitsProtocol.OP_PONG, new byte[0]);
                        break;

                    case KitsProtocol.OP_REGISTER:
                        KitsProtocol.serverRegister(ch, f.payload, serverKeys, users);
                        audit.record("anonymous", "account.register", "success");
                        writeLog("INFO", "tcp.register", who + " registered");
                        return;

                    case KitsProtocol.OP_LOGIN:
                        String user = KitsProtocol.serverLogin(ch, f.payload, serverKeys, users);
                        audit.record(user, "tcp.login", "success");
                        writeLog("INFO", "tcp.login", who + " login as " + user);
                        socket.setSoTimeout(300_000);
                        SessionLoop(ch, user);
                        return;

                    default:
                        writeLog("WARN", "tcp.protocol", who + " unknown op " + f.op);
                        return;
                }
            }
        } catch (EOFException e) {
            writeLog("INFO", "tcp.connection", "Client disconnect " + who);
        } catch (KitsProtocol.AuthException e) {
            try {
                audit.record("anonymous", "tcp.authentication", "denied");
            } catch (java.io.IOException auditError) {
                e.addSuppressed(auditError);
            }
            writeLog("WARN", "tcp.authentication", who + " rejected: " + e.getMessage());
        } catch (Exception e) {
            // error ของ client เดียว ไม่ควรทำให้ทั้ง server ดับ
            try {
                audit.record("anonymous", "tcp.client", "failed");
            } catch (java.io.IOException auditError) {
                e.addSuppressed(auditError);
            }
            writeLog("ERROR", "tcp.client", who + " " + e);
        }
    }

    /** หลัง login: ใช้ normal channel สำหรับคำสั่ง, big channel สำหรับไฟล์ */
    void SessionLoop(KitsProtocol.Channel ch, String user) throws Exception {
        while (true) {
            String cmd = ch.recvNormalString();
            switch (cmd) {
                case "ping":
                    ch.sendNormal("pong");
                    break;
                case "whoami":
                    ch.sendNormal(user);
                    break;
                case "put": {
                    String name = Paths.get(ch.recvNormalString()).getFileName().toString();
                    Path dir = MotherPath.resolve("data").resolve("uploads").resolve(user);
                    Files.createDirectories(dir);
                    long n;
                    try (OutputStream o = Files.newOutputStream(dir.resolve(name))) {
                        n = ch.recvBig(o, MAX_UPLOAD);
                    }
                    writeLog("INFO", "tcp.upload", user + " uploaded " + name + " (" + n + " bytes)");
                    ch.sendNormal("OK");
                    break;
                }
                case "bye":
                    ch.sendNormal("bye");
                    return;
                // คำสั่ง repository ใช้พื้นที่จัดเก็บแยกตามผู้ใช้ที่ผ่านการ login แล้ว
                case "repo.create": {
                    String repository = ch.recvNormalString();
                    Path metadata = null;
                    try {
                        metadata = repositories.create(user, repository);
                        gitStore.create(user, repository);
                        audit.record(user, "repo.create", repository);
                    } catch (IllegalArgumentException | java.io.IOException e) {
                        if (metadata != null) {
                            try {
                                gitStore.delete(user, repository);
                                repositories.delete(user, repositories.resolve(user, repository));
                            } catch (java.io.IOException cleanupError) {
                                e.addSuppressed(cleanupError);
                            }
                        }
                        ch.sendNormal("ERR " + e.getMessage());
                        break;
                    }
                    ch.sendNormal("OK");
                    break;
                }
                case "repo.list": {
                    Json.JsonArray names = new Json.JsonArray();
                    try {
                        for (Json.JsonObject item : repositories.listAccessible(user)) names.add(item);
                        audit.record(user, "repo.list", "success");
                    } catch (java.io.IOException e) {
                        ch.sendNormal("ERR " + e.getMessage());
                        break;
                    }
                    ch.sendNormal(names.toString());
                    break;
                }
                case "repo.files": {
                    String repositoryId = ch.recvNormalString();
                    Json.JsonArray files = new Json.JsonArray();
                    try {
                        KitsRepositoryStore.RepositoryRef repository = repositories.resolve(user, repositoryId);
                        if (!repositories.canRead(user, repository.owner, repository.name)) {
                            throw new SecurityException("repository access denied");
                        }
                        for (String file : gitStore.listFiles(repository.owner, repository.name)) files.add(file);
                        audit.record(user, "repo.files", repository.id());
                    } catch (IllegalArgumentException | SecurityException | java.io.IOException e) {
                        ch.sendNormal("ERR " + e.getMessage());
                        break;
                    }
                    ch.sendNormal(files.toString());
                    break;
                }
                case "repo.put": {
                    String repositoryId = ch.recvNormalString();
                    String fileName = ch.recvNormalString();
                    KitsRepositoryStore.RepositoryRef repository;
                    Path staged = null;
                    try {
                        repository = repositories.resolve(user, repositoryId);
                        gitStore.validateFilePath(fileName);
                        if (!repositories.canWrite(user, repository.owner, repository.name)) {
                            throw new SecurityException("repository write denied");
                        }
                        Path uploadDirectory = MotherPath.resolve("data").resolve("tmp");
                        Files.createDirectories(uploadDirectory);
                        staged = Files.createTempFile(uploadDirectory, "kitshub-upload-", ".tmp");
                    } catch (IllegalArgumentException | SecurityException | java.io.IOException e) {
                        ch.sendNormal("ERR " + e.getMessage());
                        break;
                    }
                    long bytes;
                    try {
                        try (OutputStream output = Files.newOutputStream(staged)) {
                            ch.sendNormal("READY");
                            bytes = ch.recvBig(output, maxTransferBytes);
                        }
                    } catch (java.io.IOException e) {
                        Files.deleteIfExists(staged);
                        throw e;
                    }
                    try {
                        gitStore.commitFile(repository.owner, repository.name, user, fileName, staged);
                        audit.record(user, "repo.put", repository.id() + "/" + fileName);
                    } catch (java.io.IOException | IllegalArgumentException e) {
                        ch.sendNormal("ERR " + e.getMessage());
                        break;
                    } finally {
                        Files.deleteIfExists(staged);
                    }
                    ch.sendNormal("OK " + bytes);
                    break;
                }
                case "repo.get": {
                    String repositoryId = ch.recvNormalString();
                    String fileName = ch.recvNormalString();
                    KitsRepositoryStore.RepositoryRef repository;
                    long size;
                    try {
                        repository = repositories.resolve(user, repositoryId);
                        if (!repositories.canRead(user, repository.owner, repository.name)) {
                            throw new SecurityException("repository access denied");
                        }
                        size = gitStore.fileSize(repository.owner, repository.name, fileName);
                        audit.record(user, "repo.get", repository.id() + "/" + fileName);
                    } catch (IllegalArgumentException | SecurityException | java.io.IOException e) {
                        ch.sendNormal("ERR " + e.getMessage());
                        break;
                    }
                    ch.sendNormal("READY " + size);
                    try (java.io.InputStream input = gitStore.openFile(repository.owner, repository.name, fileName)) {
                        ch.sendBig(input, size);
                    }
                    break;
                }
                case "repo.visibility": {
                    String repositoryId = ch.recvNormalString();
                    String visibility = ch.recvNormalString();
                    try {
                        KitsRepositoryStore.RepositoryRef ref = repositories.resolve(user, repositoryId);
                        repositories.setVisibility(user, ref, visibility);
                        audit.record(user, "repo.visibility", ref.id() + ":" + visibility);
                        ch.sendNormal("OK");
                    } catch (IllegalArgumentException | java.io.IOException e) {
                        ch.sendNormal("ERR " + e.getMessage());
                    }
                    break;
                }
                case "repo.share": {
                    String repositoryId = ch.recvNormalString();
                    String member = ch.recvNormalString();
                    String role = ch.recvNormalString();
                    try {
                        if (users.find(member) == null) throw new IllegalArgumentException("collaborator account not found");
                        KitsRepositoryStore.RepositoryRef ref = repositories.resolve(user, repositoryId);
                        repositories.putCollaborator(user, ref, member, role);
                        audit.record(user, "repo.share", ref.id() + ":" + member + ":" + role);
                        ch.sendNormal("OK");
                    } catch (IllegalArgumentException | java.io.IOException e) {
                        ch.sendNormal("ERR " + e.getMessage());
                    }
                    break;
                }
                case "repo.unshare": {
                    String repositoryId = ch.recvNormalString();
                    String member = ch.recvNormalString();
                    try {
                        KitsRepositoryStore.RepositoryRef ref = repositories.resolve(user, repositoryId);
                        repositories.removeCollaborator(user, ref, member);
                        audit.record(user, "repo.unshare", ref.id() + ":" + member);
                        ch.sendNormal("OK");
                    } catch (IllegalArgumentException | java.io.IOException e) {
                        ch.sendNormal("ERR " + e.getMessage());
                    }
                    break;
                }
                case "repo.rename": {
                    String repositoryId = ch.recvNormalString();
                    String newName = ch.recvNormalString();
                    try {
                        KitsRepositoryStore.RepositoryRef ref = repositories.resolve(user, repositoryId);
                        gitStore.rename(ref.owner, ref.name, newName);
                        try {
                            repositories.rename(user, ref, newName);
                            collaboration.renameRepository(ref.owner, ref.name, newName);
                        } catch (java.io.IOException e) {
                            KitsRepositoryStore.RepositoryRef renamed = repositories.resolve(user, newName);
                            if (gitStore.exists(ref.owner, newName)) gitStore.rename(ref.owner, newName, ref.name);
                            if (Files.exists(MotherPath.resolve("data").resolve("repositories")
                                    .resolve(ref.owner).resolve(newName))) {
                                repositories.rename(user, renamed, ref.name);
                            }
                            throw e;
                        }
                        audit.record(user, "repo.rename", ref.id() + "->" + newName);
                        ch.sendNormal("OK");
                    } catch (IllegalArgumentException | java.io.IOException e) {
                        ch.sendNormal("ERR " + e.getMessage());
                    }
                    break;
                }
                case "repo.delete": {
                    String repositoryId = ch.recvNormalString();
                    try {
                        KitsRepositoryStore.RepositoryRef ref = repositories.resolve(user, repositoryId);
                        if (!ref.owner.equals(user)) throw new SecurityException("only the owner can delete a repository");
                        gitStore.delete(ref.owner, ref.name);
                        collaboration.deleteRepository(ref.owner, ref.name);
                        repositories.delete(user, ref);
                        audit.record(user, "repo.delete", ref.id());
                        ch.sendNormal("OK");
                    } catch (IllegalArgumentException | SecurityException | java.io.IOException e) {
                        ch.sendNormal("ERR " + e.getMessage());
                    }
                    break;
                }
                default:
                    ch.sendNormal("ERR unknown command");
            }
        }
    }

    void dispose() {
        if (webServer != null) webServer.close();
        executor.shutdown();
    }

    public void run() throws Exception {
        Path logDirectory = MotherPath.resolve("logs");
        Files.createDirectories(logDirectory);
        SQLogError logStatus = SQLog.loadLogs(logDirectory);
        if (logStatus != SQLogError.SUCCESS) {
            throw new java.io.IOException("Unable to initialize SQLog: " + logStatus);
        }
        writeLog("INFO", "server.startup", "Starting KitsHub services");
        Path cfg = MotherPath.resolve("config");
        serverKeys = KitsProtocol.loadOrCreateServerKeys(cfg);
        users = new KitsProtocol.UserStore(MotherPath.resolve("data").resolve("users.db"));
        repositories = new KitsRepositoryStore(MotherPath.resolve("data").resolve("repositories"));
        Object transferLimit = MainConfig.opt("maxTransferBytes", MAX_UPLOAD);
        maxTransferBytes = transferLimit instanceof Number
                ? ((Number) transferLimit).longValue() : MAX_UPLOAD;
        if (maxTransferBytes < 1) throw new IllegalArgumentException("maxTransferBytes must be positive");
        gitStore = new KitsGitStore(
                MotherPath.resolve("data").resolve("git"),
                MotherPath.resolve("data").resolve("tmp"),
                maxTransferBytes);
        collaboration = new KitsCollaborationStore(MotherPath.resolve("data").resolve("collaboration"));
        audit = new KitsAuditLog(MotherPath.resolve("logs").resolve("audit.jsonl"));
        webServer = new KitsWebServer(MotherPath, MainConfig, users, repositories, gitStore, collaboration, audit);

        String bindHost = MainConfig.optString("serverHost", "127.0.0.1");
        try (ServerSocket server = new ServerSocket(
                MainConfig.getInt("serverPort"), 50, InetAddress.getByName(bindHost))) {
            webServer.start();
            writeLog("INFO", "server.listen", "KitsServer listening on "
                    + server.getInetAddress().getHostAddress() + ":" + server.getLocalPort());
            while (Running) {
                Socket socket = server.accept();
                executor.submit(() -> ClientHandle(socket));
            }
        } finally {
            writeLog("INFO", "server.shutdown", "KitsHub services stopped");
            dispose();
        }
    }

    KitsServer() {

    }
}