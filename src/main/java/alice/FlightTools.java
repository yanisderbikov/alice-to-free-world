package alice;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Инструмент LangChain4j: самые дешёвые авиабилеты по данным Aviasales. */
public class FlightTools implements ToolSet {

    private static final String PROMPT = """
            Авиабилеты:
            - Цены на билеты узнавай только через findCheapestFlights, не отвечай по памяти. Если не назван город вылета или прилёта, переспроси.
            - Если период не назван («сколько стоит билет из Москвы в Сочи»), не передавай даты: инструмент сам ищет на два месяца вперёд. Назови две-три самые дешёвые даты с ценами.
            - Если назван период («через две недели», «в январе», «на майские», «пятнадцатого марта»), переведи его в даты dateFrom и dateTo от сегодняшней даты. «Через две недели» — неделя, которая начинается через четырнадцать дней. Конкретный день — dateFrom и dateTo одинаковые. Назови самую дешёвую дату и цену.
            - Если просят без пересадок или прямой рейс, передай directOnly=true. Иначе не передавай; если самый дешёвый вариант с пересадками, можно упомянуть и самый дешёвый прямой, если он есть в ответе.
            - Даты называй словами («десятого декабря, в среду»), цены — округлённо в рублях. Скажи, что это цены из поисков на Авиасейлс и на сайте они могут немного отличаться, только если пользователь спросит о точности.
            """;

    private static final int MAX_DAYS = 365;
    private static final int TOP = 5;

    private final AviasalesClient client;
    private final ZoneId zone;
    private final int defaultDays;

    public FlightTools(AviasalesClient client, ZoneId zone, int defaultDays) {
        this.client = client;
        this.zone = zone;
        this.defaultDays = defaultDays;
    }

    @Override
    public String prompt(Provider self) {
        return PROMPT;
    }

    /** @return null, если не задан AVIASALES_API_KEY или фича выключена (AVIASALES_ENABLED=false) */
    public static FlightTools fromEnv() {
        if (!Boolean.parseBoolean(Env.get("AVIASALES_ENABLED", "true").trim())) {
            return null;
        }
        String token = Env.get("AVIASALES_API_KEY", null);
        if (token == null) {
            return null;
        }
        return new FlightTools(
                new AviasalesClient(
                        Env.get("AVIASALES_BASE_URL", "https://api.travelpayouts.com"),
                        Env.get("AVIASALES_PLACES_URL", "https://autocomplete.travelpayouts.com"),
                        token.trim(),
                        Env.get("AVIASALES_CURRENCY", "rub")),
                Env.zone(),
                Integer.parseInt(Env.get("AVIASALES_DEFAULT_DAYS", "60")));
    }

