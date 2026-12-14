package learning.email;

import java.util.List;
import java.util.UUID;

/**
 * Plain data shapes: what comes in as JSON and what goes out as JSON.
 * Times are sent as ISO-8601 strings so we do not need any extra Jackson modules.
 */
final class Models {

    private Models() {}

    // ---- requests ----

    /** POST /messages. sendAfterSeconds is optional; it delays the first attempt. */
    record SendRequest(String from, List<String> to, String subject, String body, Integer sendAfterSeconds) {}

    /** POST /webhooks/bounces. type is HARD_BOUNCE, SOFT_BOUNCE or COMPLAINT. */
    record BounceRequest(String eventId, String type, String email, String detail) {}

    // ---- responses ----

    /** What we decided for one recipient at the moment the message was accepted. */
    record RecipientStatus(String recipient, String status, String detail) {}

    record SendReceipt(UUID messageId, String status, List<RecipientStatus> recipients) {}

    record DeliveryView(long id, String recipient, String status, int attempts, String detail,
                        String nextAttemptAt, String sentAt) {}

    record MessageView(UUID id, String from, String subject, String createdAt, List<DeliveryView> deliveries) {}

    /**
     * Result of reporting a bounce. duplicate=true means we had already seen this eventId
     * and changed nothing. softBouncesInWindow counts events of the last 7 days, including this one.
     */
    record BounceReceipt(String eventId, boolean duplicate, boolean suppressed,
                         String suppressionReason, int softBouncesInWindow) {}

    record SuppressionView(String email, String reason, String causedByEventId, String createdAt) {}

    record ErrorBody(String code, String message) {}
}
