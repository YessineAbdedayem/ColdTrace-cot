package tn.supcom.coldtrace.tests.support;

/**
 * Runs mongosh inside the phase-a mongo container and returns the result as JSON text, replacing the
 * former mongo() helper. The expression is evaluated and printed as JSON.stringify(...) so the Java
 * side can parse it.
 */
public final class Mongo {

    private final Compose compose;

    public Mongo(Compose compose) {
        this.compose = compose;
    }

    /** Evaluates a JavaScript expression against mongodb://mongo/coldtrace and returns its JSON text. */
    public String eval(String expression) {
        String out = compose.exec("mongo", "mongosh", "mongodb://mongo/coldtrace", "--quiet",
                "--eval", "print(JSON.stringify(" + expression + "))").trim();
        String[] lines = out.split("\\R");
        return lines[lines.length - 1].trim();
    }

    public long countDocuments(String filterExpression) {
        return Long.parseLong(eval("db.measurements.countDocuments(" + filterExpression + ")"));
    }

    public long countByMsgId(String msgId) {
        return countDocuments("{msgId:" + quote(msgId) + "}");
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
