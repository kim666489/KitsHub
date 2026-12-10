package sqlog;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** โครงสร้างคำสั่ง (AST) + ฟังก์ชันช่วยของภาษา query (SQExpr, sqLike, sqCompare ... ใน engine.hpp) */
final class Query {
    private Query() {}

    /** query ผิดตอนรัน (SQLogQueryError) */
    static final class QueryError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        QueryError(String msg) { super(msg); }
    }

    // ------------------------------------------------------------------ statements

    sealed interface Stmt permits Print, Select, Count, Delete, Show, Head, Tail, Load, Save, Clear, Help {}

    record Print(List<String> values) implements Stmt {}
    /** fields == null  =>  * หรือไม่ระบุ;  limit/offset เก็บเป็นข้อความ เพราะตรวจชนิดตอนรัน */
    record Select(boolean distinct, List<String> fields, Expr where,
                  List<OrderItem> orderBy, String limit, String offset) implements Stmt {}
    record Count(Expr where, String groupBy) implements Stmt {}
    record Delete(Expr where) implements Stmt {}
    record Show(String target) implements Stmt {}
    record Head(String n) implements Stmt {}
    record Tail(String n) implements Stmt {}
    record Load(String path) implements Stmt {}
    record Save(String path) implements Stmt {}
    record Clear() implements Stmt {}
    record Help() implements Stmt {}

    record OrderItem(String field, boolean desc) {}

    // ------------------------------------------------------------------ expression tree

    static final class Expr {
        enum Type { AND, OR, NOT, CMP, LIKE, IN, BETWEEN, CONTAINS, REGEX }

        Type type = Type.CMP;
        final List<Expr> kids = new ArrayList<>();
        String field = "";
        String op = "";
        final List<String> values = new ArrayList<>();
        boolean negate = false;
        Pattern re;

        /** ตรวจ/เตรียมก่อนรัน (compile regex, เช็ค id เป็นตัวเลข) = ส่วน validate ของ sqBuildExpr */
        void compile() {
            if (type == Type.AND || type == Type.OR || type == Type.NOT) {
                for (Expr k : kids) k.compile();
                return;
            }
            if (type == Type.REGEX) {
                try {
                    re = Pattern.compile(values.get(0), Pattern.CASE_INSENSITIVE);
                } catch (PatternSyntaxException ex) {
                    throw new QueryError("invalid regex: " + ex.getDescription());
                }
            }
            if (field.equals("id")) {
                for (String v : values) {
                    if (!isInt(v)) throw new QueryError("id must be compared with a number, got: " + v);
                }
            }
        }

        boolean eval(LogLine l) {
            switch (type) {
                case AND: for (Expr k : kids) if (!k.eval(l)) return false; return true;
                case OR:  for (Expr k : kids) if (k.eval(l))  return true;  return false;
                case NOT: return !kids.get(0).eval(l);
                default:  break;
            }

            String v = fieldOf(l, field);
            boolean r = false;

            switch (type) {
                case CMP: {
                    int c = compare(field, v, values.get(0));
                    switch (op) {
                        case "=":              return c == 0;
                        case "!=": case "<>":  return c != 0;
                        case "<":              return c < 0;
                        case ">":              return c > 0;
                        case "<=":             return c <= 0;
                        case ">=":             return c >= 0;
                        default:               return false;
                    }   // CMP ไม่มี negate (ใช้ != แทน)
                }
                case LIKE:
                    r = like(v, values.get(0));
                    break;
                case IN:
                    for (String x : values) if (compare(field, v, x) == 0) { r = true; break; }
                    break;
                case BETWEEN:
                    r = compare(field, v, values.get(0)) >= 0 && compare(field, v, values.get(1)) <= 0;
                    break;
                case CONTAINS:
                    r = lower(v).contains(values.get(0));
                    break;
                case REGEX:
                    r = re.matcher(v).find();
                    break;
                default:
                    break;
            }
            return negate ? !r : r;
        }
    }

    // ------------------------------------------------------------------ helpers

    static String lower(String s) { return s.toLowerCase(Locale.ROOT); }

    static boolean isInt(String s) {
        if (s.isEmpty()) return false;
        int i = (s.charAt(0) == '-') ? 1 : 0;
        if (i >= s.length()) return false;
        for (; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    static String fieldOf(LogLine l, String f) {
        switch (f) {
            case "id":     return String.valueOf(l.id());
            case "tag":    return l.tag();
            case "time":   return l.time();
            case "config": return l.config();
            default:       return l.content();
        }
    }

    /** id เทียบเป็นตัวเลข, field อื่นเทียบเป็น string */
    static int compare(String field, String a, String b) {
        if (field.equals("id")) {
            return Long.compare(Long.parseLong(a), Long.parseLong(b));
        }
        return Integer.signum(a.compareTo(b));
    }

    /** SQL LIKE: % = อะไรก็ได้ (หลายตัว), _ = 1 ตัว, ไม่สนตัวพิมพ์ */
    static boolean like(String text, String pattern) {
        String t = lower(text), p = lower(pattern);
        int ti = 0, pi = 0, star = -1, mark = 0;
        while (ti < t.length()) {
            if (pi < p.length() && (p.charAt(pi) == '_' || p.charAt(pi) == t.charAt(ti))) { ti++; pi++; }
            else if (pi < p.length() && p.charAt(pi) == '%') { star = pi++; mark = ti; }
            else if (star != -1) { pi = star + 1; ti = ++mark; }
            else return false;
        }
        while (pi < p.length() && p.charAt(pi) == '%') pi++;
        return pi == p.length();
    }

    /** แกะ escape (\n \t \r \\ \") */
    static String unescape(String input) {
        StringBuilder result = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\\' && i + 1 < input.length()) {
                i++;
                switch (input.charAt(i)) {
                    case 'n':  result.append('\n'); break;
                    case 't':  result.append('\t'); break;
                    case 'r':  result.append('\r'); break;
                    case '\\': result.append('\\'); break;
                    case '"':  result.append('"');  break;
                    default:   result.append('\\').append(input.charAt(i)); break;
                }
            } else {
                result.append(c);
            }
        }
        return result.toString();
    }

    static String escape(String s) {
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
}
