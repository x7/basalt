package basalt.exec;

import basalt.SqlException;
import basalt.catalog.Catalog;
import basalt.catalog.Catalog.Column;
import basalt.catalog.Catalog.Index;
import basalt.catalog.Catalog.Table;
import basalt.sql.Ast;
import basalt.sql.Parser;
import basalt.types.Type;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

final class Binder {
    static final Set<String> AGGS = Set.of("count", "sum", "avg", "min", "max", "bool_and", "bool_or", "every", "string_agg");

    static final class Params {
        final List<Type> types = new ArrayList<>();

        Params(Type[] given) {
            if(given == null) {
                return;
            }

            for(Type t : given) {
                types.add(t == null ? Type.UNKNOWN : t);
            }
        }

        Type get(int i) {
            return i < types.size() ? types.get(i) : Type.UNKNOWN;
        }

        void set(int i, Type t) {
            while(types.size() <= i) {
                types.add(Type.UNKNOWN);
            }

            types.set(i, t);
        }

        Type[] finish() {
            Type[] out = new Type[types.size()];
            for(int i = 0; i < out.length; i++) {
                out[i] = types.get(i) == Type.UNKNOWN ? Type.TEXT : types.get(i);
            }

            return out;
        }
    }

    record Entry(String table, String name, Type type, int typmod, int index, boolean[] need, int col, boolean hidden) {
        Entry at(int off) {
            return new Entry(table, name, type, typmod, index + off, need, col, hidden);
        }

        Entry hide() {
            return new Entry(table, name, type, typmod, index, need, col, true);
        }
    }

    record Scope(List<Entry> entries, int width) {
        static final Scope EMPTY = new Scope(List.of(), 0);

        Scope shift(int off) {
            return new Scope(entries.stream().map(e -> e.at(off)).toList(), width);
        }

        Scope concat(Scope o) {
            List<Entry> all = new ArrayList<>(entries);
            all.addAll(o.shift(width).entries());

            return new Scope(all, width + o.width());
        }
    }

    static final class AggState {
        final List<Ast.Node> nodes = new ArrayList<>();
        final List<Expr> exprs = new ArrayList<>();
        final List<Aggregate.Call> calls = new ArrayList<>();
        final List<Ast.FuncCall> callNodes = new ArrayList<>();

        int groupOf(int index) {
            for(int i = 0; i < exprs.size(); i++) {
                if(exprs.get(i) instanceof Expr.Col c && c.index() == index) {
                    return i;
                }
            }

            return -1;
        }

        Expr groupCol(int g) {
            Expr e = exprs.get(g);

            return new Expr.Col(g, e.type(), e.typmod(), "?column?");
        }

        Expr callCol(int k) {
            return new Expr.Col(nodes.size() + k, calls.get(k).type(), -1, calls.get(k).fn());
        }

        List<Plan.OutCol> cols() {
            List<Plan.OutCol> out = new ArrayList<>();
            exprs.forEach(e -> out.add(new Plan.OutCol("?column?", e.type(), e.typmod())));
            calls.forEach(c -> out.add(new Plan.OutCol(c.fn(), c.type(), -1)));

            return out;
        }
    }

    record Item(Ast.Node node, Entry entry, String name) {
    }

    private record Rel(Plan plan, Scope scope, Table table, boolean[] need, List<Ast.Node> conds) {
    }

    private record Using(int leftStart, int rightStart, int end, List<String> columns) {
    }

    final Catalog catalog;
    final Params params;
    final Binder parent;
    final SystemViews system;
    Scope scope = Scope.EMPTY;
    Map<String, CteDef> ctes = Map.of();
    boolean correlated;
    private BitSet touched;
    private AggState agg;
    private boolean inAgg;
    String clause = "WHERE";

    Binder(Catalog catalog, Params params, Binder parent, SystemViews system) {
        this.catalog = catalog;
        this.params = params;
        this.parent = parent;
        this.system = system;
    }

    record CteDef(Ast.Cte cte, Map<String, CteDef> visible) {
    }

    Binder sibling(Scope s) {
        Binder b = peer();
        b.scope = s;

        return b;
    }

    private Binder peer() {
        Binder b = new Binder(catalog, params, parent, system);
        b.ctes = ctes;

        return b;
    }

    private Binder child() {
        Binder b = new Binder(catalog, params, this, system);
        b.ctes = ctes;

        return b;
    }

    private <T> T absorb(Binder b, T result) {
        if(b.correlated) {
            correlated = true;
        }

        return result;
    }

    private Entry lookup(String table, String name) {
        Entry found = null;
        for(Entry e : scope.entries()) {
            if(!matches(e, table, name)) {
                continue;
            }

            if(found != null) {
                throw new SqlException(SqlException.AMBIGUOUS_COLUMN, "column reference \"" + name + "\" is ambiguous");
            }

            found = e;
        }

        return found;
    }

    private static boolean matches(Entry e, String table, String name) {
        if(!e.name().equals(name)) {
            return false;
        }

        return table == null ? !e.hidden() : table.equals(e.table());
    }

    private void use(Entry e) {
        if(e.need() != null && e.col() < e.need().length) {
            e.need()[e.col()] = true;
        }

        if(touched != null) {
            touched.set(e.index());
        }
    }

    private Expr column(Ast.ColumnRef ref) {
        Entry e = lookup(ref.table(), ref.column());
        if(e != null) {
            use(e);
            return local(e, ref);
        }

        int depth = 1;
        for(Binder p = parent; p != null; p = p.parent) {
            Expr x = p.outerRef(ref, depth);
            if(x != null) {
                markCorrelated(p);
                return x;
            }

            depth++;
        }

        throw undefined(ref);
    }

    private SqlException undefined(Ast.ColumnRef ref) {
        if(ref.table() != null && !knowsTable(ref.table())) {
            return new SqlException(SqlException.UNDEFINED_TABLE, "missing FROM-clause entry for table \"" + ref.table() + "\"");
        }

        String name = ref.table() == null ? ref.column() : ref.table() + "." + ref.column();

        return new SqlException(SqlException.UNDEFINED_COLUMN, "column " + quoteIfSimple(name) + " does not exist");
    }

    private static String quoteIfSimple(String name) {
        return name.contains(".") ? name : "\"" + name + "\"";
    }

    private boolean knowsTable(String table) {
        for(Binder b = this; b != null; b = b.parent) {
            if(b.scope.entries().stream().anyMatch(e -> table.equals(e.table()))) {
                return true;
            }
        }

        return false;
    }

    private void markCorrelated(Binder upTo) {
        for(Binder b = this; b != upTo && b != null; b = b.parent) {
            b.correlated = true;
        }
    }

    private Expr local(Entry e, Ast.ColumnRef ref) {
        if(agg == null || inAgg) {
            return new Expr.Col(e.index(), e.type(), e.typmod(), e.name());
        }

        int g = agg.groupOf(e.index());
        if(g < 0) {
            throw grouping(ref);
        }

        return agg.groupCol(g);
    }

    private static SqlException grouping(Ast.ColumnRef ref) {
        String name = ref.table() == null ? ref.column() : ref.table() + "." + ref.column();

        return new SqlException(SqlException.GROUPING, "column \"" + name + "\" must appear in the GROUP BY clause or be used in an aggregate function");
    }

