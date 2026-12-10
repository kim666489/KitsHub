import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.List;
import java.util.Properties;
import java.util.Scanner;

public class KitsClient {
    static boolean Running = true;
    private static final long MAX_REPOSITORY_FILE = 1L << 30;
    public Json.JsonObject MainConfig;
    public Path MotherPath;

    // ---- ไฟล์ฝั่ง client (เก็บใน config/)
    //   server_public.key     : public key ของ server (ต้อง copy มาจาก server ก่อน = pinned)
    //   client_private.key    : private key ของ client เอง
    //   identity.properties   : username
    Path cfg() { return MotherPath.resolve("config"); }

    Socket open() throws Exception {
        return new Socket(MainConfig.getString("targetHost"), MainConfig.getInt("targetPort"));
    }

    PublicKey serverPub() throws Exception {
        Path p = cfg().resolve("server_public.key");
        if (!Files.exists(p))
            throw new IllegalStateException("ไม่พบ " + p + " — copy server_public.key จากเครื่อง server มาวางก่อน");
        return KitsProtocol.loadPublic(p);
    }

    String readPassword(Scanner sc) {
        if (System.console() != null) return new String(System.console().readPassword("Password > "));
        System.out.print("Password >");
        return sc.nextLine();
    }

    void doPing() throws Exception {
        try (Socket s = open(); KitsProtocol.Channel ch = new KitsProtocol.Channel(s)) {
            ch.sendPlain(KitsProtocol.OP_PING, new byte[0]);
            KitsProtocol.Plain r = ch.recvPlain();
            System.out.println("Server Respone: " + (r.op == KitsProtocol.OP_PONG ? "pong" : "unexpected"));
        }
    }

    void doRegister(Scanner sc) throws Exception {
        PublicKey spub = serverPub();
        System.out.print("Username > ");
        String username = sc.nextLine().trim();
        String password = readPassword(sc);

        KeyPair kp = KitsProtocol.generateRsa();
        try (Socket s = open(); KitsProtocol.Channel ch = new KitsProtocol.Channel(s)) {
            KitsProtocol.clientRegister(ch, username, password, spub, kp.getPublic());
        }

        // สำเร็จแล้วค่อยเก็บ identity
        KitsProtocol.savePrivate(cfg().resolve("client_private.key"), kp.getPrivate());
        KitsProtocol.savePublic(cfg().resolve("client_public.key"), kp.getPublic());
        Properties pr = new Properties();
        pr.setProperty("username", username);
        try (var w = Files.newBufferedWriter(cfg().resolve("identity.properties"))) { pr.store(w, "Kits identity"); }
        System.out.println("Register OK as " + username);
    }

    /** เชื่อมต่อ + login (คืน Channel ที่พร้อมใช้งาน) */
    KitsProtocol.Channel connectAndLogin(Scanner sc) throws Exception {
        PublicKey spub = serverPub();
        Properties pr = new Properties();
        try (var r = Files.newBufferedReader(cfg().resolve("identity.properties"))) { pr.load(r); }
        String username = pr.getProperty("username");
        PrivateKey priv = KitsProtocol.loadPrivate(cfg().resolve("client_private.key"));
        System.out.println("Username > " + username);
        String password = readPassword(sc);

        Socket s = open();
        KitsProtocol.Channel ch = new KitsProtocol.Channel(s);
        try {
            KitsProtocol.clientLogin(ch, username, password, spub, priv);
        } catch (Exception e) {
            ch.close();
            throw e;
        }
        return ch;
    }

    void doLogin(Scanner sc) throws Exception {
        try (KitsProtocol.Channel ch = connectAndLogin(sc)) {
            System.out.println("Login OK as " + ch.username);
            ch.sendNormal("ping");
            System.out.println("Server: " + ch.recvNormalString());
            ch.sendNormal("bye");
            ch.recvNormalString();
        }
    }

    void doPut(Scanner sc, String file) throws Exception {
        Path p = Path.of(file);
        try (KitsProtocol.Channel ch = connectAndLogin(sc)) {
            ch.sendNormal("put");
            ch.sendNormal(p.getFileName().toString());
            try (InputStream in = Files.newInputStream(p)) {
                ch.sendBig(in, Files.size(p));        // big channel
            }
            System.out.println("Server: " + ch.recvNormalString());
            ch.sendNormal("bye");
            ch.recvNormalString();
        }
    }

