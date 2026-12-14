package learning.email;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Business rules live here: validation, "accept the message and decide who is suppressed",
 * and "record a bounce and decide whether to suppress". The service owns the transaction
 * boundaries; the repository only runs SQL.
 */
final class EmailService {

    static final int MAX_RECIPIENTS = 50;
    static final int MAX_DELAY_SECONDS = 3600;

    // Deliberately simple. The only real proof an address works is delivering to it.
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    private final Db db;
    private final EmailRepository repo;

    EmailService(Db db, EmailRepository repo) {
        this.db = db;
        this.repo = repo;
    }

    // ------------------------------------------------------------------
    // Core flow: accept a message
    // ------------------------------------------------------------------

    Models.SendReceipt send(Models.SendRequest req) throws SQLException {
        List<String> problems = new ArrayList<>();

        String from = normalizeOrNull(req.from());
        if (from == null) {
            problems.add("from must be a valid email address");
        }
        String subject = req.subject() == null ? "" : req.subject().strip();
        if (subject.isEmpty() || subject.length() > 200) {
            problems.add("subject must be 1 to 200 characters");
        }
        String body = req.body() == null ? "" : req.body();
        if (body.isBlank() || body.length() > 100_000) {
            problems.add("body must be 1 to 100000 characters");
        }
        int delay = req.sendAfterSeconds() == null ? 0 : req.sendAfterSeconds();
        if (delay < 0 || delay > MAX_DELAY_SECONDS) {
            problems.add("sendAfterSeconds must be between 0 and " + MAX_DELAY_SECONDS);
        }

        // LinkedHashSet removes duplicates (a@x.com listed twice, or A@X.com and a@x.com)
        // while keeping the order the caller gave us.
        Set<String> recipients = new LinkedHashSet<>();
        if (req.to() == null || req.to().isEmpty()) {
            problems.add("to must contain at least one address");
        } else {
            for (String raw : req.to()) {
                String address = normalizeOrNull(raw);
                if (address == null) {
                    problems.add("invalid recipient: " + raw);
                } else {
                    recipients.add(address);
                }
            }
            if (recipients.size() > MAX_RECIPIENTS) {
                problems.add("a message can have at most " + MAX_RECIPIENTS + " recipients");
            }
        }
        if (!problems.isEmpty()) {
            throw Failure.badRequest("VALIDATION_FAILED", String.join("; ", problems));
        }

        UUID messageId = UUID.randomUUID();
        final int firstAttemptDelay = delay;

        // One transaction: the message, the suppression check and every delivery row commit
        // together. A crash in the middle leaves nothing half-saved.
        List<Models.RecipientStatus> statuses = db.inTransaction(c -> {
            repo.insertMessage(c, messageId, from, subject, body);

            // CHECKPOINT 1 of the suppression feature: do not even queue mail for known-bad addresses.
            Map<String, EmailRepository.Suppression> blocked = repo.findSuppressions(c, recipients);

            List<Models.RecipientStatus> result = new ArrayList<>();
            for (String recipient : recipients) {
                EmailRepository.Suppression s = blocked.get(recipient);
                if (s != null) {
                    String detail = "suppressed: " + s.reason();
                    repo.insertDelivery(c, messageId, recipient, "SUPPRESSED", detail, 0);
                    result.add(new Models.RecipientStatus(recipient, "SUPPRESSED", detail));
                } else {
                    repo.insertDelivery(c, messageId, recipient, "QUEUED", null, firstAttemptDelay);
                    result.add(new Models.RecipientStatus(recipient, "QUEUED", null));
                }
            }
            return result;
        });
        return new Models.SendReceipt(messageId, "ACCEPTED", statuses);
    }

    Models.MessageView getMessage(UUID id) throws SQLException {
        return db.read(c -> repo.loadMessage(c, id))
                .orElseThrow(() -> Failure.notFound("MESSAGE_NOT_FOUND", "No message with id " + id));
    }

