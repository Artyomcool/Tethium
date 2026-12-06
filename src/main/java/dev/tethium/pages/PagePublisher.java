package dev.tethium.pages;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.tethium.json.Json;
import java.io.*;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pages that projects publish on the Cloudflare worker: https://worker/p/room-secret/... The core keeps one socket to the
 * worker's pages room; each browser request arrives over it and is answered from a project folder or a local port.
 */
public final class PagePublisher implements AutoCloseable {
    private static final int REQ_HEAD = 1, REQ_BODY = 2, REQ_END = 3, RES_HEAD = 4, RES_BODY = 5, RES_END = 6, RES_ERROR = 7, CHUNK = 256 * 1024;
    private static final String NAME = "[a-z0-9][a-z0-9-]{0,40}", ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final Set<String> NOT_FORWARDED = Set.of("host", "connection", "content-length", "expect", "upgrade", "keep-alive", "transfer-encoding", "te", "trailer", "proxy-authorization", "http2-settings");
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Path file;
    private final String wss, admission;
    private ObjectNode registry;
    private final ExecutorService loops = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final HttpClient local = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    private volatile boolean closed, running; private volatile String lastError = ""; private volatile long connectedAt;
    private final boolean connect;

    public PagePublisher(Path data, boolean connect) throws IOException {
        this.connect = connect;
        file = data.resolve("pages.json");
        registry = Files.isRegularFile(file) && Json.MAPPER.readTree(file.toFile()) instanceof ObjectNode saved ? saved : Json.object();
        if (!registry.has("room")) registry.put("room", random(10));
        if (!registry.has("pages")) registry.set("pages", Json.MAPPER.createArrayNode());
        String url = "", key = "";
        Path relay = data.resolve("mobile").resolve("relay.json");
        if (Files.isRegularFile(relay)) { var n = Json.MAPPER.readTree(relay.toFile()); url = n.path("url").asText().replaceFirst("/+$", ""); key = n.path("admission").asText(); }
        wss = url; admission = key;
        ensureRunning();
    }
    private static String random(int n) { var s = new StringBuilder(); for (int i = 0; i < n; i++) s.append(ALNUM.charAt(RANDOM.nextInt(ALNUM.length()))); return s.toString(); }
    private boolean enabled() { return wss.startsWith("wss://") && !admission.isBlank(); }
    private String base() { return wss.replaceFirst("^wss://", "https://") + "/p/" + registry.path("room").asText() + "-"; }
    private synchronized void save() throws IOException {
        Path tmp = file.resolveSibling("pages.tmp"); Json.MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), registry);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Publishes or replaces a page of a project; the same name keeps its address. Exactly one of path (a folder or file in the project) or port. */
    public synchronized JsonNode publish(String projectId, Path projectRoot, Path directory, String name, String path, int port) throws IOException {
        if (!enabled()) throw new IllegalStateException("Cloudflare-шлюз Tethium не настроен (mobile/relay.json)");
        if (!name.matches(NAME)) throw new IllegalArgumentException("Имя страницы: строчные латинские буквы, цифры и дефис");
        if ((path == null || path.isBlank()) == (port <= 0)) throw new IllegalArgumentException("Укажите либо path (папку или файл проекта), либо port (локальный сервер 127.0.0.1)");
        var entry = Json.object("name", name, "project", projectId, "createdAt", System.currentTimeMillis());
        if (port > 0) { if (port > 65535) throw new IllegalArgumentException("Неверный порт"); entry.put("port", port); }
        else {
            Path target = directory.resolve(path).toRealPath();
            if (!target.startsWith(projectRoot.toRealPath())) throw new IllegalArgumentException("Публиковать можно только файлы внутри проекта");
            entry.put("path", target.toString());
        }
        var pages = (ArrayNode) registry.path("pages"); String secret = null;
        for (int i = 0; i < pages.size(); i++) if (pages.get(i).path("project").asText().equals(projectId) && pages.get(i).path("name").asText().equals(name)) { secret = pages.get(i).path("secret").asText(); pages.remove(i); break; }
        entry.put("secret", secret == null ? random(22) : secret);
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
        return Json.object("pages", out, "online", running && connectedAt > 0, "lastError", lastError);
    }
    private JsonNode describe(JsonNode p) {
        return Json.object("name", p.path("name").asText(), "url", base() + p.path("secret").asText() + "/", "source", p.has("port") ? "http://127.0.0.1:" + p.path("port").asInt() : p.path("path").asText());
    }
    private synchronized JsonNode page(String secret) { for (var p : registry.path("pages")) if (p.path("secret").asText().equals(secret)) return p; return null; }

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
                    String room = registry.path("room").asText();
                    var socket = http.newWebSocketBuilder().header("x-tethium-ticket", ticket(room)).header("x-tethium-role", "pages").connectTimeout(Duration.ofSeconds(10))
                            .buildAsync(URI.create(wss + "/v1/pages/" + room), listener).get(20, TimeUnit.SECONDS);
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
    private String ticket(String room) throws Exception {
        var mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(admission.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal((room + "\npages").getBytes(StandardCharsets.UTF_8)));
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
        private void plain(int id, int status, String text) throws IOException {
            head(id, status, Map.of("content-type", List.of("text/plain; charset=utf-8"), "cache-control", List.of("no-store")));
            body(id, new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
        }
        private void serve(int id, String head, byte[] requestBody) throws Exception {
            var lines = head.split("\n"); var first = lines[0].split(" ", 2);
            String method = first[0], target = first.length > 1 ? first[1] : "/";
            var m = java.util.regex.Pattern.compile("^/p/[A-Za-z0-9]{10}-([A-Za-z0-9_-]+)(/[^?]*)?(\\?.*)?$").matcher(target);
            if (!m.matches()) { plain(id, 404, "Нет такой страницы"); return; }
            var page = page(m.group(1));
            if (page == null) { plain(id, 404, "Страница снята с публикации"); return; }
            String rest = m.group(2) == null ? "/" : m.group(2), query = m.group(3) == null ? "" : m.group(3);
            String prefix = "/p/" + registry.path("room").asText() + "-" + m.group(1);
            if (page.has("port")) {
                var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + page.path("port").asInt() + rest + query)).timeout(Duration.ofSeconds(55))
                        .method(method, requestBody.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(requestBody));
                for (int i = 1; i < lines.length; i++) { int at = lines[i].indexOf(':'); if (at <= 0) continue; String k = lines[i].substring(0, at).trim(); if (NOT_FORWARDED.contains(k.toLowerCase(Locale.ROOT)) || k.toLowerCase(Locale.ROOT).startsWith("x-forwarded")) continue; try { builder.header(k, lines[i].substring(at + 1).trim()); } catch (IllegalArgumentException restricted) { } }
                builder.header("X-Forwarded-Prefix", prefix).header("X-Forwarded-Proto", "https");
                HttpResponse<InputStream> response;
                try { response = local.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream()); }
                catch (java.net.ConnectException e) { plain(id, 502, "Локальный сервер страницы не запущен (порт " + page.path("port").asInt() + ")"); return; }
                head(id, response.statusCode(), response.headers().map()); body(id, response.body());
                return;
            }
            if (!method.equals("GET") && !method.equals("HEAD")) { plain(id, 405, "Только чтение"); return; }
            Path root = Path.of(page.path("path").asText()), file;
            if (Files.isRegularFile(root)) file = rest.equals("/") ? root : root.resolveSibling(URLDecoder.decode(rest.substring(1), StandardCharsets.UTF_8)).normalize();
            else file = root.resolve(URLDecoder.decode(rest.substring(1), StandardCharsets.UTF_8)).normalize();
            Path scope = Files.isRegularFile(root) ? root.getParent() : root;
            if (!file.startsWith(scope)) { plain(id, 403, "Вне опубликованной папки"); return; }
            if (Files.isDirectory(file)) file = file.resolve("index.html");
            if (!Files.isRegularFile(file)) { plain(id, 404, "Файл не найден"); return; }
            String type = Files.probeContentType(file); String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.endsWith(".js") || name.endsWith(".mjs")) type = "text/javascript"; else if (name.endsWith(".css")) type = "text/css"; else if (name.endsWith(".svg")) type = "image/svg+xml"; else if (name.endsWith(".json")) type = "application/json"; else if (name.endsWith(".wasm")) type = "application/wasm";
            if (type == null) type = "application/octet-stream";
            if (type.startsWith("text/") || type.endsWith("javascript") || type.endsWith("json") || type.endsWith("xml")) type += "; charset=utf-8";
            head(id, 200, Map.of("content-type", List.of(type), "cache-control", List.of("no-cache")));
            body(id, method.equals("HEAD") ? InputStream.nullInputStream() : Files.newInputStream(file));
        }
    }
    @Override public void close() { closed = true; loops.shutdownNow(); http.close(); local.close(); }
}
