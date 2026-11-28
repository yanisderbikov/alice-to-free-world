package alice;

import java.util.Optional;

/** Модели, между которыми можно переключаться голосом. */
public enum Provider {
    CLAUDE("claude", "Claude"),
    CHATGPT("chatgpt", "ChatGPT");

    /** Значение параметра инструмента set_model и переменной DEFAULT_MODEL. */
    final String id;
    /** Как называть модель вслух. */
    final String title;

    Provider(String id, String title) {
        this.id = id;
        this.title = title;
    }

    static Optional<Provider> byId(String id) {
        for (Provider p : values()) {
            if (p.id.equalsIgnoreCase(id == null ? "" : id.trim())) return Optional.of(p);
        }
        return Optional.empty();
    }
}
