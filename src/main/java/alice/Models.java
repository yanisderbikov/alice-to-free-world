package alice;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiResponsesChatModel;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Собирает доступные модели ответа: подключается та, для которой задан ключ API. */
final class Models {
    private Models() {}

    static Map<Provider, ClaudeService> fromEnv() {
        List<Object> tools = new ArrayList<>();
        AirQualityTools air = AirQualityTools.fromEnv();
        if (air != null) {
            tools.add(air);
        }
        FlightTools flights = FlightTools.fromEnv();
        if (flights != null) {
            tools.add(flights);
        }
        tools.add(new ModelSwitchTool());

        Map<Provider, ClaudeService> models = new EnumMap<>(Provider.class);
        if (ClaudeService.env("ANTHROPIC_API_KEY", null) != null) {
            models.put(Provider.CLAUDE, new ClaudeService(ClaudeService.anthropicModel(), Provider.CLAUDE, tools));
        }
        if (ClaudeService.env("OPENAI_API_KEY", null) != null) {
            models.put(Provider.CHATGPT, new ClaudeService(openAiModel(), Provider.CHATGPT, tools));
        }
        if (models.isEmpty()) {
            throw new IllegalStateException("Не задан ни ANTHROPIC_API_KEY, ни OPENAI_API_KEY");
        }
        return models;
    }

    /** Модель по умолчанию: DEFAULT_MODEL (claude | chatgpt), если она настроена, иначе первая доступная. */
    static Provider defaultProvider(Map<Provider, ClaudeService> models) {
        return Provider.byId(ClaudeService.env("DEFAULT_MODEL", Provider.CLAUDE.id))
                .filter(models::containsKey)
                .orElseGet(() -> models.keySet().iterator().next());
    }

    /**
     * Responses API, а не Chat Completions: актуальные модели OpenAI не принимают
     * инструменты вместе с reasoning_effort через /v1/chat/completions.
     */
    private static ChatModel openAiModel() {
        var builder = OpenAiResponsesChatModel.builder()
                .apiKey(System.getenv("OPENAI_API_KEY"))
                .modelName(ClaudeService.env("OPENAI_MODEL", "gpt-6-luna"))
                .maxOutputTokens(Integer.parseInt(ClaudeService.env("OPENAI_MAX_TOKENS", "4000")))
                .reasoningEffort(ClaudeService.env("OPENAI_EFFORT", "low"));
        String baseUrl = ClaudeService.env("OPENAI_BASE_URL", null);
        if (baseUrl != null) {
            builder.baseUrl(baseUrl);
        }
        return builder.build();
    }
}
