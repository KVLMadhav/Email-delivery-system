package learning.email;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.Executors;

/**
 * The HTTP layer. It does three things only: pick the route, turn JSON into Java objects,
 * and turn results and errors back into JSON. No business rule is decided here.
 */
final class Api {

    private static final int MAX_BODY_BYTES = 512 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final EmailService service;
    private final Db db;
    private HttpServer server;

    Api(EmailService service, Db db) {
        this.service = service;
        this.db = db;
    }

    /** What a route returns: a status code, a body, and optionally a Location header. */
    private record Reply(int status, Object body, String location) {
        Reply(int status, Object body) {
            this(status, body, null);
        }
    }

    void start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", this::handle);
        // A small fixed pool: requests wait their turn instead of the JVM running out of threads.
        server.setExecutor(Executors.newFixedThreadPool(16));
        server.start();
    }

    void stop() {
        if (server != null) {
            server.stop(1);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        Reply reply;
        try {
            reply = route(exchange);
        } catch (Failure f) {
            reply = new Reply(f.status, new Models.ErrorBody(f.code, f.getMessage()));
        } catch (SQLException e) {
            // Full detail goes to our log; the caller only sees a safe summary.
            System.err.println("[api] database error: " + e.getMessage());
            Failure f = Failure.fromSql(e);
            reply = new Reply(f.status, new Models.ErrorBody(f.code, f.getMessage()));
        } catch (RuntimeException e) {
            e.printStackTrace();
            reply = new Reply(500, new Models.ErrorBody("INTERNAL_ERROR", "Something went wrong on our side."));
        }
        write(exchange, reply);
    }

    private Reply route(HttpExchange ex) throws IOException, SQLException {
        String method = ex.getRequestMethod();
        String[] parts = ex.getRequestURI().getRawPath().split("/");
        // "/messages/abc".split("/") gives ["", "messages", "abc"], so real segments start at 1.
        int n = parts.length - 1;

        if (n == 1 && parts[1].equals("health")) {
            requireMethod(method, "GET");
            db.read(c -> c.createStatement().execute("SELECT 1"));
            return new Reply(200, java.util.Map.of("status", "ok"));
        }
        if (n == 1 && parts[1].equals("messages")) {
            requireMethod(method, "POST");
            Models.SendReceipt receipt = service.send(readJson(ex, Models.SendRequest.class));
            return new Reply(202, receipt, "/messages/" + receipt.messageId());
        }
        if (n == 2 && parts[1].equals("messages")) {
            requireMethod(method, "GET");
            return new Reply(200, service.getMessage(parseUuid(parts[2])));
        }
        if (n == 2 && parts[1].equals("webhooks") && parts[2].equals("bounces")) {
            requireMethod(method, "POST");
            return new Reply(200, service.recordBounce(readJson(ex, Models.BounceRequest.class)));
        }
        if (n == 2 && parts[1].equals("suppressions")) {
            requireMethod(method, "GET");
            String email = URLDecoder.decode(parts[2], StandardCharsets.UTF_8);
            return new Reply(200, service.getSuppression(email));
        }
        throw Failure.notFound("NOT_FOUND", "No such route: " + method + " " + ex.getRequestURI().getPath());
    }

    private static void requireMethod(String actual, String expected) {
        if (!actual.equals(expected)) {
            throw new Failure(405, "METHOD_NOT_ALLOWED", "Use " + expected + " for this route");
        }
    }

    private static UUID parseUuid(String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw Failure.badRequest("INVALID_ID", "Message ids look like 3f2b8c1e-...; got: " + text);
        }
    }

    private static <T> T readJson(HttpExchange ex, Class<T> type) throws IOException {
        // Read one byte more than the limit so we can tell "exactly at the limit" from "too big".
        byte[] bytes = ex.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new Failure(413, "BODY_TOO_LARGE", "Request body is larger than " + MAX_BODY_BYTES + " bytes");
        }
        if (bytes.length == 0) {
            throw Failure.badRequest("EMPTY_BODY", "Send a JSON body");
        }
        try {
            return JSON.readValue(bytes, type);
        } catch (JsonProcessingException e) {
            // Unknown field names are rejected on purpose: a typo like "sendAfterSecond" should be an error, not ignored.
            throw Failure.badRequest("INVALID_JSON", "Could not read the JSON body: " + e.getOriginalMessage());
        }
    }

    private static void write(HttpExchange ex, Reply reply) throws IOException {
        byte[] payload = JSON.writeValueAsBytes(reply.body());
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        if (reply.location() != null) {
            ex.getResponseHeaders().set("Location", reply.location());
        }
        ex.sendResponseHeaders(reply.status(), payload.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(payload);
        }
    }
}