    private Expr outerRef(Ast.ColumnRef ref, int depth) {
        Entry e = lookup(ref.table(), ref.column());
        if(e == null) {
            return null;
        }

        use(e);
        if(agg == null || inAgg) {
            return new Expr.OuterCol(depth, e.index(), e.type(), e.typmod());
        }

        int g = agg.groupOf(e.index());
        if(g < 0) {
            throw grouping(ref);
        }

        Expr gc = agg.groupCol(g);

        return new Expr.OuterCol(depth, g, gc.type(), gc.typmod());
    }

    Expr bind(Ast.Node n) {
        if(agg != null && !inAgg) {
            int g = agg.nodes.indexOf(n);
            if(g >= 0) {
                return agg.groupCol(g);
            }
        }

        return switch(n) {
            case Ast.Literal l -> literal(l);
            case Ast.Param p -> new Expr.Param(p.index() - 1, params.get(p.index() - 1));
            case Ast.ColumnRef c -> column(c);
            case Ast.Star s -> throw SqlException.syntax("syntax error at or near \"*\"");
            case Ast.Unary u -> unary(u);
            case Ast.Binary b -> binary(b);
            case Ast.IsNull x -> new Expr.IsNull(bind(x.arg()), x.not());
            case Ast.IsBool x -> new Expr.IsBool(bool(bind(x.arg())), x.value(), x.not());
            case Ast.Between x -> between(x);
            case Ast.InList x -> inList(x);
            case Ast.InSubquery x -> inSubquery(x);
            case Ast.Exists x -> subquery(x.query(), Expr.SubSelect.EXISTS, null, x.not());
            case Ast.ScalarSubquery x -> subquery(x.query(), Expr.SubSelect.SCALAR, null, false);
            case Ast.FuncCall f -> func(f);
            case Ast.Cast c -> cast(bind(c.arg()), c.type().type(), c.type().typmod(), true);
            case Ast.Case c -> caseExpr(c);
        };
    }

    private Expr literal(Ast.Literal l) {
        if(l.value() == Parser.DEFAULT) {
            throw SqlException.syntax("DEFAULT is not allowed in this context");
        }

        return new Expr.Const(l.value(), l.type());
    }

    private Expr unary(Ast.Unary u) {
        Expr arg = bind(u.arg());
        if(u.op().equals("not")) {
            return new Expr.Not(bool(arg));
        }

        if(u.op().equals("~")) {
            Expr x = coerce(arg, arg.type() == Type.UNKNOWN ? Type.INT8 : arg.type(), -1);

            return Functions.bitwise("~", x, x);
        }

        if(arg.type() == Type.UNKNOWN) {
            arg = coerce(arg, Type.NUMERIC, -1);
        }

        Expr neg = new Expr.Neg(arg);
        if(arg instanceof Expr.Const) {
            return new Expr.Const(neg.eval(null, null), arg.type(), arg.typmod());
        }

        return neg;
    }

    private void flatten(Ast.Node n, String op, List<Ast.Node> out) {
        if(n instanceof Ast.Binary b && b.op().equals(op)) {
            flatten(b.left(), op, out);
            flatten(b.right(), op, out);

            return;
        }

        out.add(n);
    }

    private Expr binary(Ast.Binary b) {
        String op = b.op();
        if(op.equals("and") || op.equals("or")) {
            List<Ast.Node> parts = new ArrayList<>();
            flatten(b, op, parts);
            List<Expr> args = parts.stream().map(p -> bool(bind(p))).toList();

            return op.equals("and") ? new Expr.And(args) : new Expr.Or(args);
        }

        Expr l = bind(b.left());
        Expr r = bind(b.right());

        return switch(op) {
            case "=", "<>", "<", "<=", ">", ">=" -> compare(op, l, r);
            case "+", "-", "*", "/", "%", "^" -> arith(op.charAt(0), l, r);
            case "||" -> concat(l, r);
            case "like", "~~" -> like(l, r, false, false);
            case "notlike", "!~~" -> like(l, r, false, true);
            case "ilike", "~~*" -> like(l, r, true, false);
            case "notilike", "!~~*" -> like(l, r, true, true);
            case "~", "~*", "!~", "!~*" -> regex(op, l, r);
            case "isdistinct", "isnotdistinct" -> distinct(op, l, r);
            case "&", "|", "#", "<<", ">>" -> bitwise(op, l, r);
            default -> throw new SqlException(SqlException.UNDEFINED_FUNCTION, "operator does not exist: " + l.type().sqlName + " " + op + " " + r.type().sqlName);
        };
    }

    Expr[] unify(Expr l, Expr r, String op) {
        if(l.type() == Type.UNKNOWN && r.type() == Type.UNKNOWN) {
            return new Expr[] { coerce(l, Type.TEXT, -1), coerce(r, Type.TEXT, -1) };
        }

        if(l.type() == Type.UNKNOWN) {
            l = coerce(l, r.type(), -1);
        }

        if(r.type() == Type.UNKNOWN) {
            r = coerce(r, l.type(), -1);
        }

        Type lt = l.type();
        Type rt = r.type();
        if(lt == Type.BPCHAR && rt == Type.BPCHAR) {
            return new Expr[] { cast(l, Type.TEXT, -1, false), cast(r, Type.TEXT, -1, false) };
        }

        if(lt.isText() && rt.isText() && (lt == Type.BPCHAR || rt == Type.BPCHAR)) {
            return new Expr[] { cast(l, Type.TEXT, -1, false), cast(r, Type.TEXT, -1, false) };
        }

        if(lt == rt || (lt.isNumeric() && rt.isNumeric()) || (lt.isText() && rt.isText())) {
            return new Expr[] { l, r };
        }

        if(lt.isTemporal() && rt.isTemporal()) {
            Type t = lt.ordinal() > rt.ordinal() ? lt : rt;

            return new Expr[] { coerce(l, t, -1), coerce(r, t, -1) };
        }

        throw new SqlException(SqlException.UNDEFINED_FUNCTION, "operator does not exist: " + lt.sqlName + " " + op + " " + rt.sqlName);
    }

    private Expr compare(String op, Expr l, Expr r) {
        Expr[] p = unify(l, r, op);

        return new Expr.Cmp(op, p[0], p[1]);
    }

    private Expr distinct(String op, Expr l, Expr r) {
        Expr[] p = unify(l, r, "IS DISTINCT FROM");

        return new Expr.Distinct(p[0], p[1], op.equals("isnotdistinct"));
    }

    private Expr arith(char op, Expr l, Expr r) {
        if(l.type() == Type.UNKNOWN && r.type() == Type.UNKNOWN) {
            throw new SqlException(SqlException.UNDEFINED_FUNCTION, "operator is not unique: unknown " + op + " unknown");
        }

        if(l.type() == Type.UNKNOWN) {
            l = coerce(l, r.type() == Type.DATE ? Type.INT4 : r.type(), -1);
        }

        if(r.type() == Type.UNKNOWN) {
            r = coerce(r, otherOperand(op, l.type(), r), -1);
        }

        Type t = Arith.resultType(op, l.type(), r.type());

        return new Expr.Arith(op, l, r, t);
    }

    private static Type otherOperand(char op, Type known, Expr unknown) {
        if(known != Type.DATE) {
            return known;
        }

        boolean looksLikeDate = unknown instanceof Expr.Const c && c.value() instanceof String s && s.contains("-");

        return op == '-' && looksLikeDate ? Type.DATE : Type.INT4;
    }

