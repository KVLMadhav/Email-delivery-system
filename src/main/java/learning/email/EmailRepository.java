package learning.email;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * All SQL lives here, and nothing else does. Every method takes the Connection it should use,
 * so the caller (service or worker) decides which statements share one transaction.
 */
final class EmailRepository {

    /** A row from the suppressions table. */
    record Suppression(String email, String reason, String causedByEventId, String createdAt) {}

    /** A due delivery joined with the message it belongs to, ready to hand to the transport. */
    record Claimed(long deliveryId, String recipient, int attempts, String sender, String subject, String body) {}

    // ---------- messages and deliveries ----------

    void insertMessage(Connection c, UUID id, String sender, String subject, String body) throws SQLException {
        String sql = "INSERT INTO messages (id, sender, subject, body) VALUES (?, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, id);
            ps.setString(2, sender);
            ps.setString(3, subject);
            ps.setString(4, body);
            ps.executeUpdate();
        }
    }

    void insertDelivery(Connection c, UUID messageId, String recipient, String status, String detail,
                        int delaySeconds) throws SQLException {
        // The delay is added on the database clock, so app servers with slightly different
        // clocks cannot disagree about when a delivery is due.
        String sql = "INSERT INTO deliveries (message_id, recipient, status, detail, next_attempt_at) "
                + "VALUES (?, ?, ?, ?, now() + (? * interval '1 second'))";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, messageId);
            ps.setString(2, recipient);
            ps.setString(3, status);
            ps.setString(4, detail);
            ps.setInt(5, delaySeconds);
            ps.executeUpdate();
        }
    }

    Optional<Models.MessageView> loadMessage(Connection c, UUID id) throws SQLException {
        Models.MessageView header = null;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT sender, subject, created_at FROM messages WHERE id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    header = new Models.MessageView(id, rs.getString("sender"), rs.getString("subject"),
                            rs.getTimestamp("created_at").toInstant().toString(), List.of());
                }
            }
        }
        if (header == null) {
            return Optional.empty();
        }
        List<Models.DeliveryView> deliveries = new ArrayList<>();
        String sql = "SELECT id, recipient, status, attempts, detail, next_attempt_at, sent_at "
                + "FROM deliveries WHERE message_id = ? ORDER BY id";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp sentAt = rs.getTimestamp("sent_at");
                    deliveries.add(new Models.DeliveryView(
                            rs.getLong("id"), rs.getString("recipient"), rs.getString("status"),
                            rs.getInt("attempts"), rs.getString("detail"),
                            rs.getTimestamp("next_attempt_at").toInstant().toString(),
                            sentAt == null ? null : sentAt.toInstant().toString()));
                }
            }
        }
        return Optional.of(new Models.MessageView(header.id(), header.from(), header.subject(),
                header.createdAt(), deliveries));
    }

    // ---------- the queue ----------

    /**
     * Picks the oldest due delivery and locks its row for the rest of the transaction.
     *
     * FOR UPDATE locks the row so no other worker can take it.
     * SKIP LOCKED makes other workers walk past locked rows instead of waiting for them.
     * Together: many workers can share one table-as-queue and no two ever get the same row.
     */
    Optional<Claimed> claimNextDue(Connection c) throws SQLException {
        String sql = "SELECT d.id, d.recipient, d.attempts, m.sender, m.subject, m.body "
                + "FROM deliveries d JOIN messages m ON m.id = d.message_id "
                + "WHERE d.status = 'QUEUED' AND d.next_attempt_at <= now() "
                + "ORDER BY d.next_attempt_at, d.id "
                + "LIMIT 1 "
                + "FOR UPDATE OF d SKIP LOCKED";
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return Optional.empty();
            }
            return Optional.of(new Claimed(rs.getLong("id"), rs.getString("recipient"), rs.getInt("attempts"),
                    rs.getString("sender"), rs.getString("subject"), rs.getString("body")));
        }
    }

    void markSent(Connection c, long deliveryId, int attempts, String detail) throws SQLException {
        update(c, "UPDATE deliveries SET status = 'SENT', attempts = ?, detail = ?, sent_at = now(), "
                + "updated_at = now() WHERE id = ?", attempts, detail, deliveryId);
    }

    void markSuppressed(Connection c, long deliveryId, String detail) throws SQLException {
        update(c, "UPDATE deliveries SET status = 'SUPPRESSED', detail = ?, updated_at = now() WHERE id = ?",
                detail, deliveryId);
    }

    void markFailed(Connection c, long deliveryId, int attempts, String detail) throws SQLException {
        update(c, "UPDATE deliveries SET status = 'FAILED', attempts = ?, detail = ?, updated_at = now() "
                + "WHERE id = ?", attempts, detail, deliveryId);
    }

    void reschedule(Connection c, long deliveryId, int attempts, String detail, int delaySeconds) throws SQLException {
        update(c, "UPDATE deliveries SET attempts = ?, detail = ?, "
                + "next_attempt_at = now() + (? * interval '1 second'), updated_at = now() WHERE id = ?",
                attempts, detail, delaySeconds, deliveryId);
    }

    // ---------- suppression (the unique feature) ----------

    Optional<Suppression> findSuppression(Connection c, String email) throws SQLException {
        return Optional.ofNullable(findSuppressions(c, List.of(email)).get(email));
    }

    /** One query for a whole recipient list, so a 50-recipient message costs one lookup, not 50. */
    Map<String, Suppression> findSuppressions(Connection c, Collection<String> emails) throws SQLException {
        Map<String, Suppression> found = new HashMap<>();
        String sql = "SELECT email, reason, caused_by_event_id, created_at FROM suppressions WHERE email = ANY (?)";
        Array emailArray = c.createArrayOf("text", emails.toArray());
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setArray(1, emailArray);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.put(rs.getString("email"), new Suppression(rs.getString("email"), rs.getString("reason"),
                            rs.getString("caused_by_event_id"), rs.getTimestamp("created_at").toInstant().toString()));
                }
            }
        } finally {
            emailArray.free();
        }
        return found;
    }

    /**
     * Takes a lock that is held until the transaction ends and is keyed by the email address.
     * Two bounce reports for the same address now run one after the other. Without it, two
     * reports could each count "2 soft bounces", neither see the third, and nobody suppresses.
     * The lock is advisory: PostgreSQL does not attach it to any row, it only makes callers who
     * ask for the same key wait for each other. Different addresses never block each other.
     */
    void lockAddress(Connection c, String email) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
            ps.setString(1, email);
            ps.execute();
        }
    }

    /** Returns false when this eventId was already stored (the provider re-sent it). */
    boolean insertBounceEvent(Connection c, String eventId, String email, String type, String detail)
            throws SQLException {
        String sql = "INSERT INTO bounce_events (event_id, email, type, detail) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (event_id) DO NOTHING";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, eventId);
            ps.setString(2, email);
            ps.setString(3, type);
            ps.setString(4, detail);
            return ps.executeUpdate() == 1;
        }
    }

    int countRecentSoftBounces(Connection c, String email, int windowDays) throws SQLException {
        String sql = "SELECT count(*) FROM bounce_events WHERE email = ? AND type = 'SOFT_BOUNCE' "
                + "AND received_at > now() - make_interval(days => ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, email);
            ps.setInt(2, windowDays);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** If the address is already suppressed we keep the ORIGINAL reason and event. */
    void insertSuppression(Connection c, String email, String reason, String eventId) throws SQLException {
        String sql = "INSERT INTO suppressions (email, reason, caused_by_event_id) VALUES (?, ?, ?) "
                + "ON CONFLICT (email) DO NOTHING";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, email);
            ps.setString(2, reason);
            ps.setString(3, eventId);
            ps.executeUpdate();
        }
    }

    // ---------- small helper ----------

    private static void update(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }
}
