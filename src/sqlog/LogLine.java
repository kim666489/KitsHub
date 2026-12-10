package sqlog;

/** แถว log หนึ่งบรรทัด (struct LogLine ใน C++) */
public record LogLine(int id, String content, String tag, String config, String time) {}
