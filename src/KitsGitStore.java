import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** ใช้ Git CLI เพื่อสร้าง bare repository และคงรูปแบบข้อมูล Git มาตรฐาน */
public final class KitsGitStore {
    private final Path root;
    private final Path temporaryRoot;
    private final long maxTransferBytes;

    public KitsGitStore(Path root, Path temporaryRoot, long maxTransferBytes) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        this.temporaryRoot = temporaryRoot.toAbsolutePath().normalize();
        if (maxTransferBytes < 1) throw new IllegalArgumentException("transfer limit must be positive");
        this.maxTransferBytes = maxTransferBytes;
        Files.createDirectories(this.root);
        Files.createDirectories(this.temporaryRoot);
        if (Files.isSymbolicLink(this.root) || Files.isSymbolicLink(this.temporaryRoot)) {
            throw new IOException("Git storage directories cannot be symbolic links");
        }
        requireGitAvailable();
    }

    public Path create(String owner, String name) throws IOException {
        Path repository = repositoryPath(owner, name);
        Files.createDirectories(repository.getParent());
        if (Files.isSymbolicLink(repository.getParent())) {
            throw new IOException("Git owner directory cannot be a symbolic link");
        }
        if (Files.exists(repository, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Git repository already exists");
        }
        run(List.of("git", "init", "--bare", "--initial-branch=main", repository.toString()));
        run(List.of("git", "--git-dir=" + repository, "config", "http.receivepack", "true"));
        run(List.of("git", "--git-dir=" + repository, "config", "receive.maxInputSize",
                Long.toString(maxTransferBytes)));
        return repository;
    }

    public boolean exists(String owner, String name) {
        Path repository = repositoryPath(owner, name);
        return Files.isDirectory(repository, LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(repository.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS);
    }

    public void rename(String owner, String oldName, String newName) throws IOException {
        Path oldPath = repositoryPath(owner, oldName);
        Path newPath = repositoryPath(owner, newName);
        if (!exists(owner, oldName)) throw new IOException("Git repository not found");
        Files.move(oldPath, newPath);
    }

    public void delete(String owner, String name) throws IOException {
        Path repository = repositoryPath(owner, name);
        if (!Files.exists(repository, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> paths = Files.walk(repository)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                deleteEntry(path);
            }
        }
    }

    public List<String> listFiles(String owner, String name) throws IOException {
        Path repository = requireRepository(owner, name);
        Result head = runAllowFailure(List.of("git", "--git-dir=" + repository, "rev-parse", "--verify", "HEAD"));
        if (head.exitCode != 0) return new ArrayList<>();
        byte[] output = run(List.of("git", "--git-dir=" + repository, "ls-tree", "-rz", "--name-only", "HEAD"));
        List<String> files = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < output.length; i++) {
            if (output[i] == 0) {
                if (i > start) files.add(new String(output, start, i - start, StandardCharsets.UTF_8));
                start = i + 1;
            }
        }
        files.sort(Comparator.naturalOrder());
        return files;
    }

    public List<Json.JsonObject> listCommits(String owner, String name) throws IOException {
        Path repository = requireRepository(owner, name);
        Result head = runAllowFailure(List.of("git", "--git-dir=" + repository, "rev-parse", "--verify", "HEAD"));
        if (head.exitCode != 0) return new ArrayList<>();
        byte[] output = run(List.of("git", "--git-dir=" + repository, "log", "-z", "-50",
                "--format=%H%x00%an%x00%s%x00%aI"));
        String[] fields = new String(output, StandardCharsets.UTF_8).split("\u0000", -1);
        List<Json.JsonObject> commits = new ArrayList<>();
        for (int i = 0; i + 3 < fields.length; i += 4) {
            String timestamp = fields[i + 3].replace("\r", "").replace("\n", "");
            if (fields[i].isBlank()) continue;
            commits.add(new Json.JsonObject()
                    .put("hash", fields[i])
                    .put("author", fields[i + 1])
                    .put("subject", fields[i + 2])
                    .put("committedAt", timestamp));
        }
        return commits;
    }

    public long fileSize(String owner, String name, String fileName) throws IOException {
        Path repository = requireRepository(owner, name);
        String gitPath = validateFilePath(fileName);
        Result result = runAllowFailure(List.of("git", "--git-dir=" + repository, "cat-file", "-s",
                "HEAD:" + gitPath));
        if (result.exitCode != 0) throw new IOException("file not found in Git history");
        try {
            long size = Long.parseLong(new String(result.output, StandardCharsets.UTF_8).trim());
            if (size > maxTransferBytes) throw new IOException("file exceeds transfer quota");
            return size;
        } catch (NumberFormatException e) {
            throw new IOException("invalid Git object size", e);
        }
    }

    /** เปิด stream จาก Git object โดยไม่โหลดไฟล์ทั้งหมดเข้า heap */
    public InputStream openFile(String owner, String name, String fileName) throws IOException {
        Path repository = requireRepository(owner, name);
        String gitPath = validateFilePath(fileName);
        Process process = new ProcessBuilder("git", "--git-dir=" + repository, "cat-file", "blob",
                "HEAD:" + gitPath)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        return new FilterInputStream(process.getInputStream()) {
            private boolean closed;

            @Override
            public void close() throws IOException {
                if (closed) return;
                closed = true;
                super.close();
                try {
                    if (!process.waitFor(30, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                        throw new IOException("Git read timed out");
                    }
                    if (process.exitValue() != 0) throw new IOException("unable to read Git object");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while reading Git object", e);
                }
            }
        };
    }

    /** สร้าง commit ใหม่จากไฟล์ที่รับผ่าน KitsHub CLI */
    public void commitFile(String owner, String name, String username, String fileName, Path upload)
            throws IOException {
        Path repository = requireRepository(owner, name);
        String gitPath = validateFilePath(fileName);
        long uploadSize = Files.size(upload);
        if (uploadSize > maxTransferBytes) throw new IOException("file exceeds transfer quota");

        Path workspace = Files.createTempDirectory(temporaryRoot, "kitshub-git-");
        try {
            run(List.of("git", "clone", repository.toString(), workspace.toString()));
            run(List.of("git", "-C", workspace.toString(), "config", "user.name", username));
            run(List.of("git", "-C", workspace.toString(), "config", "user.email", username + "@localhost"));
            Path destination = workspace.resolve(Paths.get(gitPath)).normalize();
            if (!destination.startsWith(workspace)) throw new IOException("file path escapes repository");
            Files.createDirectories(destination.getParent());
            Files.copy(upload, destination, StandardCopyOption.REPLACE_EXISTING);
            run(List.of("git", "-C", workspace.toString(), "add", "--", gitPath));
            run(List.of("git", "-C", workspace.toString(), "commit", "-m", "Update " + gitPath));
            run(List.of("git", "-C", workspace.toString(), "push", "origin", "HEAD:refs/heads/main"));
        } finally {
            deleteTree(workspace);
        }
    }

    public Path repositoryPath(String owner, String name) {
        if (!KitsProtocol.UserStore.validUsername(owner) || name == null
                || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("invalid Git repository path");
        }
        Path path = root.resolve(owner).resolve(name + ".git").normalize();
        if (!path.startsWith(root)) throw new IllegalArgumentException("invalid Git repository path");
        return path;
    }

    public Path projectRoot() {
        return root;
    }

    private Path requireRepository(String owner, String name) throws IOException {
        Path repository = repositoryPath(owner, name);
        if (!exists(owner, name) || Files.isSymbolicLink(repository)
                || Files.isSymbolicLink(repository.getParent())) {
            throw new IOException("Git repository not found");
        }
        return repository;
    }

    public String validateFilePath(String fileName) throws IOException {
        if (fileName == null || fileName.isBlank() || fileName.indexOf('\n') >= 0 || fileName.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("file path is required and must be a single line");
        }
        Path relative = Paths.get(fileName);
        Path normalized = relative.normalize();
        if (relative.isAbsolute() || normalized.toString().isBlank() || normalized.startsWith("..")) {
            throw new IllegalArgumentException("file path must stay inside the repository");
        }
        return normalized.toString().replace(relative.getFileSystem().getSeparator(), "/");
    }

    private static void requireGitAvailable() throws IOException {
        run(List.of("git", "--version"));
    }

    private static byte[] run(List<String> command) throws IOException {
        Result result = runAllowFailure(command);
        if (result.exitCode != 0) {
            throw new IOException("Git command failed (" + result.exitCode + "): "
                    + new String(result.output, StandardCharsets.UTF_8).trim());
        }
        return result.output;
    }

    private static Result runAllowFailure(List<String> command) throws IOException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        byte[] output;
        try (InputStream stream = process.getInputStream(); ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            stream.transferTo(buffer);
            output = buffer.toByteArray();
        }
        try {
            if (!process.waitFor(2, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException("Git command timed out");
            }
            return new Result(output, process.exitValue());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while running Git", e);
        }
    }

    private static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> paths = Files.walk(path)) {
            for (Path entry : paths.sorted(Comparator.reverseOrder()).toList()) {
                deleteEntry(entry);
            }
        }
    }

    private static void deleteEntry(Path path) throws IOException {
        DosFileAttributeView dos = Files.getFileAttributeView(path, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (dos != null) dos.setReadOnly(false);
        Files.deleteIfExists(path);
    }

    private static final class Result {
        final byte[] output;
        final int exitCode;

        Result(byte[] output, int exitCode) {
            this.output = output;
            this.exitCode = exitCode;
        }
    }
}
