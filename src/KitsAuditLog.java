import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/** บันทึกเหตุการณ์ที่ไม่รวมรหัสผ่านหรือ token เพื่อใช้ตรวจสอบย้อนหลัง */
public final class KitsAuditLog {
    private static final long MAX_LOG_BYTES = 10L * 1024 * 1024;
    private final Path file;

    public KitsAuditLog(Path file) throws IOException {
        this.file = file.toAbsolutePath().normalize();
        Files.createDirectories(this.file.getParent());
    }

    public synchronized void record(String actor, String action, String result) throws IOException {
        if (Files.isSymbolicLink(file)) throw new IOException("audit log cannot be a symbolic link");
        if (Files.exists(file) && Files.size(file) >= MAX_LOG_BYTES) {
            Files.move(file, file.resolveSibling(file.getFileName() + ".1"), StandardCopyOption.REPLACE_EXISTING);
        }
        Json.JsonObject event = new Json.JsonObject()
                .put("timestamp", Instant.now().toString())
                .put("actor", actor == null ? "anonymous" : actor)
                .put("action", action)
                .put("result", result);
        Files.writeString(file, event.toString() + System.lineSeparator(),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
    }
}
