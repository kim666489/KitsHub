import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.stream.Stream;

/** ตรวจ bare repository และ commit ที่สร้างผ่าน Git CLI จริง */
public final class KitsGitStoreTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("kitshub-git-test-");
        try {
            runCases(root);
            System.out.println("KitsGitStoreTest: OK");
        } finally {
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    DosFileAttributeView dos = Files.getFileAttributeView(
                            path, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                    if (dos != null) dos.setReadOnly(false);
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static void runCases(Path root) throws Exception {
        KitsGitStore store = new KitsGitStore(root.resolve("git"), root.resolve("tmp"), 1024 * 1024);
        Path repo = store.create("alice", "project");
        Path upload = root.resolve("input.txt");
        Files.writeString(upload, "first version");
        store.commitFile("alice", "project", "alice", "docs/readme.txt", upload);
        check(store.listFiles("alice", "project").equals(java.util.List.of("docs/readme.txt")),
                "Git tree lists committed file");
        check(store.fileSize("alice", "project", "docs/readme.txt") == 13, "Git object size is returned");
        try (InputStream input = store.openFile("alice", "project", "docs/readme.txt")) {
            check(new String(input.readAllBytes(), StandardCharsets.UTF_8).equals("first version"),
                    "Git blob can be streamed");
        }

        Path clone = root.resolve("clone");
        runGit("clone", repo.toString(), clone.toString());
        check(runGit("-C", clone.toString(), "log", "-1", "--format=%s").contains("Update docs/readme.txt"),
                "standard Git clone contains commit history");
        Files.writeString(upload, "second version");
        store.commitFile("alice", "project", "alice", "docs/readme.txt", upload);
        check(store.fileSize("alice", "project", "docs/readme.txt") == 14, "later commits update branch tip");
        check(store.listCommits("alice", "project").size() == 2, "commit history can be listed");
    }

    private static String runGit(String... args) throws Exception {
        java.util.List<String> command = new java.util.ArrayList<>();
        command.add("git");
        for (String arg : args) command.add(arg);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        byte[] output;
        try (InputStream input = process.getInputStream(); ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            input.transferTo(buffer);
            output = buffer.toByteArray();
        }
        if (process.waitFor() != 0) throw new AssertionError(new String(output, StandardCharsets.UTF_8));
        return new String(output, StandardCharsets.UTF_8);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
