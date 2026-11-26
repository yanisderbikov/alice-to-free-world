package alice;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;

import java.util.List;
import java.util.stream.Collectors;

/** Тонкая обёртка над Anthropic SDK: история диалога на вход, текст ответа на выход. */
public class ClaudeService {

    static final String SYSTEM_PROMPT = """
            Ты голосовой ассистент, который отвечает через умную колонку. Твой ответ будет прочитан вслух синтезатором речи.
            Правила:
            - Отвечай по-русски, если тебя не попросили иначе.
            - Давай развёрнутые, содержательные ответы: объясняй суть, приводи детали и примеры, но без воды.
            - Пиши обычным разговорным текстом. Никакого Markdown: без звёздочек, решёток, списков с дефисами, таблиц, ссылок и кода.
            - Перечисления оформляй словами: «во-первых», «во-вторых», «и наконец».
            - Числа, единицы и сокращения пиши так, чтобы их было удобно произнести.
            - Пользовательские реплики приходят из распознавания речи и могут содержать ошибки — угадывай смысл.
            - Помни весь предыдущий разговор и опирайся на него.
            """;

    private final AnthropicClient client;
    private final String model;
    private final OutputConfig.Effort effort;
    private final long maxTokens;

    public ClaudeService() {
        this.client = AnthropicOkHttpClient.fromEnv();
        this.model = env("CLAUDE_MODEL", "claude-opus-5-5");
        this.effort = OutputConfig.Effort.of(env("CLAUDE_EFFORT", "low"));
        this.maxTokens = Long.parseLong(env("CLAUDE_MAX_TOKENS", "4000"));
    }

    public String ask(List<MessageParam> history) {
        MessageCreateParams params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(maxTokens)
                .system(SYSTEM_PROMPT)
                .outputConfig(OutputConfig.builder().effort(effort).build())
                .messages(history)
                .build();

        Message response = client.messages().create(params);

        if (response.stopReason().map(r -> r.equals(StopReason.REFUSAL)).orElse(false)) {
            return "Извини, на этот вопрос я ответить не могу.";
        }
        String text = response.content().stream()
                .flatMap(b -> b.text().stream())
                .map(t -> t.text())
                .collect(Collectors.joining("\n"))
                .trim();
        return text.isEmpty() ? "Мне нечего на это ответить." : text;
    }

    static String env(String name, String def) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? def : v;
    }
}
