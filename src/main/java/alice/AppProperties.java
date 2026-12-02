package alice;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Настройки из application.properties. Значение вида {@code ${ПЕРЕМЕННАЯ:по умолчанию}} берётся из переменной
 * окружения, а если она не задана или пустая — из значения по умолчанию.
 */
final class AppProperties {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9_]+)(?::([^}]*))?}");
    private static final Properties FILE = load();

    private AppProperties() {}

    /** @return значение настройки или null, если оно пустое */
    static String get(String key) {
        String raw = FILE.getProperty(key);
        if (raw == null) {
            throw new IllegalStateException("Нет настройки " + key + " в application.properties");
        }
        Matcher m = PLACEHOLDER.matcher(raw);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String env = System.getenv(m.group(1));
            String value = env != null && !env.isBlank() ? env : m.group(2) == null ? "" : m.group(2);
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        String value = out.toString().trim();
        return value.isEmpty() ? null : value;
    }

    static int getInt(String key) {
        return Integer.parseInt(required(key));
    }

    static long getLong(String key) {
        return Long.parseLong(required(key));
    }

    static boolean getBoolean(String key) {
        return Boolean.parseBoolean(get(key));
    }

    private static String required(String key) {
        String value = get(key);
        if (value == null) {
            throw new IllegalStateException("Настройка " + key + " пустая");
        }
        return value;
    }

    private static Properties load() {
        Properties props = new Properties();
        var in = AppProperties.class.getResourceAsStream("/application.properties");
        if (in == null) {
            throw new IllegalStateException("Не найден application.properties");
        }
        try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            props.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return props;
    }
}
