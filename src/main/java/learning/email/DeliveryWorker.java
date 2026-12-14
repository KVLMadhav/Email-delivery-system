package learning.email;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Background threads that take QUEUED deliveries from PostgreSQL and send them.
 * The queue is just the deliveries table, which means "accepted" and "queued" can never
 * disagree: they are the same row, saved in the same transaction.
 */
final class DeliveryWorker {

    /** After this many failed tries a delivery is given up on. */
    static final int MAX_ATTEMPTS = 4;

    private final Db db;
    private final EmailRepository repo;
    private final EmailService service;
    private final MailTransport transport;
    private final int retryBaseSeconds;
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running = true;

    DeliveryWorker(Db db, EmailRepository repo, EmailService service, MailTransport transport, int retryBaseSeconds) {
        this.db = db;
        this.repo = repo;
        this.service = service;
        this.transport = transport;
        this.retryBaseSeconds = retryBaseSeconds;
    }

    void start(int threadCount, long pollMillis) {
        for (int i = 1; i <= threadCount; i++) {
            Thread t = new Thread(() -> loop(pollMillis), "delivery-worker-" + i);
            // Daemon threads never keep the JVM alive on their own; Main's shutdown hook calls stop().
            t.setDaemon(true);
            threads.add(t);
            t.start();
        }
    }

    void stop() {
        running = false;
        threads.forEach(Thread::interrupt);
    }

    private void loop(long pollMillis) {
        while (running) {
            try {
                // Keep going while there is work; sleep only when the queue is empty.
                if (!processOne()) {
                    Thread.sleep(pollMillis);
                }
            } catch (InterruptedException e) {
                return;
            } catch (SQLException | RuntimeException e) {
                // The database being down must not kill the worker. Log it, wait, try again.
                System.err.println("[worker] " + Thread.currentThread().getName() + " problem: " + e.getMessage());
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    /**
     * Handles at most one delivery. Returns true if it found one, false if the queue was empty.
     * Public to the package so tests can drive the worker one step at a time.
     *
     * Everything below runs in ONE transaction, which gives us the crash story for free:
     * if the process dies before COMMIT, PostgreSQL rolls back, the row is unlocked and still
     * QUEUED, and another worker picks it up. The cost: the row stays locked while we talk to
     * the mail server. Fine for a demo, a known limit for real SMTP (see the guide, Part 10).
     */
    boolean processOne() throws SQLException {
        return db.inTransaction(c -> {
            var claimed = repo.claimNextDue(c);
            if (claimed.isEmpty()) {
                return false;
            }
            EmailRepository.Claimed d = claimed.get();

            // CHECKPOINT 2 of the suppression feature. The message may have waited in the queue
            // for minutes or hours; a bounce could have been reported since we accepted it.
            // Looking again right before sending is what makes the rule trustworthy.
            var suppression = repo.findSuppression(c, d.recipient());
            if (suppression.isPresent()) {
                repo.markSuppressed(c, d.deliveryId(), "suppressed: " + suppression.get().reason());
                System.out.println("[worker] skipped " + d.recipient() + " (suppressed: " + suppression.get().reason() + ")");
                return true;
            }

            MailTransport.Result result = transport.send(d.sender(), d.recipient(), d.subject(), d.body());
            int attempts = d.attempts() + 1;

            switch (result.outcome()) {
                case ACCEPTED:
                    repo.markSent(c, d.deliveryId(), attempts, result.detail());
                    break;

                case PERMANENT_FAILURE:
                    // The provider says this mailbox will never work. Fail the delivery and record
                    // a hard bounce in the same transaction. The event id is derived from the
                    // delivery id, so even a replay could not create a second event.
                    repo.markFailed(c, d.deliveryId(), attempts, result.detail());
                    service.recordBounce(c, "delivery-" + d.deliveryId() + "-permanent",
                            SuppressionPolicy.EventType.HARD_BOUNCE, d.recipient(), result.detail());
                    break;

                case TEMPORARY_FAILURE:
                    if (attempts >= MAX_ATTEMPTS) {
                        // Out of retries. One more strike against this address.
                        repo.markFailed(c, d.deliveryId(), attempts, result.detail());
                        service.recordBounce(c, "delivery-" + d.deliveryId() + "-gave-up",
                                SuppressionPolicy.EventType.SOFT_BOUNCE, d.recipient(), result.detail());
                    } else {
                        // Exponential backoff: wait base, 2*base, 4*base... so a struggling
                        // mail server is not hammered while it recovers.
                        int delay = retryBaseSeconds * (1 << (attempts - 1));
                        repo.reschedule(c, d.deliveryId(), attempts, result.detail(), delay);
                    }
                    break;
            }
            return true;
        });
    }
}
