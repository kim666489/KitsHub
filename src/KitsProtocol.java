import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;

/**
 * KitsProtocol
 *
 * ภาพรวม
 *  - Transport  : frame = [int length][bytes]   (ไม่ใช้ readLine แล้ว เพราะข้อมูลเป็น binary)
 *  - Pre-auth   : PING / REGISTER / LOGIN เป็น "plain frame" (byte op + payload)
 *  - Identity   : RSA-2048
 *        Server เก็บ : username, password(PBKDF2 hash+salt), public key ของ client
 *        Client เก็บ : username, public key ของ server (pinned) + private key ของตัวเอง
 *  - Session    : หลัง login สำเร็จ derive AES-256 สองดอก
 *        normalKey : ข้อความ/คำสั่งทั่วไป  (AES-GCM, random IV, มี sequence number กัน replay)
 *        bigKey    : ข้อมูลขนาดใหญ่ (AES-GCM แบบ chunk 64KB, stream ได้, IV = counter)
 */
public final class KitsProtocol {
    private KitsProtocol() {}

    // ------------------------------------------------------------------ constants
    public static final byte OP_PING = 1, OP_PONG = 2, OP_REGISTER = 3, OP_LOGIN = 4, OP_OK = 5, OP_ERR = 6;
    public static final byte ROLE_CLIENT = 0, ROLE_SERVER = 1;

    public static final int MAX_CONTROL_FRAME = 1 << 20;   // 1 MB
    public static final int MAX_NORMAL_MSG    = 1 << 20;   // 1 MB
    public static final int BIG_CHUNK         = 64 * 1024; // 64 KB

