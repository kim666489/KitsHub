import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Comparator;
import java.util.stream.Stream;

/** ทดสอบการแยก repository และการตรวจสอบเส้นทางไฟล์ */
public final class KitsRepositoryStoreTest {
    public static void main(String[] args) throws Exception {
        Path temporaryRoot = Files.createTempDirectory("kitshub-store-test-");
        try {
            runCases(temporaryRoot);
            System.out.println("KitsRepositoryStoreTest: OK");
        } finally {
            try (Stream<Path> paths = Files.walk(temporaryRoot)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static void runCases(Path root) throws Exception {
        KitsRepositoryStore store = new KitsRepositoryStore(root);
        store.create("alice", "project");
        store.create("alice", "docs");
        check(store.list("alice").equals(List.of("docs", "project")), "repositories are sorted");
        check(store.list("bob").isEmpty(), "repository lists are owner-scoped");
        KitsRepositoryStore.RepositoryRef project = store.resolve("alice", "project");
        check(!store.canRead("bob", "alice", "project"), "new repositories are private");
        store.putCollaborator("alice", project, "bob", "reader");
        check(store.canRead("bob", "alice", "project"), "reader collaborators can read");
        check(!store.canWrite("bob", "alice", "project"), "reader collaborators cannot write");
        store.putCollaborator("alice", project, "bob", "writer");
        check(store.canWrite("bob", "alice", "project"), "writer collaborators can write");
        store.removeCollaborator("alice", project, "bob");
        store.setVisibility("alice", project, "public");
        check(store.canRead("bob", "alice", "project"), "public repositories can be read");
        store.setVisibility("alice", project, "private");

        Path staged = store.createStagedFile("alice", "project", "docs/guide.txt");
        Files.writeString(staged, "KitsHub");
        store.publishStagedFile("alice", "project", "docs/guide.txt", staged);
        check(store.listFiles("alice", "project").equals(List.of("docs/guide.txt")), "nested files are listed");
        check(store.fileSize("alice", "project", "docs/guide.txt") == 7, "file size is reported");
        try (var input = store.openFile("alice", "project", "docs/guide.txt")) {
            check(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).equals("KitsHub"),
                    "file contents can be read");
        }

        expectIllegalArgument(() -> store.create("alice", "../escape"), "invalid repository names are rejected");
        expectIllegalArgument(() -> store.createStagedFile("alice", "project", "../outside.txt"),
                "parent traversal is rejected");
        expectIOException(() -> store.fileSize("bob", "project", "docs/guide.txt"),
                "another owner's repository is inaccessible");
        expectIOException(() -> store.create("alice", "project"), "duplicate repository names are rejected");
        expectIOException(() -> store.setVisibility("bob", project, "public"),
                "non-owners cannot change visibility");
        store.rename("alice", project, "renamed");
        check(store.list("alice").contains("renamed"), "repository can be renamed");
        store.delete("alice", store.resolve("alice", "renamed"));
        check(!store.list("alice").contains("renamed"), "repository can be deleted");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expectIllegalArgument(CheckedAction action, String message) throws Exception {
        try {
            action.run();
        } catch (IllegalArgumentException e) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void expectIOException(CheckedAction action, String message) throws Exception {
        try {
            action.run();
        } catch (IOException e) {
            return;
        }
        throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }
}
