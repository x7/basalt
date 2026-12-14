package basalt.sql;

import basalt.types.Type;

import java.util.List;

public final class Ast {
    private Ast() {
    }

    public sealed interface Node permits Literal, Param, ColumnRef, Star, Unary, Binary, IsNull, IsBool, Between, InList,
        InSubquery, Exists, ScalarSubquery, FuncCall, Cast, Case {
    }

    public record Literal(Object value, Type type) implements Node {
    }

    public record Param(int index) implements Node {
    }

    public record ColumnRef(String table, String column) implements Node {
    }

    public record Star(String table) implements Node {
    }

    public record Unary(String op, Node arg) implements Node {
    }

    public record Binary(String op, Node left, Node right) implements Node {
    }

    public record IsNull(Node arg, boolean not) implements Node {
    }

    public record IsBool(Node arg, boolean value, boolean not) implements Node {
    }

    public record Between(Node arg, Node lo, Node hi, boolean not, boolean symmetric) implements Node {
    }

    public record InList(Node arg, List<Node> items, boolean not) implements Node {
    }

    public record InSubquery(Node arg, Query query, boolean not) implements Node {
    }

    public record Exists(Query query, boolean not) implements Node {
    }

    public record ScalarSubquery(Query query) implements Node {
    }

    public record FuncCall(String name, List<Node> args, boolean star, boolean distinct, List<OrderItem> order, Node filter) implements Node {
        public FuncCall(String name, List<Node> args, boolean star, boolean distinct) {
            this(name, args, star, distinct, List.of(), null);
        }
    }

    public record Cast(Node arg, TypeName type) implements Node {
    }

    public record Case(Node operand, List<When> whens, Node otherwise) implements Node {
    }

    public record When(Node cond, Node result) {
    }

    public record TypeName(Type type, int typmod, boolean serial) {
    }

    public sealed interface Stmt permits Query, Insert, Update, Delete, CreateTable, DropTable, CreateIndex, DropIndex,
        AlterTable, Truncate, Begin, Commit, Rollback, SetVar, Show, Explain, Noop, Copy, Vacuum {
    }

    public sealed interface Query extends Stmt permits Select, SetOp, With {
    }

    public record Select(boolean distinct, List<SelectItem> items, List<FromItem> from, Node where, List<Node> groupBy,
                         Node having, List<OrderItem> orderBy, Node limit, Node offset) implements Query {
    }

    public record SetOp(String op, boolean all, Query left, Query right, List<OrderItem> orderBy, Node limit, Node offset) implements Query {
    }

    public record Cte(String name, List<String> columns, Query query) {
    }

    public record With(List<Cte> ctes, Query body) implements Query {
    }

    public record SelectItem(Node expr, String alias) {
    }

    public sealed interface FromItem permits TableRef, SubqueryRef, Join, ValuesRef, FuncRef {
    }

    public record TableRef(String schema, String name, String alias) implements FromItem {
    }

    public record SubqueryRef(Query query, String alias) implements FromItem {
    }

    public record FuncRef(String name, List<Node> args, String alias, List<String> columns) implements FromItem {
    }

    public record ValuesRef(List<List<Node>> rows, String alias, List<String> columns) implements FromItem {
    }

    public enum JoinType { INNER, LEFT, RIGHT, FULL, CROSS }

    public record Join(FromItem left, FromItem right, JoinType type, Node on, List<String> using) implements FromItem {
    }

    public record OrderItem(Node expr, boolean desc, Boolean nullsFirst) {
    }

    public record Insert(String table, List<String> columns, List<List<Node>> values, Query query, List<SelectItem> returning,
                         OnConflict onConflict) implements Stmt {
    }

    public record OnConflict(List<String> columns, List<Assign> updates, Node where) {
    }

    public record Assign(String column, Node value) {
    }

    public record Update(String table, String alias, List<Assign> sets, Node where, List<SelectItem> returning) implements Stmt {
    }

    public record Delete(String table, String alias, Node where, List<SelectItem> returning) implements Stmt {
    }

    public record ColumnDef(String name, TypeName type, boolean notNull, boolean primaryKey, boolean unique, Node defaultExpr,
                            String defaultSql, boolean identity) {
    }

    public record TableConstraint(String name, boolean primary, List<String> columns) {
    }

    public record CreateTable(String name, boolean ifNotExists, List<ColumnDef> columns, List<TableConstraint> constraints) implements Stmt {
    }

    public record DropTable(List<String> names, boolean ifExists) implements Stmt {
    }

    public record CreateIndex(String name, String table, List<String> columns, boolean unique, boolean ifNotExists) implements Stmt {
    }

    public record DropIndex(List<String> names, boolean ifExists) implements Stmt {
    }

    public sealed interface AlterAction permits AddColumn, AddConstraint, DropColumn, RenameTable, RenameColumn {
    }

    public record AddColumn(ColumnDef column, boolean ifNotExists) implements AlterAction {
    }

    public record AddConstraint(TableConstraint constraint) implements AlterAction {
    }

    public record DropColumn(String name, boolean ifExists) implements AlterAction {
    }

    public record RenameTable(String to) implements AlterAction {
    }

    public record RenameColumn(String from, String to) implements AlterAction {
    }

    public record AlterTable(String table, boolean ifExists, List<AlterAction> actions) implements Stmt {
    }

    public record Vacuum(List<String> tables) implements Stmt {
    }

    public record Truncate(List<String> tables) implements Stmt {
    }

    public record Begin(String isolation) implements Stmt {
    }

    public record Commit() implements Stmt {
    }

    public record Rollback() implements Stmt {
    }

    public record SetVar(String name, String value, boolean local) implements Stmt {
    }

    public record Show(String name) implements Stmt {
    }

    public record Explain(Stmt stmt, boolean analyze) implements Stmt {
    }

    public record Noop(String tag) implements Stmt {
    }

    public record Copy(String table, List<String> columns, boolean csv, boolean binary, char delimiter, boolean header, String nullText) implements Stmt {
    }
}
