package basalt.exec;

import basalt.types.Type;

import java.util.ArrayList;
import java.util.List;

public abstract class Plan {
    public record OutCol(String name, Type type, int typmod) {
    }

    public interface RowIter {
        Object[] next();

        default void close() {
        }
    }

    protected final List<OutCol> cols;

    protected Plan(List<OutCol> cols) {
        this.cols = cols;
    }

    public List<OutCol> cols() {
        return cols;
    }

    public int width() {
        return cols.size();
    }

    public abstract RowIter open(Ctx ctx);

    protected abstract String label();

    protected List<Plan> children() {
        return List.of();
    }

    protected List<String> details() {
        return List.of();
    }

    public List<Object[]> collect(Ctx ctx) {
        List<Object[]> out = new ArrayList<>();
        RowIter it = open(ctx);
        try {
            for(Object[] r = it.next(); r != null; r = it.next()) {
                out.add(r);
            }
        } finally {
            it.close();
        }

        return out;
    }

    public void explain(List<String> lines, int depth) {
        String pad = depth == 0 ? "" : " ".repeat(2 + 6 * (depth - 1)) + "->  ";
        lines.add(pad + label());
        String inner = " ".repeat(depth == 0 ? 2 : 2 + 6 * depth);
        for(String d : details()) {
            lines.add(inner + d);
        }

        for(Plan c : children()) {
            c.explain(lines, depth + 1);
        }
    }

    static RowIter of(List<Object[]> rows) {
        return new RowIter() {
            int pos;

            @Override
            public Object[] next() {
                return pos < rows.size() ? rows.get(pos++) : null;
            }
        };
    }

    static final RowIter EMPTY = () -> null;
}