    private static final SecureRandom RNG = new SecureRandom();
    private static final OAEPParameterSpec OAEP = new OAEPParameterSpec(
            "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);

    // ------------------------------------------------------------------ exceptions
    public static class ProtocolException extends IOException {
        public ProtocolException(String m) { super(m); }
        public ProtocolException(String m, Throwable c) { super(m, c); }
    }

    public static class AuthException extends ProtocolException {
        public AuthException(String m) { super(m); }
    }

    // ------------------------------------------------------------------ small helpers
    public static byte[] utf(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    public static String str(byte[] b) { return new String(b, StandardCharsets.UTF_8); }
    public static byte[] rand(int n) { byte[] b = new byte[n]; RNG.nextBytes(b); return b; }

    public static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] r = new byte[n];
        int o = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, r, o, p.length); o += p.length; }
        return r;
    }

    /** เอา field หลายก้อนมาต่อกันแบบมี length นำหน้า */
    public static byte[] pack(byte[]... fields) {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(bo);
            for (byte[] f : fields) { d.writeInt(f.length); d.write(f); }
            return bo.toByteArray();
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public static byte[][] unpack(byte[] data, int count) throws ProtocolException {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            byte[][] r = new byte[count][];
            for (int i = 0; i < count; i++) {
                int n = in.readInt();
                if (n < 0 || n > in.available()) throw new ProtocolException("malformed payload");
                r[i] = new byte[n];
                in.readFully(r[i]);
            }
            if (in.available() != 0) throw new ProtocolException("malformed payload (trailing bytes)");
            return r;
        } catch (IOException e) {
            if (e instanceof ProtocolException) throw (ProtocolException) e;
            throw new ProtocolException("malformed payload", e);
        }
    }

    private static byte[] transcript(String label, String username, byte[] cn, byte[] sn) {
        return pack(utf(label), utf(username), cn, sn);
    }

    // ------------------------------------------------------------------ crypto primitives
    public static KeyPair generateRsa() throws ProtocolException {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            return g.generateKeyPair();
        } catch (GeneralSecurityException e) { throw new ProtocolException("RSA keygen failed", e); }
    }

    public static byte[] rsaEncrypt(PublicKey k, byte[] d) throws ProtocolException {
        try {
            Cipher c = Cipher.getInstance("RSA/ECB/OAEPPadding");
            c.init(Cipher.ENCRYPT_MODE, k, OAEP);
            return c.doFinal(d);
        } catch (GeneralSecurityException e) { throw new ProtocolException("RSA encrypt failed", e); }
    }

    public static byte[] rsaDecrypt(PrivateKey k, byte[] d) throws ProtocolException {
        try {
            Cipher c = Cipher.getInstance("RSA/ECB/OAEPPadding");
            c.init(Cipher.DECRYPT_MODE, k, OAEP);
            return c.doFinal(d);
        } catch (GeneralSecurityException e) { throw new ProtocolException("RSA decrypt failed", e); }
    }

    public static byte[] sign(PrivateKey k, byte[] data) throws ProtocolException {
        try {
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initSign(k);
            s.update(data);
            return s.sign();
        } catch (GeneralSecurityException e) { throw new ProtocolException("sign failed", e); }
    }

    public static boolean verify(PublicKey k, byte[] data, byte[] sig) {
        try {
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initVerify(k);
            s.update(data);
            return s.verify(sig);
        } catch (GeneralSecurityException e) { return false; }
    }

    public static byte[] sha256(byte[] d) throws ProtocolException {
        try { return MessageDigest.getInstance("SHA-256").digest(d); }
        catch (GeneralSecurityException e) { throw new ProtocolException("sha256 failed", e); }
    }

    static byte[] gcm(int mode, SecretKey k, byte[] iv, byte[] aad, byte[] data) throws ProtocolException {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, k, new GCMParameterSpec(128, iv));
            if (aad != null) c.updateAAD(aad);
            return c.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new ProtocolException("AES-GCM " + (mode == Cipher.ENCRYPT_MODE ? "encrypt" : "decrypt")
                    + " failed (data tampered or wrong key)", e);
        }
    }

    private static SecretKey derive(byte[] secret, String label) throws ProtocolException {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(secret, "HmacSHA256"));
            return new SecretKeySpec(m.doFinal(utf(label)), "AES");
        } catch (GeneralSecurityException e) { throw new ProtocolException("key derive failed", e); }
    }

    // ------------------------------------------------------------------ key files
    public static void savePublic(Path p, PublicKey k) throws IOException {
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        Files.writeString(p, Base64.getMimeEncoder().encodeToString(k.getEncoded()) + "\n");
    }

    public static void savePrivate(Path p, PrivateKey k) throws IOException {
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        Files.writeString(p, Base64.getMimeEncoder().encodeToString(k.getEncoded()) + "\n");
        try { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------")); }
        catch (Exception ignored) { /* เช่น /mnt/d บน WSL ตั้ง permission ไม่ได้ */ }
    }

    public static PublicKey decodePublic(byte[] der) throws ProtocolException {
        try { return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der)); }
        catch (GeneralSecurityException e) { throw new ProtocolException("bad public key", e); }
    }

    public static PublicKey loadPublic(Path p) throws IOException {
        return decodePublic(Base64.getMimeDecoder().decode(Files.readString(p).trim()));
    }

    public static PrivateKey loadPrivate(Path p) throws IOException {
        try {
            byte[] der = Base64.getMimeDecoder().decode(Files.readString(p).trim());
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (GeneralSecurityException e) { throw new ProtocolException("bad private key", e); }
    }

    /** Server: โหลด server_private.key / server_public.key ถ้าไม่มีจะสร้างใหม่ */
    public static KeyPair loadOrCreateServerKeys(Path dir) throws IOException {
        Path priv = dir.resolve("server_private.key"), pub = dir.resolve("server_public.key");
        if (Files.exists(priv) && Files.exists(pub)) return new KeyPair(loadPublic(pub), loadPrivate(priv));
        KeyPair kp = generateRsa();
        savePrivate(priv, kp.getPrivate());
        savePublic(pub, kp.getPublic());
        System.out.println("[Log] Generated new server keypair in " + dir);
        return kp;
    }

    // ------------------------------------------------------------------ Plain frame
    public static final class Plain {
        public final byte op;
        public final byte[] payload;
        Plain(byte op, byte[] payload) { this.op = op; this.payload = payload; }
    }

    // ------------------------------------------------------------------ Channel
    public static final class Channel implements Closeable {
        public final Socket socket;
        private final DataInputStream in;
        private final DataOutputStream out;
        public String username;

        private SecretKey normalKey, bigKey;
        private byte role;
        private long sendSeq, recvSeq;
        private int bigSendId, bigRecvId;

        public Channel(Socket s) throws IOException {
            this.socket = s;
            this.in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            this.out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
        }

        // ---- raw frames
        private void writeFrame(byte[] data) throws IOException {
            out.writeInt(data.length);
            out.write(data);
            out.flush();
        }

        private byte[] readFrame(int max) throws IOException {
            int n = in.readInt();
            if (n < 0 || n > max) throw new ProtocolException("bad frame size " + n);
            byte[] b = new byte[n];
            in.readFully(b);
            return b;
        }

        // ---- plain (pre-auth)
        public void sendPlain(byte op, byte[] payload) throws IOException {
            writeFrame(concat(new byte[]{op}, payload));
        }

        public Plain recvPlain() throws IOException {
            byte[] f = readFrame(MAX_CONTROL_FRAME);
            if (f.length < 1) throw new ProtocolException("empty frame");
            return new Plain(f[0], Arrays.copyOfRange(f, 1, f.length));
        }

        // ---- session
        void enableCrypto(byte[] cn, byte[] sn, byte role) throws ProtocolException {
            byte[] secret = concat(cn, sn);
            this.normalKey = derive(secret, "KITS/normal/v1");
            this.bigKey = derive(secret, "KITS/big/v1");
            this.role = role;
        }

        public boolean isSecure() { return normalKey != null; }

        // ---- normal channel (AES-GCM, random IV, AAD = role + seq)
        private static byte[] normalAad(byte role, long seq) {
            return ByteBuffer.allocate(9).put(role).putLong(seq).array();
        }

        public void sendNormal(byte[] data) throws IOException {
            if (!isSecure()) throw new ProtocolException("channel not secure");
            if (data.length > MAX_NORMAL_MSG) throw new ProtocolException("message too large, use sendBig");
            byte[] iv = rand(12);
            byte[] ct = gcm(Cipher.ENCRYPT_MODE, normalKey, iv, normalAad(role, sendSeq++), data);
            writeFrame(concat(iv, ct));
        }

        public void sendNormal(String s) throws IOException { sendNormal(utf(s)); }

        public byte[] recvNormal() throws IOException {
            if (!isSecure()) throw new ProtocolException("channel not secure");
            byte[] f = readFrame(MAX_NORMAL_MSG + 64);
            if (f.length < 12 + 16) throw new ProtocolException("frame too short");
            byte[] iv = Arrays.copyOfRange(f, 0, 12);
            byte[] ct = Arrays.copyOfRange(f, 12, f.length);
            byte peer = (byte) (1 - role);
            return gcm(Cipher.DECRYPT_MODE, normalKey, iv, normalAad(peer, recvSeq++), ct);
        }

        public String recvNormalString() throws IOException { return str(recvNormal()); }

        // ---- big channel (AES-GCM แบบ chunk, IV = [role bit|transferId][chunkIndex])
        private static byte[] bigIv(byte role, int transferId, long chunk) {
            int idWithRole = transferId | (role == ROLE_SERVER ? 0x80000000 : 0);
            return ByteBuffer.allocate(12).putInt(idWithRole).putLong(chunk).array();
        }

        private static byte[] bigAad(byte role, long total) {
            return ByteBuffer.allocate(9).put(role).putLong(total).array();
        }

        /** ส่งข้อมูลใหญ่จาก InputStream (รู้ขนาดล่วงหน้า) */
        public void sendBig(InputStream src, long total) throws IOException {
            if (!isSecure()) throw new ProtocolException("channel not secure");
            if (total < 0) throw new IllegalArgumentException("total < 0");
            int tid = bigSendId++;
            if (tid < 0) throw new ProtocolException("too many big transfers, reconnect");
            out.writeLong(total);
            byte[] buf = new byte[BIG_CHUNK];
            long sent = 0, idx = 0;
            do {
                int want = (int) Math.min(BIG_CHUNK, total - sent);
                int got = src.readNBytes(buf, 0, want);
                if (got < want) throw new EOFException("source ended early");
                byte[] ct = gcm(Cipher.ENCRYPT_MODE, bigKey, bigIv(role, tid, idx++),
                        bigAad(role, total), Arrays.copyOf(buf, want));
                out.writeInt(ct.length);
                out.write(ct);
                sent += want;
            } while (sent < total);
            out.flush();
        }

        public void sendBig(byte[] data) throws IOException {
            sendBig(new ByteArrayInputStream(data), data.length);
        }

        /** รับข้อมูลใหญ่เขียนลง OutputStream (จำกัดขนาดสูงสุดด้วย maxSize) */
        public long recvBig(OutputStream dst, long maxSize) throws IOException {
            if (!isSecure()) throw new ProtocolException("channel not secure");
            int tid = bigRecvId++;
            long total = in.readLong();
            if (total < 0 || total > maxSize) throw new ProtocolException("big payload too large: " + total);
            byte peer = (byte) (1 - role);
            long got = 0, idx = 0;
            do {
                int n = in.readInt();
                if (n < 16 || n > BIG_CHUNK + 16) throw new ProtocolException("bad chunk size");
                byte[] ct = new byte[n];
                in.readFully(ct);
                byte[] pt = gcm(Cipher.DECRYPT_MODE, bigKey, bigIv(peer, tid, idx++), bigAad(peer, total), ct);
                got += pt.length;
                if (got > total) throw new ProtocolException("chunk overflow");
                dst.write(pt);
            } while (got < total);
            return total;
        }

        public byte[] recvBig(long maxSize) throws IOException {
            if (maxSize > Integer.MAX_VALUE - 8) throw new IllegalArgumentException("maxSize too large for byte[]");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            recvBig(bo, maxSize);
            return bo.toByteArray();
        }

        @Override public void close() throws IOException { socket.close(); }
    }

    // ------------------------------------------------------------------ User store (ฝั่ง Server)
    public static final class UserStore {
        public static final class User {
            public final String name;
            final byte[] salt, hash;
            public final PublicKey publicKey;
            User(String n, byte[] s, byte[] h, PublicKey p) { name = n; salt = s; hash = h; publicKey = p; }
        }

        private static final int PBKDF2_ITER = 210_000;
        private final Path file;
        private final Map<String, User> users = new HashMap<>();

        /** รูปแบบไฟล์: username \t saltB64 \t hashB64 \t publicKeyB64  (ย้ายไปใช้ SQLog ได้ภายหลัง) */
        public UserStore(Path file) throws IOException {
            this.file = file;
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            if (Files.exists(file)) {
                for (String line : Files.readAllLines(file)) {
                    if (line.isBlank()) continue;
                    String[] t = line.split("\t");
                    if (t.length != 4) continue;
                    Base64.Decoder d = Base64.getDecoder();
                    users.put(t[0], new User(t[0], d.decode(t[1]), d.decode(t[2]), decodePublic(d.decode(t[3]))));
                }
            }
        }

        public static boolean validUsername(String n) { return n != null && n.matches("[A-Za-z0-9_]{3,32}"); }

        private static byte[] pbkdf2(String pw, byte[] salt) throws ProtocolException {
            try {
                SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
                return f.generateSecret(new PBEKeySpec(pw.toCharArray(), salt, PBKDF2_ITER, 256)).getEncoded();
            } catch (GeneralSecurityException e) { throw new ProtocolException("pbkdf2 failed", e); }
        }

        public synchronized User find(String name) { return users.get(name); }

        public synchronized boolean add(String name, String password, PublicKey pub) throws IOException {
            if (users.containsKey(name)) return false;
            byte[] salt = rand(16);
            User u = new User(name, salt, pbkdf2(password, salt), pub);
            users.put(name, u);
            Base64.Encoder e = Base64.getEncoder();
            String line = name + "\t" + e.encodeToString(salt) + "\t" + e.encodeToString(u.hash)
                    + "\t" + e.encodeToString(pub.getEncoded()) + "\n";
            Files.writeString(file, line, java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
            return true;
        }

        public boolean checkPassword(User u, String pw) throws IOException {
            return MessageDigest.isEqual(u.hash, pbkdf2(pw, u.salt));
        }
    }

    // ================================================================== HANDSHAKES
    //
    // REGISTER  (client -> server)
    //   C: OP_REGISTER [username][RSA-OAEP(serverPub, k)][iv][AES-GCM(k, [password][clientPubDER])]
    //   S: OP_OK       [iv][AES-GCM(k, SHA256(clientPubDER))]   <- พิสูจน์ว่า server ถือ private key จริง
    //
    // LOGIN  (mutual auth + password)
    //   C: OP_LOGIN [username][RSA-OAEP(serverPub, cn)]
    //   S: OP_OK    [RSA-OAEP(clientPub, sn)][Sign_server(cn,sn)]
    //   C: OP_OK    [Sign_client(cn,sn)]
    //   -> ทั้งสองฝั่ง derive normalKey/bigKey จาก (cn||sn)
    //   C: [normal] password      S: [normal] "OK" | "FAIL"

    // ---------------- client side
    public static void clientRegister(Channel ch, String username, String password,
                                      PublicKey serverPub, PublicKey clientPub) throws IOException {
        if (!UserStore.validUsername(username)) throw new AuthException("username must be 3-32 chars of A-Z a-z 0-9 _");
        byte[] k = rand(32);
        SecretKey sk = new SecretKeySpec(k, "AES");
        byte[] iv = rand(12);
        byte[] pubDer = clientPub.getEncoded();
        byte[] blob = gcm(Cipher.ENCRYPT_MODE, sk, iv, pack(utf("KITS-REG-REQ"), utf(username)),
                pack(utf(password), pubDer));
        ch.sendPlain(OP_REGISTER, pack(utf(username), rsaEncrypt(serverPub, k), iv, blob));

        Plain r = ch.recvPlain();
        if (r.op == OP_ERR) throw new AuthException(str(r.payload));
        if (r.op != OP_OK) throw new ProtocolException("unexpected reply");
        byte[][] f = unpack(r.payload, 2);
        byte[] proof = gcm(Cipher.DECRYPT_MODE, sk, f[0], pack(utf("KITS-REG-OK"), utf(username)), f[1]);
        if (!MessageDigest.isEqual(proof, sha256(pubDer)))
            throw new AuthException("server proof invalid (wrong server key?)");
    }

    public static void clientLogin(Channel ch, String username, String password,
                                   PublicKey serverPub, PrivateKey clientPriv) throws IOException {
        byte[] cn = rand(32);
        ch.sendPlain(OP_LOGIN, pack(utf(username), rsaEncrypt(serverPub, cn)));

        Plain r = ch.recvPlain();
        if (r.op == OP_ERR) throw new AuthException(str(r.payload));
        byte[][] f = unpack(r.payload, 2);
        byte[] sn = rsaDecrypt(clientPriv, f[0]);
        if (!verify(serverPub, transcript("KITS-S", username, cn, sn), f[1]))
            throw new AuthException("server signature invalid (wrong server key / possible MITM)");

        ch.sendPlain(OP_OK, pack(sign(clientPriv, transcript("KITS-C", username, cn, sn))));
        ch.enableCrypto(cn, sn, ROLE_CLIENT);

        ch.sendNormal(password);
        if (!ch.recvNormalString().equals("OK")) throw new AuthException("login failed");
        ch.username = username;
    }

    // ---------------- server side
    public static void serverRegister(Channel ch, byte[] payload, KeyPair serverKeys, UserStore users)
            throws IOException {
        byte[][] f = unpack(payload, 4);
        String username = str(f[0]);
        byte[] k = rsaDecrypt(serverKeys.getPrivate(), f[1]);
        if (k.length != 32) throw new ProtocolException("bad session key");
        SecretKey sk = new SecretKeySpec(k, "AES");

        byte[] plain = gcm(Cipher.DECRYPT_MODE, sk, f[2], pack(utf("KITS-REG-REQ"), utf(username)), f[3]);
        byte[][] g = unpack(plain, 2);
        String password = str(g[0]);
        PublicKey pub = decodePublic(g[1]);

        if (!UserStore.validUsername(username)) { ch.sendPlain(OP_ERR, utf("invalid username")); throw new AuthException("invalid username"); }
        if (password.length() < 8) { ch.sendPlain(OP_ERR, utf("password must be at least 8 chars")); throw new AuthException("weak password"); }
        if (!users.add(username, password, pub)) { ch.sendPlain(OP_ERR, utf("username already taken")); throw new AuthException("username taken: " + username); }

        byte[] iv = rand(12);
        byte[] proof = gcm(Cipher.ENCRYPT_MODE, sk, iv, pack(utf("KITS-REG-OK"), utf(username)), sha256(g[1]));
        ch.sendPlain(OP_OK, pack(iv, proof));
    }

    /** @return username ที่ login สำเร็จ (Channel พร้อมใช้ sendNormal/sendBig แล้ว) */
    public static String serverLogin(Channel ch, byte[] payload, KeyPair serverKeys, UserStore users)
            throws IOException {
        byte[][] f = unpack(payload, 2);
        String username = str(f[0]);
        byte[] cn = rsaDecrypt(serverKeys.getPrivate(), f[1]);
        if (cn.length != 32) throw new ProtocolException("bad nonce");

        UserStore.User u = users.find(username);
        if (u == null) { ch.sendPlain(OP_ERR, utf("invalid credentials")); throw new AuthException("unknown user: " + username); }

        byte[] sn = rand(32);
        byte[] sig = sign(serverKeys.getPrivate(), transcript("KITS-S", username, cn, sn));
        ch.sendPlain(OP_OK, pack(rsaEncrypt(u.publicKey, sn), sig));

        Plain r = ch.recvPlain();
        if (r.op != OP_OK) throw new ProtocolException("unexpected reply");
        byte[] clientSig = unpack(r.payload, 1)[0];
        if (!verify(u.publicKey, transcript("KITS-C", username, cn, sn), clientSig))
            throw new AuthException("client signature invalid for " + username);

        ch.enableCrypto(cn, sn, ROLE_SERVER);

        String password = ch.recvNormalString();
        if (!users.checkPassword(u, password)) {
            ch.sendNormal("FAIL");
            throw new AuthException("wrong password for " + username);
        }
        ch.sendNormal("OK");
        ch.username = username;
        return username;
    }
}