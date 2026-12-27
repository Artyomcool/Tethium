package dev.tethium.desktop;

import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.DefaultUrlSanitizer;
import org.commonmark.renderer.html.HtmlRenderer;

final class ChatMarkdown {
    private static final java.util.regex.Pattern VISUALIZE=java.util.regex.Pattern.compile("\\uE200visualize\\uE202(.*?)\\uE201",java.util.regex.Pattern.DOTALL);
    private final java.util.List<org.commonmark.Extension> extensions=java.util.List.of(org.commonmark.ext.gfm.tables.TablesExtension.create());
    private final Parser parser = Parser.builder().extensions(extensions).includeSourceSpans(org.commonmark.parser.IncludeSourceSpans.BLOCKS).build();
    private static final java.util.regex.Pattern NUMBER = java.util.regex.Pattern.compile("\\G[ \\t]*(\\d{1,9})[.)]");
    /** Markdown numbers a list on from its first item whatever is written; here an item keeps the number it was given, as people refer to it. */
    private static void number(org.commonmark.node.Node node, String tag, java.util.Map<String, String> attributes, String[] lines) {
        if (!tag.equals("li") || !(node.getParent() instanceof org.commonmark.node.OrderedList)) return;
        int own = number(node, lines), before = node.getPrevious() == null ? own - 1 : number(node.getPrevious(), lines);
        if (own >= 0 && own != before + 1) attributes.put("value", Integer.toString(own));
    }
    private static int number(org.commonmark.node.Node item, String[] lines) {
        var spans = item.getSourceSpans(); if (spans.isEmpty() || spans.getFirst().getLineIndex() >= lines.length) return -1;
        String line = lines[spans.getFirst().getLineIndex()]; var number = NUMBER.matcher(line); int column = spans.getFirst().getColumnIndex();
        return column <= line.length() && number.find(column) ? Integer.parseInt(number.group(1)) : -1;
    }
    private HtmlRenderer renderer(String text, String lineBreak) { String[] lines = text.split("\r\n|\r|\n", -1); return HtmlRenderer.builder().softbreak(lineBreak).extensions(extensions).escapeHtml(true).sanitizeUrls(true)
            .attributeProviderFactory(context -> (node, tag, attributes) -> number(node, tag, attributes, lines)).urlSanitizer(new DefaultUrlSanitizer() {
                @Override public String sanitizeLinkUrl(String url) {
                    // Markdown treats C:/ as a URI scheme. In this desktop chat it is a local file link.
                    if (url.matches("(?i)^[a-z]:[/\\\\].*")) return url.replace('\\', '/');
                    if (url.regionMatches(true, 0, "file:/", 0, 6)) return url;
                    // Action lines link to their step; the sanitizer would blank this private scheme.
                    if (url.startsWith(dev.tethium.core.ActionLines.ACTION_LINK)) return url;
                    return super.sanitizeLinkUrl(url);
                }
            }).build(); }

    /** Thoughts of the live answer are shown muted when on, dropped when off; action lines are always muted. */
    static volatile boolean showThoughts = true;
    /** What the person typed keeps its lines: Markdown would join them, and take the line after a quoted one into the quote. */
    String typed(String text) { return render(endQuotes(text), "<br />\n"); }
    private static String endQuotes(String text) {
        var out = new StringBuilder(); String fence = null; boolean quoted = false;
        for (String line : text.split("\r\n|\r|\n", -1)) {
            String start = line.strip(); boolean quote = fence == null && start.startsWith(">");
            if (quoted && !quote && !start.isEmpty()) out.append('\n');
            if (!quote && (start.startsWith("```") || start.startsWith("~~~"))) { String mark = start.substring(0, 3); fence = fence == null ? mark : fence.equals(mark) ? null : fence; }
            out.append(line).append('\n'); quoted = quote;
        }
        out.setLength(out.length() - 1); return out.toString();
    }
    String render(String text) { return render(text, "\n"); }
    private String render(String text, String lineBreak) {
        text=visualizeLinks(text);
        String html = renderer(text, lineBreak).render(parser.parse(text)).replaceAll("<img[^>]*>", "<em>[изображение — откройте в результатах]</em>");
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

    static final String PEER_LINK = "tethium-peer:", PEER_ID = "peer-";
    /** Messages of other sessions the reader unfolded, by message number; the rest show their beginning only. */
    private static final java.util.Set<String> PEERS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static void togglePeer(String sequence) { if (!PEERS.remove(sequence)) PEERS.add(sequence); epoch++; }
    static boolean peerOpen(String sequence) { return PEERS.contains(sequence); }
    static String openPeers() { return String.join(".", new java.util.TreeSet<>(PEERS)); }
    private static final java.util.regex.Pattern PEER_HEAD = java.util.regex.Pattern.compile("\\A((?:От «|Результат сессии «)[^\\n]*):[ ]*\\n");
    /** One piece of a message from another session. A short message is shown whole; a longer one folds to its first line and beginning. */
    String peer(String sequence, String text, boolean first, boolean last) {
        var head = PEER_HEAD.matcher(text); String title = first && head.find() ? head.group(1) : "", body = title.isEmpty() ? text : text.substring(head.end());
        String beginning = beginning(body.replaceAll("\\*\\*|`", "").replaceAll("(?m)^#+ ", ""));
        if (beginning == null && first && last) return render(text);
        String link = "<a href='" + PEER_LINK + sequence + "'>";
        if (!peerOpen(sequence)) return !first ? "" : "<div id='" + PEER_ID + sequence + "'>" + (title.isEmpty() ? "" : "<p>" + Theme.escape(title) + ":</p>") + "<p class='muted'>" + Theme.escape(beginning == null ? body.strip() : beginning) + "… " + link + "развернуть</a></p></div>";
        // Long ones can be folded from either end.
        String top = first && (!last || text.length() > 2000) ? "<p>" + link + "свернуть</a></p>" : "", bottom = last ? "<p>" + link + "свернуть</a></p>" : "";
        return first ? "<div id='" + PEER_ID + sequence + "'>" + top + render(text) + bottom + "</div>" : render(text) + bottom;
    }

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
        boolean diff = details.path("colors").isArray() && !command.isEmpty();
        String shown = command.isEmpty() ? "(подробностей нет)" : diff ? head(command, 150, 12000) : head(command, 60, 6000);
        var block = new StringBuilder(diff ? DiffColors.html(shown, details.path("colors")) : "<div class='command'><pre><code>" + Theme.escape(shown) + "</code></pre></div>");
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
