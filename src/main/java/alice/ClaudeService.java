package alice;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.DefaultToolExecutor;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Обёртка над LangChain4j: история диалога на вход, текст ответа на выход. По пути модель может вызывать инструменты. */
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

    static final String AIR_PROMPT = """
            Качество воздуха узнавай только через инструменты, не отвечай по памяти:
            - Если город или место не названы, вызови airQualityAtHome.
            - Если город назван, найди его точное название через listCities (страну и регион при необходимости уточни через listCountries и listStates) и затем вызови airQualityInCity.
            - В ответе назови индекс, объясни словами, насколько это хорошо или плохо, и коротко посоветуй, что делать. На такие вопросы отвечай кратко, в два-три предложения.
            """;

    /** Предел кругов «модель → инструменты», чтобы не зациклиться. */
    private static final int MAX_TOOL_ROUNDS = 8;

    private final ChatModel model;
    /** Как называть модель в логах. */
    private final String label;
    /** Имя инструмента → объект, у которого его вызывать. */
    private final Map<String, Object> toolOwners = new HashMap<>();
    private final List<ToolSpecification> toolSpecifications = new ArrayList<>();
    private final String systemPrompt;

    public ClaudeService() {
        this(anthropicModel(), AirQualityTools.fromEnv());
    }

    ClaudeService(ChatModel model, Object tools) {
        this(model, null, tools == null ? List.of() : List.of(tools));
    }

    /**
     * @param self  какая это модель ответа (Claude или ChatGPT — класс обслуживает обе); null — модель не знает о переключении
     * @param tools объекты с методами @Tool
     */
    ClaudeService(ChatModel model, Provider self, List<Object> tools) {
        this.model = model;
        this.label = self == null ? "model" : self.title;
        StringBuilder prompt = new StringBuilder(SYSTEM_PROMPT);
        for (Object owner : tools) {
            for (ToolSpecification spec : ToolSpecifications.toolSpecificationsFrom(owner)) {
                toolSpecifications.add(spec);
                toolOwners.put(spec.name(), owner);
            }
            if (owner instanceof AirQualityTools) {
                prompt.append(AIR_PROMPT);
            }
            if (owner instanceof FlightTools) {
                prompt.append(FlightTools.PROMPT);
            }
        }
        if (self != null) {
            prompt.append(ModelSwitchTool.prompt(self));
        }
        this.systemPrompt = prompt.toString();
    }

    /** Часовой пояс пользователя: от него считаются «сегодня», «через две недели» и т. п. */
    static ZoneId zone() {
        return ZoneId.of(env("TIMEZONE", "Europe/Moscow"));
    }

    /** Системный промпт с сегодняшней датой — без неё модель не переведёт «через две недели» в даты. */
    private SystemMessage systemMessage() {
        LocalDate today = LocalDate.now(zone());
        return SystemMessage.from(systemPrompt + "Сегодня " + today + ", "
                + today.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.forLanguageTag("ru")) + ".\n");
    }

    static ChatModel anthropicModel() {
        return AnthropicChatModel.builder()
                .baseUrl(env("ANTHROPIC_BASE_URL", "https://api.anthropic.com/v1/"))
                .apiKey(System.getenv("ANTHROPIC_API_KEY"))
                .modelName(env("CLAUDE_MODEL", "claude-opus-5-5"))
                .maxTokens(Integer.parseInt(env("CLAUDE_MAX_TOKENS", "4000")))
                .customParameters(Map.of("output_config", Map.of("effort", env("CLAUDE_EFFORT", "low"))))
                .timeout(Duration.ofSeconds(120))
                .build();
    }

    public String ask(List<ChatMessage> history) {
        List<ChatMessage> messages = new ArrayList<>(history.size() + 1);
        messages.add(systemMessage());
        messages.addAll(history);

        for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
            ChatRequest.Builder request = ChatRequest.builder().messages(messages);
            if (!toolSpecifications.isEmpty()) {
                request.toolSpecifications(toolSpecifications);
            }
            long started = System.nanoTime();
            ChatResponse response = model.chat(request.build());
            AiMessage answer = response.aiMessage();
            Log.info(label + ": круг " + (round + 1) + ", " + (System.nanoTime() - started) / 1_000_000 + " мс, модель "
                    + response.modelName() + ", завершение " + response.finishReason() + ", токены " + tokens(response)
                    + (answer.hasToolExecutionRequests() ? ", вызовов инструментов: " + answer.toolExecutionRequests().size() : ""));

            if (!answer.hasToolExecutionRequests()) {
                String text = answer.text() == null ? "" : answer.text().trim();
                return text.isEmpty() ? "Мне нечего на это ответить." : text;
            }
            messages.add(answer);
            boolean onlySwitch = true;
            String lastResult = "";
            for (ToolExecutionRequest call : answer.toolExecutionRequests()) {
                lastResult = execute(call);
                messages.add(ToolExecutionResultMessage.from(call, lastResult));
                onlySwitch &= ModelSwitchTool.NAME.equals(call.name());
            }
            if (onlySwitch) {
                // Результат setModel — готовая фраза для пользователя: второй круг к модели не нужен, так смена модели вдвое быстрее.
                return lastResult;
            }
        }
        Log.info(label + ": исчерпан предел кругов с инструментами (" + MAX_TOOL_ROUNDS + ")");
        return "Не получилось собрать данные для ответа. Попробуйте спросить ещё раз.";
    }

    private String execute(ToolExecutionRequest call) {
        try {
            Object owner = toolOwners.get(call.name());
            if (owner == null) {
                return "Ошибка: неизвестный инструмент " + call.name();
            }
            String result = new DefaultToolExecutor(owner, call).execute(call, null);
            Log.info(label + ": инструмент " + call.name() + " " + oneLine(call.arguments()) + " -> " + abbreviate(result));
            return result;
        } catch (Exception e) {
            Log.error(label + ": инструмент " + call.name() + " " + oneLine(call.arguments()) + " упал", e);
            return "Ошибка: " + e.getMessage();
        }
    }

    private static String tokens(ChatResponse response) {
        var usage = response.tokenUsage();
        return usage == null ? "?" : "вход " + usage.inputTokenCount() + " / выход " + usage.outputTokenCount();
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ");
    }

    private static String abbreviate(String s) {
        return s == null || s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }

    static String env(String name, String def) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? def : v;
    }
}
