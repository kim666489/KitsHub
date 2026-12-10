import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** ทดสอบ collaboration, audit log และ backup/restore */
public final class KitsOperationsTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("kitshub-ops-test-");
        try {
            testCollaboration(root.resolve("collaboration"));
            testAudit(root.resolve("logs").resolve("audit.jsonl"));
            testBackup(root);
            System.out.println("KitsOperationsTest: OK");
        } finally {
            deleteTree(root);
        }
    }

    private static void testCollaboration(Path root) throws Exception {
        KitsCollaborationStore store = new KitsCollaborationStore(root);
        Json.JsonObject issue = store.createIssue("alice", "project", "alice", "Bug", "Details");
        store.addIssueComment("alice", "project", issue.getLong("id"), "bob", "Investigating");
        check(store.listIssues("alice", "project").getJsonObject(0).getJsonArray("comments").size() == 1,
                "issue comments persist");
        Json.JsonObject pull = store.createPullRequest(
                "alice", "project", "bob", "Fix", "", "feature", "main");
        store.reviewPullRequest("alice", "project", pull.getLong("id"), "alice", "approve", "");
        check(store.listPullRequests("alice", "project").getJsonObject(0).getJsonArray("reviews").size() == 1,
                "pull request review persists");
        store.addNotification("alice", "issue", "alice/project", "New issue");
        check(store.listNotifications("alice").size() == 1, "notifications persist per user");
    }

    private static void testAudit(Path path) throws Exception {
        KitsAuditLog log = new KitsAuditLog(path);
        log.record("alice", "login", "success");
        String content = Files.readString(path);
        check(content.contains("\"actor\":\"alice\"") && !content.contains("password"),
                "audit records metadata without credentials");
    }

    private static void testBackup(Path root) throws Exception {
        Path app = root.resolve("application");
        Files.createDirectories(app.resolve("data"));
        Files.createDirectories(app.resolve("config"));
        Files.writeString(app.resolve("data").resolve("users.db"), "users");
        Files.writeString(app.resolve("config").resolve("config.json"), "{}");
        Path archive = root.resolve("backup.zip");
        KitsBackup.create(app, archive);
        Path restored = root.resolve("restored");
        KitsBackup.restore(archive, restored);
        check(Files.readString(restored.resolve("data").resolve("users.db")).equals("users"),
                "backup restores application data");
        check(Files.readString(restored.resolve("config").resolve("config.json")).equals("{}"),
                "backup restores configuration");

        Files.writeString(root.resolve("existing.zip"), "keep");
        expectIOException(() -> KitsBackup.create(app, root.resolve("existing.zip")),
                "backup does not overwrite existing archive");
        check(Files.readString(root.resolve("existing.zip")).equals("keep"),
                "existing backup remains unchanged");

        Path malicious = root.resolve("malicious.zip");
        try (OutputStream output = Files.newOutputStream(malicious);
             ZipOutputStream zip = new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry("../outside.txt"));
            zip.write("unsafe".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Path maliciousRestore = root.resolve("malicious-restore");
        expectIOException(() -> KitsBackup.restore(malicious, maliciousRestore), "Zip Slip is rejected");
        check(!Files.exists(root.resolve("outside.txt")), "restore cannot escape destination");
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private static void expectIOException(CheckedAction action, String message) throws Exception {
        try {
            action.run();
        } catch (IOException e) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }
}
