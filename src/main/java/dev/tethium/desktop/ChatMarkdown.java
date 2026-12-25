package dev.tethium.desktop;

import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.DefaultUrlSanitizer;
import org.commonmark.renderer.html.HtmlRenderer;

final class ChatMarkdown {
    private static final java.util.regex.Pattern VISUALIZE=java.util.regex.Pattern.compile("\\uE200visualize\\uE202(.*?)\\uE201",java.util.regex.Pattern.DOTALL);
    private final java.util.List<org.commonmark.Extension> extensions=java.util.List.of(org.commonmark.ext.gfm.tables.TablesExtension.create());
    private final Parser parser = Parser.builder().extensions(extensions).build();
    private final HtmlRenderer renderer = HtmlRenderer.builder().extensions(extensions).escapeHtml(true).sanitizeUrls(true)
            .urlSanitizer(new DefaultUrlSanitizer() {
                @Override public String sanitizeLinkUrl(String url) {
                    // Markdown treats C:/ as a URI scheme. In this desktop chat it is a local file link.
                    if (url.matches("(?i)^[a-z]:[/\\\\].*")) return url.replace('\\', '/');
                    if (url.regionMatches(true, 0, "file:/", 0, 6)) return url;
                    // Action lines link to their step; the sanitizer would blank this private scheme.
                    if (url.startsWith(dev.tethium.core.ActionLines.ACTION_LINK)) return url;
                    return super.sanitizeLinkUrl(url);
                }
            }).build();

    /** Thoughts of the live answer are shown muted when on, dropped when off; action lines are always muted. */
    static volatile boolean showThoughts = true;
    String render(String text) {
        text=visualizeLinks(text);
        String html = renderer.render(parser.parse(text)).replaceAll("<img[^>]*>", "<em>[изображение — откройте в результатах]</em>");
        // A run of actions arrives as one paragraph with hard breaks; each becomes its own muted line without a marker.
        html = html.replaceAll("(?s)<p>—\u2063 (.*?)</p>", "<p class='action'>$1</p>").replaceAll("<br />\\s*—\u2063 ", "</p>\n<p class='action'>");
        var thought = java.util.regex.Pattern.compile("(?s)<pre><code class=\"language-thought\">(.*?)</code></pre>").matcher(html);
        int total = 0; while (thought.find()) total++; thought.reset();
        var out = new StringBuilder(); int index = 0;
        while (thought.find()) {
            String body = thought.group(1).strip(); boolean last = ++index == total;
            String shown = "";
            if (showThoughts && !body.isEmpty()) {
                // Every long thought but the last of a message folds to its beginning; a click unfolds it (and folds it back).
                String key = Integer.toHexString(body.hashCode()), beginning = last ? null : beginning(body.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&"));
                String open = "<div class='thought' id='" + THOUGHT_ID + key + "'>";
                if (beginning == null) shown = open + body.replace("\n", "<br>") + "</div>";
                else if (EXPANDED.contains(key)) shown = open + body.replace("\n", "<br>") + " <a href='" + THOUGHT_LINK + key + "'>свернуть</a></div>";
                else shown = open + Theme.escape(beginning) + "… <a href='" + THOUGHT_LINK + key + "'>развернуть</a></div>";
            }
            thought.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(shown));
        }
        thought.appendTail(out);
        return unfoldActions(out.toString());
    }
    /** About the first 160 characters up to a word's end, on one line; null when the thought is short enough to show whole. */
    private static String beginning(String thought) {
        String line = thought.strip().replaceAll("\\s+", " "); if (line.length() <= 200) return null;
        int cut = line.lastIndexOf(' ', 160); return line.substring(0, cut < 100 ? 160 : cut);
    }
    static final String THOUGHT_LINK = "tethium-thought:", THOUGHT_ID = "thought-";
    private static final java.util.Set<String> EXPANDED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static void toggleThought(String key) { if (!EXPANDED.remove(key)) EXPANDED.add(key); epoch++; }

