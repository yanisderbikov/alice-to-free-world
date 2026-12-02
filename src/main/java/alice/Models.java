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

    static Map<Provider, ChatService> fromEnv() {
        List<ToolSet> tools = new ArrayList<>();
        AirQualityTools air = AirQualityTools.fromEnv();
        if (air != null) {
            tools.add(air);
        }
        FlightTools flights = FlightTools.fromEnv();
        if (flights != null) {
            tools.add(flights);
        }
        tools.add(new ModelSwitchTool());

        Map<Provider, ChatService> models = new EnumMap<>(Provider.class);
        if (AppProperties.get("claude.api-key") != null) {
            models.put(Provider.CLAUDE, new ChatService(ChatService.anthropicModel(), Provider.CLAUDE, tools));
        }
        if (AppProperties.get("openai.api-key") != null) {
            models.put(Provider.CHATGPT, new ChatService(openAiModel(), Provider.CHATGPT, tools));
        }
        if (models.isEmpty()) {
            throw new IllegalStateException("Не задан ни ANTHROPIC_API_KEY, ни OPENAI_API_KEY");
        }
        return models;
    }

    /** Модель по умолчанию: DEFAULT_MODEL (claude | chatgpt), если она настроена, иначе первая доступная. */
    static Provider defaultProvider(Map<Provider, ChatService> models) {
        return Provider.byId(AppProperties.get("model.default"))
                .filter(models::containsKey)
                .orElseGet(() -> models.keySet().iterator().next());
    }

    /**
     * Responses API, а не Chat Completions: актуальные модели OpenAI не принимают
     * инструменты вместе с reasoning_effort через /v1/chat/completions.
     */
    private static ChatModel openAiModel() {
        var builder = OpenAiResponsesChatModel.builder()
                .apiKey(AppProperties.get("openai.api-key"))
                .modelName(AppProperties.get("openai.model"))
                .maxOutputTokens(AppProperties.getInt("openai.max-tokens"))
                .reasoningEffort(AppProperties.get("openai.effort"));
        String baseUrl = AppProperties.get("openai.base-url");
        if (baseUrl != null) {
            builder.baseUrl(baseUrl);
        }
        return builder.build();
    }
}
