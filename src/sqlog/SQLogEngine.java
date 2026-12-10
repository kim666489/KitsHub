package sqlog;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Query engine สำหรับไฟล์ log (แปลงจาก engine.hpp)
 *
 *   SQLogEngine.parse(Path.of("logs/main.log"));
 *   SQLogEngine.doString("search * where tag = \"ERROR\" limit 10");
 *   List<LogLine> rows = SQLogEngine.getResult();
 */
public final class SQLogEngine {
    private SQLogEngine() {}

    private static final List<LogLine> logBuffer = new ArrayList<>();   // log ทั้งหมดที่ load อยู่
    private static final List<LogLine> sqLogResult = new ArrayList<>(); // ผลของ search / head / tail ล่าสุด
    private static String lastError = "";                               // error ล่าสุดจาก doString

    private static final List<String> ALL_COLS = List.of("id", "tag", "time", "config", "content");

    private static PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), false, StandardCharsets.UTF_8);
    private static PrintStream err = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);

    // ------------------------------------------------------------------ public accessors

    public static synchronized List<LogLine> getLogBuffer() { return List.copyOf(logBuffer); }
    public static synchronized List<LogLine> getResult()    { return List.copyOf(sqLogResult); }
    public static synchronized String getLastError()        { return lastError; }

    /** เปลี่ยนที่ที่ผลลัพธ์ (ตาราง, print) ถูกพิมพ์ออก (ค่าเริ่มต้น = stdout แบบ UTF-8) */
    public static synchronized void setOutput(PrintStream p) { out = p; }
    public static synchronized void setErrorOutput(PrintStream p) { err = p; }

    public static synchronized EngineError clear() {
        logBuffer.clear();
        return EngineError.SUCCESS;
    }

    // ------------------------------------------------------------------ parse log file -> logBuffer

    public static synchronized EngineError parse(Path path) {
        if (!Files.exists(path)) return EngineError.FILE_NOT_FOUND;
        if (Files.isDirectory(path)) return EngineError.ERROR_TYPE;

        String source;
        try {
            source = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return EngineError.FILE_NOT_FOUND;
        }

        List<LogLine> parsed = parseLogText(source);
        if (parsed == null) return EngineError.INVALID_INPUT;

        logBuffer.clear();
        logBuffer.addAll(parsed);
        return EngineError.SUCCESS;
    }

    /**
     * ไวยากรณ์ไฟล์ log (LogGrmmar):   [Tag] [time] [config] "content"
     * คืน null ถ้ารูปแบบไม่ถูกต้อง
     */
    private static List<LogLine> parseLogText(String src) {
        List<LogLine> list = new ArrayList<>();
        int n = src.length();
        int p = skipNewlines(src, 0);
        int id = 0;

        while (p < n) {
            // '[' Type ']' Space
            if (src.charAt(p) != '[') return null;
            p++;
            int e = p;
            while (e < n && !isFieldStop(src.charAt(e))) e++;
            if (e == p) return null;
            String tag = src.substring(p, e);
            p = e;
            if (p >= n || src.charAt(p) != ']') return null;
            p++;
            if ((p = skipSpaces(src, p)) < 0) return null;

            // '[' Timestamp ']' Space
            if (p >= n || src.charAt(p) != '[') return null;
            p++;
            if (!isTimestamp(src, p)) return null;
            String time = src.substring(p, p + 19);
            p += 19;
            if (p >= n || src.charAt(p) != ']') return null;
            p++;
            if ((p = skipSpaces(src, p)) < 0) return null;

            // '[' User ']' Space
            if (p >= n || src.charAt(p) != '[') return null;
            p++;
            e = p;
            while (e < n && !isFieldStop(src.charAt(e))) e++;
            if (e == p) return null;
            String config = src.substring(p, e);
            p = e;
            if (p >= n || src.charAt(p) != ']') return null;
            p++;
            if ((p = skipSpaces(src, p)) < 0) return null;

            // Message <- '"' ('\\' . / !'"' .)* '"'
            if (p >= n || src.charAt(p) != '"') return null;
            p++;
            int start = p;
            while (true) {
                if (p >= n) return null;
                char c = src.charAt(p);
                if (c == '\\' && p + 1 < n) p += 2;
                else if (c == '"') break;
                else p++;
            }
            String content = Query.unescape(src.substring(start, p));
            p++;

            list.add(new LogLine(id++, content, tag, config, time));
            p = skipNewlines(src, p);
        }
        return list;
    }

    private static boolean isFieldStop(char c) {   // [^\] \t\r\n]
        return c == ']' || c == ' ' || c == '\t' || c == '\r' || c == '\n';
    }

    private static int skipNewlines(String s, int p) {   // NewLine* , NewLine <- '\r'? '\n'
        while (p < s.length()) {
            if (s.charAt(p) == '\n') p++;
            else if (s.charAt(p) == '\r' && p + 1 < s.length() && s.charAt(p + 1) == '\n') p += 2;
            else break;
        }
        return p;
    }

    private static int skipSpaces(String s, int p) {     // Space <- [ \t]+ ; -1 = ไม่เจอเลย
        int st = p;
        while (p < s.length() && (s.charAt(p) == ' ' || s.charAt(p) == '\t')) p++;
        return p == st ? -1 : p;
    }

    private static boolean isTimestamp(String s, int p) {   // YYYY-MM-DDThh:mm:ss
        if (p + 19 > s.length()) return false;
        String pattern = "dddd-dd-ddTdd:dd:dd";
        for (int i = 0; i < 19; i++) {
            char c = s.charAt(p + i), m = pattern.charAt(i);
            if (m == 'd' ? (c < '0' || c > '9') : c != m) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ table output

    private static final class Table {
        final List<String> cols;
        final List<List<String>> rows = new ArrayList<>();
        Table(List<String> cols) { this.cols = cols; }
    }

    private static String display(String s) {
        StringBuilder o = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n') o.append("\\n");
            else if (c == '\r') o.append("\\r");
            else if (c == '\t') o.append("\\t");
            else o.append(c);
        }
        return o.toString();
    }

    /** ความกว้างเป็น code point */
    private static int width(String s) { return s.codePointCount(0, s.length()); }

    private static void appendLine(StringBuilder sb, List<String> cells, int[] w) {
        for (int i = 0; i < cells.size(); i++) {
            String c = cells.get(i);
            if (i > 0) sb.append(" | ");
            sb.append(c).append(" ".repeat(Math.max(0, w[i] - width(c))));
        }
        sb.append('\n');
    }

    private static void printTable(Table t) {
        if (t.cols.isEmpty()) return;

        int[] w = new int[t.cols.size()];
        for (int i = 0; i < w.length; i++) w[i] = width(t.cols.get(i));

        List<List<String>> shown = new ArrayList<>();
        for (List<String> r : t.rows) {
            List<String> row = new ArrayList<>();
            for (int i = 0; i < r.size(); i++) {
                String d = display(r.get(i));
                row.add(d);
                w[i] = Math.max(w[i], width(d));
            }
            shown.add(row);
        }

        StringBuilder sb = new StringBuilder();
        appendLine(sb, t.cols, w);
        for (int i = 0; i < w.length; i++) sb.append(i > 0 ? "-+-" : "").append("-".repeat(w[i]));
        sb.append('\n');
        for (List<String> r : shown) appendLine(sb, r, w);
        sb.append('(').append(t.rows.size()).append(t.rows.size() == 1 ? " row)" : " rows)").append('\n');

        out.print(sb);
        out.flush();
    }

    // ------------------------------------------------------------------ query execution

    private static long number(String t) {
        if (!Query.isInt(t) || t.charAt(0) == '-') throw new Query.QueryError("expected a non-negative number, got: " + t);
        try {
            return Long.parseLong(t);
        } catch (NumberFormatException e) {
            throw new Query.QueryError("number out of range: " + t);
        }
    }

    private static List<LogLine> filter(Query.Expr where) {
        if (where != null) where.compile();
        List<LogLine> rows = new ArrayList<>();
        for (LogLine l : logBuffer) {
            if (where == null || where.eval(l)) rows.add(l);
        }
        return rows;
    }

    private static void emitRows(List<LogLine> rows, List<String> cols, boolean distinct, long offset, Long limit) {
        Table t = new Table(cols);
        sqLogResult.clear();

        Set<List<String>> seen = new HashSet<>();
        long skipped = 0;

        for (LogLine l : rows) {
            List<String> r = new ArrayList<>();
            for (String c : cols) r.add(Query.fieldOf(l, c));

            if (distinct && !seen.add(r)) continue;
            if (skipped < offset) { skipped++; continue; }
            if (limit != null && t.rows.size() >= limit) break;

            t.rows.add(r);
            sqLogResult.add(l);
        }
        printTable(t);
    }

    private static void groupCount(String field, List<LogLine> rows) {
        Map<String, Long> groups = new TreeMap<>();
        for (LogLine l : rows) groups.merge(Query.fieldOf(l, field), 1L, Long::sum);

        List<Map.Entry<String, Long>> sorted = new ArrayList<>(groups.entrySet());
        sorted.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));   // stable

        Table t = new Table(List.of(field, "count"));
        for (Map.Entry<String, Long> e : sorted) t.rows.add(List.of(e.getKey(), String.valueOf(e.getValue())));
        printTable(t);
    }

    private static void runSelect(Query.Select n) {
        List<LogLine> rows = filter(n.where());

        // ORDER BY
        if (!n.orderBy().isEmpty()) {
            List<Query.OrderItem> keys = n.orderBy();
            rows.sort((a, b) -> {
                for (Query.OrderItem k : keys) {
                    int c = Query.compare(k.field(), Query.fieldOf(a, k.field()), Query.fieldOf(b, k.field()));
                    if (c != 0) return k.desc() ? -c : c;
                }
                return 0;
            });
        }

        List<String> cols = n.fields() != null ? n.fields() : ALL_COLS;

        // LIMIT / OFFSET
        long offset = 0;
        Long limit = null;
        if (n.limit() != null) {
            limit = number(n.limit());
            if (n.offset() != null) offset = number(n.offset());
        }

        emitRows(rows, cols, n.distinct(), offset, limit);
    }

    private static void runCount(Query.Count n) {
        List<LogLine> rows = filter(n.where());
        if (n.groupBy() != null) {
            groupCount(n.groupBy(), rows);
            return;
        }
        Table t = new Table(List.of("count"));
        t.rows.add(List.of(String.valueOf(rows.size())));
        printTable(t);
    }

    private static void runDelete(Query.Delete n) {
        n.where().compile();
        int before = logBuffer.size();
        logBuffer.removeIf(n.where()::eval);
        out.print("deleted " + (before - logBuffer.size()) + " row(s) (in memory, use `save` to write)\n");
    }

    private static void runShow(Query.Show n) {
        List<LogLine> all = new ArrayList<>(logBuffer);

        if (n.target().equals("tags"))    { groupCount("tag", all);    return; }
        if (n.target().equals("configs")) { groupCount("config", all); return; }

        // stats
        Table t = new Table(List.of("key", "value"));
        t.rows.add(List.of("total", String.valueOf(logBuffer.size())));
        if (!logBuffer.isEmpty()) {
            LogLine mn = logBuffer.get(0), mx = logBuffer.get(0);
            Set<String> tags = new TreeSet<>(), configs = new TreeSet<>();
            for (LogLine l : logBuffer) {
                if (l.time().compareTo(mn.time()) < 0) mn = l;
                if (l.time().compareTo(mx.time()) >= 0) mx = l;
                tags.add(l.tag());
                configs.add(l.config());
            }
            t.rows.add(List.of("first", mn.time()));
            t.rows.add(List.of("last", mx.time()));
            t.rows.add(List.of("tags", String.valueOf(tags.size())));
            t.rows.add(List.of("configs", String.valueOf(configs.size())));
        }
        printTable(t);
    }

    private static void runHeadTail(boolean head, String num) {
        long k = 10;
        if (num != null) k = number(num);
        k = Math.min(k, logBuffer.size());
        int start = head ? 0 : (int) (logBuffer.size() - k);
        List<LogLine> rows = new ArrayList<>(logBuffer.subList(start, (int) (start + k)));
        emitRows(rows, ALL_COLS, false, 0, null);
    }

    private static void runStatement(Query.Stmt st) {
        if (st instanceof Query.Print p) {
            for (String v : p.values()) out.print(v + "\n");
        } else if (st instanceof Query.Select s) {
            runSelect(s);
        } else if (st instanceof Query.Count c) {
            runCount(c);
        } else if (st instanceof Query.Delete d) {
            runDelete(d);
        } else if (st instanceof Query.Show s) {
            runShow(s);
        } else if (st instanceof Query.Head h) {
            runHeadTail(true, h.n());
        } else if (st instanceof Query.Tail t) {
            runHeadTail(false, t.n());
        } else if (st instanceof Query.Load l) {
            EngineError r = parse(Path.of(l.path()));
            if (r != EngineError.SUCCESS) {
                throw new Query.QueryError("load \"" + l.path() + "\" failed: " + r.describe());
            }
            out.print("loaded " + logBuffer.size() + " row(s) from " + l.path() + "\n");
        } else if (st instanceof Query.Save s) {
            try (BufferedWriter w = Files.newBufferedWriter(Path.of(s.path()), StandardCharsets.UTF_8)) {
                for (LogLine l : logBuffer) {
                    w.write("[" + l.tag() + "] [" + l.time() + "] [" + l.config() + "] \""
                            + Query.escape(l.content()) + "\"\n");
                }
            } catch (IOException e) {
                throw new Query.QueryError("cannot write file: " + s.path());
            }
            out.print("saved " + logBuffer.size() + " row(s) to " + s.path() + "\n");
        } else if (st instanceof Query.Clear) {
            clear();
            out.print("cleared\n");
        } else if (st instanceof Query.Help) {
            out.print(HELP);
        }
    }

    private static EngineError runtime(List<Query.Stmt> program) {
        try {
            for (Query.Stmt st : program) runStatement(st);
        } catch (RuntimeException e) {   // รวม QueryError
            lastError = String.valueOf(e.getMessage());
            err.print("error: " + lastError + "\n");
            return EngineError.RUNTIME_ERROR;
        }
        return EngineError.SUCCESS;
    }

    // ------------------------------------------------------------------ entry point

    /** doString("search * where tag = \"ERROR\" limit 10") */
    public static synchronized EngineError doString(String code) {
        lastError = "";
        try {
            List<Query.Stmt> program;
            try {
                program = QueryParser.parse(code);
            } catch (QueryParser.SyntaxError e) {
                lastError = "syntax error at " + e.getMessage();
                err.print("error: " + lastError + "\n");
                return EngineError.INVALID_INPUT;
            }
            return runtime(program);
        } finally {
            out.flush();
        }
    }

    private static final String HELP = """
            Commands (keywords are case-insensitive, `;` is optional, `-- comment` supported)

              search [distinct] [* | field, ...] [where <cond>] [order by f [asc|desc], ...] [limit N [offset M]]
              select ...                        same as search
              count [where <cond>] [group by field]
              delete where <cond>               remove rows from memory (use `save` to persist)
              head [N]    tail [N]              first / last N rows (default 10)
              show tags | configs | stats
              load "file.log"                   load a log file into memory
              save "file.log"                   write rows in memory to a file
              clear                             empty memory
              print "text", ...                 print text
              help

            Fields : id, tag, time, config, content

            Conditions
              field = v   !=   <>   <   >   <=   >=
              field [not] like "net%"           % = any text, _ = one char, case-insensitive
              field [not] contains "timeout"    case-insensitive
              field [not] regex "err(or)?\\\\d+"  case-insensitive (java.util.regex)
              field [not] in ("a", "b")
              field [not] between "x" and "y"
              not <cond>   <cond> and <cond>   <cond> or <cond>   ( ... )

            Examples
              search * where tag = "ERROR" order by time desc limit 20
              search tag, config where content contains "timeout" and not config like "test%"
              search distinct config where tag in ("WARN", "ERROR")
              search where time between "2026-11-22T00:00:00" and "2026-11-22T23:59:59"
              search where time like "2026-11-22%" and id >= 100
              count group by tag
            """;
}
