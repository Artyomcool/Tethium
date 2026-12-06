package dev.tethium.pages;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.tethium.json.Json;
import java.io.*;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pages that projects publish on the Cloudflare worker: https://worker/p/project/page/... The core keeps one socket to the
 * worker's pages room; each browser request arrives over it and is answered from a project folder or a local port, once the
 * request carries a key whose grants cover the page. Keys are issued here; only their hashes are kept.
 */
public final class PagePublisher implements AutoCloseable {
    private static final int REQ_HEAD = 1, REQ_BODY = 2, REQ_END = 3, RES_HEAD = 4, RES_BODY = 5, RES_END = 6, RES_ERROR = 7, CHUNK = 256 * 1024;
    private static final String NAME = "[a-z0-9][a-z0-9-]{0,40}", ROOM = "main", COOKIE = "tethium_page_key";
    private static final String ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final Set<String> NOT_FORWARDED = Set.of("host", "connection", "content-length", "expect", "upgrade", "keep-alive", "transfer-encoding", "te", "trailer", "proxy-authorization", "http2-settings");
    private static final Pattern PATH = Pattern.compile("^/p/([a-z0-9][a-z0-9-]{0,60})/([a-z0-9][a-z0-9-]{0,40})(/[^?]*)?(\\?.*)?$");
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Path file;
    private final String wss, admission;
    private final ObjectNode registry;
    private final ExecutorService loops = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final HttpClient local = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    private volatile boolean closed, running; private volatile String lastError = ""; private volatile long connectedAt;
    private final boolean connect;

