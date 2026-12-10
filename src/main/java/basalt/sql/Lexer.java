package basalt.sql;

import basalt.SqlException;

import java.util.ArrayList;
import java.util.List;

public final class Lexer {
    public enum Kind { IDENT, STRING, NUMBER, PARAM, OP, EOF }

    public record Token(Kind kind, String text, boolean quoted, int pos) {
        public boolean is(String s) {
            return kind == Kind.IDENT && !quoted && text.equals(s);
        }

        public boolean op(String s) {
            return kind == Kind.OP && text.equals(s);
        }
    }

    private static final String OP_CHARS = "+-*/<>=~!@#%^&|`?";

    private final String src;
    private int pos;
    private final List<Token> out = new ArrayList<>();

    private Lexer(String src) {
        this.src = src;
    }

    public static List<Token> lex(String sql) {
        Lexer l = new Lexer(sql);
        l.run();

        return l.out;
    }

    private void run() {
        while(true) {
            skipSpace();
            if(pos >= src.length()) {
                out.add(new Token(Kind.EOF, "", false, pos));
                return;
            }

            next();
        }
    }

    private void skipSpace() {
        while(pos < src.length()) {
            char c = src.charAt(pos);
            if(Character.isWhitespace(c)) {
                pos++;
                continue;
            }

            if(c == '-' && peek(1) == '-') {
                skipLine();
                continue;
            }

            if(c == '/' && peek(1) == '*') {
                skipBlock();
                continue;
            }

            return;
        }
    }

    private char peek(int ahead) {
        int p = pos + ahead;

        return p < src.length() ? src.charAt(p) : '\0';
    }

    private void skipLine() {
        while(pos < src.length() && src.charAt(pos) != '\n') {
            pos++;
        }
    }

    private void skipBlock() {
        int depth = 0;
        while(pos < src.length()) {
            if(src.startsWith("/*", pos)) {
                depth++;
                pos += 2;
                continue;
            }

            if(src.startsWith("*/", pos) && depth == 1) {
                pos += 2;
                return;
            }

            if(src.startsWith("*/", pos)) {
                depth--;
                pos += 2;
                continue;
            }

            pos++;
        }

        throw SqlException.syntax("unterminated /* comment");
    }

    private void next() {
        char c = src.charAt(pos);
        int start = pos;
        if((c == 'e' || c == 'E') && peek(1) == '\'') {
            pos++;
            out.add(new Token(Kind.STRING, quoted(true), false, start));

            return;
        }

        if(c == '\'') {
            out.add(new Token(Kind.STRING, quoted(false), false, start));
            return;
        }

        if(c == '"') {
            out.add(new Token(Kind.IDENT, quotedIdent(), true, start));
            return;
        }

        if(c == '$' && Character.isDigit(peek(1))) {
            pos++;
            out.add(new Token(Kind.PARAM, digits(), false, start));

            return;
        }

        if(c == '$' && (peek(1) == '$' || Character.isLetter(peek(1)))) {
            out.add(new Token(Kind.STRING, dollarQuoted(), false, start));
            return;
        }

        if(Character.isDigit(c) || (c == '.' && Character.isDigit(peek(1)))) {
            out.add(new Token(Kind.NUMBER, number(), false, start));
            return;
        }

        if(Character.isLetter(c) || c == '_') {
            out.add(new Token(Kind.IDENT, word(), false, start));
            return;
        }

        out.add(new Token(Kind.OP, operator(), false, start));
    }

    private String quoted(boolean escapes) {
        pos++;
        StringBuilder sb = new StringBuilder();
        while(pos < src.length()) {
            char c = src.charAt(pos++);
            if(c == '\'' && peek(0) == '\'') {
                sb.append('\'');
                pos++;
                continue;
            }

            if(c == '\'') {
                return continuation(sb, escapes);
            }

            if(c == '\\' && escapes) {
                sb.append(escape());
                continue;
            }

            sb.append(c);
        }

        throw SqlException.syntax("unterminated quoted string");
    }

    private String continuation(StringBuilder sb, boolean escapes) {
        int save = pos;
        boolean newline = false;
        while(pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
            newline |= src.charAt(pos) == '\n';
            pos++;
        }

        if(newline && pos < src.length() && src.charAt(pos) == '\'') {
            return sb + quoted(escapes);
        }

        pos = save;

        return sb.toString();
    }

    private char escape() {
        char c = src.charAt(pos++);

        return switch(c) {
            case 'n' -> '\n';
            case 't' -> '\t';
            case 'r' -> '\r';
            case 'b' -> '\b';
            case 'f' -> '\f';
            case '0' -> '\0';
            default -> c;
        };
    }

    private String quotedIdent() {
        pos++;
        StringBuilder sb = new StringBuilder();
        while(pos < src.length()) {
            char c = src.charAt(pos++);
            if(c == '"' && peek(0) == '"') {
                sb.append('"');
                pos++;
                continue;
            }

            if(c == '"') {
                return sb.toString();
            }

            sb.append(c);
        }

        throw SqlException.syntax("unterminated quoted identifier");
    }

    private String dollarQuoted() {
        int end = src.indexOf('$', pos + 1);
        if(end < 0) {
            throw SqlException.syntax("unterminated dollar-quoted string");
        }

        String tag = src.substring(pos, end + 1);
        int close = src.indexOf(tag, end + 1);
        if(close < 0) {
            throw SqlException.syntax("unterminated dollar-quoted string");
        }

        String body = src.substring(end + 1, close);
        pos = close + tag.length();

        return body;
    }

    private String digits() {
        int start = pos;
        while(pos < src.length() && Character.isDigit(src.charAt(pos))) {
            pos++;
        }

        return src.substring(start, pos);
    }

    private String number() {
        int start = pos;
        digits();
        if(peek(0) == '.' && peek(1) != '.') {
            pos++;
            digits();
        }

        char e = peek(0);
        boolean sign = peek(1) == '+' || peek(1) == '-';
        if((e == 'e' || e == 'E') && (Character.isDigit(peek(1)) || (sign && Character.isDigit(peek(2))))) {
            pos += sign ? 2 : 1;
            digits();
        }

        return src.substring(start, pos);
    }

    private String word() {
        int start = pos;
        while(pos < src.length()) {
            char c = src.charAt(pos);
            if(!Character.isLetterOrDigit(c) && c != '_' && c != '$') {
                break;
            }

            pos++;
        }

        return src.substring(start, pos).toLowerCase(java.util.Locale.ROOT);
    }

    private String operator() {
        char c = src.charAt(pos);
        if(c == ':' && peek(1) == ':') {
            pos += 2;
            return "::";
        }

        if(OP_CHARS.indexOf(c) < 0) {
            pos++;
            return String.valueOf(c);
        }

        int start = pos;
        while(pos < src.length() && OP_CHARS.indexOf(src.charAt(pos)) >= 0) {
            if(src.startsWith("--", pos) || src.startsWith("/*", pos)) {
                break;
            }

            pos++;
        }

        String op = src.substring(start, pos);
        if(containsSpecial(op)) {
            return op;
        }

        while(op.length() > 1 && (op.endsWith("+") || op.endsWith("-"))) {
            op = op.substring(0, op.length() - 1);
        }

        pos = start + op.length();

        return op;
    }

    private static boolean containsSpecial(String op) {
        for(char c : op.toCharArray()) {
            if("~!@#%^&|`?".indexOf(c) >= 0) {
                return true;
            }
        }

        return false;
    }
}
