package alice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/** HTTP-сервер: POST /alice — вебхук навыка Яндекс Алисы, GET /health — проверка живости. */
public class App {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(ClaudeService.env("PORT", "8080"));
        String skillId = System.getenv("ALICE_SKILL_ID"); // опционально: принимать запросы только от своего навыка
        var models = Models.fromEnv();
        Provider defaultProvider = Models.defaultProvider(models);
        AliceHandler handler = new AliceHandler(models, defaultProvider);

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        server.createContext("/health", ex -> send(ex, 200, "{\"status\":\"ok\"}"));
        server.createContext("/alice", ex -> {
            try {
                if (!"POST".equals(ex.getRequestMethod())) {
                    send(ex, 405, "{\"error\":\"POST only\"}");
                    return;
                }
                JsonNode req = JSON.readTree(ex.getRequestBody());
                JsonNode session = req.path("session");
                if (skillId != null && !skillId.isBlank() && !skillId.equals(session.path("skill_id").asText())) {
                    send(ex, 403, "{\"error\":\"unknown skill\"}");
                    return;
                }
                String userKey = firstNonBlank(
                        session.path("user").path("user_id").asText(""),
                        session.path("application").path("application_id").asText(""),
                        session.path("session_id").asText("anonymous"));

                AliceHandler.Answer answer = handler.handle(
                        userKey,
                        req.path("request").path("command").asText(""),
                        req.path("request").path("original_utterance").asText(""),
                        session.path("new").asBoolean(false));

                ObjectNode resp = JSON.createObjectNode();
                ObjectNode r = resp.putObject("response");
                r.put("text", answer.text());
                if (answer.tts() != null) {
                    r.put("tts", answer.tts());
                }
                r.put("end_session", false);
                resp.put("version", req.path("version").asText("1.0"));
                send(ex, 200, JSON.writeValueAsString(resp));
            } catch (Exception e) {
                e.printStackTrace();
                send(ex, 500, "{\"error\":\"internal\"}");
            }
        });

        server.start();
        System.out.println("Listening on :" + port + ", models: " + models.keySet() + ", default: " + defaultProvider);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) if (v != null && !v.isBlank()) return v;
        return "anonymous";
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
