package dev.tethium.images;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.tethium.core.SessionStore;
import dev.tethium.json.Json;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/**
 * GPT Image API is the only way agents make images. The core keeps the key and a monthly limit: every call is reserved
 * before it goes out and recorded with its real cost after. With an admin key the month is also read from OpenAI billing,
 * and the larger of the two figures counts against the limit.
 * Its state is guarded by the store's own monitor: tool calls arrive already holding it, so a second monitor here would be taken
 * in the opposite order by the window's snapshot and stop the whole core.
 */
public final class ImageBilling {
    public static final String DEFAULT_MODEL = "gpt-image-2.6-sunburst";
    /** USD per 1M tokens, the same for every current GPT Image model. */
    static final double TEXT_IN = 5, IMAGE_IN = 8, IMAGE_OUT = 30;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private final Path file;
    private final SessionStore store;
    private ObjectNode config;
    private final Map<String, Double> reserved = new HashMap<>();
    private volatile double billing = -1; private volatile long billingAt; private volatile String billingMonth = "", billingError = "";

    public ImageBilling(Path data, SessionStore store) throws IOException {
        this.file = data.resolve("images.json"); this.store = store;
        config = Files.isRegularFile(file) && Json.MAPPER.readTree(file.toFile()) instanceof ObjectNode saved ? saved : Json.object();
    }
    private void save() throws IOException {synchronized(store){
        Path tmp = file.resolveSibling("images.tmp"); Json.MAPPER.writeValue(tmp.toFile(), config);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }}
    static String month(long at) { return YearMonth.from(Instant.ofEpochMilli(at).atZone(ZoneOffset.UTC)).toString(); }
    static long monthStart(String month) { return YearMonth.parse(month).atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(); }

    /** Key, limit, admin key, default model; blank values leave the saved ones. */
    public JsonNode configure(JsonNode body) throws IOException {synchronized(store){
        for (String key : List.of("apiKey", "adminKey", "model")) if (body.hasNonNull(key) && !body.path(key).asText().isBlank()) config.put(key, body.path(key).asText().strip());
        if (body.path("clearAdminKey").asBoolean()) config.remove("adminKey");
        if (body.hasNonNull("backend")) { String b = body.path("backend").asText(); if (!List.of("auto", "api", "codex").contains(b)) throw new IllegalArgumentException("Источник: auto, api или codex"); config.put("backend", b); }
        if (body.has("monthlyLimit")) { double limit = body.path("monthlyLimit").asDouble(); if (limit < 0) throw new IllegalArgumentException("Лимит не может быть отрицательным"); config.put("monthlyLimit", limit); }
        save(); billingAt = 0; return state();
    }}
    public JsonNode state() {synchronized(store){
        String month = month(System.currentTimeMillis()); double local = local(month);
        return Json.object("configured", !config.path("apiKey").asText().isEmpty(), "adminKey", !config.path("adminKey").asText().isEmpty(),
                "model", config.path("model").asText(DEFAULT_MODEL), "month", month, "limit", config.path("monthlyLimit").asDouble(0),
                "local", round(local), "billing", billingMonth.equals(month) && billing >= 0 ? round(billing) : null, "billingAt", billingAt, "billingError", billingError,
                "spent", round(spent(month, local)), "reserved", round(reserved.values().stream().mapToDouble(Double::doubleValue).sum()), "images", count(month), "backend", backend());
    }}
    private double spent(String month, double local) { return Math.max(local, billingMonth.equals(month) && billing >= 0 ? billing : 0); }
    private double local(String month) { try { return store.imageSpend(monthStart(month)); } catch (Exception e) { return 0; } }
    private long count(String month) { try { return store.imageCount(monthStart(month)); } catch (Exception e) { return 0; } }
    private static double round(double v) { return Math.round(v * 10000) / 10000.0; }

    /** Upper bound of one call: max quality, by area, per image. */
    static double estimate(String size, String quality, int n) {
        double area = 1;
        var m = java.util.regex.Pattern.compile("(\\d+)x(\\d+)").matcher(size == null ? "" : size);
        if (m.matches()) area = Math.max(0.25, Integer.parseInt(m.group(1)) * (double) Integer.parseInt(m.group(2)) / (1024 * 1024));
        else if ("auto".equals(size)) area = 1.5;
        double perImage = switch (quality == null ? "auto" : quality) { case "low" -> 0.03; case "medium" -> 0.07; case "high" -> 0.22; default -> 0.25; };
        return Math.max(1, n) * perImage * area + 0.02;
    }