    // ------------------------------------------------------------------
    // The unique feature: bounce-aware suppression
    // ------------------------------------------------------------------

    /** Entry point for the webhook: validates, then runs the rule in its own transaction. */
    Models.BounceReceipt recordBounce(Models.BounceRequest req) throws SQLException {
        List<String> problems = new ArrayList<>();

        String eventId = req.eventId() == null ? "" : req.eventId().strip();
        if (eventId.isEmpty() || eventId.length() > 100) {
            problems.add("eventId must be 1 to 100 characters");
        }
        SuppressionPolicy.EventType type = null;
        try {
            type = SuppressionPolicy.EventType.valueOf(req.type() == null ? "" : req.type());
        } catch (IllegalArgumentException e) {
            problems.add("type must be one of HARD_BOUNCE, SOFT_BOUNCE, COMPLAINT");
        }
        String email = normalizeOrNull(req.email());
        if (email == null) {
            problems.add("email must be a valid email address");
        }
        String detail = req.detail();
        if (detail != null && detail.length() > 500) {
            problems.add("detail must be at most 500 characters");
        }
        if (!problems.isEmpty()) {
            throw Failure.badRequest("VALIDATION_FAILED", String.join("; ", problems));
        }

        final SuppressionPolicy.EventType eventType = type;
        return db.inTransaction(c -> recordBounce(c, eventId, eventType, email, detail));
    }

    /**
     * The rule itself. It takes a Connection so the delivery worker can call it inside ITS
     * transaction: "mark this delivery FAILED" and "record the bounce" then commit together.
     *
     * Steps: lock the address, store the event once, count soft bounces, apply the policy.
     */
    Models.BounceReceipt recordBounce(Connection c, String eventId, SuppressionPolicy.EventType type,
                                      String email, String detail) throws SQLException {
        // Serialize all work for this address. Needed so that two soft-bounce reports arriving
        // together cannot both stop at "only 2 so far".
        repo.lockAddress(c, email);

        boolean firstTime = repo.insertBounceEvent(c, eventId, email, type.name(), detail);
        int softBounces = repo.countRecentSoftBounces(c, email, SuppressionPolicy.WINDOW_DAYS);

        // A replayed event must not run the rule again: same event, same effect, once.
        if (firstTime) {
            SuppressionPolicy.Decision decision = SuppressionPolicy.decide(type, softBounces);
            if (decision.suppress()) {
                repo.insertSuppression(c, email, decision.reason(), eventId);
            }
        }

        var suppression = repo.findSuppression(c, email);
        return new Models.BounceReceipt(eventId, !firstTime, suppression.isPresent(),
                suppression.map(EmailRepository.Suppression::reason).orElse(null), softBounces);
    }

    Models.SuppressionView getSuppression(String rawEmail) throws SQLException {
        String email = normalizeOrNull(rawEmail);
        if (email == null) {
            throw Failure.badRequest("VALIDATION_FAILED", "email must be a valid email address");
        }
        return db.read(c -> repo.findSuppression(c, email))
                .map(s -> new Models.SuppressionView(s.email(), s.reason(), s.causedByEventId(), s.createdAt()))
                .orElseThrow(() -> Failure.notFound("NOT_SUPPRESSED", email + " is not suppressed"));
    }

    // ------------------------------------------------------------------

    /**
     * Trims and lower-cases, then checks the shape. Returns null when it is not an address.
     * Strictly speaking the part before @ can be case-sensitive; in practice almost no
     * provider treats it that way, and treating "Bob@x.com" and "bob@x.com" as different
     * would let a suppressed address sneak through by changing capitals.
     */
    static String normalizeOrNull(String raw) {
        if (raw == null) {
            return null;
        }
        String email = raw.strip().toLowerCase(Locale.ROOT);
        if (email.length() < 3 || email.length() > 254 || !EMAIL.matcher(email).matches()) {
            return null;
        }
        return email;
    }
}