    public PagePublisher(Path data, boolean connect) throws IOException {
        this.connect = connect;
        file = data.resolve("pages.json");
        registry = Files.isRegularFile(file) && Json.MAPPER.readTree(file.toFile()) instanceof ObjectNode saved ? saved : Json.object();
        // Pages of the first version had secret links and no project slug: they are not carried over.
        if (registry.path("version").asInt() < 2) { registry.removeAll(); registry.put("version", 2); }
        if (!registry.has("pages")) registry.set("pages", Json.MAPPER.createArrayNode());
        if (!registry.has("keys")) registry.set("keys", Json.MAPPER.createArrayNode());
        String url = "", key = "";
        Path relay = data.resolve("mobile").resolve("relay.json");
        if (Files.isRegularFile(relay)) { var n = Json.MAPPER.readTree(relay.toFile()); url = n.path("url").asText().replaceFirst("/+$", ""); key = n.path("admission").asText(); }
        wss = url; admission = key;
        ensureRunning();
    }
    private static String random(int n) { var s = new StringBuilder(); for (int i = 0; i < n; i++) s.append(ALNUM.charAt(RANDOM.nextInt(ALNUM.length()))); return s.toString(); }
    private boolean enabled() { return wss.startsWith("wss://") && !admission.isBlank(); }
    private String origin() { return wss.replaceFirst("^wss://", "https://"); }
    /** A project's part of the address: its folder name, lowercased, other characters as hyphens. */
    public static String slug(Path projectRoot) {
        String s = projectRoot.getFileName().toString().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        return s.isEmpty() ? "project" : s.length() > 60 ? s.substring(0, 60) : s;
    }
    private synchronized void save() throws IOException {
        Path tmp = file.resolveSibling("pages.tmp"); Json.MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), registry);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
    private static String hash(String key) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    // ---- pages ----
    /** Publishes or replaces a page of a project. Exactly one of path (a folder or file in the project) or port. */
    public synchronized JsonNode publish(String projectId, Path projectRoot, Path directory, String name, String path, int port) throws IOException {
        if (!enabled()) throw new IllegalStateException("Cloudflare-шлюз Tethium не настроен (mobile/relay.json)");
        if (!name.matches(NAME)) throw new IllegalArgumentException("Имя страницы: строчные латинские буквы, цифры и дефис");
        if ((path == null || path.isBlank()) == (port <= 0)) throw new IllegalArgumentException("Укажите либо path (папку или файл проекта), либо port (локальный сервер 127.0.0.1)");
        String slug = slug(projectRoot);
        for (var p : registry.path("pages")) if (p.path("slug").asText().equals(slug) && !p.path("project").asText().equals(projectId))
            throw new IllegalStateException("Адрес /p/" + slug + "/ уже занят другим проектом с таким же именем папки");
        var entry = Json.object("name", name, "project", projectId, "slug", slug, "createdAt", System.currentTimeMillis());
        if (port > 0) { if (port > 65535) throw new IllegalArgumentException("Неверный порт"); entry.put("port", port); }
        else {
            Path target = directory.resolve(path).toRealPath();
            if (!target.startsWith(projectRoot.toRealPath())) throw new IllegalArgumentException("Публиковать можно только файлы внутри проекта");
            entry.put("path", target.toString());
        }
        var pages = (ArrayNode) registry.path("pages");
        for (int i = 0; i < pages.size(); i++) if (pages.get(i).path("slug").asText().equals(slug) && pages.get(i).path("name").asText().equals(name)) { pages.remove(i); break; }
        pages.add(entry); save(); ensureRunning();
        return describe(entry);
    }
    public synchronized JsonNode unpublish(String projectId, String name) throws IOException {
        var pages = (ArrayNode) registry.path("pages");
        for (int i = 0; i < pages.size(); i++) if (pages.get(i).path("project").asText().equals(projectId) && pages.get(i).path("name").asText().equals(name)) { pages.remove(i); save(); return Json.object("removed", name); }
        throw new IllegalArgumentException("Нет страницы " + name);
    }
    public synchronized JsonNode list(String projectId) {
        var out = Json.MAPPER.createArrayNode();
        for (var p : registry.path("pages")) if (projectId == null || p.path("project").asText().equals(projectId)) out.add(describe(p));
        return Json.object("pages", out, "online", running && connectedAt > 0, "lastError", lastError,
                "access", "Every page needs a key; keys and their grants are issued by the user in Tethium. Open a page once with ?key=<key> (kept in a cookie) or send Authorization: Bearer <key>.");
    }
    private JsonNode describe(JsonNode p) {
        String id = p.path("slug").asText() + "/" + p.path("name").asText();
        var keys = Json.MAPPER.createArrayNode();
        for (var k : registry.path("keys")) if (allows(k, p.path("slug").asText(), p.path("name").asText())) keys.add(k.path("label").asText());
        return Json.object("name", p.path("name").asText(), "id", id, "url", origin() + "/p/" + id + "/", "source", p.has("port") ? "http://127.0.0.1:" + p.path("port").asInt() : p.path("path").asText(), "keys", keys);
    }
    private synchronized JsonNode page(String slug, String name) {
        for (var p : registry.path("pages")) if (p.path("slug").asText().equals(slug) && p.path("name").asText().equals(name)) return p;
        return null;
    }

    // ---- keys ----
    /** Grants: "project/page", "project/*" or "*". */
    private static List<String> grants(JsonNode body) {
        var out = new ArrayList<String>();
        var source = body.path("grants");
        if (source.isTextual()) for (String g : source.asText().split("[,\\s]+")) { if (!g.isBlank()) out.add(g.strip()); }
        else for (var g : source) if (!g.asText().isBlank()) out.add(g.asText().strip());
        for (String g : out) if (!g.matches("\\*|\\*/\\*|[a-z0-9][a-z0-9-]{0,60}/(\\*|[a-z0-9][a-z0-9-]{0,40})")) throw new IllegalArgumentException("Право: проект/страница, проект/* или * — не " + g);
        if (out.isEmpty()) throw new IllegalArgumentException("Укажите права ключа (grants)");
        return out;
    }
    public synchronized JsonNode issueKey(JsonNode body) throws IOException {
        String label = body.path("label").asText("").strip(); if (label.isEmpty()) throw new IllegalArgumentException("Укажите название ключа (label)");
        String key = "tpk_" + random(32), id = random(8);
        ((ArrayNode) registry.path("keys")).add(Json.object("id", id, "label", label, "hash", hash(key), "grants", grants(body), "createdAt", System.currentTimeMillis(), "lastUsedAt", 0));
        save();
        return Json.object("id", id, "label", label, "key", key, "grants", grants(body), "note", "Ключ показывается один раз: в Tethium хранится только его хэш.");
    }
    public synchronized JsonNode updateKey(JsonNode body) throws IOException {
        var k = key(body.path("id").asText()); ((ObjectNode) k).set("grants", Json.MAPPER.valueToTree(grants(body)));
        if (body.hasNonNull("label") && !body.path("label").asText().isBlank()) ((ObjectNode) k).put("label", body.path("label").asText().strip());
        save(); return keyView(k);
    }
    public synchronized JsonNode revokeKey(String id) throws IOException {
        var keys = (ArrayNode) registry.path("keys");
        for (int i = 0; i < keys.size(); i++) if (keys.get(i).path("id").asText().equals(id)) { var label = keys.get(i).path("label").asText(); keys.remove(i); save(); return Json.object("revoked", id, "label", label); }
        throw new IllegalArgumentException("Нет ключа " + id);
    }
    public synchronized JsonNode keys() {
        var out = Json.MAPPER.createArrayNode(); for (var k : registry.path("keys")) out.add(keyView(k));
        return Json.object("keys", out, "pages", list(null).path("pages"));
    }
    private JsonNode key(String id) { for (var k : registry.path("keys")) if (k.path("id").asText().equals(id)) return k; throw new IllegalArgumentException("Нет ключа " + id); }
    private static JsonNode keyView(JsonNode k) { return Json.object("id", k.path("id").asText(), "label", k.path("label").asText(), "grants", k.path("grants"), "createdAt", k.path("createdAt").asLong(), "lastUsedAt", k.path("lastUsedAt").asLong()); }
    private static boolean allows(JsonNode key, String slug, String name) {
        for (var g : key.path("grants")) { String s = g.asText(); if (s.equals("*") || s.equals("*/*") || s.equals(slug + "/*") || s.equals(slug + "/" + name)) return true; }
        return false;
    }
    /** The key's record when the presented key is known, else null. */
    private synchronized JsonNode keyFor(String presented) {
        if (presented == null || presented.isBlank()) return null;
        String h = hash(presented.strip());
        for (var k : registry.path("keys")) if (MessageDigest.isEqual(k.path("hash").asText().getBytes(StandardCharsets.US_ASCII), h.getBytes(StandardCharsets.US_ASCII))) {
            if (System.currentTimeMillis() - k.path("lastUsedAt").asLong() > 3_600_000L) { ((ObjectNode) k).put("lastUsedAt", System.currentTimeMillis()); try { save(); } catch (IOException ignored) { } }
            return k;
        }
        return null;
    }

    // ---- connection ----
    private synchronized void ensureRunning() {
        if (!connect || closed || running || !enabled() || registry.path("pages").isEmpty()) return;
        running = true; loops.execute(this::loop);
    }
    private void loop() {
        long delay = 1_000;
        try {
            while (!closed && !registry.path("pages").isEmpty()) {
                var listener = new Listener();
                try {
                    var socket = http.newWebSocketBuilder().header("x-tethium-ticket", ticket()).header("x-tethium-role", "pages").connectTimeout(Duration.ofSeconds(10))
                            .buildAsync(URI.create(wss + "/v1/pages/" + ROOM), listener).get(20, TimeUnit.SECONDS);
                    listener.socket = socket; connectedAt = System.currentTimeMillis(); lastError = ""; delay = 1_000;
                    while (!closed && !listener.closed.isDone()) {
                        try { listener.closed.get(20, TimeUnit.SECONDS); } catch (TimeoutException idle) { listener.text("@tethium-host-probe"); }
                    }
                } catch (Exception e) { lastError = Objects.toString(e.getMessage(), e.toString()); }
                finally { listener.abort(); connectedAt = 0; }
                if (closed) return;
                Thread.sleep(delay); delay = Math.min(30_000, delay * 2);
            }
        } catch (InterruptedException ignored) { }
        finally { running = false; if (!closed && !registry.path("pages").isEmpty()) ensureRunning(); }
    }
    private String ticket() throws Exception {
        var mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(admission.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal((ROOM + "\npages").getBytes(StandardCharsets.UTF_8)));
    }

    private static Map<String, String> query(String q) {
        var out = new LinkedHashMap<String, String>(); if (q == null || q.isEmpty()) return out;
        for (String part : q.replaceFirst("^\\?", "").split("&")) { if (part.isEmpty()) continue; int at = part.indexOf('='); out.put(URLDecoder.decode(at < 0 ? part : part.substring(0, at), StandardCharsets.UTF_8), at < 0 ? "" : URLDecoder.decode(part.substring(at + 1), StandardCharsets.UTF_8)); }
        return out;
    }
    private static String cookie(String header) {
        if (header == null) return null;
        for (String part : header.split(";")) { part = part.strip(); if (part.startsWith(COOKIE + "=")) return part.substring(COOKIE.length() + 1); }
        return null;
    }
    private static String withoutOurCookie(String header) {
        var kept = new ArrayList<String>(); for (String part : header.split(";")) if (!part.strip().startsWith(COOKIE + "=")) kept.add(part.strip());
        return String.join("; ", kept);
    }
    private static String html(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"); }
    private static String loginPage(String next, String message) {
        return "<!doctype html><html lang=ru><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'><title>Доступ по ключу</title>"
                + "<body style='font:16px system-ui;margin:3em;max-width:30em'><h2>Доступ по ключу</h2><p>" + html(message) + "</p>"
                + "<form method=post action='/p/_login'><input type=hidden name=next value=\"" + html(next) + "\">"
                + "<input name=key type=password autocomplete=off placeholder='tpk_…' style='font:inherit;width:100%;padding:.5em;box-sizing:border-box' autofocus>"
                + "<p><button style='font:inherit;padding:.4em 1.2em'>Войти</button></p></form></body></html>";
    }

    private final class Listener implements WebSocket.Listener {
        volatile WebSocket socket; final CompletableFuture<Void> closed = new CompletableFuture<>();
        private final Object sendLock = new Object();
        private ByteArrayOutputStream message = new ByteArrayOutputStream();
        private final Map<Integer, Incoming> requests = new ConcurrentHashMap<>();
        record Incoming(String head, ByteArrayOutputStream body) {}
        public void onOpen(WebSocket s) { socket = s; s.request(1); }
        public CompletionStage<?> onText(WebSocket s, CharSequence data, boolean last) { s.request(1); return null; }
        public CompletionStage<?> onBinary(WebSocket s, ByteBuffer data, boolean last) {
            byte[] part = new byte[data.remaining()]; data.get(part); message.write(part, 0, part.length);
            if (last) { byte[] frame = message.toByteArray(); message = new ByteArrayOutputStream(); receive(frame); }
            s.request(1); return null;
        }
        public CompletionStage<?> onClose(WebSocket s, int status, String reason) { closed.complete(null); return null; }
        public void onError(WebSocket s, Throwable error) { closed.complete(null); }
        void abort() { var s = socket; if (s != null && !s.isOutputClosed()) s.abort(); closed.complete(null); }
        void text(String t) { synchronized (sendLock) { var s = socket; if (s != null && !s.isOutputClosed()) s.sendText(t, true).join(); } }
        void send(int type, int id, byte[] payload, int offset, int length) {
            var b = ByteBuffer.allocate(5 + length); b.put((byte) type).putInt(id).put(payload, offset, length).flip();
            synchronized (sendLock) { var s = socket; if (s == null || s.isOutputClosed()) throw new UncheckedIOException(new IOException("Pages socket closed")); s.sendBinary(b, true).join(); }
        }
        private void receive(byte[] frame) {
            if (frame.length < 5) return;
            int type = frame[0] & 255, id = ByteBuffer.wrap(frame, 1, 4).getInt();
            switch (type) {
                case REQ_HEAD -> requests.put(id, new Incoming(new String(frame, 5, frame.length - 5, StandardCharsets.UTF_8), new ByteArrayOutputStream()));
                case REQ_BODY -> { var r = requests.get(id); if (r != null) r.body.write(frame, 5, frame.length - 5); }
                case REQ_END -> { var r = requests.remove(id); if (r != null) loops.execute(() -> answer(id, r)); }
                default -> { }
            }
        }
        private void answer(int id, Incoming r) {
            try { serve(id, r.head, r.body.toByteArray()); }
            catch (Exception e) { try { byte[] t = Objects.toString(e.getMessage(), "Ошибка").getBytes(StandardCharsets.UTF_8); send(RES_ERROR, id, t, 0, t.length); } catch (Exception ignored) { } }
        }
        private void head(int id, int status, Map<String, List<String>> headers) {
            var s = new StringBuilder().append(status).append('\n');
            headers.forEach((k, vs) -> { if (!NOT_FORWARDED.contains(k.toLowerCase(Locale.ROOT)) && !k.startsWith(":")) for (String v : vs) s.append(k).append(": ").append(v.replace('\n', ' ')).append('\n'); });
            byte[] b = s.toString().getBytes(StandardCharsets.UTF_8); send(RES_HEAD, id, b, 0, b.length);
        }
        private void body(int id, InputStream in) throws IOException {
            byte[] buffer = new byte[CHUNK]; int n;
            try (in) { while ((n = in.readNBytes(buffer, 0, buffer.length)) > 0) send(RES_BODY, id, buffer, 0, n); }
            send(RES_END, id, new byte[0], 0, 0);
        }
        private void text(int id, int status, String type, String text, Map<String, List<String>> extra) throws IOException {
            var h = new LinkedHashMap<String, List<String>>(Map.of("content-type", List.of(type + "; charset=utf-8"), "cache-control", List.of("no-store"))); h.putAll(extra);
            head(id, status, h); body(id, new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
        }
        private void redirect(int id, String location, String setCookie) throws IOException {
            var h = new LinkedHashMap<String, List<String>>(Map.of("location", List.of(location), "cache-control", List.of("no-store")));
            if (setCookie != null) h.put("set-cookie", List.of(setCookie));
            head(id, 303, h); body(id, InputStream.nullInputStream());
        }
        private String setCookie(String key) { return COOKIE + "=" + key + "; Path=/p/; Max-Age=31536000; Secure; HttpOnly; SameSite=Lax"; }

        private void serve(int id, String head, byte[] requestBody) throws Exception {
            var lines = head.split("\n"); var first = lines[0].split(" ", 2);
            String method = first[0], target = first.length > 1 ? first[1] : "/";
            var headers = new LinkedHashMap<String, String>();
            for (int i = 1; i < lines.length; i++) { int at = lines[i].indexOf(':'); if (at > 0) headers.merge(lines[i].substring(0, at).trim().toLowerCase(Locale.ROOT), lines[i].substring(at + 1).trim(), (a, b) -> a + ", " + b); }
            if (target.startsWith("/p/_login")) {
                if (!method.equals("POST")) { text(id, 200, "text/html", loginPage(query(target.contains("?") ? target.substring(target.indexOf('?')) : "").getOrDefault("next", "/p/"), "Введите ключ доступа."), Map.of()); return; }
                var form = query(new String(requestBody, StandardCharsets.UTF_8));
                String next = form.getOrDefault("next", "/p/"); if (!next.startsWith("/p/") || next.startsWith("//")) next = "/p/";
                var key = keyFor(form.get("key"));
                if (key == null) { text(id, 401, "text/html", loginPage(next, "Ключ не подошёл."), Map.of()); return; }
                redirect(id, next, setCookie(form.get("key").strip())); return;
            }
            var m = PATH.matcher(target);
            if (!m.matches()) { text(id, 404, "text/plain", "Нет такой страницы", Map.of()); return; }
            String slug = m.group(1), name = m.group(2), rest = m.group(3) == null ? "/" : m.group(3), q = m.group(4) == null ? "" : m.group(4);
            var page = page(slug, name);
            if (page == null) { text(id, 404, "text/plain", "Нет такой страницы", Map.of()); return; }
            // ?key= in the address: check it, keep it in a cookie and drop it from the address.
            var params = query(q);
            if (params.containsKey("key")) {
                String presented = params.remove("key"); var key = keyFor(presented);
                var kept = new StringBuilder(); params.forEach((k, v) -> kept.append(kept.isEmpty() ? "?" : "&").append(URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
                String clean = "/p/" + slug + "/" + name + rest + kept;
                if (key == null) { text(id, 401, "text/html", loginPage(clean, "Ключ из ссылки не подошёл."), Map.of()); return; }
                redirect(id, clean, setCookie(presented.strip())); return;
            }
            String presented = cookie(headers.get("cookie"));
            String auth = headers.get("authorization"); if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) presented = auth.substring(7).strip();
            if (headers.containsKey("x-tethium-key")) presented = headers.get("x-tethium-key");
            var key = keyFor(presented);
            if (key == null) { text(id, 401, "text/html", loginPage(target, "Для этой страницы нужен ключ доступа."), Map.of()); return; }
            if (!allows(key, slug, name)) { text(id, 403, "text/html", loginPage(target, "У ключа «" + key.path("label").asText() + "» нет доступа к " + slug + "/" + name + "."), Map.of()); return; }
            String prefix = "/p/" + slug + "/" + name;
            if (page.has("port")) {
                var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + page.path("port").asInt() + rest + q)).timeout(Duration.ofSeconds(55))
                        .method(method, requestBody.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(requestBody));
                for (var e : headers.entrySet()) {
                    String k = e.getKey(), v = e.getValue();
                    if (NOT_FORWARDED.contains(k) || k.startsWith("x-forwarded") || k.equals("authorization") || k.equals("x-tethium-key")) continue;
                    if (k.equals("cookie")) { v = withoutOurCookie(v); if (v.isEmpty()) continue; }
                    try { builder.header(k, v); } catch (IllegalArgumentException restricted) { }
                }
                builder.header("X-Forwarded-Prefix", prefix).header("X-Forwarded-Proto", "https").header("X-Tethium-Key-Label", key.path("label").asText());
                HttpResponse<InputStream> response;
                try { response = local.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream()); }
                catch (java.net.ConnectException e) { text(id, 502, "text/plain", "Локальный сервер страницы не запущен (порт " + page.path("port").asInt() + ")", Map.of()); return; }
                head(id, response.statusCode(), response.headers().map()); body(id, response.body());
                return;
            }
            if (!method.equals("GET") && !method.equals("HEAD")) { text(id, 405, "text/plain", "Только чтение", Map.of()); return; }
            Path root = Path.of(page.path("path").asText()), file;
            String relative = URLDecoder.decode(rest.substring(1), StandardCharsets.UTF_8);
            if (Files.isRegularFile(root)) file = rest.equals("/") ? root : root.resolveSibling(relative).normalize();
            else file = root.resolve(relative).normalize();
            Path scope = Files.isRegularFile(root) ? root.getParent() : root;
            if (!file.startsWith(scope)) { text(id, 403, "text/plain", "Вне опубликованной папки", Map.of()); return; }
            if (Files.isDirectory(file)) file = file.resolve("index.html");
            if (!Files.isRegularFile(file)) { text(id, 404, "text/plain", "Файл не найден", Map.of()); return; }
            String type = Files.probeContentType(file); String lower = file.getFileName().toString().toLowerCase(Locale.ROOT);
            if (lower.endsWith(".js") || lower.endsWith(".mjs")) type = "text/javascript"; else if (lower.endsWith(".css")) type = "text/css"; else if (lower.endsWith(".svg")) type = "image/svg+xml"; else if (lower.endsWith(".json")) type = "application/json"; else if (lower.endsWith(".wasm")) type = "application/wasm"; else if (lower.endsWith(".html") || lower.endsWith(".htm")) type = "text/html";
            if (type == null) type = "application/octet-stream";
            if (type.startsWith("text/") || type.endsWith("javascript") || type.endsWith("json") || type.endsWith("xml")) type += "; charset=utf-8";
            head(id, 200, Map.of("content-type", List.of(type), "cache-control", List.of("private, no-cache")));
            body(id, method.equals("HEAD") ? InputStream.nullInputStream() : Files.newInputStream(file));
        }
    }
    @Override public void close() { closed = true; loops.shutdownNow(); http.close(); local.close(); }
}
