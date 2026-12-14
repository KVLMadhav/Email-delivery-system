package learning.email;

/**
 * The part that talks to the outside world (in real life: an SMTP server or a provider API).
 * The worker only knows this interface, so swapping the simulator for real SMTP later
 * would not touch any queue or suppression logic.
 */
interface MailTransport {

    /** Same three outcomes real SMTP gives us: 2xx accepted, 4xx try later, 5xx never going to work. */
    enum Outcome { ACCEPTED, TEMPORARY_FAILURE, PERMANENT_FAILURE }

    record Result(Outcome outcome, String detail) {}

    Result send(String from, String to, String subject, String body);
}
