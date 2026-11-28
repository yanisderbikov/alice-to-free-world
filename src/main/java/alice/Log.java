package alice;

/** Логи в stdout/stderr — их показывает Railway. Время ставит сам Railway. */
final class Log {
    private Log() {}

    static void info(String message) {
        System.out.println(message);
    }

    /** Ошибка одной строкой: вся цепочка причин, чтобы было видно ответ API. */
    static void error(String message, Throwable e) {
        StringBuilder sb = new StringBuilder("ОШИБКА " + message);
        for (Throwable t = e; t != null && t != t.getCause(); t = t.getCause()) {
            sb.append(" <- ").append(t.getClass().getSimpleName()).append(": ")
                    .append(String.valueOf(t.getMessage()).replaceAll("\\s+", " "));
        }
        System.err.println(sb);
    }
}
