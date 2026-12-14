package learning.email;

/**
 * Wires the pieces together and starts them. No logic of its own.
 * All settings come from environment variables so Docker Compose can change them without a rebuild.
 */
public final class Main {

    private Main() {}

    public static void main(String[] args) throws Exception {
        Db db = new Db(
                env("DB_URL", "jdbc:postgresql://localhost:5432/email"),
                env("DB_USER", "email"),
                env("DB_PASSWORD", "learning-only"));

        EmailRepository repo = new EmailRepository();
        EmailService service = new EmailService(db, repo);
        MailTransport transport = new SimulatedTransport(Long.parseLong(env("SIMULATED_SEND_DELAY_MILLIS", "100")));
        DeliveryWorker worker = new DeliveryWorker(db, repo, service, transport,
                Integer.parseInt(env("RETRY_BASE_SECONDS", "2")));
        Api api = new Api(service, db);

        int port = Integer.parseInt(env("PORT", "8080"));
        api.start(port);
        worker.start(Integer.parseInt(env("WORKER_THREADS", "2")), 300);

        // On "docker compose stop", stop taking requests and let workers finish. A delivery that
        // is mid-send is rolled back and stays QUEUED, so nothing is lost.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            worker.stop();
            api.stop();
        }));
        System.out.println("Email delivery system listening on port " + port);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
