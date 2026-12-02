package alice;

import java.time.ZoneId;

/** Настройки из переменных окружения. */
final class Env {
    private Env() {}

    /** @return значение переменной или def, если она не задана или пустая */
    static String get(String name, String def) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? def : v;
    }

    /** Часовой пояс пользователя: от него считаются «сегодня», «через две недели» и т. п. */
    static ZoneId zone() {
        return ZoneId.of(get("TIMEZONE", "Europe/Moscow"));
    }
}
