package dev.tethium.images;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.tethium.json.Json;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** `tethium-image`: the agents' only image generator. Goes through the calling session's Tethium core for the key and the monthly limit. */
public final class ImageCli {
    private static final String HELP = """
            tethium-image — generate or edit bitmap images with the GPT Image API (billed; monthly limit set by the user).
              tethium-image --prompt "..." --out art/hero.png [--size 1024x1024|1536x1024|1024x1536|auto|WxH] [--quality low|medium|high|xhigh|max|auto]
                            [--background transparent|opaque|auto] [--format png|webp|jpeg] [--n 1..4] [--model gpt-image-...]
                            [--image ref.png ...] [--mask mask.png] [--prompt-file prompt.txt]
              tethium-image --usage          this month's spend and limit
            --image switches to editing: the listed images are references/inputs (up to 16), as --image a.png b.png or --image a.png --image b.png.
            With --n above 1 files get -1, -2 ... suffixes. The source (Codex's generator while its quota lasts, or the API) is the user's global setting.
            Next to each image a <name>.prompt.json keeps the prompt, parameters and cost. Sizes: edges multiples of 16.
            """;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();

    public static void main(String[] argv) throws Exception {
        try { System.exit(run(argv)); }
        catch (Exception e) { System.err.println("tethium-image: " + Objects.toString(e.getMessage(), e.toString())); System.exit(1); }
    }
    static int run(String[] argv) throws Exception {
        var args = new LinkedHashMap<String, List<String>>();
        for (int i = 0; i < argv.length; i++) {
            String a = argv[i];
            if (a.equals("-h") || a.equals("--help")) { System.out.print(HELP); return 0; }
            if (a.equals("--usage")) { args.put("usage", List.of()); continue; }
            if (!a.startsWith("--") || i + 1 >= argv.length) throw new IllegalArgumentException("Неверный аргумент " + a + "\n" + HELP);
            var values = args.computeIfAbsent(a.substring(2), k -> new ArrayList<>());
            values.add(argv[++i]);
            // --image takes several files in a row as well as repeated: --image a.png b.png
            if (a.equals("--image")) while (i + 1 < argv.length && !argv[i + 1].startsWith("--")) values.add(argv[++i]);
        }
        String url = System.getenv("TETHIUM_TOOLS_URL"), auth = System.getenv("TETHIUM_TOOLS_AUTH");
        if (url == null || auth == null) throw new IllegalStateException("Запускайте из сессии Tethium: нет TETHIUM_TOOLS_URL/TETHIUM_TOOLS_AUTH");
        if (args.containsKey("usage")) { System.out.println(Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(tool(url, auth, "image_state", Json.object()))); return 0; }
        String prompt = one(args, "prompt");
        if (prompt == null && one(args, "prompt-file") != null) prompt = Files.readString(Path.of(one(args, "prompt-file")), StandardCharsets.UTF_8);
        if (prompt == null || prompt.isBlank()) throw new IllegalArgumentException("Нужен --prompt или --prompt-file\n" + HELP);
        String outArg = one(args, "out"); if (outArg == null) throw new IllegalArgumentException("Нужен --out путь.png");
        Path out = Path.of(outArg).toAbsolutePath().normalize();
        String size = Objects.requireNonNullElse(one(args, "size"), "auto"), quality = Objects.requireNonNullElse(one(args, "quality"), "auto");
        String background = one(args, "background"), format = one(args, "format"), mask = one(args, "mask");
        if (format == null) { String name = out.getFileName().toString().toLowerCase(Locale.ROOT); format = name.endsWith(".webp") ? "webp" : name.endsWith(".jpg") || name.endsWith(".jpeg") ? "jpeg" : "png"; }
        int n = Integer.parseInt(Objects.requireNonNullElse(one(args, "n"), "1")); if (n < 1 || n > 4) throw new IllegalArgumentException("--n от 1 до 4");
        var images = args.getOrDefault("image", List.of()).stream().map(p -> Path.of(p).toAbsolutePath().normalize()).toList();
        for (var p : images) if (!Files.isRegularFile(p)) throw new IllegalArgumentException("Нет файла " + p);

        var ask = Json.object("size", size, "quality", quality, "n", n, "model", Objects.toString(one(args, "model"), ""), "path", out.toString());
        var reservation = tool(url, auth, "image_reserve", ask);
        if (reservation.path("backend").asText().equals("codex")) {
            String cid = reservation.path("reservation").asText();
            try {
                var command = new ArrayList<String>(); reservation.path("codex").forEach(c -> command.add(c.asText()));
                var saved = CodexImages.generate(command, prompt, images, out, n, size, background);
                var record = tool(url, auth, "image_record", Json.object("reservation", cid, "backend", "codex", "model", "codex", "size", size, "quality", quality, "count", saved.size(), "path", String.join("\n", saved), "prompt", prompt));
                for (String path : saved) {
                    var meta = Json.object("prompt", prompt, "model", "codex", "source", "codex", "size", size, "background", Objects.toString(background, "auto"), "references", images.stream().map(Path::toString).toList(), "costUsd", 0, "createdAt", java.time.Instant.now().toString());
                    Files.writeString(sibling(Path.of(path), ".prompt.json", true), Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(meta), StandardCharsets.UTF_8);
                }
                for (String path : saved) System.out.println(path);
                System.out.printf(Locale.ROOT, "source Codex (plan quota, no API cost) · API month $%.2f of $%.2f%n", record.path("spent").asDouble(), record.path("limit").asDouble());
                return 0;
            } catch (Exception codexFailed) {
                tool(url, auth, "image_record", Json.object("reservation", cid, "failed", true));
                if (!reservation.path("fallback").asBoolean()) throw codexFailed;
                System.err.println("tethium-image: Codex не сгенерировал (" + Objects.toString(codexFailed.getMessage(), codexFailed.toString()) + "), беру GPT Image API");
                ((ObjectNode) ask).put("forceApi", true);
                reservation = tool(url, auth, "image_reserve", ask);
            }
        }
        String id = reservation.path("reservation").asText(), model = reservation.path("model").asText();
        JsonNode response; HttpResponse<String> raw;
        try {
            HttpRequest.Builder request;
            if (images.isEmpty()) {
                var body = Json.object("model", model, "prompt", prompt, "n", n, "size", size, "quality", quality, "output_format", format);
                if (background != null) ((ObjectNode) body).put("background", background);
                request = HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/images/generations")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(Json.MAPPER.writeValueAsString(body)));
            } else {
                var form = new Multipart();
                form.field("model", model); form.field("prompt", prompt); form.field("n", Integer.toString(n)); form.field("size", size); form.field("quality", quality); form.field("output_format", format);
                if (background != null) form.field("background", background);
                for (var p : images) form.file("image[]", p);
                if (mask != null) form.file("mask", Path.of(mask));
                request = HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/images/edits")).header("Content-Type", "multipart/form-data; boundary=" + form.boundary).POST(HttpRequest.BodyPublishers.ofByteArray(form.bytes()));
            }
            raw = HTTP.send(request.header("Authorization", "Bearer " + reservation.path("apiKey").asText()).timeout(Duration.ofMinutes(10)).build(), HttpResponse.BodyHandlers.ofString());
            response = Json.MAPPER.readTree(raw.body());
        } catch (Exception e) { tool(url, auth, "image_record", Json.object("reservation", id, "failed", true)); throw e; }
        if (raw.statusCode() != 200) {
            tool(url, auth, "image_record", Json.object("reservation", id, "failed", true));
            String code = response.path("error").path("code").asText(""), message = response.path("error").path("message").asText(raw.body());
            if (code.endsWith("spend_limit_exceeded")) throw new IllegalStateException("OpenAI остановил запросы по лимиту расходов в биллинге: " + message);
            throw new IllegalStateException("OpenAI " + raw.statusCode() + (code.isEmpty() ? "" : " " + code) + ": " + message);
        }
        var saved = new ArrayList<String>(); var data = response.path("data");
        for (int i = 0; i < data.size(); i++) {
            Path target = data.size() == 1 ? out : sibling(out, "-" + (i + 1));
            Files.createDirectories(target.getParent());
            Files.write(target, Base64.getDecoder().decode(data.get(i).path("b64_json").asText()));
            saved.add(target.toString());
        }
        var record = tool(url, auth, "image_record", Json.object("reservation", id, "usage", response.path("usage"), "model", model, "size", size, "quality", quality, "count", saved.size(), "path", String.join("\n", saved), "prompt", prompt));
        for (String path : saved) {
            var meta = Json.object("prompt", prompt, "model", model, "size", size, "quality", quality, "background", Objects.toString(background, "auto"), "format", format, "references", images.stream().map(Path::toString).toList(),
                    "costUsd", record.path("cost").asDouble() / saved.size(), "estimatedCost", record.path("estimated").asBoolean(), "createdAt", java.time.Instant.now().toString());
            Files.writeString(sibling(Path.of(path), ".prompt.json", true), Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(meta), StandardCharsets.UTF_8);
        }
        for (String path : saved) System.out.println(path);
        System.out.printf(Locale.ROOT, "cost $%.4f%s · month $%.2f of $%.2f%n", record.path("cost").asDouble(), record.path("estimated").asBoolean() ? " (estimated)" : "", record.path("spent").asDouble(), record.path("limit").asDouble());
        return 0;
    }
    private static Path sibling(Path p, String suffix) { return sibling(p, suffix, false); }
    private static Path sibling(Path p, String suffix, boolean replaceExtension) {
        String name = p.getFileName().toString(); int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        return p.resolveSibling(replaceExtension ? base + suffix : base + suffix + ext);
    }
    private static String one(Map<String, List<String>> args, String key) { var v = args.get(key); return v == null || v.isEmpty() ? null : v.get(v.size() - 1); }
    /** A hidden Tethium call through the session's tool channel; the result is the tool's JSON text. */
    public static JsonNode tool(String url, String auth, String name, JsonNode arguments) throws Exception {
        var body = Json.object("jsonrpc", "2.0", "id", 1, "method", "tools/call", "params", Json.object("name", name, "arguments", arguments));
        var response = HTTP.send(HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + auth).header("Content-Type", "application/json").timeout(Duration.ofMinutes(2))
                .POST(HttpRequest.BodyPublishers.ofString(Json.MAPPER.writeValueAsString(body))).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IllegalStateException("Tethium " + response.statusCode());
        var json = Json.MAPPER.readTree(response.body()); var result = json.path("result");
        if (json.has("error")) throw new IllegalStateException(json.path("error").path("message").asText());
        String text = result.path("content").path(0).path("text").asText();
        if (result.path("isError").asBoolean()) throw new IllegalStateException(text);
        return Json.MAPPER.readTree(text);
    }
    private static final class Multipart {
        final String boundary = "tethium" + UUID.randomUUID().toString().replace("-", "");
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        void field(String name, String value) { write("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n"); }
        void file(String name, Path path) throws java.io.IOException {
            String file = path.getFileName().toString(), lower = file.toLowerCase(Locale.ROOT);
            String type = lower.endsWith(".png") ? "image/png" : lower.endsWith(".webp") ? "image/webp" : "image/jpeg";
            write("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"; filename=\"" + file.replace("\"", "") + "\"\r\nContent-Type: " + type + "\r\n\r\n");
            out.writeBytes(Files.readAllBytes(path)); write("\r\n");
        }
        byte[] bytes() { write("--" + boundary + "--\r\n"); return out.toByteArray(); }
        private void write(String s) { out.writeBytes(s.getBytes(StandardCharsets.UTF_8)); }
    }
}
