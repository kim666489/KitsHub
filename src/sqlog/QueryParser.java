package sqlog;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Recursive-descent parser เขียนมือ แทน cpp-peglib (SQLogGrammar)
 * - keyword ไม่สนตัวพิมพ์เล็ก/ใหญ่ และต้องไม่ตามด้วยตัวอักษร/ตัวเลข/_  (= %word)
 * - ข้าม whitespace และ comment แบบ  -- ถึงท้ายบรรทัด (= %whitespace)
 */
final class QueryParser {

    static final class SyntaxError extends Exception {
        private static final long serialVersionUID = 1L;
        SyntaxError(String msg) { super(msg); }
    }

    private final String s;
    private int pos = 0;
    private int errPos = -1;                                   // ตำแหน่งที่ไกลที่สุดที่ match ไม่ได้
    private final Set<String> expected = new LinkedHashSet<>();

    private QueryParser(String s) { this.s = s; }

    static List<Query.Stmt> parse(String src) throws SyntaxError {
        return new QueryParser(src).program();
    }

    // ------------------------------------------------------------------ low level

    private void fail(String what) {
        if (pos > errPos) { errPos = pos; expected.clear(); }
        if (pos == errPos) expected.add(what);
    }

    private SyntaxError error() {
        int at = Math.max(errPos, 0);
        int line = 1, lastNl = -1;
        for (int i = 0; i < at && i < s.length(); i++) {
            if (s.charAt(i) == '\n') { line++; lastNl = i; }
        }
        int col = at - lastNl;

        String got;
        if (at >= s.length()) {
            got = "end of input";
        } else {
            int e = at;
            while (e < s.length() && !Character.isWhitespace(s.charAt(e)) && e - at < 20) e++;
            if (e == at) e++;
            got = "'" + s.substring(at, e) + "'";
        }
        String msg = line + ":" + col + ": unexpected " + got;
        if (!expected.isEmpty()) msg += ", expecting " + String.join(", ", expected);
        return new SyntaxError(msg);
    }

