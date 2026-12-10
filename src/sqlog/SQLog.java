package sqlog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * ตัวเขียน log  (แปลงจาก sqlog.hpp)
 * รูปแบบบรรทัด:  [Tag] [time] [config] "content"
 *
 * ทุก method สาธารณะเป็น static synchronized => thread-safe (แทน std::mutex)
 */
public final class SQLog {
    private SQLog() {}

    private static final String TS_FORMAT = "yyyy-MM-dd'T'HH:mm:ss";
    private static final String ARCHIVE_FORMAT = "yyyyMMdd_HHmmss";

    private static final String INIT_LOGS_JSON = """
            {
                "MainLogsFile": "main.log",
                "SaveLastLog": false,
                "LogSaveInit": {},
                "MaxLogSize": 4000
            }
            """;

    private static Path logPath;
    private static boolean saveLastLog = false;     // true = เก็บไฟล์เก่าไว้ใน archive/ ตอนเต็ม, false = ล้างทิ้ง
    private static double maxLogSizeKB = 4000;      // ขนาดสูงสุดต่อไฟล์ (KB)
    private static String mainLogName = "main.log";
    private static boolean loaded = false;
    private static boolean isOpenLog = false;
    private static String openLogName = "";

    // ---------------------------------------------------------------- config accessors

    public static synchronized boolean isSaveLastLog() { return saveLastLog; }
    public static synchronized void setSaveLastLog(boolean v) { saveLastLog = v; }
    public static synchronized double getMaxLogSizeKB() { return maxLogSizeKB; }
    public static synchronized void setMaxLogSizeKB(double v) { maxLogSizeKB = v; }
    public static synchronized String getMainLogName() { return mainLogName; }

    // ---------------------------------------------------------------- utils

    private static boolean createFile(Path target, String data) {
        try {
            Files.writeString(target, data, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public static String getCurrentTime(String fmt) {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern(fmt));
    }

    public static String getCurrentTime() { return getCurrentTime(TS_FORMAT); }

    private static double getFileSizeKB(Path target) {
        try {
            if (!Files.exists(target)) return 0.0;
            return Files.size(target) / 1024.0;
        } catch (IOException e) {
            return 0.0;
        }
    }

    /** escape " \ และขึ้นบรรทัดใหม่ เพื่อให้ 1 log = 1 บรรทัดเสมอ */
    static String escapeContent(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n");  break;
                case '\r': out.append("\\r");  break;
                default:   out.append(c);
            }
        }
        return out.toString();
    }

