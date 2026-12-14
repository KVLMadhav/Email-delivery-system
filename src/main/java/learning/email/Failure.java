package learning.email;

import java.sql.SQLException;

/**
 * An error we want to show the caller as a clean JSON response.
 * Business rules throw this; Api.java turns it into an HTTP status and body.
 */
final class Failure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    final int status;
    final String code;

    Failure(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static Failure badRequest(String code, String message) {
        return new Failure(400, code, message);
    }

    static Failure notFound(String code, String message) {
        return new Failure(404, code, message);
    }

    /**
     * Connection problems (SQLState class 08) and "server is shutting down" (57P01) mean
     * "try again later", so they become 503. Everything else is our bug and becomes 500.
     * Either way the caller never sees SQL text or stack traces.
     */
    static Failure fromSql(SQLException e) {
        String state = e.getSQLState();
        boolean unavailable = state != null && (state.startsWith("08") || state.equals("57P01"));
        if (unavailable) {
            return new Failure(503, "DATABASE_UNAVAILABLE", "The database is not reachable right now. Try again shortly.");
        }
        return new Failure(500, "INTERNAL_ERROR", "Something went wrong on our side.");
    }
}
