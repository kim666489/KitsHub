import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Stream;

/** จัดการพื้นที่ repository และไฟล์ โดยแยกข้อมูลตามเจ้าของ */
public final class KitsRepositoryStore {
    private static final String UPLOAD_PREFIX = ".kitshub-upload-";
    private static final String METADATA_FILE = "repository.json";

    private final Path root;

    public static final class RepositoryRef {
        public final String owner;
        public final String name;

        private RepositoryRef(String owner, String name) {
            this.owner = owner;
            this.name = name;
        }

        public String id() {
            return owner + "/" + name;
        }
    }

    public KitsRepositoryStore(Path root) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        Files.createDirectories(this.root);
        if (Files.isSymbolicLink(this.root)) {
            throw new IOException("repository storage cannot be a symbolic link");
        }
    }

    /** สร้าง repository ใหม่ภายใต้พื้นที่ของผู้ใช้ที่ผ่านการยืนยันตัวตนแล้ว */
    public Path create(String username, String repositoryName) throws IOException {
        Path owner = ownerPath(username);
        validateRepositoryName(repositoryName);
        Files.createDirectories(owner);
        rejectSymbolicLink(owner);
        Path repository = owner.resolve(repositoryName);
        Files.createDirectory(repository);
        try {
            writeMetadata(repository, metadata(username, repositoryName, "private", new LinkedHashMap<>()));
        } catch (IOException e) {
            Files.deleteIfExists(repository.resolve(METADATA_FILE));
            Files.deleteIfExists(repository);
            throw e;
        }
        return repository;
    }

    /** คืนรายชื่อ repository ของผู้ใช้ โดยเรียงชื่อเพื่อให้ผลลัพธ์คงที่ */
    public List<String> list(String username) throws IOException {
        Path owner = ownerPath(username);
        if (!Files.exists(owner, LinkOption.NOFOLLOW_LINKS)) {
            return new ArrayList<>();
        }
        rejectSymbolicLink(owner);
        List<String> repositories = new ArrayList<>();
        try (Stream<Path> entries = Files.list(owner)) {
            entries.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .map(path -> path.getFileName().toString())
                    .filter(KitsRepositoryStore::isValidRepositoryName)
                    .forEach(repositories::add);
        }
        repositories.sort(Comparator.naturalOrder());
        return repositories;
    }

    /** คืนรายชื่อไฟล์ปกติใน repository โดยใช้เครื่องหมาย / คั่น path */
    public List<String> listFiles(String username, String repositoryName) throws IOException {
        Path repository = repositoryPath(username, repositoryName);
        List<String> files = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(repository)) {
            paths.filter(path -> !path.equals(repository))
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> !path.getFileName().toString().startsWith(UPLOAD_PREFIX))
                    .filter(path -> !path.getFileName().toString().equals(METADATA_FILE))
                    .map(repository::relativize)
                    .map(path -> path.toString().replace(path.getFileSystem().getSeparator(), "/"))
                    .forEach(files::add);
        }
        files.sort(Comparator.naturalOrder());
        return files;
    }

    /** แปลงชื่อสั้นหรือ owner/name ให้เป็น repository อ้างอิงที่ตรวจสอบแล้ว */
    public RepositoryRef resolve(String actingUser, String repositoryId) {
        if (repositoryId == null) throw new IllegalArgumentException("repository is required");
        String[] parts = repositoryId.split("/", -1);
        String owner;
        String name;
        if (parts.length == 1) {
            owner = actingUser;
            name = parts[0];
        } else if (parts.length == 2) {
            owner = parts[0];
            name = parts[1];
        } else {
            throw new IllegalArgumentException("repository must be name or owner/name");
        }
        ownerPath(owner);
        validateRepositoryName(name);
        return new RepositoryRef(owner, name);
    }

    /** ตรวจสิทธิ์อ่าน: เจ้าของ, สมาชิก หรือ repository สาธารณะ */
    public boolean canRead(String username, String owner, String repositoryName) throws IOException {
        if (username == null || !KitsProtocol.UserStore.validUsername(username)) return false;
        Path repository = existingRepositoryPath(owner, repositoryName);
        if (username.equals(owner)) return true;
        Json.JsonObject data = readMetadata(repository, owner, repositoryName);
        if ("public".equals(data.optString("visibility", "private"))) return true;
        Json.JsonObject collaborators = data.getJsonObject("collaborators");
        String role = collaborators.optString(username, "");
        return role.equals("reader") || role.equals("writer");
    }

    /** ตรวจสิทธิ์เขียน: เจ้าของหรือสมาชิกที่ได้รับ role writer */
    public boolean canWrite(String username, String owner, String repositoryName) throws IOException {
        if (username == null || !KitsProtocol.UserStore.validUsername(username)) return false;
        Path repository = existingRepositoryPath(owner, repositoryName);
        if (username.equals(owner)) return true;
        Json.JsonObject collaborators = readMetadata(repository, owner, repositoryName).getJsonObject("collaborators");
        return collaborators.optString(username, "").equals("writer");
    }

    public boolean isPublic(String owner, String repositoryName) throws IOException {
        Json.JsonObject data = readMetadata(
                existingRepositoryPath(owner, repositoryName), owner, repositoryName);
        return "public".equals(data.optString("visibility", "private"));
    }

    /** คืนข้อมูล repository ที่ผู้ใช้เข้าถึงได้ โดยแสดง public และ repository ที่แชร์ให้ */
    public List<Json.JsonObject> listAccessible(String username) throws IOException {
        ownerPath(username);
        List<Json.JsonObject> result = new ArrayList<>();
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return result;
        try (Stream<Path> owners = Files.list(root)) {
            for (Path ownerPath : owners.toList()) {
                if (!Files.isDirectory(ownerPath, LinkOption.NOFOLLOW_LINKS)) continue;
                String owner = ownerPath.getFileName().toString();
                if (!KitsProtocol.UserStore.validUsername(owner)) continue;
                try (Stream<Path> repositories = Files.list(ownerPath)) {
                    for (Path repository : repositories.toList()) {
                        if (!Files.isDirectory(repository, LinkOption.NOFOLLOW_LINKS)) continue;
                        String name = repository.getFileName().toString();
                        if (!isValidRepositoryName(name) || !canRead(username, owner, name)) continue;
                        result.add(repositoryInfo(owner, name));
                    }
                }
            }
        }
        result.sort(Comparator.comparing(info -> info.getString("owner") + "/" + info.getString("name")));
        return result;
    }

    /** เปลี่ยน visibility ได้เฉพาะเจ้าของ repository */
    public void setVisibility(String actor, RepositoryRef ref, String visibility) throws IOException {
        requireOwner(actor, ref);
        if (!visibility.equals("private") && !visibility.equals("public")) {
            throw new IllegalArgumentException("visibility must be private or public");
        }
        Path repository = existingRepositoryPath(ref.owner, ref.name);
        Json.JsonObject data = readMetadata(repository, ref.owner, ref.name);
        data.put("visibility", visibility);
        writeMetadata(repository, data);
    }

    /** เพิ่มหรือปรับ role ของสมาชิก โดยมีได้เฉพาะ reader และ writer */
    public void putCollaborator(String actor, RepositoryRef ref, String member, String role) throws IOException {
        requireOwner(actor, ref);
        ownerPath(member);
        if (member.equals(ref.owner)) throw new IllegalArgumentException("repository owner cannot be a collaborator");
        if (!role.equals("reader") && !role.equals("writer")) {
            throw new IllegalArgumentException("role must be reader or writer");
        }
        Path repository = existingRepositoryPath(ref.owner, ref.name);
        Json.JsonObject data = readMetadata(repository, ref.owner, ref.name);
        data.getJsonObject("collaborators").put(member, role);
        writeMetadata(repository, data);
    }

    public void removeCollaborator(String actor, RepositoryRef ref, String member) throws IOException {
        requireOwner(actor, ref);
        Path repository = existingRepositoryPath(ref.owner, ref.name);
        Json.JsonObject data = readMetadata(repository, ref.owner, ref.name);
        data.getJsonObject("collaborators").remove(member);
        writeMetadata(repository, data);
    }

    public Json.JsonObject repositoryInfo(String owner, String name) throws IOException {
        Path repository = existingRepositoryPath(owner, name);
        Json.JsonObject data = readMetadata(repository, owner, name);
        return new Json.JsonObject()
                .put("id", owner + "/" + name)
                .put("owner", owner)
                .put("name", name)
                .put("visibility", data.optString("visibility", "private"))
                .put("collaborators", data.getJsonObject("collaborators"));
    }

    /** เปลี่ยนชื่อโฟลเดอร์ metadata ของ repository; ตัวจัดการ Git ต้องเปลี่ยนชื่อ bare repo แยกกัน */
    public void rename(String actor, RepositoryRef ref, String newName) throws IOException {
        requireOwner(actor, ref);
        validateRepositoryName(newName);
        Path oldPath = existingRepositoryPath(ref.owner, ref.name);
        Path newPath = ownerPath(ref.owner).resolve(newName);
        Files.move(oldPath, newPath);
        Json.JsonObject data = readMetadata(newPath, ref.owner, newName);
        data.put("name", newName);
        writeMetadata(newPath, data);
    }

    /** ลบเฉพาะโฟลเดอร์ metadata ของ repository ที่ผู้ใช้เป็นเจ้าของ */
    public void delete(String actor, RepositoryRef ref) throws IOException {
        requireOwner(actor, ref);
        Path repository = existingRepositoryPath(ref.owner, ref.name);
        try (Stream<Path> paths = Files.walk(repository)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    /** เตรียมไฟล์ชั่วคราวในโฟลเดอร์ปลายทาง เพื่อไม่เผยแพร่ไฟล์ที่อัปโหลดไม่ครบ */
    public Path createStagedFile(String username, String repositoryName, String fileName) throws IOException {
        Path destination = resolveFile(username, repositoryName, fileName);
        Path parent = destination.getParent();
        Files.createDirectories(parent);
        rejectSymbolicLinks(repositoryPath(username, repositoryName), destination);
        return Files.createTempFile(parent, UPLOAD_PREFIX, ".tmp");
    }

    /** ย้ายไฟล์อัปโหลดที่รับครบแล้วไปยังตำแหน่งจริง */
    public void publishStagedFile(
            String username, String repositoryName, String fileName, Path stagedFile) throws IOException {
        Path destination = resolveFile(username, repositoryName, fileName);
        Path staged = stagedFile.toAbsolutePath().normalize();
        if (!staged.getParent().equals(destination.getParent())
                || !staged.getFileName().toString().startsWith(UPLOAD_PREFIX)
                || Files.isSymbolicLink(staged)) {
            throw new IOException("invalid staged upload");
        }
        rejectSymbolicLinks(repositoryPath(username, repositoryName), destination);
        try {
            Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(staged, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** ลบไฟล์ชั่วคราวที่ยังไม่ถูกเผยแพร่ หลังการรับข้อมูลล้มเหลว */
    public void discardStagedFile(Path stagedFile) throws IOException {
        Path staged = stagedFile.toAbsolutePath().normalize();
        if (!staged.startsWith(root) || !staged.getFileName().toString().startsWith(UPLOAD_PREFIX)) {
            throw new IOException("invalid staged upload");
        }
        Files.deleteIfExists(staged);
    }

    public long fileSize(String username, String repositoryName, String fileName) throws IOException {
        Path file = resolveFile(username, repositoryName, fileName);
        rejectSymbolicLinks(repositoryPath(username, repositoryName), file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("file not found");
        }
        return Files.size(file);
    }

    public InputStream openFile(String username, String repositoryName, String fileName) throws IOException {
        Path file = resolveFile(username, repositoryName, fileName);
        rejectSymbolicLinks(repositoryPath(username, repositoryName), file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("file not found");
        }
        return Files.newInputStream(file);
    }

    private Path ownerPath(String username) {
        if (!KitsProtocol.UserStore.validUsername(username)) {
            throw new IllegalArgumentException("invalid username");
        }
        return root.resolve(username);
    }

    private Path existingRepositoryPath(String owner, String repositoryName) throws IOException {
        Path ownerDirectory = ownerPath(owner);
        validateRepositoryName(repositoryName);
        Path repository = ownerDirectory.resolve(repositoryName).normalize();
        if (!repository.startsWith(root) || !Files.isDirectory(repository, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("repository not found");
        }
        rejectSymbolicLinks(ownerDirectory, repository);
        return repository;
    }

    private static Json.JsonObject metadata(
            String owner, String name, String visibility, java.util.Map<String, String> collaborators) {
        Json.JsonObject members = new Json.JsonObject();
        collaborators.forEach(members::put);
        return new Json.JsonObject()
                .put("owner", owner)
                .put("name", name)
                .put("visibility", visibility)
                .put("collaborators", members);
    }

    private static Json.JsonObject readMetadata(Path repository, String owner, String name) throws IOException {
        Path metadataFile = repository.resolve(METADATA_FILE);
        if (!Files.exists(metadataFile, LinkOption.NOFOLLOW_LINKS)) {
            return metadata(owner, name, "private", new LinkedHashMap<>());
        }
        if (Files.isSymbolicLink(metadataFile)) {
            throw new IOException("repository metadata cannot be a symbolic link");
        }
        Object parsed;
        try {
            parsed = Json.parse(Files.readString(metadataFile));
        } catch (Json.JsonParseException e) {
            throw new IOException("invalid repository metadata: " + metadataFile, e);
        }
        if (!(parsed instanceof Json.JsonObject)) {
            throw new IOException("invalid repository metadata: " + metadataFile);
        }
        Json.JsonObject data = (Json.JsonObject) parsed;
        if (!data.has("collaborators") || !(data.opt("collaborators", null) instanceof Json.JsonObject)) {
            data.put("collaborators", new Json.JsonObject());
        }
        return data;
    }

    private static void writeMetadata(Path repository, Json.JsonObject data) throws IOException {
        Path file = repository.resolve(METADATA_FILE);
        Path staged = Files.createTempFile(repository, ".kh-meta-", ".tmp");
        try {
            Files.writeString(staged, data.toString(2), StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(staged, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            Files.deleteIfExists(staged);
            throw e;
        }
    }

    private static void requireOwner(String actor, RepositoryRef ref) throws IOException {
        if (ref == null || !ref.owner.equals(actor)) {
            throw new IOException("only the repository owner can manage it");
        }
    }

    private Path repositoryPath(String username, String repositoryName) throws IOException {
        Path owner = ownerPath(username);
        validateRepositoryName(repositoryName);
        Path repository = owner.resolve(repositoryName).normalize();
        if (!repository.startsWith(root) || !Files.isDirectory(repository, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("repository not found");
        }
        rejectSymbolicLinks(owner, repository);
        return repository;
    }

    private Path resolveFile(String username, String repositoryName, String fileName) throws IOException {
        Path repository = repositoryPath(username, repositoryName);
        if (fileName == null || fileName.isBlank()) {
            throw new IllegalArgumentException("file path is required");
        }
        Path relative = Paths.get(fileName);
        if (relative.isAbsolute()) {
            throw new IllegalArgumentException("absolute file paths are not allowed");
        }
        Path normalized = relative.normalize();
        if (normalized.toString().isBlank() || normalized.startsWith("..")) {
            throw new IllegalArgumentException("file path must stay inside the repository");
        }
        Path destination = repository.resolve(normalized).normalize();
        if (!destination.startsWith(repository) || destination.equals(repository)) {
            throw new IllegalArgumentException("file path must stay inside the repository");
        }
        rejectSymbolicLinks(repository, destination);
        return destination;
    }

    private static void validateRepositoryName(String name) {
        if (!isValidRepositoryName(name)) {
            throw new IllegalArgumentException(
                    "repository name must be 1-64 characters and use letters, numbers, '.', '_' or '-'");
        }
    }

    private static boolean isValidRepositoryName(String name) {
        return name != null && name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    }

    /** ปฏิเสธ symbolic link ในทุกองค์ประกอบ เพื่อไม่ให้ path หลุดออกจากพื้นที่จัดเก็บ */
    private static void rejectSymbolicLinks(Path base, Path target) throws IOException {
        Path current = base;
        if (Files.isSymbolicLink(current)) {
            throw new IOException("symbolic links are not allowed in repository paths");
        }
        for (Path part : base.relativize(target)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new IOException("symbolic links are not allowed in repository paths");
            }
        }
    }

    private static void rejectSymbolicLink(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) {
            throw new IOException("symbolic links are not allowed in repository paths");
        }
    }
}
