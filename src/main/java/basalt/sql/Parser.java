package basalt.sql;

import basalt.SqlException;
import basalt.sql.Ast.*;
import basalt.sql.Lexer.Kind;
import basalt.sql.Lexer.Token;
import basalt.types.Type;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class Parser {
    public static final Object DEFAULT = new Object() {
        @Override
        public String toString() {
            return "DEFAULT";
        }
    };

    private static final Set<String> RESERVED = Set.of(
        "select", "from", "where", "group", "order", "having", "limit", "offset", "union", "intersect", "except", "join", "on",
        "and", "or", "not", "as", "inner", "left", "right", "full", "cross", "natural", "using", "into", "values", "set",
        "returning", "case", "when", "then", "else", "end", "is", "null", "true", "false", "in", "between", "like", "ilike",
        "distinct", "all", "fetch", "window", "for", "outer", "default", "with", "asc", "desc", "nulls", "do", "isnull", "notnull");

    private static final Set<String> COMPARE = Set.of("=", "<", ">", "<=", ">=", "<>", "!=");

    private final String sql;
    private final List<Token> toks;
    private int i;

    private Parser(String sql) {
        this.sql = sql;
        this.toks = Lexer.lex(sql);
    }

    public static List<Stmt> parse(String sql) {
        Parser p = new Parser(sql);

        return p.statements();
    }

    public static Node parseExpr(String sql) {
        Parser p = new Parser(sql);
        Node n = p.expr();
        if(p.peek().kind() != Kind.EOF) {
            throw p.error();
        }

        return n;
    }

    private List<Stmt> statements() {
        List<Stmt> out = new ArrayList<>();
        while(true) {
            while(acceptOp(";")) {
                continue;
            }

            if(peek().kind() == Kind.EOF) {
                return out;
            }

            out.add(statement());
            if(!acceptOp(";") && peek().kind() != Kind.EOF) {
                throw error();
            }
        }
    }

    private Token peek() {
        return toks.get(i);
    }

    private Token peek(int ahead) {
        return toks.get(Math.min(i + ahead, toks.size() - 1));
    }

    private Token advance() {
        Token t = toks.get(i);
        if(t.kind() != Kind.EOF) {
            i++;
        }

        return t;
    }

    private boolean accept(String kw) {
        if(peek().is(kw)) {
            i++;
            return true;
        }

        return false;
    }

    private boolean acceptOp(String op) {
        if(peek().op(op)) {
            i++;
            return true;
        }

        return false;
    }

    private void expect(String kw) {
        if(!accept(kw)) {
            throw error();
        }
    }

    private void expectOp(String op) {
        if(!acceptOp(op)) {
            throw error();
        }
    }

    private SqlException error() {
        Token t = peek();
        if(t.kind() == Kind.EOF) {
            return SqlException.syntax("syntax error at end of input");
        }

        String text = t.kind() == Kind.STRING ? "'" + t.text() + "'" : t.text();

        return SqlException.syntax("syntax error at or near \"" + text + "\"");
    }

    private String ident() {
        Token t = peek();
        if(t.kind() != Kind.IDENT) {
            throw error();
        }

        i++;

        return t.text();
    }

    private boolean isIdent() {
        Token t = peek();

        return t.kind() == Kind.IDENT && (t.quoted() || !RESERVED.contains(t.text()));
    }

    private String qualifiedName() {
        String name = ident();
        while(acceptOp(".")) {
            name = ident();
        }

        return name;
    }

    private List<String> identList() {
        expectOp("(");
        List<String> out = new ArrayList<>();
        do {
            out.add(ident());
            skipOrdering();
        } while(acceptOp(","));
        expectOp(")");

        return out;
    }

    private void skipOrdering() {
        if(accept("asc") || accept("desc")) {
            skipNulls();
            return;
        }

        skipNulls();
    }

    private void skipNulls() {
        if(accept("nulls") && !accept("first")) {
            expect("last");
        }
    }

    private String restAsText() {
        StringBuilder sb = new StringBuilder();
        while(peek().kind() != Kind.EOF && !peek().op(";")) {
            sb.append(advance().text());
        }

        return sb.toString();
    }

    private Stmt statement() {
        Token t = peek();
        if(t.op("(") || t.is("select") || t.is("values") || t.is("with")) {
            return query();
        }

        if(t.kind() != Kind.IDENT) {
            throw error();
        }

        return switch(t.text()) {
            case "insert" -> insert();
            case "update" -> update();
            case "delete" -> delete();
            case "create" -> create();
            case "drop" -> drop();
            case "alter" -> alter();
            case "truncate" -> truncate();
            case "begin", "start" -> begin();
            case "commit", "end" -> commit();
            case "rollback", "abort" -> rollback();
            case "set" -> set();
            case "reset" -> reset();
            case "show" -> show();
            case "explain" -> explain();
            case "copy" -> copy();
            case "vacuum" -> vacuum();
            case "analyze", "checkpoint", "discard", "deallocate", "listen", "unlisten", "notify", "lock" -> noop();
            default -> throw error();
        };
    }

    private Stmt noop() {
        String tag = advance().text().toUpperCase(java.util.Locale.ROOT);
        if(tag.equals("DISCARD")) {
            tag = "DISCARD ALL";
        }

        if(tag.equals("DEALLOCATE")) {
            tag = "DEALLOCATE";
        }

        restAsText();

        return new Noop(tag);
    }

    private Query with() {
        if(accept("recursive")) {
            throw SqlException.unsupported("WITH RECURSIVE");
        }

        List<Cte> ctes = new ArrayList<>();
        do {
            String name = ident();
            List<String> cols = peek().op("(") ? identList() : null;
            expect("as");
            if(accept("not")) {
                expect("materialized");
            }

            accept("materialized");
            expectOp("(");
            ctes.add(new Cte(name, cols, query()));
            expectOp(")");
        } while(acceptOp(","));

        return new With(ctes, query());
    }

    public Query query() {
        if(accept("with")) {
            return with();
        }

        Query q = setOps();
        List<OrderItem> order = List.of();
        if(accept("order")) {
            expect("by");
            order = orderList();
        }

        Node limit = null;
        Node offset = null;
        for(int n = 0; n < 2; n++) {
            if(accept("limit")) {
                limit = accept("all") ? null : expr();
            }

            if(accept("offset")) {
                offset = expr();
                acceptRows();
            }

            if(accept("fetch")) {
                limit = fetchFirst();
            }
        }

        return attachTail(q, order, limit, offset);
    }

    private void acceptRows() {
        if(!accept("rows")) {
            accept("row");
        }
    }

    private Node fetchFirst() {
        if(!accept("first")) {
            expect("next");
        }

        Node n = new Literal(1L, Type.INT8);
        if(!peek().is("row") && !peek().is("rows")) {
            n = expr();
        }

        acceptRows();
        expect("only");

        return n;
    }

    private Query attachTail(Query q, List<OrderItem> order, Node limit, Node offset) {
        if(order.isEmpty() && limit == null && offset == null) {
            return q;
        }

        if(q instanceof Select s && s.orderBy().isEmpty() && s.limit() == null && s.offset() == null) {
            return new Select(s.distinct(), s.items(), s.from(), s.where(), s.groupBy(), s.having(), order, limit, offset);
        }

        if(q instanceof SetOp s && s.orderBy().isEmpty() && s.limit() == null && s.offset() == null) {
            return new SetOp(s.op(), s.all(), s.left(), s.right(), order, limit, offset);
        }

        Select wrap = new Select(false, List.of(new SelectItem(new Star(null), null)), List.of(new SubqueryRef(q, "_sub")),
            null, List.of(), null, order, limit, offset);

        return wrap;
    }

    private Query setOps() {
        Query left = queryPrimary();
        while(peek().is("union") || peek().is("intersect") || peek().is("except")) {
            String op = advance().text();
            boolean all = accept("all");
            if(!all) {
                accept("distinct");
            }

            left = new SetOp(op, all, left, queryPrimary(), List.of(), null, null);
        }

        return left;
    }

    private Query queryPrimary() {
        if(acceptOp("(")) {
            Query q = query();
            expectOp(")");

            return q;
        }

        if(accept("values")) {
            ValuesRef v = valuesBody(null);

            return new Select(false, List.of(new SelectItem(new Star(null), null)), List.of(v), null, List.of(), null, List.of(), null, null);
        }

        return selectCore();
    }

    private ValuesRef valuesBody(String alias) {
        List<List<Node>> rows = new ArrayList<>();
        do {
            rows.add(exprTuple());
        } while(acceptOp(","));

        return new ValuesRef(rows, alias, null);
    }

    private List<Node> exprTuple() {
        expectOp("(");
        List<Node> row = new ArrayList<>();
        do {
            row.add(accept("default") ? new Literal(DEFAULT, Type.UNKNOWN) : expr());
        } while(acceptOp(","));
        expectOp(")");

        return row;
    }

    private Select selectCore() {
        expect("select");
        boolean distinct = accept("distinct");
        if(distinct && accept("on")) {
            throw SqlException.unsupported("DISTINCT ON");
        }

        if(!distinct) {
            accept("all");
        }

        List<SelectItem> items = selectItems();
        List<FromItem> from = List.of();
        if(accept("from")) {
            from = fromList();
        }

        Node where = accept("where") ? expr() : null;
        List<Node> group = List.of();
        if(accept("group")) {
            expect("by");
            group = exprList();
        }

        Node having = accept("having") ? expr() : null;

        return new Select(distinct, items, from, where, group, having, List.of(), null, null);
    }

    private List<SelectItem> selectItems() {
        List<SelectItem> items = new ArrayList<>();
        if(peek().is("from") || peek().kind() == Kind.EOF || peek().op(";")) {
            return items;
        }

        do {
            items.add(selectItem());
        } while(acceptOp(","));

        return items;
    }

    private SelectItem selectItem() {
        if(acceptOp("*")) {
            return new SelectItem(new Star(null), null);
        }

        Node e = expr();
        if(accept("as")) {
            return new SelectItem(e, ident());
        }

        if(isIdent()) {
            return new SelectItem(e, ident());
        }

        return new SelectItem(e, null);
    }

    private List<Node> exprList() {
        List<Node> out = new ArrayList<>();
        do {
            out.add(expr());
        } while(acceptOp(","));

        return out;
    }

    private Boolean nullsOrder() {
        if(!accept("nulls")) {
            return null;
        }

        if(accept("first")) {
            return true;
        }

        expect("last");

        return false;
    }

    private List<OrderItem> orderList() {
        List<OrderItem> out = new ArrayList<>();
        do {
            Node e = expr();
            boolean desc = accept("desc");
            if(!desc) {
                accept("asc");
            }

            out.add(new OrderItem(e, desc, nullsOrder()));
        } while(acceptOp(","));

        return out;
    }

    private List<FromItem> fromList() {
        List<FromItem> out = new ArrayList<>();
        do {
            out.add(fromItem());
        } while(acceptOp(","));

        return out;
    }

    private FromItem fromItem() {
        FromItem left = fromPrimary();
        while(true) {
            boolean natural = accept("natural");
            JoinType type = joinType();
            if(type == null) {
                return left;
            }

            FromItem right = fromPrimary();
            if(natural) {
                left = new Join(left, right, type, null, List.of("*"));
                continue;
            }

            if(type == JoinType.CROSS) {
                left = new Join(left, right, type, null, null);
                continue;
            }

            if(accept("using")) {
                left = new Join(left, right, type, null, identList());
                continue;
            }

            expect("on");
            left = new Join(left, right, type, expr(), null);
        }
    }

    private JoinType joinType() {
        if(accept("cross")) {
            expect("join");
            return JoinType.CROSS;
        }

        if(accept("join")) {
            return JoinType.INNER;
        }

        if(accept("inner")) {
            expect("join");
            return JoinType.INNER;
        }

        return outerJoin();
    }

    private JoinType outerJoin() {
        JoinType t = null;
        if(accept("left")) {
            t = JoinType.LEFT;
        }

        if(t == null && accept("right")) {
            t = JoinType.RIGHT;
        }

        if(t == null && accept("full")) {
            t = JoinType.FULL;
        }

        if(t == null) {
            return null;
        }

        accept("outer");
        expect("join");

        return t;
    }

    private FromItem fromPrimary() {
        if(acceptOp("(")) {
            return parenFrom();
        }

        accept("only");
        String schema = null;
        String name = ident();
        if(acceptOp(".")) {
            schema = name;
            name = ident();
        }

        if(acceptOp("(")) {
            return funcRef(name);
        }

        return new TableRef(schema, name, alias());
    }

    private FromItem funcRef(String name) {
        List<Node> args = peek().op(")") ? List.of() : exprList();
        expectOp(")");
        String alias = alias();
        List<String> cols = alias != null && peek().op("(") ? identList() : null;

        return new FuncRef(name, args, alias, cols);
    }

    private FromItem parenFrom() {
        if(accept("values")) {
            ValuesRef v = valuesBody(null);
            expectOp(")");
            String alias = alias();
            List<String> cols = peek().op("(") ? identList() : null;

            return new ValuesRef(v.rows(), alias, cols);
        }

        if(peek().is("select") || peek().is("with") || peek().op("(")) {
            Query q = query();
            expectOp(")");
            String alias = alias();
            if(alias == null) {
                alias = "_sub";
            }

            return new SubqueryRef(q, alias);
        }

        FromItem f = fromItem();
        expectOp(")");

        return f;
    }

    private String alias() {
        if(accept("as")) {
            return ident();
        }

        if(isIdent()) {
            return ident();
        }

        return null;
    }

    public Node expr() {
        return or();
    }

    private Node or() {
        Node l = and();
        while(accept("or")) {
            l = new Binary("or", l, and());
        }

        return l;
    }

    private Node and() {
        Node l = not();
        while(accept("and")) {
            l = new Binary("and", l, not());
        }

        return l;
    }

    private Node not() {
        if(accept("not")) {
            return new Unary("not", not());
        }

        return is();
    }

    private Node is() {
        Node l = compare();
        while(true) {
            if(accept("isnull")) {
                l = new IsNull(l, false);
                continue;
            }

            if(accept("notnull")) {
                l = new IsNull(l, true);
                continue;
            }

            if(!accept("is")) {
                return l;
            }

            l = isTail(l);
        }
    }

    private Node isTail(Node l) {
        boolean not = accept("not");
        if(accept("null")) {
            return new IsNull(l, not);
        }

        if(accept("true")) {
            return new IsBool(l, true, not);
        }

        if(accept("false")) {
            return new IsBool(l, false, not);
        }

        if(accept("unknown")) {
            return new IsNull(l, not);
        }

        expect("distinct");
        expect("from");

        return new Binary(not ? "isnotdistinct" : "isdistinct", l, compare());
    }

    private Node compare() {
        Node l = predicate();
        Token t = peek();
        if(t.kind() == Kind.OP && COMPARE.contains(t.text())) {
            advance();
            String op = t.text().equals("!=") ? "<>" : t.text();

            return new Binary(op, l, predicate());
        }

        return l;
    }

    private Node predicate() {
        Node l = otherOp();
        while(true) {
            int save = i;
            boolean not = accept("not");
            Node r = predicateTail(l, not);
            if(r == null) {
                i = save;
                return l;
            }

            l = r;
        }
    }

    private Node predicateTail(Node l, boolean not) {
        if(accept("between")) {
            boolean symmetric = accept("symmetric");
            Node lo = otherOp();
            expect("and");

            return new Between(l, lo, otherOp(), not, symmetric);
        }

        if(accept("in")) {
            return inTail(l, not);
        }

        if(accept("like")) {
            return likeTail(l, not ? "notlike" : "like");
        }

        if(accept("ilike")) {
            return likeTail(l, not ? "notilike" : "ilike");
        }

        return null;
    }

    private Node likeTail(Node l, String op) {
        Node pattern = otherOp();
        if(accept("escape")) {
            throw SqlException.unsupported("LIKE ... ESCAPE");
        }

        return new Binary(op, l, pattern);
    }

    private Node inTail(Node l, boolean not) {
        expectOp("(");
        if(peek().is("select") || peek().is("values") || peek().is("with")) {
            Query q = query();
            expectOp(")");

            return new InSubquery(l, q, not);
        }

        List<Node> items = exprList();
        expectOp(")");

        return new InList(l, items, not);
    }

    private Node otherOp() {
        Node l = additive();
        while(peek().kind() == Kind.OP && isOtherOp(peek().text())) {
            String op = advance().text();
            l = new Binary(op, l, additive());
        }

        return l;
    }

    private static boolean isOtherOp(String op) {
        return switch(op) {
            case "||", "~~", "!~~", "~~*", "!~~*", "~", "~*", "!~", "!~*", "&", "|", "#", "<<", ">>" -> true;
            default -> false;
        };
    }

    private Node additive() {
        Node l = multiplicative();
        while(peek().op("+") || peek().op("-")) {
            String op = advance().text();
            l = new Binary(op, l, multiplicative());
        }

        return l;
    }

    private Node multiplicative() {
        Node l = power();
        while(peek().op("*") || peek().op("/") || peek().op("%")) {
            String op = advance().text();
            l = new Binary(op, l, power());
        }

        return l;
    }

    private Node power() {
        Node l = unary();
        while(acceptOp("^")) {
            l = new Binary("^", l, unary());
        }

        return l;
    }

    private Node unary() {
        if(acceptOp("-")) {
            return negate(unary());
        }

        if(acceptOp("+")) {
            return unary();
        }

        if(acceptOp("~")) {
            return new Unary("~", unary());
        }

        return postfix();
    }

    private static Node negate(Node n) {
        if(n instanceof Literal lit && lit.value() instanceof Long v && v != Long.MIN_VALUE) {
            return intLiteral(-v);
        }

        if(n instanceof Literal lit && lit.value() instanceof BigDecimal d) {
            return numericLiteral(d.negate());
        }

        return new Unary("-", n);
    }

    private static Node numericLiteral(BigDecimal d) {
        if(d.scale() <= 0 && d.precision() - d.scale() <= 18) {
            return intLiteral(d.longValueExact());
        }

        return new Literal(d, Type.NUMERIC);
    }

    private Node postfix() {
        Node n = primary();
        while(true) {
            if(acceptOp("::")) {
                n = new Cast(n, typeName());
                continue;
            }

            if(peek().op("[")) {
                throw SqlException.unsupported("arrays");
            }

            return n;
        }
    }

    private Node primary() {
        Token t = peek();
        switch(t.kind()) {
            case NUMBER:
                advance();
                return number(t.text());
            case STRING:
                advance();
                return new Literal(t.text(), Type.UNKNOWN);
            case PARAM:
                advance();
                return new Param(Integer.parseInt(t.text()));
            case OP:
                return parenExpr();
            case IDENT:
                return identExpr();
            default:
                throw error();
        }
    }

    private Node parenExpr() {
        if(!acceptOp("(")) {
            throw error();
        }

        if(peek().is("select") || peek().is("values") || peek().is("with")) {
            Query q = query();
            expectOp(")");

            return new ScalarSubquery(q);
        }

        Node e = expr();
        if(peek().op(",")) {
            throw SqlException.unsupported("row constructors");
        }

        expectOp(")");

        return e;
    }

    private static Node number(String text) {
        if(text.indexOf('.') >= 0 || text.indexOf('e') >= 0 || text.indexOf('E') >= 0) {
            return new Literal(new BigDecimal(text), Type.NUMERIC);
        }

        if(text.length() > 18) {
            BigDecimal d = new BigDecimal(text);
            if(d.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) <= 0) {
                return intLiteral(d.longValueExact());
            }

            return new Literal(d, Type.NUMERIC);
        }

        return intLiteral(Long.parseLong(text));
    }

    private static Literal intLiteral(long v) {
        boolean small = v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE;

        return new Literal(v, small ? Type.INT4 : Type.INT8);
    }

    private Node identExpr() {
        Token t = peek();
        if(!t.quoted()) {
            Node special = keywordExpr(t.text());
            if(special != null) {
                return special;
            }
        }

        String name = ident();
        if(peek().op("(")) {
            return call(name);
        }

        if(!acceptOp(".")) {
            return new ColumnRef(null, name);
        }

        if(acceptOp("*")) {
            return new Star(name);
        }

        String second = ident();
        if(peek().op("(")) {
            return call(second);
        }

        if(acceptOp(".")) {
            return new ColumnRef(second, ident());
        }

        return new ColumnRef(name, second);
    }

    private Node keywordExpr(String w) {
        switch(w) {
            case "null":
                advance();
                return new Literal(null, Type.UNKNOWN);
            case "true", "false":
                advance();
                return new Literal(w.equals("true"), Type.BOOL);
            case "case":
                advance();
                return caseExpr();
            case "cast":
                advance();
                return castExpr();
            case "exists":
                advance();
                return existsExpr();
            case "current_timestamp", "localtimestamp", "current_date", "current_user", "session_user", "user", "current_schema", "current_catalog":
                return niladic(w);
            case "extract", "substring", "position", "trim", "overlay":
                return peek(1).op("(") ? specialCall(w) : null;
            default:
                return typedLiteral(w);
        }
    }

    private Node niladic(String w) {
        advance();
        if(acceptOp("(")) {
            if(!acceptOp(")")) {
                expr();
                expectOp(")");
            }
        }

        String fn = switch(w) {
            case "current_timestamp" -> "now";
            case "localtimestamp" -> "localtimestamp";
            case "session_user", "user" -> "current_user";
            default -> w;
        };

        return new FuncCall(fn, List.of(), false, false);
    }

    private Node typedLiteral(String w) {
        if(peek(1).kind() != Kind.STRING) {
            return null;
        }

        Type type = switch(w) {
            case "date" -> Type.DATE;
            case "timestamp" -> Type.TIMESTAMP;
            case "timestamptz" -> Type.TIMESTAMPTZ;
            case "uuid" -> Type.UUID;
            case "bool", "boolean" -> Type.BOOL;
            case "int", "integer", "int4" -> Type.INT4;
            case "bigint", "int8" -> Type.INT8;
            case "numeric", "decimal" -> Type.NUMERIC;
            case "text" -> Type.TEXT;
            case "bytea" -> Type.BYTEA;
            case "float8", "float4", "real" -> w.equals("float8") ? Type.FLOAT8 : Type.FLOAT4;
            default -> null;
        };
        if(type == null) {
            return null;
        }

        advance();
        String text = advance().text();

        return new Cast(new Literal(text, Type.UNKNOWN), new TypeName(type, -1, false));
    }

    private Node caseExpr() {
        Node operand = peek().is("when") ? null : expr();
        List<When> whens = new ArrayList<>();
        while(accept("when")) {
            Node cond = expr();
            expect("then");
            whens.add(new When(cond, expr()));
        }

        if(whens.isEmpty()) {
            throw error();
        }

        Node otherwise = accept("else") ? expr() : null;
        expect("end");

        return new Case(operand, whens, otherwise);
    }

    private Node castExpr() {
        expectOp("(");
        Node e = expr();
        expect("as");
        TypeName t = typeName();
        expectOp(")");

        return new Cast(e, t);
    }

    private Node existsExpr() {
        expectOp("(");
        Query q = query();
        expectOp(")");

        return new Exists(q, false);
    }

    private Node specialCall(String w) {
        advance();
        expectOp("(");
        Node out = switch(w) {
            case "extract" -> extractArgs();
            case "substring" -> substringArgs();
            case "position" -> positionArgs();
            case "trim" -> trimArgs();
            default -> throw SqlException.unsupported(w.toUpperCase(java.util.Locale.ROOT));
        };
        expectOp(")");

        return out;
    }

    private Node extractArgs() {
        Token f = advance();
        expect("from");

        return new FuncCall("extract", List.of(new Literal(f.text().toLowerCase(java.util.Locale.ROOT), Type.UNKNOWN), expr()), false, false);
    }

    private Node substringArgs() {
        Node s = expr();
        if(acceptOp(",")) {
            List<Node> args = new ArrayList<>(List.of(s));
            args.addAll(exprList());

            return new FuncCall("substring", args, false, false);
        }

        List<Node> args = new ArrayList<>(List.of(s));
        args.add(accept("from") ? expr() : new Literal(1L, Type.INT4));
        if(accept("for")) {
            args.add(expr());
        }

        return new FuncCall("substring", args, false, false);
    }

    private Node positionArgs() {
        Node needle = otherOp();
        expect("in");

        return new FuncCall("position", List.of(expr(), needle), false, false);
    }

    private Node trimArgs() {
        String fn = "btrim";
        if(accept("leading")) {
            fn = "ltrim";
        }

        if(fn.equals("btrim") && accept("trailing")) {
            fn = "rtrim";
        }

        accept("both");
        if(accept("from")) {
            return new FuncCall(fn, List.of(expr()), false, false);
        }

        Node first = expr();
        if(accept("from")) {
            return new FuncCall(fn, List.of(expr(), first), false, false);
        }

        if(acceptOp(",")) {
            return new FuncCall(fn, List.of(first, expr()), false, false);
        }

        return new FuncCall(fn, List.of(first), false, false);
    }

    private Node call(String name) {
        expectOp("(");
        if(acceptOp("*")) {
            expectOp(")");
            return aggTail(name, List.of(), true, false, List.of());
        }

        if(acceptOp(")")) {
            return new FuncCall(name, List.of(), false, false);
        }

        boolean distinct = accept("distinct");
        if(!distinct) {
            accept("all");
        }

        List<Node> args = exprList();
        List<OrderItem> order = List.of();
        if(accept("order")) {
            expect("by");
            order = orderList();
        }

        expectOp(")");

        return aggTail(name, args, false, distinct, order);
    }

    private Node aggTail(String name, List<Node> args, boolean star, boolean distinct, List<OrderItem> order) {
        if(peek().is("over")) {
            throw SqlException.unsupported("window functions");
        }

        Node filter = null;
        if(accept("filter")) {
            expectOp("(");
            expect("where");
            filter = expr();
            expectOp(")");
        }

        return new FuncCall(name, args, star, distinct, order, filter);
    }

    public TypeName typeName() {
        String name = ident();
        if(acceptOp(".")) {
            name = ident();
        }

        TypeName t = switch(name) {
            case "double" -> {
                accept("precision");
                yield new TypeName(Type.FLOAT8, -1, false);
            }
            case "character", "char", "nchar" -> charType();
            case "varchar" -> new TypeName(Type.VARCHAR, lengthMod(), false);
            case "timestamp" -> timestampType();
            case "numeric", "decimal" -> new TypeName(Type.NUMERIC, numericMod(), false);
            case "float" -> floatType();
            case "time", "timetz", "interval", "json", "jsonb", "inet", "money", "xml" -> throw SqlException.unsupported("type " + name);
            default -> new TypeName(Type.byName(name), -1, name.endsWith("serial") || name.startsWith("serial"));
        };
        if(peek().op("[")) {
            throw SqlException.unsupported("arrays");
        }

        return t;
    }

    private TypeName charType() {
        if(accept("varying")) {
            return new TypeName(Type.VARCHAR, lengthMod(), false);
        }

        int mod = lengthMod();

        return new TypeName(Type.BPCHAR, mod < 0 ? 5 : mod, false);
    }

    private int lengthMod() {
        if(!acceptOp("(")) {
            return -1;
        }

        int n = Integer.parseInt(advance().text());
        expectOp(")");

        return n + 4;
    }

    private int numericMod() {
        if(!acceptOp("(")) {
            return -1;
        }

        int p = Integer.parseInt(advance().text());
        int s = 0;
        if(acceptOp(",")) {
            s = Integer.parseInt(advance().text());
        }

        expectOp(")");

        return ((p << 16) | s) + 4;
    }

    private TypeName floatType() {
        if(!acceptOp("(")) {
            return new TypeName(Type.FLOAT8, -1, false);
        }

        int p = Integer.parseInt(advance().text());
        expectOp(")");

        return new TypeName(p <= 24 ? Type.FLOAT4 : Type.FLOAT8, -1, false);
    }

    private TypeName timestampType() {
        if(acceptOp("(")) {
            advance();
            expectOp(")");
        }

        if(accept("with")) {
            expect("time");
            expect("zone");

            return new TypeName(Type.TIMESTAMPTZ, -1, false);
        }

        if(accept("without")) {
            expect("time");
            expect("zone");
        }

        return new TypeName(Type.TIMESTAMP, -1, false);
    }

    private Stmt insert() {
        expect("insert");
        expect("into");
        String table = qualifiedName();
        if(accept("as")) {
            ident();
        }

        List<String> cols = peek().op("(") && !peek(1).is("select") && !peek(1).is("values") ? identList() : null;
        List<List<Node>> values = null;
        Query q = null;
        if(accept("default")) {
            expect("values");
            values = List.of(List.of());
        }

        if(values == null && accept("values")) {
            values = valuesBody(null).rows();
        }

        if(values == null) {
            q = query();
        }

        OnConflict oc = onConflict();
        List<SelectItem> ret = returning();

        return new Insert(table, cols, values, q, ret, oc);
    }

    private OnConflict onConflict() {
        if(!accept("on")) {
            return null;
        }

        expect("conflict");
        List<String> cols = peek().op("(") ? identList() : List.of();
        if(accept("on")) {
            throw SqlException.unsupported("ON CONFLICT ON CONSTRAINT");
        }

        expect("do");
        if(accept("nothing")) {
            return new OnConflict(cols, null, null);
        }

        expect("update");
        expect("set");
        List<Assign> sets = assignments();
        Node where = accept("where") ? expr() : null;

        return new OnConflict(cols, sets, where);
    }

    private List<SelectItem> returning() {
        if(!accept("returning")) {
            return null;
        }

        return selectItems();
    }

    private List<Assign> assignments() {
        List<Assign> out = new ArrayList<>();
        do {
            String col = ident();
            if(acceptOp(".")) {
                col = ident();
            }

            expectOp("=");
            out.add(new Assign(col, accept("default") ? new Literal(DEFAULT, Type.UNKNOWN) : expr()));
        } while(acceptOp(","));

        return out;
    }

    private Stmt update() {
        expect("update");
        accept("only");
        String table = qualifiedName();
        String alias = peek().is("set") ? null : alias();
        expect("set");
        List<Assign> sets = assignments();
        if(accept("from")) {
            throw SqlException.unsupported("UPDATE ... FROM");
        }

        Node where = accept("where") ? expr() : null;

        return new Update(table, alias, sets, where, returning());
    }

    private Stmt delete() {
        expect("delete");
        expect("from");
        accept("only");
        String table = qualifiedName();
        String alias = peek().is("where") || peek().is("returning") ? null : alias();
        if(accept("using")) {
            throw SqlException.unsupported("DELETE ... USING");
        }

        Node where = accept("where") ? expr() : null;

        return new Delete(table, alias, where, returning());
    }

    private Stmt create() {
        expect("create");
        if(accept("or")) {
            throw SqlException.unsupported("CREATE OR REPLACE");
        }

        boolean unique = accept("unique");
        if(accept("index")) {
            return createIndex(unique);
        }

        if(!accept("temp") && !accept("temporary")) {
            accept("unlogged");
        }

        if(accept("table")) {
            return createTable();
        }

        throw SqlException.unsupported("CREATE " + peek().text().toUpperCase(java.util.Locale.ROOT));
    }

    private boolean ifNotExists() {
        if(accept("if")) {
            expect("not");
            expect("exists");

            return true;
        }

        return false;
    }

    private boolean ifExists() {
        if(accept("if")) {
            expect("exists");
            return true;
        }

        return false;
    }

    private Stmt createIndex(boolean unique) {
        accept("concurrently");
        boolean ine = ifNotExists();
        String name = peek().is("on") ? null : qualifiedName();
        expect("on");
        accept("only");
        String table = qualifiedName();
        if(accept("using")) {
            String method = ident();
            if(!method.equals("btree")) {
                throw SqlException.unsupported("index method " + method);
            }
        }

        List<String> cols = identList();
        restAsText();

        return new CreateIndex(name, table, cols, unique, ine);
    }

    private Stmt createTable() {
        boolean ine = ifNotExists();
        String name = qualifiedName();
        expectOp("(");
        List<ColumnDef> cols = new ArrayList<>();
        List<TableConstraint> cons = new ArrayList<>();
        do {
            TableConstraint c = tableConstraint();
            if(c != null) {
                cons.add(c);
                continue;
            }

            if(!skippedConstraint()) {
                cols.add(columnDef());
            }
        } while(acceptOp(","));
        expectOp(")");
        if(accept("with")) {
            skipParens();
        }

        return new CreateTable(name, ine, cols, cons);
    }

    private boolean skippedConstraint() {
        int save = i;
        if(accept("constraint")) {
            ident();
        }

        if(accept("foreign") || accept("check") || accept("exclude")) {
            skipUntilComma();
            return true;
        }

        i = save;

        return false;
    }

    private void skipUntilComma() {
        int depth = 0;
        while(peek().kind() != Kind.EOF) {
            Token t = peek();
            if(depth == 0 && (t.op(",") || t.op(")"))) {
                return;
            }

            depth += t.op("(") ? 1 : t.op(")") ? -1 : 0;
            advance();
        }
    }

    private void skipParens() {
        expectOp("(");
        int depth = 1;
        while(depth > 0 && peek().kind() != Kind.EOF) {
            Token t = advance();
            depth += t.op("(") ? 1 : t.op(")") ? -1 : 0;
        }
    }

    private TableConstraint tableConstraint() {
        int save = i;
        String name = accept("constraint") ? ident() : null;
        if(accept("primary")) {
            expect("key");
            return new TableConstraint(name, true, identList());
        }

        if(accept("unique")) {
            return new TableConstraint(name, false, identList());
        }

        i = save;

        return null;
    }

    private ColumnDef columnDef() {
        String name = ident();
        TypeName type = typeName();
        boolean notNull = false;
        boolean pk = false;
        boolean unique = false;
        boolean identity = type.serial();
        Node def = null;
        String defSql = null;
        while(true) {
            if(accept("constraint")) {
                ident();
            }

            if(accept("not")) {
                expect("null");
                notNull = true;
                continue;
            }

            if(accept("null")) {
                continue;
            }

            if(accept("primary")) {
                expect("key");
                pk = true;
                continue;
            }

            if(accept("unique")) {
                unique = true;
                continue;
            }

            if(accept("default")) {
                int from = peek().pos();
                def = otherOp();
                defSql = sql.substring(from, peek().pos()).trim();
                continue;
            }

            if(accept("generated")) {
                identity = generatedIdentity();
                continue;
            }

            if(skipColumnExtra()) {
                continue;
            }

            break;
        }

        return new ColumnDef(name, type, notNull || pk || identity, pk, unique, def, defSql, identity);
    }

    private boolean generatedIdentity() {
        if(!accept("always")) {
            expect("by");
            expect("default");
        }

        expect("as");
        if(!accept("identity")) {
            throw SqlException.unsupported("generated columns");
        }

        if(peek().op("(")) {
            skipParens();
        }

        return true;
    }

    private boolean skipColumnExtra() {
        if(accept("references")) {
            qualifiedName();
            if(peek().op("(")) {
                skipParens();
            }

            skipReferentialActions();
            return true;
        }

        if(accept("check")) {
            skipParens();
            return true;
        }

        if(accept("collate")) {
            qualifiedName();
            return true;
        }

        return false;
    }

    private void skipReferentialActions() {
        while(accept("on")) {
            advance();
            if(accept("set")) {
                advance();
                continue;
            }

            if(accept("no")) {
                expect("action");
                continue;
            }

            advance();
        }
    }

    private Stmt drop() {
        expect("drop");
        if(accept("table")) {
            boolean ie = ifExists();
            List<String> names = nameList();
            dropBehavior();

            return new DropTable(names, ie);
        }

        if(accept("index")) {
            accept("concurrently");
            boolean ie = ifExists();
            List<String> names = nameList();
            dropBehavior();

            return new DropIndex(names, ie);
        }

        throw SqlException.unsupported("DROP " + peek().text().toUpperCase(java.util.Locale.ROOT));
    }

    private void dropBehavior() {
        if(!accept("cascade")) {
            accept("restrict");
        }
    }

    private List<String> nameList() {
        List<String> out = new ArrayList<>();
        do {
            out.add(qualifiedName());
        } while(acceptOp(","));

        return out;
    }

    private Stmt alter() {
        expect("alter");
        expect("table");
        boolean ie = ifExists();
        accept("only");
        String table = qualifiedName();
        List<AlterAction> actions = new ArrayList<>();
        do {
            AlterAction a = alterAction();
            if(a != null) {
                actions.add(a);
            }
        } while(acceptOp(","));

        return new AlterTable(table, ie, actions);
    }

    private AlterAction alterAction() {
        if(accept("add")) {
            return addAction();
        }

        if(accept("drop")) {
            accept("column");
            boolean ie = ifExists();
            String name = ident();
            dropBehavior();

            return new DropColumn(name, ie);
        }

        if(accept("rename")) {
            return renameAction();
        }

        throw SqlException.unsupported("ALTER TABLE " + peek().text().toUpperCase(java.util.Locale.ROOT));
    }

    private AlterAction addAction() {
        TableConstraint c = tableConstraint();
        if(c != null) {
            return new AddConstraint(c);
        }

        if(skippedConstraint()) {
            return null;
        }

        accept("column");
        boolean ine = ifNotExists();

        return new AddColumn(columnDef(), ine);
    }

    private AlterAction renameAction() {
        if(accept("to")) {
            return new RenameTable(ident());
        }

        accept("column");
        String from = ident();
        expect("to");

        return new RenameColumn(from, ident());
    }

    private Stmt truncate() {
        expect("truncate");
        accept("table");
        accept("only");
        List<String> names = nameList();
        restAsText();

        return new Truncate(names);
    }

    private Stmt vacuum() {
        expect("vacuum");
        if(acceptOp("(")) {
            while(!acceptOp(")")) {
                advance();
            }
        }

        boolean more = true;
        while(more) {
            more = accept("full") || accept("freeze") || accept("verbose") || accept("analyze");
        }

        List<String> names = peek().kind() == Kind.IDENT ? nameList() : List.of();
        restAsText();

        return new Vacuum(names);
    }

    private Stmt begin() {
        if(accept("start")) {
            expect("transaction");
        }

        accept("begin");
        if(!accept("work")) {
            accept("transaction");
        }

        return new Begin(transactionModes());
    }

    private Stmt isolation(String var, boolean local) {
        String iso = transactionModes();
        if(iso == null) {
            return new Noop("SET");
        }

        return new SetVar(var, iso, local);
    }

    private String transactionModes() {
        String iso = null;
        while(peek().kind() == Kind.IDENT) {
            if(accept("isolation")) {
                expect("level");
                iso = isolationLevel();
                acceptOp(",");
                continue;
            }

            if(accept("read") || accept("not")) {
                advance();
                acceptOp(",");
                continue;
            }

            if(accept("deferrable")) {
                continue;
            }

            break;
        }

        return iso;
    }

    private String isolationLevel() {
        String first = ident();
        if(first.equals("serializable")) {
            return first;
        }

        String second = ident();

        return first + " " + second;
    }

    private Stmt commit() {
        advance();
        if(!accept("work")) {
            accept("transaction");
        }

        return new Commit();
    }

    private Stmt rollback() {
        advance();
        if(!accept("work")) {
            accept("transaction");
        }

        if(peek().is("to")) {
            throw SqlException.unsupported("savepoints");
        }

        return new Rollback();
    }

    private Stmt set() {
        expect("set");
        boolean local = accept("local");
        if(!local) {
            accept("session");
        }

        if(accept("characteristics")) {
            expect("as");
            expect("transaction");

            return isolation("default_transaction_isolation", local);
        }

        if(accept("transaction")) {
            return isolation("transaction_isolation", local);
        }

        if(accept("time")) {
            expect("zone");
            return new SetVar("timezone", setValue(), local);
        }

        if(accept("names")) {
            return new SetVar("client_encoding", setValue(), local);
        }

        String name = ident();
        while(acceptOp(".")) {
            name = name + "." + ident();
        }

        if(!acceptOp("=")) {
            expect("to");
        }

        return new SetVar(name, setValue(), local);
    }

    private String setValue() {
        StringBuilder sb = new StringBuilder();
        while(peek().kind() != Kind.EOF && !peek().op(";")) {
            Token t = advance();
            if(sb.length() > 0 && !t.op(",")) {
                sb.append(t.kind() == Kind.OP ? "" : " ");
            }

            sb.append(t.text());
        }

        return sb.toString().trim();
    }

    private Stmt reset() {
        expect("reset");
        String name = accept("all") ? "all" : ident();

        return new SetVar(name, null, false);
    }

    private Stmt show() {
        expect("show");
        if(accept("time")) {
            expect("zone");
            return new Show("timezone");
        }

        if(accept("transaction")) {
            expect("isolation");
            expect("level");

            return new Show("transaction_isolation");
        }

        String name = ident();
        while(acceptOp(".")) {
            name = name + "." + ident();
        }

        return new Show(name);
    }

    private Stmt explain() {
        expect("explain");
        boolean analyze = false;
        if(acceptOp("(")) {
            while(!acceptOp(")")) {
                analyze |= advance().is("analyze");
            }
        }

        if(accept("analyze")) {
            analyze = true;
        }

        accept("verbose");

        return new Explain(statement(), analyze);
    }

    private Stmt copy() {
        expect("copy");
        String table = qualifiedName();
        List<String> cols = peek().op("(") ? identList() : null;
        if(accept("to")) {
            throw SqlException.unsupported("COPY TO");
        }

        expect("from");
        if(!accept("stdin")) {
            throw SqlException.unsupported("COPY FROM a file");
        }

        return copyOptions(table, cols);
    }

    private Stmt copyOptions(String table, List<String> cols) {
        boolean csv = false;
        boolean binary = false;
        char delim = 0;
        boolean header = false;
        String nullText = null;
        accept("with");
        boolean paren = acceptOp("(");
        while(peek().kind() == Kind.IDENT) {
            String opt = ident();
            switch(opt) {
                case "csv" -> csv = true;
                case "binary" -> binary = true;
                case "format" -> {
                    String f = ident();
                    csv = f.equals("csv");
                    binary = f.equals("binary");
                }
                case "delimiter" -> delim = advance().text().charAt(0);
                case "header" -> header = !(accept("false") || accept("off"));
                case "null" -> nullText = advance().text();
                case "freeze" -> accept("on");
                default -> skipCopyOption();
            }

            acceptOp(",");
        }

        if(paren) {
            expectOp(")");
        }

        if(delim == 0) {
            delim = csv ? ',' : '\t';
        }

        if(nullText == null) {
            nullText = csv ? "" : "\\N";
        }

        return new Copy(table, cols, csv, binary, delim, header, nullText);
    }

    private void skipCopyOption() {
        if(peek().kind() == Kind.STRING || peek().is("true") || peek().is("false")) {
            advance();
        }
    }
}
