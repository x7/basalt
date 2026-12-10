package basalt.exec;

import basalt.types.Type;
import basalt.types.Values;

import java.util.List;

final class Deparse {
    private Deparse() {
    }

    static String cond(Expr e) {
        return "(" + text(e) + ")";
    }

    static String conds(List<String> parts) {
        if(parts.size() == 1) {
            return "(" + parts.get(0) + ")";
        }

        return "((" + String.join(") AND (", parts) + "))";
    }

    static String text(Expr e) {
        return switch(e) {
            case Expr.Const c -> literal(c);
            case Expr.Param p -> "$" + (p.index() + 1);
            case Expr.Col c -> c.name();
            case Expr.Cast c -> "(" + text(c.arg()) + ")::" + c.type().sqlName;
            case Expr.Arith a -> wrap(a.l()) + " " + a.op() + " " + wrap(a.r());
            case Expr.Neg n -> "-" + wrap(n.arg());
            case Expr.Cmp c -> wrap(c.l()) + " " + c.op() + " " + wrap(c.r());
            case Expr.Distinct d -> wrap(d.l()) + (d.not() ? " IS NOT DISTINCT FROM " : " IS DISTINCT FROM ") + wrap(d.r());
            case Expr.And a -> join(a.args(), " AND ");
            case Expr.Or o -> join(o.args(), " OR ");
            case Expr.Not n -> "NOT " + wrap(n.arg());
            case Expr.IsNull n -> wrap(n.arg()) + (n.not() ? " IS NOT NULL" : " IS NULL");
            case Expr.IsBool b -> wrap(b.arg()) + " IS " + (b.not() ? "NOT " : "") + (b.value() ? "TRUE" : "FALSE");
            case Expr.Like l -> wrap(l.arg) + " " + (l.not ? "!" : "") + (l.ci ? "~~*" : "~~") + " " + wrap(l.pattern);
            case Expr.InList in -> wrap(in.arg) + (in.not ? " <> ALL (" : " = ANY (") + list(in.items) + ")";
            case Expr.Concat c -> wrap(c.l()) + " || " + wrap(c.r());
            case Expr.Call c -> c.fn().name() + "(" + list(c.args()) + ")";
            case Expr.SubSelect s -> "(SubPlan)";
            default -> "?";
        };
    }

    private static String wrap(Expr e) {
        boolean bare = e instanceof Expr.Const || e instanceof Expr.Param || e instanceof Expr.Col || e instanceof Expr.Call || e instanceof Expr.Cast;

        return bare ? text(e) : "(" + text(e) + ")";
    }

    private static String join(List<Expr> args, String sep) {
        return String.join(sep, args.stream().map(Deparse::wrap).toList());
    }

    private static String list(List<Expr> args) {
        return String.join(", ", args.stream().map(Deparse::text).toList());
    }

    private static String literal(Expr.Const c) {
        if(c.value() == null) {
            return "NULL";
        }

        String v = Values.format(c.value(), c.type());
        if(c.type() == Type.BOOL) {
            return v.equals("t") ? "true" : "false";
        }

        if(c.type().isNumeric() && !v.startsWith("-")) {
            return v;
        }

        return "'" + v.replace("'", "''") + "'::" + c.type().sqlName;
    }
}