    private Expr concat(Expr l, Expr r) {
        if(l.type() == Type.UNKNOWN || l.type() == Type.BPCHAR) {
            l = cast(l, Type.TEXT, -1, false);
        }

        if(r.type() == Type.UNKNOWN || r.type() == Type.BPCHAR) {
            r = cast(r, Type.TEXT, -1, false);
        }

        return new Expr.Concat(l, r);
    }

    private Expr like(Expr l, Expr r, boolean ci, boolean not) {
        Expr arg = l.type() == Type.BPCHAR ? cast(l, Type.TEXT, -1, false) : coerce(l, Type.TEXT, -1);

        return new Expr.Like(arg, coerce(r, Type.TEXT, -1), ci, not);
    }

    private static final ConcurrentHashMap<String, Pattern> REGEX = new ConcurrentHashMap<>();

    private static Pattern regexOf(String p, boolean ci) {
        String key = (ci ? "i:" : "c:") + p;
        Pattern hit = REGEX.get(key);
        if(hit != null) {
            return hit;
        }

        if(REGEX.size() > 1000) {
            REGEX.clear();
        }

        Pattern compiled = Pattern.compile(p, ci ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
        REGEX.put(key, compiled);

        return compiled;
    }

    private Expr regex(String op, Expr l, Expr r) {
        boolean ci = op.endsWith("*");
        boolean neg = op.startsWith("!");
        List<Expr> args = List.of(coerce(l, Type.TEXT, -1), coerce(r, Type.TEXT, -1));
        Functions.Fn fn = new Functions.Fn(op, (a, c, e) -> regexOf((String) a[1], ci).matcher((String) a[0]).find() != neg, true);

        return new Expr.Call(fn, args, Type.BOOL);
    }

    private Expr bitwise(String op, Expr l, Expr r) {
        Type t = commonType(List.of(l, r));
        if(!t.isInteger()) {
            throw new SqlException(SqlException.UNDEFINED_FUNCTION, "operator does not exist: " + l.type().sqlName + " " + op + " " + r.type().sqlName);
        }

        return Functions.bitwise(op, coerce(l, t, -1), coerce(r, t, -1));
    }

    Expr bool(Expr e) {
        Expr b = coerce(e, Type.BOOL, -1);
        if(b.type() != Type.BOOL) {
            throw new SqlException(SqlException.DATATYPE_MISMATCH, "argument of " + clause + " must be type boolean, not type " + e.type().sqlName);
        }

        return b;
    }

    private Expr between(Ast.Between x) {
        Expr arg = bind(x.arg());
        Expr lo = bind(x.lo());
        Expr hi = bind(x.hi());
        Expr ret = inRange(arg, lo, hi);
        if(x.symmetric()) {
            ret = new Expr.Or(List.of(ret, inRange(arg, hi, lo)));
        }

        return x.not() ? new Expr.Not(ret) : ret;
    }

    private Expr inRange(Expr arg, Expr lo, Expr hi) {
        return new Expr.And(List.of(compare(">=", arg, lo), compare("<=", arg, hi)));
    }

    private Expr inList(Ast.InList x) {
        List<Expr> all = new ArrayList<>();
        all.add(bind(x.arg()));
        x.items().forEach(i -> all.add(bind(i)));
        Type t = commonType(all);
        List<Expr> conv = all.stream().map(e -> coerce(e, t, -1)).toList();

        return new Expr.InList(conv.get(0), conv.subList(1, conv.size()), x.not());
    }

    private Expr inSubquery(Ast.InSubquery x) {
        Binder c = child();
        Plan p = c.query(x.query());
        if(p.width() != 1) {
            throw SqlException.syntax("subquery has too many columns");
        }

        Expr arg = bind(x.arg());
        Type st = p.cols().get(0).type();
        Type t = commonType(List.of(arg, new Expr.Const(null, st)));
        arg = coerce(arg, t, -1);
        if(st != t) {
            Expr col = cast(new Expr.Col(0, st, -1, "?column?"), t, -1, false);
            p = new Ops.Project(p, List.of(col), List.of(new Plan.OutCol(p.cols().get(0).name(), t, -1)));
        }

        return new Expr.SubSelect(p, Type.BOOL, Expr.SubSelect.IN, arg, x.not(), c.correlated);
    }

    private Expr subquery(Ast.Query q, int kind, Expr arg, boolean not) {
        Binder c = child();
        Plan p = c.query(q);
        if(kind == Expr.SubSelect.SCALAR && p.width() != 1) {
            throw SqlException.syntax("subquery must return only one column");
        }

        Type t = kind == Expr.SubSelect.SCALAR ? p.cols().get(0).type() : Type.BOOL;

        return new Expr.SubSelect(p, t, kind, arg, not, c.correlated);
    }

    private Expr func(Ast.FuncCall f) {
        String name = f.name().startsWith("pg_catalog.") ? f.name().substring(11) : f.name();
        if(AGGS.contains(name)) {
            return aggregate(f, name);
        }

        if(f.star() || f.distinct() || !f.order().isEmpty() || f.filter() != null) {
            String what = f.star() ? "*" : f.distinct() ? "DISTINCT" : f.filter() != null ? "FILTER" : "ORDER BY";
            throw new SqlException("42809", what + " specified, but " + name + " is not an aggregate function");
        }

        List<Expr> args = f.args().stream().map(this::bind).toList();

        return Functions.resolve(name, args, this);
    }

    private Expr aggregate(Ast.FuncCall f, String name) {
        if(agg == null || inAgg) {
            String msg = inAgg ? "aggregate function calls cannot be nested" : "aggregate functions are not allowed in " + clause;
            throw new SqlException(SqlException.GROUPING, msg);
        }

        int k = agg.callNodes.indexOf(f);
        if(k >= 0) {
            return agg.callCol(k);
        }

        inAgg = true;
        try {
            agg.calls.add(aggCall(f, name));
            agg.callNodes.add(f);
        } finally {
            inAgg = false;
        }

        return agg.callCol(agg.calls.size() - 1);
    }

    private Aggregate.Call aggCall(Ast.FuncCall f, String name) {
        Aggregate.Call c = plainAggCall(f, name);
        Expr filter = f.filter() == null ? null : bool(bind(f.filter()));
        List<Aggregate.SortSpec> order = new ArrayList<>();
        for(Ast.OrderItem o : f.order()) {
            boolean nullsFirst = o.nullsFirst() == null ? o.desc() : o.nullsFirst();
            order.add(new Aggregate.SortSpec(bind(o.expr()), o.desc(), nullsFirst));
        }

        return c.with(order, filter);
    }

    private Aggregate.Call plainAggCall(Ast.FuncCall f, String name) {
        int want = name.equals("string_agg") ? 2 : 1;
        if(f.star() && name.equals("count")) {
            return new Aggregate.Call(name, null, null, false, Type.INT8);
        }

        if(f.args().size() != want) {
            throw new SqlException(SqlException.UNDEFINED_FUNCTION, "function " + name + " with " + f.args().size() + " arguments does not exist");
        }

        Expr arg = bind(f.args().get(0));
        Expr sep = null;
        if(want == 2) {
            arg = coerce(arg, Type.TEXT, -1);
            sep = coerce(bind(f.args().get(1)), Type.TEXT, -1);
        }

        if(name.equals("bool_and") || name.equals("bool_or") || name.equals("every")) {
            arg = bool(arg);
        }

        if(arg.type() == Type.UNKNOWN) {
            arg = coerce(arg, name.equals("sum") || name.equals("avg") ? Type.NUMERIC : Type.TEXT, -1);
        }

        return new Aggregate.Call(name, arg, sep, f.distinct(), Aggregate.resultType(name, arg.type()));
    }

    private Expr caseExpr(Ast.Case c) {
        Expr operand = c.operand() == null ? null : bind(c.operand());
        List<Expr> conds = new ArrayList<>();
        List<Expr> results = new ArrayList<>();
        for(Ast.When w : c.whens()) {
            Expr cond = bind(w.cond());
            conds.add(operand == null ? bool(cond) : compare("=", operand, cond));
            results.add(bind(w.result()));
        }

        Expr other = c.otherwise() == null ? null : bind(c.otherwise());
        List<Expr> all = new ArrayList<>(results);
        if(other != null) {
            all.add(other);
        }

        Type t = commonType(all);
        List<Expr> conv = results.stream().map(e -> coerce(e, t, -1)).toList();

        return new Expr.Case(conds, conv, other == null ? null : coerce(other, t, -1), t);
    }

    Expr cast(Expr e, Type t, int typmod, boolean explicit) {
        if(e instanceof Expr.Param p && p.type() == Type.UNKNOWN) {
            params.set(p.index(), t);
            Expr typed = new Expr.Param(p.index(), t);

            return typmod < 0 ? typed : new Expr.Cast(typed, t, typmod, explicit);
        }

        if(e.type() == t && (typmod < 0 || typmod == e.typmod())) {
            return e;
        }

        checkCastable(e.type(), t);
        Expr c = new Expr.Cast(e, t, typmod, explicit);
        if(e instanceof Expr.Const) {
            return new Expr.Const(c.eval(null, null), t, typmod);
        }

        return c;
    }

    private static void checkCastable(Type from, Type to) {
        boolean ok = from == Type.UNKNOWN || from.isText() || to.isText() || from == to
            || (from.isNumeric() && to.isNumeric())
            || (from.isInteger() && to == Type.BOOL) || (from == Type.BOOL && to.isInteger())
            || (from.isTemporal() && to.isTemporal());
        if(!ok) {
            throw new SqlException("42846", "cannot cast type " + from.sqlName + " to " + to.sqlName);
        }
    }

    static boolean implicit(Type from, Type to) {
        if(from == to || from == Type.UNKNOWN) {
            return true;
        }

        if(from.isNumeric() && to.isNumeric()) {
            return from.numericRank() <= to.numericRank();
        }

        if(from.isText() && to.isText()) {
            return true;
        }

        return from.isTemporal() && to.isTemporal() && from.ordinal() <= to.ordinal();
    }

    Expr coerce(Expr e, Type t, int typmod) {
        if(!implicit(e.type(), t)) {
            throw new SqlException(SqlException.UNDEFINED_FUNCTION, "cannot use a value of type " + e.type().sqlName + " where " + t.sqlName + " is expected");
        }

        return cast(e, t, typmod, false);
    }

    Expr assign(Expr e, Column col) {
        Type t = col.type();
        Type from = e.type();
        boolean ok = implicit(from, t) || (from.isNumeric() && t.isNumeric()) || (from.isTemporal() && t.isTemporal()) || t.isText();
        if(!ok) {
            throw new SqlException(SqlException.DATATYPE_MISMATCH, "column \"" + col.name() + "\" is of type " + t.sqlName + " but expression is of type " + from.sqlName);
        }

        return cast(e, t, col.typmod(), false);
    }

    Type numericType(Expr e) {
        return e.type() == Type.UNKNOWN ? Type.NUMERIC : e.type();
    }

    Type commonType(List<Expr> exprs) {
        Type t = null;
        for(Expr e : exprs) {
            Type x = e.type();
            if(x == Type.UNKNOWN) {
                continue;
            }

            t = t == null ? x : unifyTypes(t, x);
        }

        return t == null ? Type.TEXT : t;
    }

    static Type unifyTypes(Type a, Type b) {
        if(a == b) {
            return a;
        }

        if(a.isNumeric() && b.isNumeric()) {
            return Arith.widen(a, b);
        }

        if(a.isText() && b.isText()) {
            return Type.TEXT;
        }

        if(a.isTemporal() && b.isTemporal()) {
            return a.ordinal() > b.ordinal() ? a : b;
        }

        throw new SqlException(SqlException.DATATYPE_MISMATCH, "types " + a.sqlName + " and " + b.sqlName + " cannot be matched");
    }

    Plan query(Ast.Query q) {
        return switch(q) {
            case Ast.SetOp s -> setOp(s);
            case Ast.With w -> with(w);
            case Ast.Select s -> select(s);
        };
    }

    private Plan with(Ast.With w) {
        Map<String, CteDef> saved = ctes;
        Map<String, CteDef> visible = new HashMap<>(ctes);
        Set<String> seen = new HashSet<>();
        for(Ast.Cte c : w.ctes()) {
            if(!seen.add(c.name())) {
                throw new SqlException("42712", "WITH query name \"" + c.name() + "\" specified more than once");
            }

            visible.put(c.name(), new CteDef(c, Map.copyOf(visible)));
        }

        ctes = visible;
        try {
            return query(w.body());
        } finally {
            ctes = saved;
        }
    }

    private Rel cteRel(Ast.TableRef ref, CteDef def) {
        Binder b = peer();
        b.ctes = def.visible();
        Plan p = absorb(b, b.query(def.cte().query()));
        List<String> names = def.cte().columns();
        if(names != null && names.size() > p.width()) {
            throw new SqlException("42P10", "WITH query \"" + ref.name() + "\" has " + p.width() + " columns available but " + names.size() + " columns specified");
        }

        String alias = ref.alias() != null ? ref.alias() : ref.name();

        return new Rel(p, scopeOf(alias, p, names), null, null, null);
    }

    private static boolean containsAgg(Ast.Node n) {
        if(n == null) {
            return false;
        }

        return switch(n) {
            case Ast.FuncCall f -> AGGS.contains(f.name()) || f.args().stream().anyMatch(Binder::containsAgg);
            case Ast.Unary u -> containsAgg(u.arg());
            case Ast.Binary b -> containsAgg(b.left()) || containsAgg(b.right());
            case Ast.IsNull x -> containsAgg(x.arg());
            case Ast.IsBool x -> containsAgg(x.arg());
            case Ast.Between x -> containsAgg(x.arg()) || containsAgg(x.lo()) || containsAgg(x.hi());
            case Ast.InList x -> containsAgg(x.arg()) || x.items().stream().anyMatch(Binder::containsAgg);
            case Ast.InSubquery x -> containsAgg(x.arg());
            case Ast.Cast x -> containsAgg(x.arg());
            case Ast.Case x -> containsAgg(x.operand()) || containsAgg(x.otherwise())
                || x.whens().stream().anyMatch(w -> containsAgg(w.cond()) || containsAgg(w.result()));
            default -> false;
        };
    }

    static String nameOf(Ast.Node n) {
        return switch(n) {
            case Ast.ColumnRef c -> c.column();
            case Ast.FuncCall f -> f.name().equals("date_part") && f.args().size() == 2 ? "date_part" : f.name();
            case Ast.Cast c -> {
                String inner = nameOf(c.arg());
                yield inner.equals("?column?") ? c.type().type().name().toLowerCase(java.util.Locale.ROOT) : inner;
            }
            case Ast.Case c -> "case";
            case Ast.Exists e -> "exists";
            case Ast.ScalarSubquery q when q.query() instanceof Ast.Select s && s.items().size() == 1 && !(s.items().get(0).expr() instanceof Ast.Star) ->
                s.items().get(0).alias() != null ? s.items().get(0).alias() : nameOf(s.items().get(0).expr());
            default -> "?column?";
        };
    }

    private List<Item> expand(List<Ast.SelectItem> items) {
        List<Item> out = new ArrayList<>();
        for(Ast.SelectItem si : items) {
            if(si.expr() instanceof Ast.Star st) {
                expandStar(st, out);
                continue;
            }

            out.add(new Item(si.expr(), null, si.alias() != null ? si.alias() : nameOf(si.expr())));
        }

        return out;
    }

    private void expandStar(Ast.Star st, List<Item> out) {
        if(scope.entries().isEmpty() && st.table() == null) {
            throw SqlException.syntax("SELECT * with no tables specified is not valid");
        }

        int before = out.size();
        for(Entry e : scope.entries()) {
            if(st.table() == null ? e.hidden() : !st.table().equals(e.table())) {
                continue;
            }

            use(e);
            out.add(new Item(null, e, e.name()));
        }

        if(out.size() == before && st.table() != null) {
            throw new SqlException(SqlException.UNDEFINED_TABLE, "missing FROM-clause entry for table \"" + st.table() + "\"");
        }
    }

    private Expr bindItem(Item it) {
        if(it.entry() != null) {
            return local(it.entry(), new Ast.ColumnRef(it.entry().table(), it.entry().name()));
        }

        Expr e = bind(it.node());

        return e.type() == Type.UNKNOWN ? coerce(e, Type.TEXT, -1) : e;
    }

    private Expr bindPlain(Ast.Node n) {
        AggState save = agg;
        agg = null;
        try {
            return bind(n);
        } finally {
            agg = save;
        }
    }

    private Plan select(Ast.Select s) {
        Plan p = from(s.from(), s.where());
        List<Item> items = expand(s.items());
        boolean grouped = !s.groupBy().isEmpty() || s.having() != null
            || items.stream().anyMatch(i -> containsAgg(i.node()))
            || s.orderBy().stream().anyMatch(o -> containsAgg(o.expr()));
        if(grouped) {
            agg = new AggState();
            bindGroups(s.groupBy(), items);
        }

        clause = "SELECT";
        List<Expr> exprs = new ArrayList<>();
        List<Plan.OutCol> cols = new ArrayList<>();
        for(Item it : items) {
            Expr e = bindItem(it);
            exprs.add(e);
            cols.add(new Plan.OutCol(it.name(), e.type(), e.typmod()));
        }

        clause = "HAVING";
        Expr having = s.having() == null ? null : bool(bind(s.having()));
        clause = "ORDER BY";
        List<Ops.Sort.Key> keys = orderKeys(s.orderBy(), items, exprs, cols);
        if(grouped) {
            p = new Aggregate(p, agg.exprs, agg.calls, agg.cols());
            p = having == null ? p : new Ops.Filter(p, having);
        }

        agg = null;
        clause = "WHERE";
        int visible = items.size();
        p = new Ops.Project(p, exprs, cols);
        if(s.distinct() && exprs.size() > visible) {
            throw new SqlException("42P10", "for SELECT DISTINCT, ORDER BY expressions must appear in select list");
        }

        if(s.distinct()) {
            p = new Ops.Distinct(p, visible);
        }

        return finish(p, keys, s.limit(), s.offset(), visible);
    }

    private Plan finish(Plan p, List<Ops.Sort.Key> keys, Ast.Node limitNode, Ast.Node offsetNode, int visible) {
        clause = "LIMIT";
        Expr limit = limitNode == null ? null : coerce(bind(limitNode), Type.INT8, -1);
        clause = "OFFSET";
        Expr offset = offsetNode == null ? null : coerce(bind(offsetNode), Type.INT8, -1);
        clause = "WHERE";
        if(!keys.isEmpty()) {
            p = new Ops.Sort(p, keys, offset == null ? limit : null);
        }

        if(limit != null || offset != null) {
            p = new Ops.Limit(p, limit, offset);
        }

        if(p.width() == visible) {
            return p;
        }

        List<Expr> trim = new ArrayList<>();
        for(int i = 0; i < visible; i++) {
            Plan.OutCol c = p.cols().get(i);
            trim.add(new Expr.Col(i, c.type(), c.typmod(), c.name()));
        }

        return new Ops.Project(p, trim, p.cols().subList(0, visible));
    }

    private void bindGroups(List<Ast.Node> groupBy, List<Item> items) {
        clause = "GROUP BY";
        for(Ast.Node g : groupBy) {
            Ast.Node n = groupTarget(g, items);
            agg.nodes.add(n);
            agg.exprs.add(bindPlain(n));
        }
    }

    private static int itemNamed(List<Item> items, String name) {
        for(int i = 0; i < items.size(); i++) {
            if(items.get(i).name().equals(name)) {
                return i;
            }
        }

        return -1;
    }

    private Ast.Node groupTarget(Ast.Node g, List<Item> items) {
        int pos = position(g, items.size(), "GROUP BY");
        if(pos >= 0) {
            return nodeOf(items.get(pos));
        }

        if(g instanceof Ast.ColumnRef c && c.table() == null && lookup(null, c.column()) == null) {
            int idx = itemNamed(items, c.column());
            return idx >= 0 ? nodeOf(items.get(idx)) : g;
        }

        return g;
    }

    private static Ast.Node nodeOf(Item it) {
        return it.node() != null ? it.node() : new Ast.ColumnRef(it.entry().table(), it.entry().name());
    }

    private static int position(Ast.Node n, int count, String where) {
        if(!(n instanceof Ast.Literal l) || !(l.value() instanceof Long v) || l.type() == Type.UNKNOWN) {
            return -1;
        }

        if(v < 1 || v > count) {
            throw new SqlException("42P10", where + " position " + v + " is not in select list");
        }

        return (int) (v - 1);
    }

    private List<Ops.Sort.Key> orderKeys(List<Ast.OrderItem> order, List<Item> items, List<Expr> exprs, List<Plan.OutCol> cols) {
        List<Ops.Sort.Key> keys = new ArrayList<>();
        for(Ast.OrderItem o : order) {
            int idx = orderTarget(o.expr(), items);
            if(idx < 0) {
                Expr e = bind(o.expr());
                exprs.add(e);
                cols.add(new Plan.OutCol("?column?", e.type(), e.typmod()));
                idx = exprs.size() - 1;
            }

            boolean nullsFirst = o.nullsFirst() == null ? o.desc() : o.nullsFirst();
            keys.add(new Ops.Sort.Key(idx, o.desc(), nullsFirst));
        }

        return keys;
    }

    private static int orderTarget(Ast.Node n, List<Item> items) {
        int pos = position(n, items.size(), "ORDER BY");
        if(pos >= 0) {
            return pos;
        }

        int named = n instanceof Ast.ColumnRef c && c.table() == null ? itemNamed(items, c.column()) : -1;
        if(named >= 0) {
            return named;
        }

        for(int i = 0; i < items.size(); i++) {
            if(n.equals(items.get(i).node())) {
                return i;
            }
        }

        return -1;
    }

    private Plan setOp(Ast.SetOp s) {
        Binder lb = sibling(Scope.EMPTY);
        Plan l = absorb(lb, lb.query(s.left()));
        Binder rb = sibling(Scope.EMPTY);
        Plan r = absorb(rb, rb.query(s.right()));
        if(l.width() != r.width()) {
            throw SqlException.syntax("each " + s.op().toUpperCase() + " query must have the same number of columns");
        }

        List<Plan.OutCol> cols = new ArrayList<>();
        for(int i = 0; i < l.width(); i++) {
            Type lt = l.cols().get(i).type();
            Type rt = r.cols().get(i).type();
            Type t = lt == Type.UNKNOWN && rt == Type.UNKNOWN ? Type.TEXT : commonType(List.of(new Expr.Const(null, lt), new Expr.Const(null, rt)));
            cols.add(new Plan.OutCol(l.cols().get(i).name(), t, -1));
        }

        Plan p = new Ops.SetOp(s.op(), s.all(), conform(l, cols), conform(r, cols), cols);
        List<Item> items = cols.stream().map(c -> new Item(null, null, c.name())).toList();
        List<Ops.Sort.Key> keys = new ArrayList<>();
        for(Ast.OrderItem o : s.orderBy()) {
            int idx = orderTarget(o.expr(), items);
            if(idx < 0) {
                throw SqlException.syntax("invalid UNION/INTERSECT/EXCEPT ORDER BY clause");
            }

            keys.add(new Ops.Sort.Key(idx, o.desc(), o.nullsFirst() == null ? o.desc() : o.nullsFirst()));
        }

        return finish(p, keys, s.limit(), s.offset(), cols.size());
    }

    private Plan conform(Plan p, List<Plan.OutCol> cols) {
        boolean same = true;
        for(int i = 0; i < cols.size(); i++) {
            same &= p.cols().get(i).type() == cols.get(i).type();
        }

        if(same) {
            return p;
        }

        List<Expr> exprs = new ArrayList<>();
        for(int i = 0; i < cols.size(); i++) {
            Plan.OutCol c = p.cols().get(i);
            exprs.add(cast(new Expr.Col(i, c.type(), c.typmod(), c.name()), cols.get(i).type(), -1, false));
        }

        return new Ops.Project(p, exprs, cols);
    }

    static List<Ast.Node> conjuncts(Ast.Node n) {
        List<Ast.Node> out = new ArrayList<>();
        if(n != null) {
            splitAnd(n, out);
        }

        return out;
    }

    private static void splitAnd(Ast.Node n, List<Ast.Node> out) {
        if(n instanceof Ast.Binary b && b.op().equals("and")) {
            splitAnd(b.left(), out);
            splitAnd(b.right(), out);

            return;
        }

        out.add(n);
    }

    static Plan oneRow() {
        return new Ops.ValuesScan(List.of(), List.of(List.of()));
    }

    Plan from(List<Ast.FromItem> items, Ast.Node where) {
        return fromList(items, where, false);
    }

    Plan fromForUpdate(Ast.FromItem item, Ast.Node where) {
        Plan p = fromList(List.of(item), where, true);
        scope.entries().forEach(this::use);

        return p;
    }

    List<Expr> projection(List<Ast.SelectItem> selectItems, List<Plan.OutCol> cols) {
        clause = "RETURNING";
        List<Expr> exprs = new ArrayList<>();
        for(Item it : expand(selectItems)) {
            Expr e = bindItem(it);
            exprs.add(e);
            cols.add(new Plan.OutCol(it.name(), e.type(), e.typmod()));
        }

        clause = "WHERE";

        return exprs;
    }

    private Plan fromList(List<Ast.FromItem> items, Ast.Node where, boolean withTid) {
        List<Ast.FromItem> flat = new ArrayList<>();
        List<Ast.Node> conds = new ArrayList<>();
        List<Using> usings = new ArrayList<>();
        for(Ast.FromItem fi : items) {
            flattenFrom(fi, flat, conds, usings);
        }

        conds.addAll(conjuncts(where));
        if(flat.isEmpty()) {
            scope = Scope.EMPTY;
            return filter(oneRow(), conds);
        }

        List<Rel> rels = new ArrayList<>();
        int[] offs = new int[flat.size() + 1];
        Scope full = Scope.EMPTY;
        for(int i = 0; i < flat.size(); i++) {
            Rel r = rel(flat.get(i), withTid);
            rels.add(r);
            offs[i] = full.width();
            full = full.concat(r.scope());
        }

        offs[flat.size()] = full.width();
        scope = full;
        resolveUsings(usings, offs, conds);

        return joinAll(rels, offs, conds, withTid);
    }

    private Plan joinAll(List<Rel> rels, int[] offs, List<Ast.Node> conds, boolean withTid) {
        List<Ast.Node> top = new ArrayList<>();
        List<List<Ast.Node>> atStep = new ArrayList<>();
        rels.forEach(r -> atStep.add(new ArrayList<>()));
        for(Ast.Node c : conds) {
            BitSet relRefs = relsOf(refs(c), offs);
            int last = relRefs.length() - 1;
            if(last < 0) {
                top.add(c);
                continue;
            }

            boolean single = relRefs.cardinality() == 1 && rels.get(last).table() != null;
            (single ? rels.get(last).conds() : atStep.get(last)).add(c);
        }

        Plan acc = null;
        for(int k = 0; k < rels.size(); k++) {
            Rel r = rels.get(k);
            Plan rp = r.table() != null ? baseScan(r, withTid) : r.plan();
            Rel built = new Rel(rp, r.scope(), null, null, null);
            acc = k == 0 ? filter(rp, atStep.get(0)) : join(acc, built, offs[k], atStep.get(k), false, false);
        }

        return filter(acc, top);
    }

    private static BitSet relsOf(BitSet entries, int[] offs) {
        BitSet out = new BitSet();
        for(int i = entries.nextSetBit(0); i >= 0; i = entries.nextSetBit(i + 1)) {
            out.set(relIndex(i, offs));
        }

        return out;
    }

    private static int relIndex(int entry, int[] offs) {
        int k = 0;
        while(k + 1 < offs.length - 1 && offs[k + 1] <= entry) {
            k++;
        }

        return k;
    }

    private BitSet refs(Ast.Node c) {
        BitSet save = touched;
        touched = new BitSet();
        try {
            bind(c);
            return touched;
        } finally {
            touched = save;
        }
    }

    private Plan filter(Plan p, List<Ast.Node> conds) {
        if(conds.isEmpty()) {
            return p;
        }

        List<Expr> bound = conds.stream().map(c -> bool(bind(c))).toList();

        return new Ops.Filter(p, and(bound));
    }

    static Expr and(List<Expr> parts) {
        if(parts.isEmpty()) {
            return null;
        }

        return parts.size() == 1 ? parts.get(0) : new Expr.And(parts);
    }

    private void flattenFrom(Ast.FromItem fi, List<Ast.FromItem> out, List<Ast.Node> conds, List<Using> usings) {
        boolean inner = fi instanceof Ast.Join j && (j.type() == Ast.JoinType.INNER || j.type() == Ast.JoinType.CROSS);
        if(!inner) {
            out.add(fi);
            return;
        }

        Ast.Join j = (Ast.Join) fi;
        int leftStart = out.size();
        flattenFrom(j.left(), out, conds, usings);
        int rightStart = out.size();
        flattenFrom(j.right(), out, conds, usings);
        conds.addAll(conjuncts(j.on()));
        if(j.using() != null && !j.using().isEmpty()) {
            usings.add(new Using(leftStart, rightStart, out.size(), j.using()));
        }
    }

    private List<String> naturalColumns(Using u, int[] offs) {
        List<String> left = new ArrayList<>();
        List<String> out = new ArrayList<>();
        for(Entry e : scope.entries()) {
            boolean inLeft = e.index() >= offs[u.leftStart()] && e.index() < offs[u.rightStart()];
            boolean inRight = e.index() >= offs[u.rightStart()] && e.index() < offs[u.end()];
            if(inLeft && !e.hidden()) {
                left.add(e.name());
            }

            if(inRight && !e.hidden() && left.contains(e.name()) && !out.contains(e.name())) {
                out.add(e.name());
            }
        }

        return out;
    }

    private void resolveUsings(List<Using> usings, int[] offs, List<Ast.Node> conds) {
        for(Using u : usings) {
            List<String> cols = u.columns().equals(List.of("*")) ? naturalColumns(u, offs) : u.columns();
            for(String col : cols) {
                Entry l = findIn(col, offs[u.leftStart()], offs[u.rightStart()], "left");
                Entry r = findIn(col, offs[u.rightStart()], offs[u.end()], "right");
                conds.add(new Ast.Binary("=", new Ast.ColumnRef(l.table(), col), new Ast.ColumnRef(r.table(), col)));
                hide(r);
            }
        }
    }

    private Entry findIn(String col, int from, int to, String side) {
        for(Entry e : scope.entries()) {
            if(e.index() >= from && e.index() < to && !e.hidden() && e.name().equals(col)) {
                return e;
            }
        }

        throw new SqlException(SqlException.UNDEFINED_COLUMN, "column \"" + col + "\" specified in USING clause does not exist in " + side + " table");
    }

    private void hide(Entry target) {
        List<Entry> next = new ArrayList<>(scope.entries());
        next.replaceAll(e -> e.equals(target) ? e.hide() : e);
        scope = new Scope(next, scope.width());
    }

    private Rel rel(Ast.FromItem fi, boolean withTid) {
        return switch(fi) {
            case Ast.TableRef t -> tableRel(t, withTid);
            case Ast.SubqueryRef s -> subqueryRel(s);
            case Ast.ValuesRef v -> valuesRel(v);
            case Ast.FuncRef f -> seriesRel(f);
            case Ast.Join j -> outerJoin(j);
        };
    }

    private Rel tableRel(Ast.TableRef ref, boolean withTid) {
        CteDef cte = ref.schema() == null ? ctes.get(ref.name()) : null;
        if(cte != null) {
            return cteRel(ref, cte);
        }

        String alias = ref.alias() != null ? ref.alias() : ref.name();
        if(system != null && system.handles(ref.schema(), ref.name())) {
            Plan p = system.plan(ref.schema(), ref.name(), catalog);
            return new Rel(p, scopeOf(alias, p), null, null, null);
        }

        Table t = catalog.table(ref.name());
        boolean[] need = new boolean[t.columns().size()];
        List<Entry> entries = new ArrayList<>();
        for(int i = 0; i < t.columns().size(); i++) {
            Column c = t.columns().get(i);
            if(!c.dropped()) {
                entries.add(new Entry(alias, c.name(), c.type(), c.typmod(), i, need, i, false));
            }
        }

        int width = t.columns().size() + (withTid ? 1 : 0);

        return new Rel(null, new Scope(entries, width), t, need, new ArrayList<>());
    }

    private static Scope scopeOf(String alias, Plan p) {
        return scopeOf(alias, p, null);
    }

    private static Scope scopeOf(String alias, Plan p, List<String> names) {
        List<Entry> entries = new ArrayList<>();
        for(int i = 0; i < p.width(); i++) {
            Plan.OutCol c = p.cols().get(i);
            String name = names != null && i < names.size() ? names.get(i) : c.name();
            entries.add(new Entry(alias, name, c.type(), c.typmod(), i, null, i, false));
        }

        return new Scope(entries, p.width());
    }

    private Rel subqueryRel(Ast.SubqueryRef s) {
        Binder b = peer();
        Plan p = absorb(b, b.query(s.query()));

        return new Rel(p, scopeOf(s.alias(), p), null, null, null);
    }

    private Rel valuesRel(Ast.ValuesRef v) {
        Binder b = sibling(Scope.EMPTY);
        b.clause = "VALUES";
        int width = v.rows().get(0).size();
        List<List<Expr>> rows = new ArrayList<>();
        for(List<Ast.Node> row : v.rows()) {
            if(row.size() != width) {
                throw SqlException.syntax("VALUES lists must all be the same length");
            }

            rows.add(new ArrayList<>(row.stream().map(b::bind).toList()));
        }

        List<Plan.OutCol> cols = new ArrayList<>();
        for(int i = 0; i < width; i++) {
            cols.add(valuesColumn(b, rows, i, v.columns()));
        }

        Plan p = new Ops.ValuesScan(cols, rows);
        String alias = v.alias() == null ? "*VALUES*" : v.alias();

        return absorb(b, new Rel(p, scopeOf(alias, p), null, null, null));
    }

    private Rel seriesRel(Ast.FuncRef f) {
        int n = f.args().size();
        if(!f.name().equals("generate_series") || n < 2 || n > 3) {
            throw new SqlException(SqlException.UNDEFINED_FUNCTION, "function " + f.name() + " does not exist");
        }

        Binder b = sibling(Scope.EMPTY);
        b.clause = "FROM";
        List<Expr> args = new ArrayList<>(f.args().stream().map(b::bind).toList());
        Type t = Type.INT4;
        for(Expr e : args) {
            t = e.type() == Type.UNKNOWN ? t : Arith.widen(t, e.type());
        }

        if(!t.isInteger() && t != Type.NUMERIC) {
            throw new SqlException(SqlException.UNDEFINED_FUNCTION, "function generate_series(" + t.sqlName + ") does not exist");
        }

        Type colType = t;
        args.replaceAll(e -> b.coerce(e, colType, -1));
        String alias = f.alias() == null ? "generate_series" : f.alias();
        String col = f.columns() != null && !f.columns().isEmpty() ? f.columns().get(0) : alias;
        Plan p = new Ops.Series(new Plan.OutCol(col, colType, -1), args);

        return absorb(b, new Rel(p, scopeOf(alias, p), null, null, null));
    }

    private static Plan.OutCol valuesColumn(Binder b, List<List<Expr>> rows, int i, List<String> names) {
        List<Expr> col = rows.stream().map(r -> r.get(i)).toList();
        Type t = b.commonType(col);
        for(List<Expr> r : rows) {
            r.set(i, b.coerce(r.get(i), t, -1));
        }

        String name = names != null && i < names.size() ? names.get(i) : "column" + (i + 1);

        return new Plan.OutCol(name, t, -1);
    }

    private Rel outerJoin(Ast.Join j) {
        Binder lb = sibling(Scope.EMPTY);
        Plan lp = absorb(lb, lb.fromList(List.of(j.left()), null, false));
        Binder rb = sibling(Scope.EMPTY);
        Plan rp = absorb(rb, rb.fromList(List.of(j.right()), null, false));
        Binder jb = sibling(lb.scope.concat(rb.scope));
        List<Ast.Node> conds = new ArrayList<>(conjuncts(j.on()));
        int[] offs = { 0, lb.scope.width(), lb.scope.width() + rb.scope.width() };
        if(j.using() != null && !j.using().isEmpty()) {
            jb.resolveUsings(List.of(new Using(0, 1, 2, j.using())), offs, conds);
        }

        boolean keepLeft = j.type() == Ast.JoinType.LEFT || j.type() == Ast.JoinType.FULL;
        boolean keepRight = j.type() == Ast.JoinType.RIGHT || j.type() == Ast.JoinType.FULL;
        Rel right = new Rel(rp, rb.scope, null, null, null);
        Plan p = jb.join(lp, right, lb.scope.width(), conds, keepLeft, keepRight);

        return absorb(jb, new Rel(p, jb.scope, null, null, null));
    }

    private Plan join(Plan left, Rel right, int off, List<Ast.Node> conds, boolean keepLeft, boolean keepRight) {
        List<Expr> lkeys = new ArrayList<>();
        List<Expr> rkeys = new ArrayList<>();
        List<Expr> residual = new ArrayList<>();
        clause = "JOIN/ON";
        for(Ast.Node c : conds) {
            if(!equiKey(c, right, off, lkeys, rkeys)) {
                residual.add(bool(bind(c)));
            }
        }

        clause = "WHERE";
        Expr cond = and(residual);
        if(lkeys.isEmpty()) {
            return new Ops.NestedLoop(left, right.plan(), keepLeft, keepRight, cond);
        }

        return new Ops.HashJoin(left, right.plan(), keepLeft, keepRight, cond, lkeys, rkeys);
    }

    private boolean equiKey(Ast.Node c, Rel right, int off, List<Expr> lkeys, List<Expr> rkeys) {
        if(!(c instanceof Ast.Binary b) || !b.op().equals("=")) {
            return false;
        }

        BitSet a = refs(b.left());
        BitSet z = refs(b.right());
        boolean straight = onlyBelow(a, off) && onlyFrom(z, off);
        boolean swapped = onlyBelow(z, off) && onlyFrom(a, off);
        if(!straight && !swapped) {
            return false;
        }

        Ast.Node ln = straight ? b.left() : b.right();
        Ast.Node rn = straight ? b.right() : b.left();
        Binder rb = sibling(right.scope());
        Expr[] p = unify(bind(ln), absorb(rb, rb.bind(rn)), "=");
        Type t = commonType(List.of(p[0], p[1]));
        lkeys.add(cast(p[0], t, -1, false));
        rkeys.add(cast(p[1], t, -1, false));

        return true;
    }

    private static boolean onlyBelow(BitSet s, int off) {
        return !s.isEmpty() && s.nextSetBit(off) < 0;
    }

    private static boolean onlyFrom(BitSet s, int off) {
        return !s.isEmpty() && s.nextSetBit(0) >= off;
    }

    private record Cand(int col, String op, Expr val, Expr src, boolean exact) {
    }

    private record Choice(Index index, List<Expr> eq, Cand lo, Cand hi, int score, List<Expr> covered) {
    }

    private Plan baseScan(Rel r, boolean withTid) {
        Binder b = sibling(r.scope());
        List<Expr> bound = r.conds().stream().map(c -> b.bool(b.bind(c))).toList();
        absorb(b, null);
        Table t = r.table();
        Type[] types = basalt.Database.types(t);
        List<Expr> conjuncts = new ArrayList<>();
        bound.forEach(e -> flatAnd(e, conjuncts));
        Choice best = chooseIndex(t, conjuncts);
        if(best == null) {
            Expr filter = and(conjuncts);
            Scans.SeqScan s = new Scans.SeqScan(t, types, r.need(), withTid);
            s.filter = filter;

            return s;
        }

        Expr lo = best.lo() == null ? null : best.lo().val();
        Expr hi = best.hi() == null ? null : best.hi().val();
        boolean loInc = best.lo() == null || best.lo().op().equals(">=");
        boolean hiInc = best.hi() == null || best.hi().op().equals("<=");
        Scans.IndexScan s = new Scans.IndexScan(t, best.index(), types, r.need(), withTid, best.eq(), lo, loInc, hi, hiInc);
        List<Expr> rest = new ArrayList<>(conjuncts);
        rest.removeIf(e -> best.covered().stream().anyMatch(c -> c == e));
        s.filter = and(rest);

        return s;
    }

    private static void flatAnd(Expr e, List<Expr> out) {
        if(e instanceof Expr.And a) {
            a.args().forEach(x -> flatAnd(x, out));
            return;
        }

        out.add(e);
    }

    private static List<Cand> candidates(List<Expr> conjuncts) {
        List<Cand> out = new ArrayList<>();
        for(Expr e : conjuncts) {
            if(e instanceof Expr.Cmp c && !c.op().equals("<>")) {
                addCand(c, c.l(), c.r(), c.op(), out);
                addCand(c, c.r(), c.l(), flip(c.op()), out);
            }
        }

        return out;
    }

    private static void addCand(Expr src, Expr col, Expr val, String op, List<Cand> out) {
        if(col instanceof Expr.Col c && val.isConst() && keyCompatible(c.type(), val.type())) {
            out.add(new Cand(c.index(), op, val, src, exact(c.type(), val.type(), op)));
        }
    }

    private static boolean exact(Type col, Type val, String op) {
        if(col.isText()) {
            return op.equals("=") && val.isText();
        }

        return col == val;
    }

    private static String flip(String op) {
        return switch(op) {
            case "<" -> ">";
            case "<=" -> ">=";
            case ">" -> "<";
            case ">=" -> "<=";
            default -> op;
        };
    }

    private static boolean keyCompatible(Type col, Type val) {
        if(col == Type.NUMERIC || col == Type.BPCHAR) {
            return false;
        }

        if(col.isInteger() && val.isInteger()) {
            return true;
        }

        if((col == Type.TEXT || col == Type.VARCHAR) && (val == Type.TEXT || val == Type.VARCHAR)) {
            return true;
        }

        return col == val;
    }

    private static Choice chooseIndex(Table t, List<Expr> conjuncts) {
        List<Cand> cands = candidates(conjuncts);
        if(cands.isEmpty()) {
            return null;
        }

        Choice best = null;
        for(Index ix : t.indexes()) {
            Choice c = evaluate(ix, cands);
            if(c != null && (best == null || c.score() > best.score())) {
                best = c;
            }
        }

        return best;
    }

    private static Cand find(List<Cand> cands, int col, String... ops) {
        for(Cand c : cands) {
            if(c.col() == col && List.of(ops).contains(c.op())) {
                return c;
            }
        }

        return null;
    }

    private static Choice evaluate(Index ix, List<Cand> cands) {
        int[] cols = ix.columns();
        List<Expr> eq = new ArrayList<>();
        List<Cand> used = new ArrayList<>();
        int pos = 0;
        while(pos < cols.length) {
            Cand m = find(cands, cols[pos], "=");
            if(m == null) {
                break;
            }

            eq.add(m.val());
            used.add(m);
            pos++;
        }

        Cand lo = pos < cols.length ? find(cands, cols[pos], ">", ">=") : null;
        Cand hi = pos < cols.length ? find(cands, cols[pos], "<", "<=") : null;
        used.add(lo);
        used.add(hi);
        List<Expr> covered = used.stream().filter(c -> c != null && c.exact()).map(Cand::src).toList();
        int score = eq.size() * 10 + (lo != null ? 3 : 0) + (hi != null ? 3 : 0);
        if(score == 0) {
            return null;
        }

        if(ix.unique() && eq.size() == cols.length) {
            score += 1000;
        }

        return new Choice(ix, eq, lo, hi, score, covered);
    }
}