    static String sanitizeField(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\f') {
                // ยุบ space ติดกันเป็น _ ตัวเดียว
                if (out.length() == 0 || out.charAt(out.length() - 1) != '_') out.append('_');
            } else if (c == '[') {
                out.append('(');
            } else if (c == ']') {
                out.append(')');
            } else {
                out.append(c);
            }
        }
        // ตัด _ หัวท้าย
        int b = 0, e = out.length();
        while (b < e && out.charAt(b) == '_') b++;
        while (e > b && out.charAt(e - 1) == '_') e--;
        String r = out.substring(b, e);
        return r.isEmpty() ? "-" : r;
    }

    // ---------------------------------------------------------------- rotation

    /** ถ้าไฟล์ log เต็ม -> เก็บไป archive/ (ถ้า saveLastLog) แล้วเริ่มไฟล์ใหม่ (เรียกภายใต้ lock เท่านั้น) */
    private static void rotateIfFull() {
        Path current = logPath.resolve(openLogName);
        if (getFileSizeKB(current) < maxLogSizeKB) return;

        if (saveLastLog) {
            try {
                Path archiveDir = logPath.resolve("archive");
                Files.createDirectories(archiveDir);

                String fn = current.getFileName().toString();
                int dot = fn.lastIndexOf('.');
                String stem = dot > 0 ? fn.substring(0, dot) : fn;
                String ext = dot > 0 ? fn.substring(dot) : "";
                String archived = stem + "_" + getCurrentTime(ARCHIVE_FORMAT) + ext;

                Files.move(current, archiveDir.resolve(archived), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                System.err.println("[SQLog] archive failed: " + e.getMessage());
            }
        }
        createFile(current, "");   // สร้างใหม่ / ล้างไฟล์
    }

    // ---------------------------------------------------------------- core API

    /** รูปแบบ: [Tag] [time] [config] "content" */
    public static synchronized SQLogError append(String tag, String config, String content) {
        if (!loaded || !isOpenLog) return SQLogError.NOT_OPEN;

        rotateIfFull();

        String line = "[" + sanitizeField(tag) + "] "
                + "[" + sanitizeField(getCurrentTime()) + "] "
                + "[" + sanitizeField(config) + "] "
                + "\"" + escapeContent(content) + "\"\n";
        try {
            Files.writeString(logPath.resolve(openLogName), line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            return SQLogError.FILE_NOT_FOUND;
        }
        return SQLogError.SUCCESS;
    }

    // shortcut ตาม tag ที่ใช้บ่อย
    public static SQLogError logInfo (String config, String msg) { return append("INFO",  config, msg); }
    public static SQLogError logWarn (String config, String msg) { return append("WARN",  config, msg); }
    public static SQLogError logError(String config, String msg) { return append("ERROR", config, msg); }
    public static SQLogError logDebug(String config, String msg) { return append("DEBUG", config, msg); }

    // ---------------------------------------------------------------- profile / init

    public static synchronized SQLogError createNewLog(String logName) {
        isOpenLog = false;
        if (!createFile(logPath.resolve(logName), "")) return SQLogError.FILE_NOT_FOUND;
        isOpenLog = true;
        openLogName = logName;
        return SQLogError.SUCCESS;
    }

    public static synchronized SQLogError loadProfile(String logName) {
        isOpenLog = false;
        Path p = logPath.resolve(logName);
        if (!Files.exists(p)) return SQLogError.FILE_NOT_FOUND;
        if (Files.isDirectory(p)) return SQLogError.ERROR_TYPE;
        isOpenLog = true;
        openLogName = logName;
        return SQLogError.SUCCESS;
    }

    /** path เต็มของไฟล์ log ที่เปิดอยู่ (canonical ถ้าทำได้) */
    public static synchronized Path getLogPath() {
        Path p = logPath.resolve(openLogName).toAbsolutePath();
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.normalize();
        }
    }

    public static synchronized SQLogError loadLogs(Path target) {
        if (!Files.exists(target)) return SQLogError.FOLDER_NOT_FOUND;
        if (!Files.isDirectory(target)) return SQLogError.ERROR_TYPE;

        logPath = target;

        Path initFile = logPath.resolve("init.json");
        if (!Files.exists(initFile)) createFile(initFile, INIT_LOGS_JSON);

        // อ่านค่า config จาก init.json
        try {
            String text = Files.readString(initFile, StandardCharsets.UTF_8);
            if (!(Json.parse(text) instanceof Json.JsonObject j)) {
                throw new IllegalArgumentException("root is not a JSON object");
            }
            mainLogName  = j.optString("MainLogsFile", "main.log");
            saveLastLog  = j.optBoolean("SaveLastLog", false);
            maxLogSizeKB = j.optDouble("MaxLogSize", 4000.0);
        } catch (Exception e) {
            System.err.println("[SQLog] init.json parse error: " + e.getMessage() + " (default)");
        }

        // เปิดไฟล์ main log (ถ้ายังไม่มีก็สร้าง)
        SQLogError r;
        if (Files.exists(logPath.resolve(mainLogName))) {
            r = loadProfile(mainLogName);
        } else {
            r = createNewLog(mainLogName);
        }
        if (r != SQLogError.SUCCESS) return r;

        loaded = true;
        return SQLogError.SUCCESS;
    }
}