    private void ws() {
        while (pos < s.length()) {
            char c = s.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                pos++;
            } else if (c == '-' && pos + 1 < s.length() && s.charAt(pos + 1) == '-') {
                while (pos < s.length() && s.charAt(pos) != '\n') pos++;
            } else {
                break;
            }
        }
    }

    private static boolean isWord(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
    }

    private boolean kw(String w) {
        int n = w.length();
        if (s.regionMatches(true, pos, w, 0, n) && !(pos + n < s.length() && isWord(s.charAt(pos + n)))) {
            pos += n;
            ws();
            return true;
        }
        fail("'" + w + "'");
        return false;
    }

    private boolean sym(String t) {
        if (s.startsWith(t, pos)) {
            pos += t.length();
            ws();
            return true;
        }
        fail("'" + t + "'");
        return false;
    }

    /** String <- '"' ('\\' . / !'"' .)* '"'   คืนค่าที่ตัด quote + unescape แล้ว */
    private String stringLit() {
        if (pos >= s.length() || s.charAt(pos) != '"') { fail("string"); return null; }
        int p = pos + 1;
        while (true) {
            if (p >= s.length()) { fail("closing '\"'"); return null; }
            char c = s.charAt(p);
            if (c == '\\' && p + 1 < s.length()) p += 2;
            else if (c == '"') break;
            else p++;
        }
        String raw = s.substring(pos + 1, p);
        pos = p + 1;
        ws();
        return Query.unescape(raw);
    }

    /** Number <- '-'? [0-9]+  (คืนเป็นข้อความ) */
    private String number() {
        int p = pos;
        if (p < s.length() && s.charAt(p) == '-') p++;
        int digits = p;
        while (p < s.length() && s.charAt(p) >= '0' && s.charAt(p) <= '9') p++;
        if (p == digits) { fail("number"); return null; }
        String t = s.substring(pos, p);
        pos = p;
        ws();
        return t;
    }

    private String value() {
        String v = stringLit();
        return v != null ? v : number();
    }

    private String requireValue() throws SyntaxError {
        String v = value();
        if (v == null) throw error();
        return v;
    }

    /** Field <- 'content' / 'config' / 'time' / 'tag' / 'id'  (คืนเป็นตัวพิมพ์เล็ก, ไม่ match = null) */
    private String field() {
        for (String f : new String[] {"content", "config", "time", "tag", "id"}) {
            if (kw(f)) return f;
        }
        return null;
    }

    private String requireField() throws SyntaxError {
        String f = field();
        if (f == null) throw error();
        return f;
    }

    // ------------------------------------------------------------------ statements

    private List<Query.Stmt> program() throws SyntaxError {
        List<Query.Stmt> out = new ArrayList<>();
        ws();
        while (pos < s.length()) {
            Query.Stmt st = statement();
            if (st == null) throw error();
            out.add(st);
            sym(";");   // optional
        }
        return out;
    }

    private Query.Stmt statement() throws SyntaxError {
        if (kw("print"))                     return print();
        if (kw("search") || kw("select"))    return select();
        if (kw("count"))                     return count();
        if (kw("delete"))                    return delete();
        if (kw("show"))                      return show();
        if (kw("head"))                      return new Query.Head(number());
        if (kw("tail"))                      return new Query.Tail(number());
        if (kw("load")) {
            String p = stringLit();
            if (p == null) throw error();
            return new Query.Load(p);
        }
        if (kw("save")) {
            String p = stringLit();
            if (p == null) throw error();
            return new Query.Save(p);
        }
        if (kw("clear"))                     return new Query.Clear();
        if (kw("help"))                      return new Query.Help();
        return null;
    }

    private Query.Stmt print() throws SyntaxError {
        List<String> values = new ArrayList<>();
        values.add(requireValue());
        while (sym(",")) values.add(requireValue());
        return new Query.Print(values);
    }

    private Query.Stmt select() throws SyntaxError {
        boolean distinct = kw("distinct");

        List<String> fields = null;
        if (!sym("*")) {
            String f = field();
            if (f != null) {
                fields = new ArrayList<>();
                fields.add(f);
                while (sym(",")) fields.add(requireField());
            }
        }

        Query.Expr where = kw("where") ? expr() : null;

        List<Query.OrderItem> orderBy = new ArrayList<>();
        if (kw("order")) {
            if (!kw("by")) throw error();
            do {
                String f = requireField();
                boolean desc = false;
                if (kw("desc")) desc = true;
                else kw("asc");
                orderBy.add(new Query.OrderItem(f, desc));
            } while (sym(","));
        }

        String limit = null, offset = null;
        if (kw("limit")) {
            limit = number();
            if (limit == null) throw error();
            if (kw("offset")) {
                offset = number();
                if (offset == null) throw error();
            }
        }
        return new Query.Select(distinct, fields, where, orderBy, limit, offset);
    }

    private Query.Stmt count() throws SyntaxError {
        Query.Expr where = kw("where") ? expr() : null;
        String groupBy = null;
        if (kw("group")) {
            if (!kw("by")) throw error();
            groupBy = requireField();
        }
        return new Query.Count(where, groupBy);
    }

    private Query.Stmt delete() throws SyntaxError {
        if (!kw("where")) throw error();
        return new Query.Delete(expr());
    }

    private Query.Stmt show() throws SyntaxError {
        for (String t : new String[] {"tags", "configs", "stats"}) {
            if (kw(t)) return new Query.Show(t);
        }
        throw error();
    }

    // ------------------------------------------------------------------ expressions

    private Query.Expr expr() throws SyntaxError { return orExpr(); }

    private Query.Expr orExpr() throws SyntaxError {
        Query.Expr first = andExpr();
        if (!kw("or")) return first;
        Query.Expr e = new Query.Expr();
        e.type = Query.Expr.Type.OR;
        e.kids.add(first);
        do { e.kids.add(andExpr()); } while (kw("or"));
        return e;
    }

    private Query.Expr andExpr() throws SyntaxError {
        Query.Expr first = notExpr();
        if (!kw("and")) return first;
        Query.Expr e = new Query.Expr();
        e.type = Query.Expr.Type.AND;
        e.kids.add(first);
        do { e.kids.add(notExpr()); } while (kw("and"));
        return e;
    }

    private Query.Expr notExpr() throws SyntaxError {
        if (kw("not")) {
            Query.Expr e = new Query.Expr();
            e.type = Query.Expr.Type.NOT;
            e.kids.add(notExpr());
            return e;
        }
        return primary();
    }

    private Query.Expr primary() throws SyntaxError {
        if (sym("(")) {
            Query.Expr e = expr();
            if (!sym(")")) throw error();
            return e;
        }
        return cond();
    }

    private Query.Expr cond() throws SyntaxError {
        Query.Expr e = new Query.Expr();
        e.field = requireField();

        boolean neg = kw("not");
        e.negate = neg;

        if (kw("between")) {
            e.type = Query.Expr.Type.BETWEEN;
            e.values.add(requireValue());
            if (!kw("and")) throw error();
            e.values.add(requireValue());
        } else if (kw("in")) {
            e.type = Query.Expr.Type.IN;
            if (!sym("(")) throw error();
            e.values.add(requireValue());
            while (sym(",")) e.values.add(requireValue());
            if (!sym(")")) throw error();
        } else if (kw("like")) {
            e.type = Query.Expr.Type.LIKE;
            e.values.add(requireValue());
        } else if (kw("contains")) {
            e.type = Query.Expr.Type.CONTAINS;
            e.values.add(Query.lower(requireValue()));
        } else if (kw("regex") || kw("matches")) {
            e.type = Query.Expr.Type.REGEX;
            e.values.add(requireValue());
        } else if (!neg) {
            e.type = Query.Expr.Type.CMP;
            e.op = compOp();
            e.values.add(requireValue());
        } else {
            throw error();
        }
        return e;
    }

    private String compOp() throws SyntaxError {
        for (String op : new String[] {"<=", ">=", "<>", "!=", "=", "<", ">"}) {
            if (sym(op)) return op;
        }
        throw error();
    }
}
