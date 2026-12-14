package learning.email;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/**
 * Opens connections and runs a unit of work either on its own or inside one transaction.
 * Repositories never decide where a transaction starts or ends; the service and the worker do,
 * by choosing read(...) or inTransaction(...).
 */
final class Db {

    @FunctionalInterface
    interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    private final String url;
    private final Properties properties = new Properties();

    Db(String url, String user, String password) {
        this.url = url;
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        // A dead database should fail a request in seconds, not hang a thread forever.
        properties.setProperty("connectTimeout", "3");
        properties.setProperty("socketTimeout", "30");
    }

    // A new connection per call is slow at high volume. A connection pool is the obvious
    // next step, but it would hide the transaction boundaries this project wants you to see.
    private Connection open() throws SQLException {
        return DriverManager.getConnection(url, properties);
    }

    /** Plain reads. Each statement commits on its own (auto-commit). */
    <T> T read(Work<T> work) throws SQLException {
        try (Connection connection = open()) {
            return work.run(connection);
        }
    }

    /**
     * Everything the work does commits together, or none of it does.
     * We stay on PostgreSQL's default isolation level (READ COMMITTED). The races in this
     * system are settled by row locks (SKIP LOCKED), unique keys and one advisory lock,
     * not by a stricter isolation level.
     */
    <T> T inTransaction(Work<T> work) throws SQLException {
        try (Connection connection = open()) {
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            }
        }
    }
}
