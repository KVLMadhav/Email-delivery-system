package learning.email;

/**
 * The suppression rule, kept free of SQL and HTTP so it is easy to read and to unit test.
 *
 * Why these rules exist: mailbox providers (Gmail, Outlook...) judge a sender by how often its
 * mail bounces or gets reported as spam. Keep mailing dead or angry addresses and the provider
 * starts putting ALL of our customers' mail in spam. So we stop mailing them.
 */
final class SuppressionPolicy {

    private SuppressionPolicy() {}

    enum EventType { HARD_BOUNCE, SOFT_BOUNCE, COMPLAINT }

    /** Three soft bounces inside the window means the address is not healthy. */
    static final int SOFT_BOUNCE_LIMIT = 3;
    static final int WINDOW_DAYS = 7;

    record Decision(boolean suppress, String reason) {
        static final Decision NO = new Decision(false, null);
    }

    /**
     * @param softBouncesInWindow soft bounces for this address in the window, counting the event being decided
     */
    static Decision decide(EventType type, int softBouncesInWindow) {
        switch (type) {
            // The mailbox does not exist, or the person said "this is spam". One strike is enough:
            // retrying later cannot fix either one.
            case HARD_BOUNCE:
                return new Decision(true, "HARD_BOUNCE");
            case COMPLAINT:
                return new Decision(true, "COMPLAINT");
            // Mailbox full, server busy... can be temporary, so we give it a few chances.
            case SOFT_BOUNCE:
                return softBouncesInWindow >= SOFT_BOUNCE_LIMIT
                        ? new Decision(true, "SOFT_BOUNCE_LIMIT")
                        : Decision.NO;
            default:
                throw new IllegalStateException("Unhandled event type " + type);
        }
    }
}
