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
import java.time.YearMonth;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Клиент Aviasales Data API (Travelpayouts). Цены — из кэша поисков пользователей Aviasales за последние дни,
 * а не живой поиск: быстро, но цена на сайте может немного отличаться.
 * Ответы кэшируются в памяти: справочник городов — на сутки, цены — на 30 минут.
 */
public class AviasalesClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration PLACES_TTL = Duration.ofHours(24);
    private static final Duration PRICES_TTL = Duration.ofMinutes(30);

    /** Найденный город или аэропорт: IATA-код и название по-русски. */
    public record Place(String code, String name, String country) {}

    private record Cached(long expiresAt, Object data) {}

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final String apiBaseUrl;
    private final String placesBaseUrl;
    private final String token;
    private final String currency;

    public AviasalesClient(String apiBaseUrl, String placesBaseUrl, String token, String currency) {
        this.apiBaseUrl = apiBaseUrl.replaceAll("/+$", "");
        this.placesBaseUrl = placesBaseUrl.replaceAll("/+$", "");
        this.token = token;
        this.currency = currency;
    }

    public String currency() {
        return currency;
    }

    /** Город (или аэропорт) по названию на любом языке; @return null, если ничего не нашлось */
    public Place place(String term) throws IOException, InterruptedException {
        String key = "place:" + term.trim().toLowerCase();
        Place hit = cached(key);
        if (hit != null) {
            return hit;
        }
        String url = placesBaseUrl + "/places2?locale=ru&types%5B%5D=city&types%5B%5D=airport&term=" + enc(term.trim());
        JsonNode list = JSON.readTree(send(HttpRequest.newBuilder(URI.create(url)), "поиск города"));
        if (!list.isArray() || list.isEmpty()) {
            return null;
        }
        JsonNode first = list.get(0);
        // Для аэропорта ищем по коду его города, чтобы не терять рейсы из соседних аэропортов.
        String code = "airport".equals(first.path("type").asText()) && !first.path("city_code").asText().isBlank()
                ? first.path("city_code").asText()
                : first.path("code").asText();
        String name = "airport".equals(first.path("type").asText())
                ? first.path("city_name").asText(first.path("name").asText())
                : first.path("name").asText();
        Place place = new Place(code, name, first.path("country_name").asText(""));
        cache.put(key, new Cached(System.currentTimeMillis() + PLACES_TTL.toMillis(), place));
        return place;
    }

    /**
     * Билеты в одну сторону с вылетом в заданном месяце, отсортированные по цене.
     * @return массив data из ответа API (поля price, departure_at, transfers, airline, flight_number, duration_to …)
     */
    public JsonNode cheapestInMonth(String origin, String destination, YearMonth month, boolean directOnly)
            throws IOException, InterruptedException {
        String query = "origin=" + enc(origin) + "&destination=" + enc(destination) + "&departure_at=" + month
                + "&one_way=true&direct=" + directOnly + "&sorting=price&unique=false&limit=1000&page=1&currency=" + enc(currency);
        String key = "prices:" + query;
        JsonNode hit = cached(key);
        if (hit != null) {
            return hit;
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(apiBaseUrl + "/aviasales/v3/prices_for_dates?" + query))
                .header("X-Access-Token", token)
                .header("Accept-Encoding", "identity");
        JsonNode body = JSON.readTree(send(request, "цены"));
        if (!body.path("success").asBoolean(false)) {
            throw new IOException("Aviasales: " + body.path("error").asText(body.toString()));
        }
        JsonNode data = body.path("data");
        cache.put(key, new Cached(System.currentTimeMillis() + PRICES_TTL.toMillis(), data));
        return data;
    }

    @SuppressWarnings("unchecked")
    private <T> T cached(String key) {
        Cached hit = cache.get(key);
        return hit != null && hit.expiresAt() > System.currentTimeMillis() ? (T) hit.data() : null;
    }

    private String send(HttpRequest.Builder request, String what) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request.timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            String body = response.body() == null ? "" : response.body().replaceAll("\\s+", " ");
            throw new IOException("Aviasales (" + what + ") HTTP " + response.statusCode()
                    + (body.isBlank() ? "" : ": " + (body.length() > 200 ? body.substring(0, 200) : body)));
        }
        return response.body();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
