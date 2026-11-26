package alice;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Логика навыка. Алиса ждёт ответ ~3 секунды, а Claude думает дольше, поэтому:
 * ждём ответ до ALICE_WAIT_MS; не успели — просим сказать «ну что» и отдаём готовый ответ на следующей реплике.
 * Длинные ответы режем на куски до 1024 символов и выдаём по «дальше».
 */
public class AliceHandler {
    private static final int MAX_CHUNK = 900;
    private static final String MORE_SUFFIX = " … Сказать дальше?";
    private static final Set<String> RESET = Set.of(
            "забудь", "забудь все", "забудь всё", "новый разговор", "начни заново", "сброс", "сбрось контекст", "очисти контекст");
    private static final Set<String> CONTINUE = Set.of(
            "дальше", "давай дальше", "продолжай", "продолжи", "да", "давай", "еще", "ещё", "ну", "ну что", "ну и", "говори");

    private static final java.util.concurrent.ExecutorService EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final ClaudeService claude;
    private final long waitMs = Long.parseLong(ClaudeService.env("ALICE_WAIT_MS", "2500"));
    private final Map<String, Conversation> conversations = new ConcurrentHashMap<>();

    public AliceHandler(ClaudeService claude) {
        this.claude = claude;
    }

    /** @return текст ответа для Алисы */
    public String handle(String userKey, String command, String utterance, boolean newSession) {
        String cmd = normalize(command);
        if ("ping".equals(normalize(utterance))) {
            return "pong";
        }

        Conversation conv = conversations.computeIfAbsent(userKey, k -> new Conversation());
        CompletableFuture<String> future;
        boolean checkIn;

        synchronized (conv) {
            if (cmd.isEmpty()) {
                return newSession && conv.pending == null
                        ? "Привет! Я Claude. Спрашивайте что угодно, я помню наш разговор. Скажите «забудь всё», чтобы начать заново."
                        : "Я слушаю.";
            }
            if (RESET.contains(cmd)) {
                conv.reset();
                return "Хорошо, начинаем разговор с чистого листа.";
            }
            if (conv.pending != null) {
                future = conv.pending;
                checkIn = true;
            } else if (!conv.chunks.isEmpty() && CONTINUE.contains(cmd)) {
                return nextChunk(conv);
            } else {
                conv.chunks.clear();
                String question = utterance == null || utterance.isBlank() ? command : utterance;
                conv.addUser(question);
                future = startAsk(conv);
                checkIn = false;
            }
        }

        try {
            String answer = future.get(waitMs, TimeUnit.MILLISECONDS);
            synchronized (conv) {
                if (conv.pending != future) {
                    return "Я слушаю.";
                }
                conv.pending = null;
                conv.chunks.clear();
                conv.chunks.addAll(split(cleanForSpeech(answer)));
                return nextChunk(conv);
            }
        } catch (TimeoutException e) {
            return checkIn
                    ? "Ещё думаю над вашим вопросом. Спросите «ну что» через несколько секунд."
                    : "Хороший вопрос, дайте подумать. Скажите «ну что» через несколько секунд.";
        } catch (InterruptedException | ExecutionException e) {
            synchronized (conv) {
                if (conv.pending == future) {
                    conv.pending = null;
                }
            }
            System.err.println("Claude error for " + userKey + ": " + e);
            return "Не получилось получить ответ. Попробуйте спросить ещё раз.";
        }
    }

    private CompletableFuture<String> startAsk(Conversation conv) {
        var snapshot = conv.snapshot();
        int generation = conv.generation;
        CompletableFuture<String> f = CompletableFuture.supplyAsync(() -> claude.ask(snapshot), EXECUTOR);
        conv.pending = f;
        f.whenComplete((text, err) -> {
            synchronized (conv) {
                if (conv.generation != generation) {
                    return; // контекст сбросили, пока думали
                }
                if (err == null) {
                    conv.addAssistant(text);
                } else if (!conv.history.isEmpty()) {
                    conv.history.remove(conv.history.size() - 1); // убрать вопрос без ответа
                }
            }
        });
        return f;
    }

    private static String nextChunk(Conversation conv) {
        String chunk = conv.chunks.pollFirst();
        return conv.chunks.isEmpty() ? chunk : chunk + MORE_SUFFIX;
    }

    static String normalize(String s) {
        if (s == null) return "";
        return s.toLowerCase().replaceAll("[^\\p{L}\\p{N} ]", " ").replaceAll("\\s+", " ").trim();
    }

    static String cleanForSpeech(String s) {
        return s.replaceAll("(?m)^\\s*[-*•]\\s+", "")
                .replaceAll("[*#`_]", "")
                .replaceAll("\\n{2,}", "\n")
                .trim();
    }

    /** Режем по границам предложений, чтобы каждый кусок был не длиннее MAX_CHUNK. */
    static List<String> split(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String sentence : text.split("(?<=[.!?…\\n])\\s+")) {
            while (sentence.length() > MAX_CHUNK) { // очень длинное предложение — режем по пробелу
                int cut = sentence.lastIndexOf(' ', MAX_CHUNK);
                if (cut <= 0) cut = MAX_CHUNK;
                flush(out, cur);
                out.add(sentence.substring(0, cut).trim());
                sentence = sentence.substring(cut).trim();
            }
            if (cur.length() + sentence.length() + 1 > MAX_CHUNK) {
                flush(out, cur);
            }
            if (!cur.isEmpty()) cur.append(' ');
            cur.append(sentence);
        }
        flush(out, cur);
        if (out.isEmpty()) out.add("…");
        return out;
    }

    private static void flush(List<String> out, StringBuilder cur) {
        if (!cur.isEmpty()) {
            out.add(cur.toString().trim());
            cur.setLength(0);
        }
    }
}
