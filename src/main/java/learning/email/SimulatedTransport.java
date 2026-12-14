package learning.email;

import java.util.Locale;

/**
 * A pretend mail server so the demo needs no real SMTP account and never emails a real person.
 * The recipient's domain decides what happens, which makes every scenario repeatable.
 */
final class SimulatedTransport implements MailTransport {

    private final long delayMillis;

    SimulatedTransport(long delayMillis) {
        this.delayMillis = delayMillis;
    }

    @Override
    public Result send(String from, String to, String subject, String body) {
        // Real network calls are slow. The pause also makes it easier to watch two workers
        // share the queue in the logs.
        try {
            Thread.sleep(delayMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(Outcome.TEMPORARY_FAILURE, "451 interrupted while sending");
        }

        String domain = to.substring(to.indexOf('@') + 1).toLowerCase(Locale.ROOT);
        Result result;
        if (domain.equals("hardbounce.test")) {
            result = new Result(Outcome.PERMANENT_FAILURE, "550 5.1.1 mailbox does not exist");
        } else if (domain.equals("softbounce.test")) {
            result = new Result(Outcome.TEMPORARY_FAILURE, "452 4.2.2 mailbox is full");
        } else {
            result = new Result(Outcome.ACCEPTED, "250 accepted");
        }
        System.out.println("[smtp-simulator] to=" + to + " -> " + result.detail());
        return result;
    }
}
