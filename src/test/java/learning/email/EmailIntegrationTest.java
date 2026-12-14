package learning.email;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Needs a real PostgreSQL with db/schema.sql already applied. It is skipped unless TEST_DB_URL is set:
 *   TEST_DB_URL=jdbc:postgresql://localhost:5432/email TEST_DB_USER=email TEST_DB_PASSWORD=learning-only mvn test
 * WARNING: it empties the tables. Point it at a throw-away database.
 */
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class EmailIntegrationTest {

    /** Records every send so tests can prove "this address was never contacted". */
    static final class RecordingTransport implements MailTransport {
        final List<String> sentTo = Collections.synchronizedList(new ArrayList<>());

        @Override
        public Result send(String from, String to, String subject, String body) {
            sentTo.add(to);
            return new Result(Outcome.ACCEPTED, "250 ok");
        }
    }

    /** Always answers the same way, so tests can force a bounce or a temporary failure. */
    static final class FixedTransport implements MailTransport {
        private final Outcome outcome;

        FixedTransport(Outcome outcome) {
            this.outcome = outcome;
        }

        @Override
        public Result send(String from, String to, String subject, String body) {
            return new Result(outcome, "scripted " + outcome);
        }
    }

    private Db db;
    private EmailRepository repo;
    private EmailService service;
    private RecordingTransport transport;
    private DeliveryWorker worker;

    @BeforeEach
    void setUp() throws SQLException {
        db = new Db(System.getenv("TEST_DB_URL"),
                System.getenv().getOrDefault("TEST_DB_USER", "email"),
                System.getenv().getOrDefault("TEST_DB_PASSWORD", "learning-only"));
        db.inTransaction(c -> {
            c.createStatement().execute("TRUNCATE deliveries, messages, suppressions, bounce_events RESTART IDENTITY");
            return null;
        });
        repo = new EmailRepository();
        service = new EmailService(db, repo);
        transport = new RecordingTransport();
        worker = new DeliveryWorker(db, repo, service, transport, 1);
    }

    private Models.SendRequest mail(String... to) {
        return new Models.SendRequest("shop@example.com", List.of(to), "Hello", "Body", null);
    }

    private Models.BounceReceipt report(String eventId, String type, String email) throws SQLException {
        return service.recordBounce(new Models.BounceRequest(eventId, type, email, "test"));
    }

    @Test
    void normalMessageIsQueuedThenSent() throws Exception {
        Models.SendReceipt receipt = service.send(mail("Ann@Example.com", "ann@example.com"));
        // The duplicate (different capitals) collapsed into one recipient.
        assertEquals(1, receipt.recipients().size());
        assertEquals("QUEUED", receipt.recipients().get(0).status());

        assertTrue(worker.processOne());
        assertFalse(worker.processOne()); // queue is now empty

        Models.DeliveryView d = service.getMessage(receipt.messageId()).deliveries().get(0);
        assertEquals("SENT", d.status());
        assertEquals(List.of("ann@example.com"), transport.sentTo);
    }

    @Test
    void hardBounceBlocksFutureMessagesAtAcceptTime() throws Exception {
        Models.BounceReceipt r = report("evt-1", "HARD_BOUNCE", "Gone@Example.com");
        assertTrue(r.suppressed());

        Models.SendReceipt receipt = service.send(mail("gone@example.com", "fine@example.com"));
        assertEquals("SUPPRESSED", receipt.recipients().get(0).status());
        assertEquals("QUEUED", receipt.recipients().get(1).status());

        while (worker.processOne()) { /* drain */ }
        assertEquals(List.of("fine@example.com"), transport.sentTo);
    }

    @Test
    void bounceAfterQueueingIsCaughtAtDispatchTime() throws Exception {
        // Accepted while the address was still healthy...
        Models.SendReceipt receipt = service.send(mail("late@example.com"));
        assertEquals("QUEUED", receipt.recipients().get(0).status());

        // ...then a bounce is reported before the worker gets to it.
        report("evt-2", "COMPLAINT", "late@example.com");

        assertTrue(worker.processOne());
        assertEquals("SUPPRESSED", service.getMessage(receipt.messageId()).deliveries().get(0).status());
        assertTrue(transport.sentTo.isEmpty(), "must never contact a suppressed address");
    }

    @Test
    void duplicateEventIsIgnored() throws Exception {
        report("evt-3", "SOFT_BOUNCE", "dup@example.com");
        Models.BounceReceipt again = report("evt-3", "SOFT_BOUNCE", "dup@example.com");
        assertTrue(again.duplicate());
        assertEquals(1, again.softBouncesInWindow());
    }

    @Test
    void threeSoftBouncesSuppressEvenWhenTheyArriveTogether() throws Exception {
        report("soft-0", "SOFT_BOUNCE", "busy@example.com"); // one already on record
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Models.BounceReceipt>> results = new ArrayList<>();
        for (String id : List.of("soft-1", "soft-2")) {
            results.add(pool.submit(() -> {
                go.await();
                return report(id, "SOFT_BOUNCE", "busy@example.com");
            }));
        }
        go.countDown();
        for (Future<Models.BounceReceipt> f : results) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        // Without the per-address lock both reports could see "2" and neither would suppress.
        Models.SuppressionView s = service.getSuppression("busy@example.com");
        assertEquals("SOFT_BOUNCE_LIMIT", s.reason());
    }

    @Test
    void manyWorkersNeverSendTheSameDeliveryTwice() throws Exception {
        List<String> recipients = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            recipients.add("user" + i + "@example.com");
        }
        service.send(new Models.SendRequest("shop@example.com", recipients.subList(0, 15), "Hi", "Body", null));
        service.send(new Models.SendRequest("shop@example.com", recipients.subList(15, 30), "Hi", "Body", null));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> done = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            done.add(pool.submit(() -> {
                try {
                    while (worker.processOne()) { /* keep taking work */ }
                } catch (SQLException e) {
                    throw new RuntimeException(e);
                }
            }));
        }
        for (Future<?> f : done) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertEquals(30, transport.sentTo.size());
        assertEquals(30, new java.util.HashSet<>(transport.sentTo).size(), "no recipient got two emails");
    }

    @Test
    void permanentFailureFailsTheDeliveryAndSuppressesTheAddress() throws Exception {
        DeliveryWorker w = new DeliveryWorker(db, repo, service, new FixedTransport(MailTransport.Outcome.PERMANENT_FAILURE), 0);
        Models.SendReceipt receipt = service.send(mail("dead@example.com"));

        assertTrue(w.processOne());

        assertEquals("FAILED", service.getMessage(receipt.messageId()).deliveries().get(0).status());
        assertEquals("HARD_BOUNCE", service.getSuppression("dead@example.com").reason());
    }

    @Test
    void temporaryFailuresRetryThenGiveUpAndCountAsOneSoftBounce() throws Exception {
        // Retry delay of 0 seconds so the test does not have to wait between attempts.
        DeliveryWorker w = new DeliveryWorker(db, repo, service, new FixedTransport(MailTransport.Outcome.TEMPORARY_FAILURE), 0);
        Models.SendReceipt receipt = service.send(mail("full@example.com"));

        for (int i = 0; i < DeliveryWorker.MAX_ATTEMPTS; i++) {
            assertTrue(w.processOne());
        }
        assertFalse(w.processOne()); // nothing left: the delivery is FAILED now

        Models.DeliveryView d = service.getMessage(receipt.messageId()).deliveries().get(0);
        assertEquals("FAILED", d.status());
        assertEquals(DeliveryWorker.MAX_ATTEMPTS, d.attempts());
        // One soft bounce is only a warning: the address is not suppressed yet.
        assertThrows(Failure.class, () -> service.getSuppression("full@example.com"));
        assertEquals(2, report("another-soft", "SOFT_BOUNCE", "full@example.com").softBouncesInWindow());
    }

    @Test
    void validationErrorsAreReportedTogether() {
        Failure f = assertThrows(Failure.class,
                () -> service.send(new Models.SendRequest("nope", List.of("bad"), "", "", 99999)));
        assertEquals("VALIDATION_FAILED", f.code);
        assertTrue(f.getMessage().contains("from"));
        assertTrue(f.getMessage().contains("invalid recipient"));
    }

    @Test
    void unknownMessageIs404() {
        Failure f = assertThrows(Failure.class, () -> service.getMessage(UUID.randomUUID()));
        assertEquals(404, f.status);
    }

    @Test
    void tablesHaveTheIndexesTheDesignReliesOn() throws Exception {
        List<String> indexes = new ArrayList<>();
        db.read(c -> {
            ResultSet rs = c.createStatement().executeQuery("SELECT indexname FROM pg_indexes WHERE schemaname = 'public'");
            while (rs.next()) {
                indexes.add(rs.getString(1));
            }
            return null;
        });
        assertTrue(indexes.contains("deliveries_due_idx"));
        assertTrue(indexes.contains("bounce_events_email_time_idx"));
    }
}