    /** ส่งคำสั่ง repository ผ่าน session ที่ยืนยันตัวตนแล้ว */
    void doRepository(Scanner sc, List<String> args) throws Exception {
        if (args.size() < 2) {
            throw new IllegalArgumentException("usage: repo <create|list|files|put|get> [arguments]");
        }
        String action = args.get(1);
        try (KitsProtocol.Channel ch = connectAndLogin(sc)) {
            switch (action) {
                case "create": {
                    requireArgs(args, 3, "repo create <name>");
                    ch.sendNormal("repo.create");
                    ch.sendNormal(args.get(2));
                    System.out.println(repositoryReply(ch));
                    break;
                }
                case "list":
                    ch.sendNormal("repo.list");
                    System.out.println(repositoryReply(ch));
                    break;
                case "files": {
                    requireArgs(args, 3, "repo files <repository>");
                    ch.sendNormal("repo.files");
                    ch.sendNormal(args.get(2));
                    System.out.println(repositoryReply(ch));
                    break;
                }
                case "put": {
                    requireArgs(args, 4, "repo put <repository> <local-file> [remote-path]");
                    Path local = Path.of(args.get(3));
                    if (!Files.isRegularFile(local)) {
                        throw new IllegalArgumentException("local file not found: " + local);
                    }
                    long localSize = Files.size(local);
                    if (localSize > MAX_REPOSITORY_FILE) {
                        throw new IllegalArgumentException("file exceeds the 1 GB upload limit");
                    }
                    String remotePath = args.size() > 4 ? args.get(4) : local.getFileName().toString();
                    ch.sendNormal("repo.put");
                    ch.sendNormal(args.get(2));
                    ch.sendNormal(remotePath);
                    String ready = ch.recvNormalString();
                    if (!"READY".equals(ready)) {
                        throw new java.io.IOException(repositoryError(ready));
                    }
                    try (InputStream input = Files.newInputStream(local)) {
                        ch.sendBig(input, localSize);
                    }
                    System.out.println(repositoryReply(ch));
                    break;
                }
                case "get": {
                    requireArgs(args, 4, "repo get <repository> <remote-path> [local-file]");
                    String remotePath = args.get(3);
                    Path fileName = Path.of(remotePath).getFileName();
                    if (args.size() <= 4 && fileName == null) {
                        throw new IllegalArgumentException("remote path must name a file");
                    }
                    Path local = args.size() > 4 ? Path.of(args.get(4)) : fileName;
                    ch.sendNormal("repo.get");
                    ch.sendNormal(args.get(2));
                    ch.sendNormal(remotePath);
                    String ready = ch.recvNormalString();
                    if (!ready.startsWith("READY ")) {
                        throw new java.io.IOException(repositoryError(ready));
                    }
                    long expectedSize;
                    try {
                        expectedSize = Long.parseLong(ready.substring("READY ".length()));
                    } catch (NumberFormatException e) {
                        throw new java.io.IOException("invalid file size from server", e);
                    }
                    if (expectedSize < 0 || expectedSize > MAX_REPOSITORY_FILE) {
                        throw new java.io.IOException("file exceeds the 1 GB download limit");
                    }
                    try (var output = Files.newOutputStream(local)) {
                        long received = ch.recvBig(output, MAX_REPOSITORY_FILE);
                        if (received != expectedSize) {
                            throw new java.io.IOException("download size did not match server response");
                        }
                    }
                    System.out.println("Downloaded " + expectedSize + " bytes to " + local);
                    break;
                }
                case "visibility": {
                    requireArgs(args, 4, "repo visibility <repository> <private|public>");
                    ch.sendNormal("repo.visibility");
                    ch.sendNormal(args.get(2));
                    ch.sendNormal(args.get(3));
                    System.out.println(repositoryReply(ch));
                    break;
                }
                case "share": {
                    requireArgs(args, 5, "repo share <repository> <username> <reader|writer>");
                    ch.sendNormal("repo.share");
                    ch.sendNormal(args.get(2));
                    ch.sendNormal(args.get(3));
                    ch.sendNormal(args.get(4));
                    System.out.println(repositoryReply(ch));
                    break;
                }
                case "unshare": {
                    requireArgs(args, 4, "repo unshare <repository> <username>");
                    ch.sendNormal("repo.unshare");
                    ch.sendNormal(args.get(2));
                    ch.sendNormal(args.get(3));
                    System.out.println(repositoryReply(ch));
                    break;
                }
                case "rename": {
                    requireArgs(args, 4, "repo rename <repository> <new-name>");
                    ch.sendNormal("repo.rename");
                    ch.sendNormal(args.get(2));
                    ch.sendNormal(args.get(3));
                    System.out.println(repositoryReply(ch));
                    break;
                }
                case "delete": {
                    requireArgs(args, 3, "repo delete <repository>");
                    ch.sendNormal("repo.delete");
                    ch.sendNormal(args.get(2));
                    System.out.println(repositoryReply(ch));
                    break;
                }
                default:
                    throw new IllegalArgumentException("unknown repository action: " + action);
            }
            ch.sendNormal("bye");
            ch.recvNormalString();
        }
    }

    private static void requireArgs(List<String> args, int count, String usage) {
        if (args.size() < count) throw new IllegalArgumentException("usage: " + usage);
    }

    private static String repositoryReply(KitsProtocol.Channel ch) throws java.io.IOException {
        String reply = ch.recvNormalString();
        if (reply.startsWith("ERR ")) throw new java.io.IOException(repositoryError(reply));
        return reply;
    }

    private static String repositoryError(String reply) {
        return reply.startsWith("ERR ") ? reply.substring("ERR ".length()) : reply;
    }

    void run(List<String> args) throws Exception {
        Scanner sc = new Scanner(System.in);
        args.remove(0);

        if (args.isEmpty()) { return; }

        try {
            switch (args.get(0)) {
                case "ping":  doPing(); break;
                case "reg":   doRegister(sc); break;
                case "login": doLogin(sc); break;
                case "put":
                    if (args.size() < 2) { System.out.println("usage: put <file>"); break; }
                    doPut(sc, args.get(1));
                    break;
                case "repo":
                    doRepository(sc, args);
                    break;
                default: System.out.println("unknown command: " + args.get(0));
            }
        } catch (KitsProtocol.AuthException e) {
            System.out.println("Auth failed: " + e.getMessage());
        }
    }

    KitsClient() {

    }
}