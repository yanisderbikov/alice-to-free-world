package alice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Клиент IQAir (AirVisual) API v2. У бесплатного тарифа жёсткие лимиты (≈5 запросов в минуту),
 * поэтому успешные ответы кэшируются: справочники — на сутки, замеры — на 10 минут.
 */
public class IqAirClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration LIST_TTL = Duration.ofHours(24);
    private static final Duration AIR_TTL = Duration.ofMinutes(10);

    private record Cached(long expiresAt, JsonNode data) {}

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final String baseUrl;
    private final String apiKey;

    public IqAirClient(String baseUrl, String apiKey) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.apiKey = apiKey;
    }

    public JsonNode countries() throws IOException, InterruptedException {
        return get("countries", Map.of(), LIST_TTL);
    }

    public JsonNode states(String country) throws IOException, InterruptedException {
        return get("states", Map.of("country", country), LIST_TTL);
    }

    public JsonNode cities(String state, String country) throws IOException, InterruptedException {
        return get("cities", Map.of("state", state, "country", country), LIST_TTL);
    }

    public JsonNode city(String city, String state, String country) throws IOException, InterruptedException {
        return get("city", Map.of("city", city, "state", state, "country", country), AIR_TTL);
    }

    public JsonNode nearestCity(String lat, String lon) throws IOException, InterruptedException {
        return get("nearest_city", Map.of("lat", lat, "lon", lon), AIR_TTL);
    }

    /** @return содержимое поля data; при ошибке API — IOException с её кодом (например, city_not_found) */
    private JsonNode get(String path, Map<String, String> params, Duration ttl) throws IOException, InterruptedException {
        String query = params.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue().trim(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        String cacheKey = path + "?" + query.toLowerCase();

        Cached hit = cache.get(cacheKey);
        if (hit != null && hit.expiresAt() > System.currentTimeMillis()) {
            return hit.data();
        }

        String url = baseUrl + "/" + path + "?" + (query.isEmpty() ? "" : query + "&")
                + "key=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        JsonNode body;
        try {
            body = JSON.readTree(response.body());
        } catch (IOException e) {
            throw new IOException("IQAir HTTP " + response.statusCode());
        }
        if (!"success".equals(body.path("status").asText())) {
            throw new IOException(body.path("data").path("message").asText("IQAir HTTP " + response.statusCode()));
        }
        JsonNode data = body.path("data");
        cache.put(cacheKey, new Cached(System.currentTimeMillis() + ttl.toMillis(), data));
        return data;
    }
}
