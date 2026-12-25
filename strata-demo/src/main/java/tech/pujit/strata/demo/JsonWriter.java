package tech.pujit.strata.demo;

/** Minimal zero-dependency JSON writer with strict string escaping and finite-number checks. */
public final class JsonWriter {

    private final StringBuilder sb = new StringBuilder(256);
    private long commaMask;
    private int depth = -1;

    public JsonWriter begin(char openBraceOrBracket) {
        commaIfNeeded();
        sb.append(openBraceOrBracket);
        depth++;
        if (depth < 64) {
            commaMask &= ~(1L << depth);
        }
        return this;
    }

    public JsonWriter end(char closeBraceOrBracket) {
        sb.append(closeBraceOrBracket);
        depth--;
        return this;
    }

    public JsonWriter key(String name) {
        commaIfNeeded();
        appendEscaped(name);
        sb.append(':');
        if (depth >= 0 && depth < 64) {
            commaMask &= ~(1L << depth);
        }
        return this;
    }

    public JsonWriter kv(String name, String value) {
        return value == null ? key(name).raw("null") : key(name).str(value);
    }

    public JsonWriter kv(String name, long value) {
        return key(name).raw(Long.toString(value));
    }

    public JsonWriter kv(String name, double value) {
        return key(name).num(value);
    }

    public JsonWriter kv(String name, boolean value) {
        return key(name).raw(Boolean.toString(value));
    }

    public JsonWriter str(String value) {
        commaIfNeeded();
        appendEscaped(value);
        return this;
    }

    public JsonWriter num(double value) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("Non-finite number in JSON: " + value);
        }
        commaIfNeeded();
        sb.append(value);
        return this;
    }

    public JsonWriter raw(String literal) {
        commaIfNeeded();
        sb.append(literal);
        return this;
    }

    @Override
    public String toString() {
        return sb.toString();
    }

    private void commaIfNeeded() {
        if (depth >= 0 && depth < 64) {
            long bit = 1L << depth;
            if ((commaMask & bit) != 0L) {
                sb.append(',');
            }
            commaMask |= bit;
        }
    }

    private void appendEscaped(String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c < 0x20 ? String.format("\\u%04x", (int) c) : c);
            }
        }
        sb.append('"');
    }
}