    /** Grows with every fold or unfold, so HTML cached or being rendered before it is not reused. */
    static volatile int epoch;
    static final String COMMAND_COPY = "tethium-action-copy:", COMMAND_WINDOW = "tethium-action-window:";
    /** Steps unfolded under their action line, by tool call id; an empty object while the core is being asked. */
    private static final java.util.Map<String, com.fasterxml.jackson.databind.JsonNode> ACTIONS = new java.util.concurrent.ConcurrentHashMap<>();
    static boolean actionShown(String id) { return ACTIONS.containsKey(id); }
    static com.fasterxml.jackson.databind.JsonNode action(String id) { return ACTIONS.get(id); }
    static void showAction(String id, com.fasterxml.jackson.databind.JsonNode details) { ACTIONS.put(id, details); epoch++; }
    static void hideAction(String id) { ACTIONS.remove(id); epoch++; }
    private static final java.util.regex.Pattern ACTION_ROW = java.util.regex.Pattern.compile("<p class='action'><a [^>]*href=\"" + dev.tethium.core.ActionLines.ACTION_LINK + "([A-Za-z0-9_.:-]+)\"[^>]*>.*?</p>", java.util.regex.Pattern.DOTALL);
    private static String unfoldActions(String html) {
        if (ACTIONS.isEmpty()) return html;
        var row = ACTION_ROW.matcher(html); var out = new StringBuilder();
        while (row.find()) {
            var details = ACTIONS.get(row.group(1));
            row.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(row.group() + (details == null ? "" : actionBlock(row.group(1), details))));
        }
        return row.appendTail(out).toString();
    }
    private static String actionBlock(String id, com.fasterxml.jackson.databind.JsonNode details) {
        if (details.has("error")) return "<p class='commandinfo'>" + Theme.escape(details.path("error").asText()) + "</p>";
        if (details.isEmpty()) return "<p class='commandinfo'>Загружаю…</p>";
        String command = details.path("command").asText().strip(), output = details.path("output").asText().stripTrailing(), info = actionInfo(details);
        var block = new StringBuilder("<div class='command'><pre><code>").append(Theme.escape(command.isEmpty() ? "(подробностей нет)" : head(command, 60, 6000))).append("</code></pre></div>");
        if (!output.isBlank()) block.append("<div class='command'><pre><code class='output'>").append(Theme.escape(head(output, 40, 4000))).append("</code></pre></div>");
        return block.append("<p class='commandinfo'>").append(info.isEmpty() ? "" : Theme.escape(info) + " · ").append("<a href='").append(COMMAND_COPY).append(id).append("'>Скопировать</a> · <a href='")
                .append(COMMAND_WINDOW).append(id).append("'>В отдельном окне</a></p>").toString();
    }
    static String actionInfo(com.fasterxml.jackson.databind.JsonNode details) {
        var parts = new java.util.ArrayList<String>();
        if (!details.path("cwd").asText().isBlank()) parts.add(details.path("cwd").asText());
        if (details.path("exitCode").isNumber()) parts.add("код выхода " + details.path("exitCode").asInt());
        if (details.path("durationMs").isNumber()) parts.add(String.format(java.util.Locale.ROOT, "%.1f с", details.path("durationMs").asLong() / 1000.0));
        return String.join(" · ", parts);
    }
    /** The beginning of a long text; the whole of it is in the separate window. */
    private static String head(String text, int lines, int characters) {
        int end = 0; for (int i = 0; i < lines && end >= 0; i++) { int next = text.indexOf('\n', end); end = next < 0 ? -1 : next + 1; }
        int cut = Math.min(end < 0 ? text.length() : end, characters);
        return cut >= text.length() ? text : text.substring(0, cut).stripTrailing() + "\n… (целиком — в отдельном окне)";
    }
    /** Codex-native rich output markers have no renderer in Tethium; retain their published file as a normal chat link. */
    static String visualizeLinks(String text){
        var matcher=VISUALIZE.matcher(text);var out=new StringBuffer();
        while(matcher.find()){
            String replacement="Визуализация";
            try{var value=dev.tethium.json.Json.parse(matcher.group(1));String path=value.path("path").asText(),title=value.path("title").asText("Визуализация");if(!path.isBlank())replacement="["+label(title)+"]("+destination(path)+")";}catch(Exception ignored){}
            matcher.appendReplacement(out,java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);return out.toString();
    }
    private static String label(String value){return value.replace("\\","\\\\").replace("[","\\[").replace("]","\\]");}
    private static String destination(String value){return value.replace('\\','/').replace("%","%25").replace(" ","%20").replace("(","%28").replace(")","%29").replace("<","%3C").replace(">","%3E");}
}
