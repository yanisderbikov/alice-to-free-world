package alice;

import com.anthropic.models.messages.MessageParam;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Состояние диалога одного пользователя колонки. Доступ — под synchronized(this). */
public class Conversation {
    private static final int MAX_MESSAGES = Integer.parseInt(ClaudeService.env("HISTORY_MAX_MESSAGES", "40"));

    final List<MessageParam> history = new ArrayList<>();
    /** Ответ, который ещё генерируется. */
    CompletableFuture<String> pending;
    /** Непрочитанные куски длинного ответа (Алиса принимает до 1024 символов за раз). */
    final Deque<String> chunks = new ArrayDeque<>();
    /** Растёт при каждом сбросе, чтобы запоздавший ответ не попал в новый контекст. */
    int generation;

    void addUser(String text) {
        history.add(MessageParam.ofUser(text));
        trim();
    }

    void addAssistant(String text) {
        history.add(MessageParam.ofAssistant(text));
        trim();
    }

    List<MessageParam> snapshot() {
        return List.copyOf(history);
    }

    void reset() {
        history.clear();
        chunks.clear();
        pending = null;
        generation++;
    }

    private void trim() {
        while (history.size() > MAX_MESSAGES) {
            history.remove(0);
        }
        // История должна начинаться с реплики пользователя.
        while (!history.isEmpty() && !MessageParam.Role.USER.equals(history.get(0).role())) {
            history.remove(0);
        }
    }
}