    /** Whether Codex sessions may use Codex's own image generator directly: every source setting but "API only". */
    public static boolean codexDirectAllowed(Path data) {
        try { var f = data.resolve("images.json"); return !Files.isRegularFile(f) || !Json.MAPPER.readTree(f.toFile()).path("backend").asText("auto").equals("api"); }
        catch (Exception e) { return true; }
    }
    /** Where images come from: "auto" — Codex's own generator while its quota lasts, then the API; "api"; "codex". */
    public String backend() {synchronized(store){ return config.path("backend").asText("auto"); }}
    /**
     * Before a call: picks the source. Codex costs no money (it spends the Codex plan quota) and is run by the calling command
     * itself; the API path checks the limit with this call's upper bound held back and hands the key over.
     */
    public JsonNode reserve(String session, JsonNode args, boolean codexAvailable, List<String> codexCommand) {synchronized(store){
        String backend = backend();
        boolean codex = !args.path("forceApi").asBoolean() && (backend.equals("codex") || backend.equals("auto") && codexAvailable && !codexCommand.isEmpty());
        if (backend.equals("codex") && (!codexAvailable || codexCommand.isEmpty())) throw new IllegalStateException("Источник изображений — только Codex, а его квота сейчас исчерпана или Codex недоступен");
        if (codex) {
            String id = UUID.randomUUID().toString(); reserved.put(id, 0.0);
            return Json.object("reservation", id, "backend", "codex", "codex", codexCommand, "fallback", backend.equals("auto"));
        }
        return reserve(session, args);
    }}
    /** Before an API call: checks the limit with this call's upper bound held back and hands the key to the calling command. */
    public JsonNode reserve(String session, JsonNode args) {synchronized(store){
        String key = config.path("apiKey").asText();
        if (key.isEmpty()) throw new IllegalStateException("Ключ GPT Image API не задан: его вводит пользователь в Tethium (панель квот → Изображения)");
        double limit = config.path("monthlyLimit").asDouble(0);
        if (limit <= 0) throw new IllegalStateException("Месячный лимит на изображения не задан: его задаёт пользователь в Tethium (панель квот → Изображения)");
        String month = month(System.currentTimeMillis());
        double held = reserved.values().stream().mapToDouble(Double::doubleValue).sum();
        double cost = estimate(args.path("size").asText("auto"), args.path("quality").asText("auto"), args.path("n").asInt(1));
        double spent = spent(month, local(month));
        if (spent + held + cost > limit) throw new IllegalStateException(String.format(Locale.ROOT, "Месячный лимит на изображения исчерпан: потрачено $%.2f из $%.2f%s, этот запрос может стоить до $%.2f. Поднять лимит может только пользователь.", spent, limit, held > 0 ? String.format(Locale.ROOT, " (ещё $%.2f в идущих запросах)", held) : "", cost));
        String id = UUID.randomUUID().toString(); reserved.put(id, cost);
        return Json.object("reservation", id, "apiKey", key, "model", args.path("model").asText("").startsWith("gpt-image") ? args.path("model").asText() : config.path("model").asText(DEFAULT_MODEL), "maxCost", cost, "remaining", round(limit - spent - held));
    }}
    /** After a call: the real cost from the response usage, or the reserved bound when OpenAI did not report it. */
    public JsonNode record(String projectId, String session, JsonNode args) throws Exception {synchronized(store){
        Double held = reserved.remove(args.path("reservation").asText());
        if (held == null) throw new IllegalArgumentException("Неизвестный запрос на изображение");
        if (args.path("failed").asBoolean() && !args.has("usage")) return Json.object("cost", 0);
        var usage = args.path("usage"); boolean viaCodex = args.path("backend").asText().equals("codex");
        boolean estimated = !viaCodex && !usage.has("output_tokens");
        double cost = viaCodex ? 0 : estimated ? held : cost(usage);
        store.recordImage(System.currentTimeMillis(), projectId, session, args.path("model").asText(), args.path("size").asText(), args.path("quality").asText(), args.path("count").asInt(1), cost, estimated, args.path("path").asText(), args.path("prompt").asText());
        String month = month(System.currentTimeMillis());
        return Json.object("cost", round(cost), "estimated", estimated, "spent", round(spent(month, local(month))), "limit", config.path("monthlyLimit").asDouble(0));
    }}
    static double cost(JsonNode usage) {
        var in = usage.path("input_tokens_details");
        long input = usage.path("input_tokens").asLong(), image = in.path("image_tokens").asLong(), text = in.has("text_tokens") ? in.path("text_tokens").asLong() : input - image;
        return (text * TEXT_IN + image * IMAGE_IN + usage.path("output_tokens").asLong() * IMAGE_OUT) / 1_000_000;
    }
    /** OpenAI's own figure for the month's image line items; needs an admin key. Runs off any lock. */
    public void syncBilling() {
        String admin; synchronized (store) { admin = config.path("adminKey").asText(); }
        if (admin.isEmpty()) { billing = -1; billingError = ""; return; }
        String month = month(System.currentTimeMillis()); long start = monthStart(month) / 1000;
        try {
            double total = 0; String page = null;
            do {
                var request = HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/organization/costs?start_time=" + start + "&bucket_width=1d&limit=31&group_by=line_item" + (page == null ? "" : "&page=" + page)))
                        .header("Authorization", "Bearer " + admin).timeout(Duration.ofSeconds(60)).GET().build();
                var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) throw new IOException("OpenAI " + response.statusCode() + ": " + response.body().substring(0, Math.min(300, response.body().length())));
                var json = Json.MAPPER.readTree(response.body());
                for (var bucket : json.path("data")) for (var result : bucket.path("results"))
                    if (result.path("line_item").asText("").toLowerCase(Locale.ROOT).contains("image")) total += result.path("amount").path("value").asDouble();
                page = json.path("has_more").asBoolean() ? json.path("next_page").asText(null) : null;
            } while (page != null);
            billing = total; billingMonth = month; billingError = "";
        } catch (Exception e) { billingError = Objects.toString(e.getMessage(), e.toString()); }
        billingAt = System.currentTimeMillis();
    }
    public boolean billingDue() { return System.currentTimeMillis() - billingAt > 30 * 60_000L; }
}
