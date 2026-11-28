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
 * Логика навыка. Алиса ждёт ответ не дольше 4,5 секунды, а модель может думать дольше, поэтому:
 * ждём ответ до ALICE_WAIT_MS; не успели — просим сказать «ну что» и отдаём готовый ответ на следующей реплике.
 * Сам навык заговорить не может (протокол Алисы — только ответ на реплику), поэтому в «дайте подумать»
 * вставляем паузу: пока колонка её выдерживает, модель успевает додумать, и ответ готов к первому же слову пользователя.
 * Длинные ответы режем на куски до 1024 символов и выдаём по «дальше».
 * Модель ответа (Claude / ChatGPT) у каждого пользователя своя; переключает её сама модель инструментом setModel.
 */
public class AliceHandler {
    private static final int MAX_CHUNK = 900;
    private static final String MORE_SUFFIX = " … Сказать дальше?";
    private static final Set<String> RESET = Set.of(
            "забудь", "забудь все", "забудь всё", "новый разговор", "начни заново", "сброс", "сбрось контекст", "очисти контекст");
    private static final Set<String> CONTINUE = Set.of(
            "дальше", "давай дальше", "продолжай", "продолжи", "да", "давай", "еще", "ещё", "ну", "ну что", "ну и", "говори");

    private static final java.util.concurrent.ExecutorService EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    /** Ответ навыка: text — что показать, tts — что произнести (null — то же, что text). */
    public record Answer(String text, String tts) {
        static Answer of(String text) {
            return new Answer(text, null);
        }
    }

    private final Map<Provider, ClaudeService> models;
    private final Provider defaultProvider;
    private final long waitMs = Long.parseLong(ClaudeService.env("ALICE_WAIT_MS", "3500"));
    private final long thinkPauseMs = Long.parseLong(ClaudeService.env("ALICE_THINK_PAUSE_MS", "2000"));
    private final Map<String, Conversation> conversations = new ConcurrentHashMap<>();

    public AliceHandler(Map<Provider, ClaudeService> models, Provider defaultProvider) {
        this.models = models;
        this.defaultProvider = defaultProvider;
    }

    public Answer handle(String userKey, String command, String utterance, boolean newSession) {
        if ("ping".equals(normalize(utterance))) {
            return Answer.of("pong");
        }
        String cmd = normalize(command);

        Conversation conv = conversations.computeIfAbsent(userKey, k -> new Conversation());
        CompletableFuture<String> future;
        boolean checkIn;

        synchronized (conv) {
            if (cmd.isEmpty()) {
                return Answer.of(newSession && conv.pending == null
                        ? "Привет! Сейчас отвечает " + providerOf(conv).title + ". Спрашивайте что угодно, я помню наш разговор. "
                                + "Скажите «забудь всё», чтобы начать заново, или «поставь модель», чтобы сменить модель ответа."
                        : "Я слушаю.");
            }
            if (RESET.contains(cmd)) {
                conv.reset();
                return Answer.of("Хорошо, начинаем разговор с чистого листа.");
            }
            if (conv.pending != null) {
                future = conv.pending;
                checkIn = true;
            } else if (!conv.chunks.isEmpty() && CONTINUE.contains(cmd)) {
                return Answer.of(nextChunk(conv));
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
                    return Answer.of("Я слушаю.");
                }
                conv.pending = null;
                conv.chunks.clear();
                conv.chunks.addAll(split(cleanForSpeech(answer)));
                return Answer.of(nextChunk(conv));
            }
        } catch (TimeoutException e) {
            return thinking(checkIn ? "Ещё думаю над вашим вопросом." : "Хороший вопрос, дайте подумать.");
        } catch (InterruptedException | ExecutionException e) {
            synchronized (conv) {
                if (conv.pending == future) {
                    conv.pending = null;
                }
            }
            System.err.println("Model error for " + userKey + ": " + e);
            return Answer.of("Не получилось получить ответ. Попробуйте спросить ещё раз.");
        }
    }

    /**
     * «Дайте подумать»: в озвучку вставляем паузу, чтобы к моменту, когда колонка снова начнёт слушать,
     * ответ с большой вероятностью уже был готов и прозвучал после первого же слова пользователя.
     */
    private Answer thinking(String lead) {
        String ask = "Скажите «ну что», и я отвечу.";
        String tts = thinkPauseMs > 0 ? lead + " sil <[" + thinkPauseMs + "]> " + ask : null;
        return new Answer(lead + " " + ask, tts);
    }

    private Provider providerOf(Conversation conv) {
        return conv.provider != null && models.containsKey(conv.provider) ? conv.provider : defaultProvider;
    }

    /** Вызывается инструментом setModel из потока, в котором думает модель. @return результат для модели */
    private String switchModel(Conversation conv, int generation, Provider target) {
        synchronized (conv) {
            if (conv.generation != generation) {
                return "Ошибка: разговор уже сброшен, модель не переключена.";
            }
            Provider current = providerOf(conv);
            if (!models.containsKey(target)) {
                return "Ошибка: модель " + target.title + " не настроена на сервере (не задан ключ API). "
                        + "По-прежнему отвечает " + current.title + ".";
            }
            if (current == target) {
                return "Модель " + target.title + " уже выбрана, ничего менять не нужно.";
            }
            conv.provider = target;
            System.out.println("Model switched: " + current.title + " -> " + target.title);
            return "Готово: начиная со следующей реплики пользователю отвечает " + target.title + ".";
        }
    }

    private CompletableFuture<String> startAsk(Conversation conv) {
        var snapshot = conv.snapshot();
        int generation = conv.generation;
        ClaudeService model = models.get(providerOf(conv));
        CompletableFuture<String> f = CompletableFuture.supplyAsync(() -> {
            ModelSwitchTool.CURRENT.set(target -> switchModel(conv, generation, target));
            try {
                return model.ask(snapshot);
            } finally {
                ModelSwitchTool.CURRENT.remove();
            }
        }, EXECUTOR);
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
