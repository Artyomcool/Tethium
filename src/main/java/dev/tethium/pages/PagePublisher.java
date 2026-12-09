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
 * Pages that projects publish on the Cloudflare worker: https://domain/project-web-name/page/... The core keeps one socket to the
 * worker's pages room; each browser request arrives over it and is answered from a project folder or a local port, once the
 * request carries a key whose grants cover the page. Keys are issued here; only their hashes are kept.
 */
public final class PagePublisher implements AutoCloseable {
    private static final int REQ_HEAD = 1, REQ_BODY = 2, REQ_END = 3, RES_HEAD = 4, RES_BODY = 5, RES_END = 6, RES_ERROR = 7, CHUNK = 256 * 1024;
    private static final String NAME = "[a-z0-9][a-z0-9-]{0,40}", ROOM = "main", COOKIE = "tethium_page_key";
    private static final String ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final Set<String> NOT_FORWARDED = Set.of("host", "connection", "content-length", "expect", "upgrade", "keep-alive", "transfer-encoding", "te", "trailer", "proxy-authorization", "http2-settings");
    // /<project>/<page>/...; the older /p/<project>/<page>/... still arrives from old links.
    private static final Pattern PATH = Pattern.compile("^(?:/p)?/([a-z0-9][a-z0-9-]{0,60})/([a-z0-9][a-z0-9-]{0,40})(/[^?]*)?(\\?.*)?$");
    private static final Set<String> RESERVED = Set.of("p", "v1", "health");
    private static final String SLUG = "[a-z0-9][a-z0-9-]{0,60}";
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
        if (!registry.has("tags")) registry.set("tags", Json.MAPPER.createArrayNode());
        for (var k : registry.path("keys")) { var o = (ObjectNode) k; if (!o.has("name")) o.put("name", o.path("label").asText("ключ " + o.path("id").asText())); if (!o.has("tags")) o.set("tags", Json.MAPPER.createArrayNode()); o.remove("label"); }
        String url = "", key = "";
        relayFile = data.resolve("mobile").resolve("relay.json");
        if (Files.isRegularFile(relayFile)) { var n = Json.MAPPER.readTree(relayFile.toFile()); url = n.path("url").asText().replaceFirst("/+$", ""); key = n.path("admission").asText(); }
        wss = url; admission = key;
        ensureRunning();
    }
    private static String random(int n) { var s = new StringBuilder(); for (int i = 0; i < n; i++) s.append(ALNUM.charAt(RANDOM.nextInt(ALNUM.length()))); return s.toString(); }
    private boolean enabled() { return wss.startsWith("wss://") && !admission.isBlank(); }
    private final Path relayFile;
    /** The worker also answers on a custom domain (relay.json pagesUrl, read each time so it can change live); links use it,
     *  while the pages socket stays on the relay address. */
    private String origin() {
        try { String pagesUrl = Json.MAPPER.readTree(relayFile.toFile()).path("pagesUrl").asText().replaceFirst("/+$", ""); if (pagesUrl.startsWith("https://")) return pagesUrl; }
        catch (Exception ignored) { }
        return wss.replaceFirst("^wss://", "https://");
    }
    /** The default web name of a project: its folder name, lowercased, other characters as hyphens. */
    public static String slug(Path projectRoot) {
        String s = projectRoot.getFileName().toString().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        s = s.isEmpty() ? "project" : s.length() > 60 ? s.substring(0, 60) : s;
        return RESERVED.contains(s) ? s + "-project" : s;
    }
    /** The project's web name: a property of its own, set by the user; until then the folder name. */
    private String webName(String projectId, Path projectRoot) {
        String set = registry.path("projects").path(projectId).asText("");
        return set.isEmpty() ? slug(projectRoot) : set;
    }
    /** Sets a project's web name; its pages move to the new address and grants naming the old one follow. */
    public synchronized JsonNode setWebName(String projectId, Path projectRoot, String webName) throws IOException {
        String name = webName.strip().toLowerCase(Locale.ROOT);
        if (!name.matches(SLUG) || RESERVED.contains(name)) throw new IllegalArgumentException("Веб-имя проекта: строчные латинские буквы, цифры и дефис; не p, v1, health");
        String old = webName(projectId, projectRoot);
        for (var e : registry.path("projects").properties()) if (!e.getKey().equals(projectId) && e.getValue().asText().equals(name)) throw new IllegalStateException("Веб-имя " + name + " уже у другого проекта");
        for (var p : registry.path("pages")) if (p.path("slug").asText().equals(name) && !p.path("project").asText().equals(projectId)) throw new IllegalStateException("Веб-имя " + name + " уже занято страницами другого проекта");
        if (!registry.has("projects")) registry.set("projects", Json.object());
        ((ObjectNode) registry.path("projects")).put(projectId, name);
        for (var p : registry.path("pages")) if (p.path("project").asText().equals(projectId)) ((ObjectNode) p).put("slug", name);
        if (!old.equals(name)) for (String kind : List.of("keys", "tags")) for (var holder : registry.path(kind)) {
            var grants = (ArrayNode) holder.path("grants");
            for (int i = 0; i < grants.size(); i++) if (grants.get(i).asText().startsWith(old + "/")) grants.set(i, name + grants.get(i).asText().substring(old.length()));
        }
        save();
        return Json.object("project", projectId, "webName", name, "previous", old, "pages", list(projectId).path("pages"));
    }
    public synchronized JsonNode webNames() { return registry.path("projects").deepCopy(); }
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
        return publish(projectId, projectRoot, directory, name, path, port, null);
    }
    /** start: a command that starts the page's server (port pages only); it runs in the session's directory when a visitor comes and nothing listens. */
    public synchronized JsonNode publish(String projectId, Path projectRoot, Path directory, String name, String path, int port, String start) throws IOException {
        if (!enabled()) throw new IllegalStateException("Cloudflare-шлюз Tethium не настроен (mobile/relay.json)");
        if (!name.matches(NAME)) throw new IllegalArgumentException("Имя страницы: строчные латинские буквы, цифры и дефис");
        if ((path == null || path.isBlank()) == (port <= 0)) throw new IllegalArgumentException("Укажите либо path (папку или файл проекта), либо port (локальный сервер 127.0.0.1)");
        String slug = webName(projectId, projectRoot);
        for (var p : registry.path("pages")) if (p.path("slug").asText().equals(slug) && !p.path("project").asText().equals(projectId))
            throw new IllegalStateException("Веб-имя /" + slug + "/ уже занято другим проектом: пользователь может задать этому проекту другое веб-имя");
        if (!registry.has("projects")) registry.set("projects", Json.object());
        ((ObjectNode) registry.path("projects")).put(projectId, slug);
        var entry = Json.object("name", name, "project", projectId, "slug", slug, "createdAt", System.currentTimeMillis());
        if (port > 0) {
            if (port > 65535) throw new IllegalArgumentException("Неверный порт"); entry.put("port", port);
            if (start != null && !start.isBlank()) { entry.put("start", start.strip()); entry.put("cwd", directory.toRealPath().toString()); }
        }
        else {
            if (start != null && !start.isBlank()) throw new IllegalArgumentException("start нужен только странице с port");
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
        for (var k : registry.path("keys")) if (allows(k, p.path("slug").asText(), p.path("name").asText())) keys.add(k.path("name").asText());
        var out = Json.object("name", p.path("name").asText(), "id", id, "url", origin() + "/" + id + "/", "source", p.has("port") ? "http://127.0.0.1:" + p.path("port").asInt() : p.path("path").asText(), "keys", keys);
        if (p.has("start")) { out.put("start", p.path("start").asText()); out.put("cwd", p.path("cwd").asText()); }
        return out;
    }

    // ---- servers started on demand ----
    private final Map<String, Process> servers = new ConcurrentHashMap<>();
    private static boolean listening(int port) {
        try (var s = new java.net.Socket()) { s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 500); return true; } catch (IOException e) { return false; }
    }
    /** Starts the page's server when nothing listens on its port and waits for it; false when it has no start command or did not come up. */
    private boolean startServer(JsonNode page) {
        if (!page.has("start")) return false;
        int port = page.path("port").asInt(); String id = page.path("slug").asText() + "/" + page.path("name").asText();
        synchronized (servers) {
            if (listening(port)) return true;
            var running = servers.get(id);
            if (running == null || !running.isAlive()) {
                try {
                    Path logs = Files.createDirectories(file.resolveSibling("pages-logs"));
                    boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
                    var command = windows ? List.of("cmd.exe", "/c", page.path("start").asText()) : List.of("sh", "-c", page.path("start").asText());
                    var builder = new ProcessBuilder(command).directory(Path.of(page.path("cwd").asText()).toFile()).redirectErrorStream(true)
                            .redirectOutput(ProcessBuilder.Redirect.appendTo(logs.resolve(id.replace('/', '-') + ".log").toFile()));
                    builder.environment().remove("JAVA_TOOL_OPTIONS");
                    servers.put(id, builder.start());
                } catch (IOException e) { lastError = "start " + id + ": " + e.getMessage(); return false; }
            }
        }
        long end = System.nanoTime() + 40_000_000_000L;
        while (System.nanoTime() < end) {
            if (listening(port)) return true;
            var process = servers.get(id); if (process != null && !process.isAlive()) return false;
            try { Thread.sleep(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }
    private synchronized JsonNode page(String slug, String name) {
        for (var p : registry.path("pages")) if (p.path("slug").asText().equals(slug) && p.path("name").asText().equals(name)) return p;
        return null;
    }

    // ---- keys and tags ----
    // A key has a human name, an optional comment, tags and grants of its own; a tag has a name, an optional comment and
    // grants. What a key opens is its own grants plus those of its tags, so changing a tag changes every key that has it.
    /** Grants: "project/page", "project/*" or "*"; a list or a comma/space separated string. */
    private static List<String> grants(JsonNode source) {
        var out = new ArrayList<String>();
        if (source.isTextual()) for (String g : source.asText().split("[,\\s]+")) { if (!g.isBlank()) out.add(g.strip()); }
        else for (var g : source) if (!g.asText().isBlank()) out.add(g.asText().strip());
        for (String g : out) if (!g.matches("\\*|\\*/\\*|[a-z0-9][a-z0-9-]{0,60}/(\\*|[a-z0-9][a-z0-9-]{0,40})")) throw new IllegalArgumentException("Право: проект/страница, проект/* или * — не " + g);
        return out;
    }
    private static List<String> names(JsonNode source) {
        var out = new ArrayList<String>();
        if (source.isTextual()) for (String t : source.asText().split(",")) { if (!t.isBlank()) out.add(t.strip()); }
        else for (var t : source) if (!t.asText().isBlank()) out.add(t.asText().strip());
        return out;
    }
    private static String humanName(JsonNode body, String what) {
        String name = body.path("name").asText(body.path("label").asText("")).strip();
        if (name.isEmpty() || name.length() > 80) throw new IllegalArgumentException("Укажите название " + what + " (до 80 знаков)");
        return name;
    }
    private JsonNode tag(String name) { for (var t : registry.path("tags")) if (t.path("name").asText().equalsIgnoreCase(name)) return t; return null; }
    private JsonNode keyByName(String name) { for (var k : registry.path("keys")) if (k.path("name").asText().equalsIgnoreCase(name)) return k; return null; }
    private JsonNode key(JsonNode body) {
        String id = body.path("id").asText(""), name = body.path("name").asText(body.path("key").asText("")).strip();
        for (var k : registry.path("keys")) if (k.path("id").asText().equals(id) || !name.isEmpty() && k.path("name").asText().equalsIgnoreCase(name)) return k;
        throw new IllegalArgumentException("Нет ключа " + (id.isEmpty() ? name : id));
    }
    private void checkTags(List<String> tags) { for (String t : tags) if (tag(t) == null) throw new IllegalArgumentException("Нет тега «" + t + "»: сначала создайте его"); }

    public synchronized JsonNode issueKey(JsonNode body) throws IOException {
        String name = humanName(body, "ключа"); if (keyByName(name) != null) throw new IllegalArgumentException("Ключ «" + name + "» уже есть");
        var tags = names(body.path("tags")); checkTags(tags); var own = grants(body.path("grants"));
        String key = "tpk_" + random(32), id = random(8);
        var entry = Json.object("id", id, "name", name, "comment", body.path("comment").asText("").strip(), "tags", tags, "grants", own, "hash", hash(key), "createdAt", System.currentTimeMillis(), "lastUsedAt", 0);
        ((ArrayNode) registry.path("keys")).add(entry); save();
        var view = (ObjectNode) keyView(entry); view.put("key", key); view.put("note", "Ключ показывается один раз: в Tethium хранится только его хэш.");
        return view;
    }
    /** Changes what is given: name (rename via newName), comment, tags, grants. */
    public synchronized JsonNode updateKey(JsonNode body) throws IOException {
        var k = (ObjectNode) key(body);
        if (body.hasNonNull("newName")) { String n = body.path("newName").asText().strip(); var other = keyByName(n); if (n.isEmpty() || other != null && other != k) throw new IllegalArgumentException("Название занято или пустое"); k.put("name", n); }
        if (body.has("comment")) k.put("comment", body.path("comment").asText("").strip());
        if (body.has("tags")) { var tags = names(body.path("tags")); checkTags(tags); k.set("tags", Json.MAPPER.valueToTree(tags)); }
        if (body.has("grants")) k.set("grants", Json.MAPPER.valueToTree(grants(body.path("grants"))));
        save(); return keyView(k);
    }
    public synchronized JsonNode revokeKey(JsonNode body) throws IOException {
        var k = key(body); var keys = (ArrayNode) registry.path("keys");
        for (int i = 0; i < keys.size(); i++) if (keys.get(i) == k) { keys.remove(i); save(); return Json.object("revoked", k.path("name").asText()); }
        throw new IllegalArgumentException("Нет ключа");
    }
    /** Creates or changes a tag: name, comment, grants. */
    public synchronized JsonNode setTag(JsonNode body) throws IOException {
        String name = humanName(body, "тега"); var t = (ObjectNode) tag(name);
        if (t == null) { t = Json.object("name", name, "comment", "", "grants", Json.MAPPER.createArrayNode(), "createdAt", System.currentTimeMillis()); ((ArrayNode) registry.path("tags")).add(t); }
        if (body.has("comment")) t.put("comment", body.path("comment").asText("").strip());
        if (body.has("grants")) t.set("grants", Json.MAPPER.valueToTree(grants(body.path("grants"))));
        if (body.hasNonNull("newName")) { String n = body.path("newName").asText().strip(); var other = tag(n); if (n.isEmpty() || other != null && other != t) throw new IllegalArgumentException("Название занято или пустое");
            for (var k : registry.path("keys")) { var tags = (ArrayNode) k.path("tags"); for (int i = 0; i < tags.size(); i++) if (tags.get(i).asText().equalsIgnoreCase(t.path("name").asText())) tags.set(i, n); }
            t.put("name", n); }
        save(); return tagView(t);
    }
    public synchronized JsonNode deleteTag(JsonNode body) throws IOException {
        var t = tag(humanName(body, "тега")); if (t == null) throw new IllegalArgumentException("Нет такого тега");
        var users = new ArrayList<String>(); for (var k : registry.path("keys")) for (var x : k.path("tags")) if (x.asText().equalsIgnoreCase(t.path("name").asText())) users.add(k.path("name").asText());
        if (!users.isEmpty() && !body.path("force").asBoolean()) throw new IllegalStateException("Тег есть у ключей: " + String.join(", ", users) + ". Снимите его с них или удалите с force=true");
        for (var k : registry.path("keys")) { var tags = (ArrayNode) k.path("tags"); for (int i = tags.size() - 1; i >= 0; i--) if (tags.get(i).asText().equalsIgnoreCase(t.path("name").asText())) tags.remove(i); }
        var all = (ArrayNode) registry.path("tags"); for (int i = 0; i < all.size(); i++) if (all.get(i) == t) { all.remove(i); break; }
        save(); return Json.object("deleted", t.path("name").asText(), "removedFrom", users);
    }
    public synchronized JsonNode keys() {
        var keys = Json.MAPPER.createArrayNode(); for (var k : registry.path("keys")) keys.add(keyView(k));
        var tags = Json.MAPPER.createArrayNode(); for (var t : registry.path("tags")) tags.add(tagView(t));
        return Json.object("keys", keys, "tags", tags, "pages", list(null).path("pages"));
    }
    private JsonNode keyView(JsonNode k) {
        return Json.object("id", k.path("id").asText(), "name", k.path("name").asText(k.path("label").asText()), "comment", k.path("comment").asText(""), "tags", k.path("tags"),
                "grants", k.path("grants"), "access", effective(k), "createdAt", k.path("createdAt").asLong(), "lastUsedAt", k.path("lastUsedAt").asLong());
    }
    private JsonNode tagView(JsonNode t) {
        var keys = Json.MAPPER.createArrayNode(); for (var k : registry.path("keys")) for (var x : k.path("tags")) if (x.asText().equalsIgnoreCase(t.path("name").asText())) keys.add(k.path("name").asText());
        return Json.object("name", t.path("name").asText(), "comment", t.path("comment").asText(""), "grants", t.path("grants"), "keys", keys);
    }
    /** The key's own grants and those of its tags. */
    private List<String> effective(JsonNode key) {
        var out = new LinkedHashSet<String>(); for (var g : key.path("grants")) out.add(g.asText());
        for (var name : key.path("tags")) { var t = tag(name.asText()); if (t != null) for (var g : t.path("grants")) out.add(g.asText()); }
        return List.copyOf(out);
    }
    private boolean allows(JsonNode key, String slug, String name) {
        for (String s : effective(key)) if (s.equals("*") || s.equals("*/*") || s.equals(slug + "/*") || s.equals(slug + "/" + name)) return true;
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
    /** Sign-in page; error is why a key was refused, or null when none was given yet. */
    private static String loginPage(String next, String error) {
        var m = PATH.matcher(next == null ? "" : next);
        return PageTemplates.login(next, m.matches() ? m.group(1) + "/" + m.group(2) : null, error);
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
        private String setCookie(String key) { return COOKIE + "=" + key + "; Path=/; Max-Age=31536000; Secure; HttpOnly; SameSite=Lax"; }

        private void serve(int id, String head, byte[] requestBody) throws Exception {
            var lines = head.split("\n"); var first = lines[0].split(" ", 2);
            String method = first[0], target = first.length > 1 ? first[1] : "/";
            var headers = new LinkedHashMap<String, String>();
            for (int i = 1; i < lines.length; i++) { int at = lines[i].indexOf(':'); if (at > 0) headers.merge(lines[i].substring(0, at).trim().toLowerCase(Locale.ROOT), lines[i].substring(at + 1).trim(), (a, b) -> a + ", " + b); }
            if (target.startsWith("/_login") || target.startsWith("/p/_login")) {
                if (!method.equals("POST")) { text(id, 200, "text/html", loginPage(query(target.contains("?") ? target.substring(target.indexOf('?')) : "").getOrDefault("next", "/"), null), Map.of()); return; }
                var form = query(new String(requestBody, StandardCharsets.UTF_8));
                String next = form.getOrDefault("next", "/"); if (!next.startsWith("/") || next.startsWith("//") || next.startsWith("/\\")) next = "/";
                var key = keyFor(form.get("key"));
                if (key == null) { text(id, 401, "text/html", loginPage(next, "Ключ не подошёл."), Map.of()); return; }
                redirect(id, next, setCookie(form.get("key").strip())); return;
            }
            var m = PATH.matcher(target);
            if (!m.matches()) { text(id, 404, "text/html", PageTemplates.notice("🔍", "Страница не найдена", "По этому адресу ничего не опубликовано. Проверьте ссылку."), Map.of()); return; }
            String slug = m.group(1), name = m.group(2), rest = m.group(3) == null ? "/" : m.group(3), q = m.group(4) == null ? "" : m.group(4);
            var page = page(slug, name);
            if (page == null) { text(id, 404, "text/html", PageTemplates.notice("🔍", "Страница не найдена", "По этому адресу ничего не опубликовано. Проверьте ссылку."), Map.of()); return; }
            // ?key= in the address: check it, keep it in a cookie and drop it from the address.
            var params = query(q);
            if (params.containsKey("key")) {
                String presented = params.remove("key"); var key = keyFor(presented);
                var kept = new StringBuilder(); params.forEach((k, v) -> kept.append(kept.isEmpty() ? "?" : "&").append(URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
                String clean = "/" + slug + "/" + name + rest + kept;
                if (key == null) { text(id, 401, "text/html", loginPage(clean, "Ключ из ссылки не подошёл."), Map.of()); return; }
                redirect(id, clean, setCookie(presented.strip())); return;
            }
            String presented = cookie(headers.get("cookie"));
            String auth = headers.get("authorization"); if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) presented = auth.substring(7).strip();
            if (headers.containsKey("x-tethium-key")) presented = headers.get("x-tethium-key");
            var key = keyFor(presented);
            if (key == null) { text(id, 401, "text/html", loginPage(target, null), Map.of()); return; }
            if (!allows(key, slug, name)) { text(id, 403, "text/html", loginPage(target, "У ключа «" + key.path("name").asText() + "» нет доступа к этой странице. Войдите другим ключом."), Map.of()); return; }
            String prefix = "/" + slug + "/" + name;
            if (page.has("port")) {
                var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + page.path("port").asInt() + rest + q)).timeout(Duration.ofSeconds(55))
                        .method(method, requestBody.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(requestBody));
                for (var e : headers.entrySet()) {
                    String k = e.getKey(), v = e.getValue();
                    if (NOT_FORWARDED.contains(k) || k.startsWith("x-forwarded") || k.equals("authorization") || k.equals("x-tethium-key")) continue;
                    if (k.equals("cookie")) { v = withoutOurCookie(v); if (v.isEmpty()) continue; }
                    try { builder.header(k, v); } catch (IllegalArgumentException restricted) { }
                }
                builder.header("X-Forwarded-Prefix", prefix).header("X-Forwarded-Proto", "https").header("X-Tethium-Key-Name", URLEncoder.encode(key.path("name").asText(), StandardCharsets.UTF_8))
                        .header("X-Tethium-Key-Tags", URLEncoder.encode(String.join(",", names(key.path("tags"))), StandardCharsets.UTF_8));
                HttpResponse<InputStream> response;
                var built = builder.build();
                try { response = local.send(built, HttpResponse.BodyHandlers.ofInputStream()); }
                catch (java.net.ConnectException e) {
                    // Nothing listens: a page with a start command gets its server started now, then the request is retried.
                    if (!startServer(page)) { text(id, 502, "text/html", PageTemplates.notice("⏸", "Сервис недоступен", "Попробуйте открыть страницу позже."), Map.of()); return; }
                    try { response = local.send(built, HttpResponse.BodyHandlers.ofInputStream()); }
                    catch (java.net.ConnectException again) { text(id, 502, "text/html", PageTemplates.notice("⏸", "Сервис недоступен", "Попробуйте открыть страницу позже."), Map.of()); return; }
                }
                head(id, response.statusCode(), response.headers().map()); body(id, response.body());
                return;
            }
            if (!method.equals("GET") && !method.equals("HEAD")) { text(id, 405, "text/html", PageTemplates.notice("🔒", "Только чтение", "Эта страница только показывает файлы, изменять их нельзя."), Map.of()); return; }
            Path root = Path.of(page.path("path").asText()), file;
            String relative = URLDecoder.decode(rest.substring(1), StandardCharsets.UTF_8);
            if (Files.isRegularFile(root)) file = rest.equals("/") ? root : root.resolveSibling(relative).normalize();
            else file = root.resolve(relative).normalize();
            Path scope = Files.isRegularFile(root) ? root.getParent() : root;
            if (!file.startsWith(scope)) { text(id, 403, "text/html", PageTemplates.notice("⛔", "Нет доступа", "Этот файл не входит в опубликованную страницу."), Map.of()); return; }
            if (Files.isDirectory(file)) file = file.resolve("index.html");
            if (!Files.isRegularFile(file)) { text(id, 404, "text/html", PageTemplates.notice("🔍", "Файл не найден", "На этой странице нет такого файла."), Map.of()); return; }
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
