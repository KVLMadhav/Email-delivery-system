package learning.email;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import learning.email.SuppressionPolicy.Decision;
import learning.email.SuppressionPolicy.EventType;
import org.junit.jupiter.api.Test;

/** Pure rule tests: no database, so they run during "docker build" too. */
class SuppressionPolicyTest {

    @Test
    void oneHardBounceSuppresses() {
        Decision d = SuppressionPolicy.decide(EventType.HARD_BOUNCE, 0);
        assertTrue(d.suppress());
        assertEquals("HARD_BOUNCE", d.reason());
    }

    @Test
    void oneComplaintSuppresses() {
        assertEquals("COMPLAINT", SuppressionPolicy.decide(EventType.COMPLAINT, 0).reason());
    }

    @Test
    void softBouncesAreForgivenUntilTheLimit() {
        assertFalse(SuppressionPolicy.decide(EventType.SOFT_BOUNCE, 1).suppress());
        assertFalse(SuppressionPolicy.decide(EventType.SOFT_BOUNCE, 2).suppress());
        Decision third = SuppressionPolicy.decide(EventType.SOFT_BOUNCE, 3);
        assertTrue(third.suppress());
        assertEquals("SOFT_BOUNCE_LIMIT", third.reason());
    }

    @Test
    void addressesAreNormalizedBeforeAnyCheck() {
        assertEquals("bob@example.com", EmailService.normalizeOrNull("  Bob@Example.COM "));
    }

    @Test
    void badAddressesAreRejected() {
        assertNull(EmailService.normalizeOrNull("not-an-email"));
        assertNull(EmailService.normalizeOrNull("a@b"));
        assertNull(EmailService.normalizeOrNull("two words@x.com"));
        assertNull(EmailService.normalizeOrNull(null));
    }
}
