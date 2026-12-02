package alice;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.util.ArrayList;
import java.util.List;

/** Инструменты LangChain4j для вопросов о качестве воздуха (данные IQAir). */
public class AirQualityTools implements ToolSet {
    private static final String PROMPT = """
            Качество воздуха узнавай только через инструменты, не отвечай по памяти:
            - Если город или место не названы, вызови airQualityAtHome.
            - Если город назван, найди его точное название через listCities (страну и регион при необходимости уточни через listCountries и listStates) и затем вызови airQualityInCity.
            - В ответе назови индекс, объясни словами, насколько это хорошо или плохо, и коротко посоветуй, что делать. На такие вопросы отвечай кратко, в два-три предложения.
            """;

    private static final String RESULT_HINT = " Ответ: aqius — индекс качества воздуха по шкале США, "
            + "mainus — главный загрязнитель (p2 — PM2.5, p1 — PM10, o3 — озон, n2 — диоксид азота, s2 — диоксид серы, co — угарный газ), "
            + "tp — температура в °C, hu — влажность в %, ws — ветер в м/с.";

    private final IqAirClient iqAir;
    private final String defaultLat;
    private final String defaultLon;

    public AirQualityTools(IqAirClient iqAir, String defaultLat, String defaultLon) {
        this.iqAir = iqAir;
        this.defaultLat = defaultLat;
        this.defaultLon = defaultLon;
    }

    @Override
    public String prompt(Provider self) {
        return PROMPT;
    }

    /** @return null, если фича выключена (AIR_QUALITY_ENABLED, по умолчанию false) или не задан IQAIR_API_KEY */
    public static AirQualityTools fromEnv() {
        if (!Boolean.parseBoolean(Env.get("AIR_QUALITY_ENABLED", "false").trim())) {
            return null;
        }
        String key = Env.get("IQAIR_API_KEY", null);
        if (key == null) {
            System.err.println("AIR_QUALITY_ENABLED=true, но IQAIR_API_KEY не задан — инструменты качества воздуха выключены");
            return null;
        }
        return new AirQualityTools(
                new IqAirClient(Env.get("IQAIR_BASE_URL", "https://api.airvisual.com/v2"), key),
                Env.get("AIR_DEFAULT_LAT", null),
                Env.get("AIR_DEFAULT_LON", null));
    }

    @Tool("Качество воздуха дома у пользователя, по заранее заданным координатам. "
            + "Вызывай, когда спрашивают про качество воздуха и не называют город или место." + RESULT_HINT)
    public String airQualityAtHome() {
        if (defaultLat == null || defaultLon == null) {
            return "Ошибка: координаты по умолчанию не заданы (AIR_DEFAULT_LAT, AIR_DEFAULT_LON). Спроси, какой город интересует.";
        }
        return call(() -> iqAir.nearestCity(defaultLat, defaultLon).toString());
    }

    @Tool("Список стран, по которым есть данные о качестве воздуха. Названия на английском, как их ждут остальные инструменты.")
    public String listCountries() {
        return call(() -> names(iqAir.countries(), "country"));
    }

    @Tool("Список регионов (областей, штатов) страны, по которым есть данные о качестве воздуха.")
    public String listStates(@P("Страна на английском, точно как в listCountries, например Kazakhstan") String country) {
        return call(() -> names(iqAir.states(country), "state"));
    }

    @Tool("Список городов региона, по которым есть данные о качестве воздуха. "
            + "Вызывай перед airQualityInCity, чтобы взять точное название города.")
    public String listCities(
            @P("Регион на английском, точно как в listStates, например Almaty") String state,
            @P("Страна на английском, например Kazakhstan") String country) {
        return call(() -> names(iqAir.cities(state, country), "city"));
    }

    @Tool("Качество воздуха в названном городе. Название города бери из listCities, региона — из listStates. "
            + "При ошибке city_not_found, state_not_found или country_not_found уточни названия через списки." + RESULT_HINT)
    public String airQualityInCity(
            @P("Город, точно как в listCities") String city,
            @P("Регион, точно как в listStates") String state,
            @P("Страна на английском") String country) {
        return call(() -> iqAir.city(city, state, country).toString());
    }

    private interface Call {
        String run() throws Exception;
    }

    /** Ошибку отдаём модели текстом, чтобы она могла поправить аргументы или объяснить её пользователю. */
    private static String call(Call c) {
        try {
            return c.run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Ошибка: запрос прерван";
        } catch (Exception e) {
            return "Ошибка: " + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static String names(JsonNode array, String field) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.path(field).asText()));
        return String.join(", ", out);
    }
}
