import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/** จัดเก็บ issues, pull requests, review และการแจ้งเตือนแบบ JSON ในเครื่อง */
public final class KitsCollaborationStore {
    private static final int MAX_ITEMS_PER_COLLECTION = 10_000;
    private final Path root;

    public KitsCollaborationStore(Path root) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        Files.createDirectories(this.root);
        if (Files.isSymbolicLink(this.root)) throw new IOException("collaboration storage cannot be a symbolic link");
    }

    public synchronized Json.JsonArray listIssues(String owner, String repository) throws IOException {
        return readRepository(owner, repository).getJsonArray("issues");
    }

    public synchronized Json.JsonObject createIssue(
            String owner, String repository, String author, String title, String body) throws IOException {
        Json.JsonObject data = readRepository(owner, repository);
        Json.JsonArray issues = data.getJsonArray("issues");
        requireAvailableSlot(issues);
        long id = nextId(issues);
        Json.JsonObject issue = new Json.JsonObject()
                .put("id", id)
                .put("title", requiredText(title, "title", 200))
                .put("body", optionalText(body, "body", 20_000))
                .put("author", author)
                .put("state", "open")
                .put("createdAt", Instant.now().toString())
                .put("comments", new Json.JsonArray());
        issues.add(issue);
        writeRepository(owner, repository, data);
        return issue;
    }

    public synchronized Json.JsonObject addIssueComment(
            String owner, String repository, long issueId, String author, String body) throws IOException {
        Json.JsonObject data = readRepository(owner, repository);
        Json.JsonObject issue = findById(data.getJsonArray("issues"), issueId);
        requireAvailableSlot(issue.getJsonArray("comments"));
        Json.JsonObject comment = comment(author, body);
        issue.getJsonArray("comments").add(comment);
        writeRepository(owner, repository, data);
        return comment;
    }

    public synchronized Json.JsonArray listPullRequests(String owner, String repository) throws IOException {
        return readRepository(owner, repository).getJsonArray("pullRequests");
    }

    public synchronized Json.JsonObject createPullRequest(
            String owner, String repository, String author, String title, String body,
            String sourceBranch, String targetBranch) throws IOException {
        Json.JsonObject data = readRepository(owner, repository);
        Json.JsonArray pulls = data.getJsonArray("pullRequests");
        requireAvailableSlot(pulls);
        Json.JsonObject pull = new Json.JsonObject()
                .put("id", nextId(pulls))
                .put("title", requiredText(title, "title", 200))
                .put("body", optionalText(body, "body", 20_000))
                .put("author", author)
                .put("sourceBranch", requiredText(sourceBranch, "source branch", 128))
                .put("targetBranch", requiredText(targetBranch, "target branch", 128))
                .put("state", "open")
                .put("createdAt", Instant.now().toString())
                .put("reviews", new Json.JsonArray());
        pulls.add(pull);
        writeRepository(owner, repository, data);
        return pull;
    }

    public synchronized Json.JsonObject reviewPullRequest(
            String owner, String repository, long pullId, String reviewer, String decision, String body)
            throws IOException {
        if (!decision.equals("comment") && !decision.equals("approve") && !decision.equals("changes_requested")) {
            throw new IllegalArgumentException("decision must be comment, approve or changes_requested");
        }
        Json.JsonObject data = readRepository(owner, repository);
        Json.JsonObject pull = findById(data.getJsonArray("pullRequests"), pullId);
        requireAvailableSlot(pull.getJsonArray("reviews"));
        Json.JsonObject review = new Json.JsonObject()
                .put("author", reviewer)
                .put("body", optionalText(body, "body", 20_000))
                .put("createdAt", Instant.now().toString())
                .put("decision", decision);
        pull.getJsonArray("reviews").add(review);
        writeRepository(owner, repository, data);
        return review;
    }

    public synchronized void addNotification(String recipient, String type, String repository, String message)
            throws IOException {
        validateUser(recipient);
        Path file = notificationPath(recipient);
        Json.JsonArray notifications = readArray(file);
        requireAvailableSlot(notifications);
        notifications.add(new Json.JsonObject()
                .put("id", nextId(notifications))
                .put("type", requiredText(type, "type", 64))
                .put("repository", requiredText(repository, "repository", 130))
                .put("message", requiredText(message, "message", 500))
                .put("createdAt", Instant.now().toString())
                .put("read", false));
        writeArray(file, notifications);
    }

    public synchronized Json.JsonArray listNotifications(String username) throws IOException {
        validateUser(username);
        return readArray(notificationPath(username));
    }

    public synchronized void renameRepository(String owner, String oldName, String newName) throws IOException {
        Path oldPath = repositoryPath(owner, oldName);
        Path newPath = repositoryPath(owner, newName);
        if (Files.exists(oldPath, LinkOption.NOFOLLOW_LINKS)) Files.move(oldPath, newPath);
    }

    public synchronized void deleteRepository(String owner, String repository) throws IOException {
        Files.deleteIfExists(repositoryPath(owner, repository));
    }

    private Json.JsonObject readRepository(String owner, String repository) throws IOException {
        Path file = repositoryPath(owner, repository);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return new Json.JsonObject()
                    .put("issues", new Json.JsonArray())
                    .put("pullRequests", new Json.JsonArray());
        }
        if (Files.isSymbolicLink(file)) throw new IOException("collaboration data cannot be a symbolic link");
        Object parsed;
        try {
            parsed = Json.parse(Files.readString(file));
        } catch (Json.JsonParseException e) {
            throw new IOException("invalid collaboration data: " + file, e);
        }
        if (!(parsed instanceof Json.JsonObject)) throw new IOException("invalid collaboration data: " + file);
        Json.JsonObject data = (Json.JsonObject) parsed;
        if (!(data.opt("issues", null) instanceof Json.JsonArray)) data.put("issues", new Json.JsonArray());
        if (!(data.opt("pullRequests", null) instanceof Json.JsonArray)) {
            data.put("pullRequests", new Json.JsonArray());
        }
        return data;
    }

    private void writeRepository(String owner, String repository, Json.JsonObject data) throws IOException {
        Path file = repositoryPath(owner, repository);
        Files.createDirectories(file.getParent());
        writeJson(file, data);
    }

    private Path repositoryPath(String owner, String repository) {
        validateUser(owner);
        if (repository == null || !repository.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("invalid repository name");
        }
        Path ownerDirectory = root.resolve(owner);
        if (Files.isSymbolicLink(ownerDirectory)) {
            throw new IllegalArgumentException("collaboration owner directory cannot be a symbolic link");
        }
        return ownerDirectory.resolve(repository + ".json").normalize();
    }

    private Path notificationPath(String username) throws IOException {
        Path directory = root.resolve("notifications");
        if (Files.isSymbolicLink(directory)) {
            throw new IOException("notification directory cannot be a symbolic link");
        }
        return directory.resolve(username + ".json");
    }

    private static Json.JsonArray readArray(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return new Json.JsonArray();
        if (Files.isSymbolicLink(file)) throw new IOException("notification data cannot be a symbolic link");
        Object parsed;
        try {
            parsed = Json.parse(Files.readString(file));
        } catch (Json.JsonParseException e) {
            throw new IOException("invalid notification data: " + file, e);
        }
        if (!(parsed instanceof Json.JsonArray)) throw new IOException("invalid notification data: " + file);
        return (Json.JsonArray) parsed;
    }

    private static void writeArray(Path file, Json.JsonArray data) throws IOException {
        Files.createDirectories(file.getParent());
        writeJson(file, data);
    }

    private static void writeJson(Path file, Object data) throws IOException {
        Path staged = Files.createTempFile(file.getParent(), ".kh-data-", ".tmp");
        try {
            Files.writeString(staged, Json.stringify(data, 2), StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(staged, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(staged, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            Files.deleteIfExists(staged);
            throw e;
        }
    }

    private static Json.JsonObject findById(Json.JsonArray items, long id) throws IOException {
        for (Object item : items) {
            Json.JsonObject object = (Json.JsonObject) item;
            if (object.getLong("id") == id) return object;
        }
        throw new IOException("item not found");
    }

    private static long nextId(Json.JsonArray items) {
        long next = 1;
        for (Object item : items) {
            long id = ((Json.JsonObject) item).getLong("id");
            if (id >= next) next = id + 1;
        }
        return next;
    }

    private static void requireAvailableSlot(Json.JsonArray items) {
        if (items.size() >= MAX_ITEMS_PER_COLLECTION) {
            throw new IllegalArgumentException("collection quota exceeded");
        }
    }

    private static Json.JsonObject comment(String author, String body) {
        return new Json.JsonObject()
                .put("author", author)
                .put("body", requiredText(body, "body", 20_000))
                .put("createdAt", Instant.now().toString());
    }

    private static String optionalText(String value, String field, int maxLength) {
        String text = value == null ? "" : value;
        if (text.length() > maxLength) throw new IllegalArgumentException(field + " is too long");
        return text;
    }

    private static String requiredText(String value, String field, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException(field + " is required and must be at most " + maxLength + " characters");
        }
        return value;
    }

    private static void validateUser(String username) {
        if (!KitsProtocol.UserStore.validUsername(username)) {
            throw new IllegalArgumentException("invalid username");
        }
    }
}
