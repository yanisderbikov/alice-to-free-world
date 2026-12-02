package alice;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

/**
 * Инструмент, которым модель переключает, кто отвечает пользователю («поставь модель ChatGPT»).
 * Сам объект общий для всех разговоров; чей разговор переключать, он узнаёт из {@link #CURRENT},
 * который AliceHandler выставляет на время обращения к модели (инструменты выполняются в том же потоке).
 */
public class ModelSwitchTool implements ToolSet {

    interface Switcher {
        /** @return готовая фраза, которую навык произнесёт пользователю */
        String switchTo(Provider target);
    }

    /** Имя инструмента — совпадает с именем метода {@link #setModel}. */
    static final String NAME = "setModel";

    static final ThreadLocal<Switcher> CURRENT = new ThreadLocal<>();

    @Override
    public String prompt(Provider self) {
        return """
                Модель ответа:
                - Сейчас пользователю отвечаешь ты, модель %s. Часть предыдущих ответов в разговоре могла дать другая модель — это нормально.
                - Если пользователь просит сменить модель ответа («поставь модель чат гпт», «отвечай как клод», «переключись на джипити»), вызови setModel и больше ничего не пиши: результат пользователю сообщит сам навык.
                - Если пользователь просто спрашивает о моделях и не просит переключиться, setModel не вызывай.
                """.formatted(self.title);
    }

    @Tool("Переключает модель, которая отвечает пользователю. Вызывай, когда пользователь просит сменить модель ответа.")
    public String setModel(
            @P("claude — Claude («клод», «клауд», «антропик»); chatgpt — ChatGPT («чат гпт», «джипити», «гпт», «опен эй ай»)")
            String model) {
        var target = Provider.byId(model);
        if (target.isEmpty()) {
            return "Не знаю модель «" + model + "». Можно выбрать Claude или ChatGPT.";
        }
        Switcher switcher = CURRENT.get();
        if (switcher == null) {
            return "Сейчас переключить модель не получилось.";
        }
        return switcher.switchTo(target.get());
    }
}