    @Tool("Самые дешёвые авиабилеты в одну сторону между двумя городами по данным Aviasales. "
            + "Возвращает самые дешёвые даты вылета в заданном периоде (по одному лучшему билету на дату), от дешёвых к дорогим. "
            + "Без дат ищет на два месяца вперёд от сегодня.")
    public String findCheapestFlights(
            @P("Город вылета, по-русски или IATA-код, например Москва или MOW") String from,
            @P("Город прилёта, по-русски или IATA-код, например Сочи или AER") String to,
            @P(value = "Самая ранняя дата вылета, ГГГГ-ММ-ДД. Не передавай, если период не назван", required = false) String dateFrom,
            @P(value = "Самая поздняя дата вылета, ГГГГ-ММ-ДД. Не передавай, если период не назван", required = false) String dateTo,
            @P(value = "true — только прямые рейсы без пересадок; по умолчанию любые", required = false) Boolean directOnly) {
        try {
            LocalDate today = LocalDate.now(zone);
            LocalDate start = parse(dateFrom, today);
            if (start.isBefore(today)) {
                start = today;
            }
            LocalDate end = parse(dateTo, start.plusDays(dateFrom == null || dateFrom.isBlank() ? defaultDays : 0));
            if (end.isBefore(start)) {
                return "Ошибка: dateTo раньше dateFrom (или период уже прошёл). Сегодня " + today + ".";
            }
            if (end.isAfter(today.plusDays(MAX_DAYS))) {
                end = today.plusDays(MAX_DAYS);
                if (end.isBefore(start)) {
                    return "Билеты дальше чем на год вперёд Aviasales не показывает.";
                }
            }
            boolean direct = Boolean.TRUE.equals(directOnly);

            AviasalesClient.Place origin = resolve(from);
            AviasalesClient.Place destination = resolve(to);
            if (origin == null) {
                return "Ошибка: не нашёл город «" + from + "». Уточни название у пользователя.";
            }
            if (destination == null) {
                return "Ошибка: не нашёл город «" + to + "». Уточни название у пользователя.";
            }
            if (origin.code().equals(destination.code())) {
                return "Ошибка: город вылета и прилёта совпадают (" + origin.name() + ").";
            }

            // Лучший билет на каждую дату вылета в периоде.
            Map<LocalDate, JsonNode> bestByDate = new LinkedHashMap<>();
            JsonNode bestDirect = null;
            for (YearMonth m = YearMonth.from(start); !m.isAfter(YearMonth.from(end)); m = m.plusMonths(1)) {
                for (JsonNode t : client.cheapestInMonth(origin.code(), destination.code(), m, direct)) {
                    LocalDate date = departureDate(t);
                    if (date == null || date.isBefore(start) || date.isAfter(end)) {
                        continue;
                    }
                    bestByDate.merge(date, t, (a, b) -> price(b) < price(a) ? b : a);
                    if (t.path("transfers").asInt() == 0 && (bestDirect == null || price(t) < price(bestDirect))) {
                        bestDirect = t;
                    }
                }
            }

            String route = origin.name() + " (" + origin.code() + ") — " + destination.name() + " (" + destination.code() + ")";
            String period = start.equals(end) ? start + " " + weekday(start) : "с " + start + " по " + end;
            String header = route + ", вылет " + period + (direct ? ", только прямые" : ", с пересадками и без")
                    + ", цены в " + client.currency().toUpperCase() + ", билет в одну сторону.";
            if (bestByDate.isEmpty()) {
                return header + " Билетов не найдено: в данных Aviasales нет цен на эти даты"
                        + (direct ? " без пересадок. Можно предложить поискать с пересадками." : ". Можно предложить другие даты.");
            }

            List<JsonNode> sorted = new ArrayList<>(bestByDate.values());
            sorted.sort(Comparator.comparingInt(FlightTools::price).thenComparing(t -> t.path("departure_at").asText()));
            StringBuilder out = new StringBuilder(header)
                    .append(" Дат с ценами: ").append(sorted.size()).append(". Самые дешёвые:");
            for (int i = 0; i < Math.min(TOP, sorted.size()); i++) {
                out.append(' ').append(i + 1).append(") ").append(describe(sorted.get(i))).append(';');
            }
            if (!direct && sorted.get(0).path("transfers").asInt() > 0 && bestDirect != null) {
                out.append(" Самый дешёвый прямой: ").append(describe(bestDirect)).append(';');
            }
            out.setLength(out.length() - 1);
            return out.append('.').toString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Ошибка: запрос прерван";
        } catch (Exception e) {
            return "Ошибка: " + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private AviasalesClient.Place resolve(String term) throws Exception {
        if (term == null || term.isBlank()) {
            return null;
        }
        return client.place(term);
    }

    private static LocalDate parse(String s, LocalDate fallback) {
        if (s == null || s.isBlank()) {
            return fallback;
        }
        try {
            return LocalDate.parse(s.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("дата «" + s + "» не в формате ГГГГ-ММ-ДД");
        }
    }

    private static LocalDate departureDate(JsonNode ticket) {
        String at = ticket.path("departure_at").asText(""); // местное время вылета: 2026-12-10T07:30:00+03:00
        try {
            return at.length() >= 10 ? LocalDate.parse(at.substring(0, 10)) : null;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static int price(JsonNode ticket) {
        return ticket.path("price").asInt(Integer.MAX_VALUE);
    }

    private static String describe(JsonNode t) {
        LocalDate date = departureDate(t);
        String at = t.path("departure_at").asText("");
        int transfers = t.path("transfers").asInt();
        int minutes = t.path("duration_to").asInt(t.path("duration").asInt());
        StringBuilder s = new StringBuilder()
                .append(date).append(' ').append(weekday(date))
                .append(at.length() >= 16 ? ", вылет в " + at.substring(11, 16) : "")
                .append(": ").append(price(t))
                .append(transfers == 0 ? ", без пересадок" : ", пересадок " + transfers);
        String airline = t.path("airline").asText("");
        if (!airline.isBlank()) {
            s.append(", авиакомпания ").append(airline);
        }
        if (minutes > 0) {
            s.append(", в пути ").append(minutes / 60).append(" ч ").append(minutes % 60).append(" мин");
        }
        return s.toString();
    }

    private static String weekday(LocalDate date) {
        DayOfWeek d = date.getDayOfWeek();
        return "(" + d.getDisplayName(TextStyle.FULL, Locale.forLanguageTag("ru")) + ")";
    }
}
