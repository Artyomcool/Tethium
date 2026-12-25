package dev.tethium.core;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.regex.Pattern;

/**
 * Reports of what the agent did and thought, kept in the dialog among its words. They are for the person: a client shows them muted,
 * and they never go back to an agent. An invisible mark tells action lines from text of the agent's own that starts with a dash.
 */
public final class ActionLines {
    public static final String MARK = "—⁣ ";
    private static final String THOUGHT_OPEN = "```thought";
    private static final Pattern LINE = Pattern.compile("(?m)^" + Pattern.quote(MARK) + ".*(\\R|\\z)");
    private static final Pattern THOUGHT = Pattern.compile("(?ms)^" + THOUGHT_OPEN + "\\R.*?(^```[ \\t]*(\\R|\\z)|\\z)");
    private ActionLines() {}

    /** One human line per tool call; empty for reasoning and unknown items. */
    public static String label(JsonNode item) {
        String label = switch (item.path("type").asText()) {
            case "commandExecution" -> "Команда: " + item.path("command").asText("выполнение");
            case "fileChange" -> "Файлы: " + paths(item.path("changes"));
            case "mcpToolCall", "dynamicToolCall" -> tool(item.path("tool").asText(item.path("name").asText("вызов")), item.path("arguments"));
            case "webSearch" -> "Поиск: " + item.path("query").asText("в интернете");
            case "imageGeneration", "imageGenerationCall" -> "Генерация изображения";
            default -> "";
        };
        label = label.replaceAll("\\s+", " ").strip();
        return label.length() > 200 ? label.substring(0, 197) + "…" : label;
    }
    /** A tool call with what it is about: the file being read, the text being searched for, the start of a message. */
    private static String tool(String name, JsonNode arguments) {
        String place = shortPath(arguments.path("path").asText(""));
        switch (name) {
            case "Read" -> {
                String file = shortPath(arguments.path("file_path").asText("")); if (file.isEmpty()) break;
                int from = arguments.path("offset").asInt(0), count = arguments.path("limit").asInt(0);
                String pages = arguments.path("pages").asText("");
                return "Чтение: " + file + (!pages.isEmpty() ? ", страницы " + pages : count > 0 ? ", строки " + Math.max(1, from) + "–" + (Math.max(1, from) + count - 1) : from > 1 ? ", со строки " + from : "");
            }
            case "Grep", "Glob" -> {
                String pattern = arguments.path("pattern").asText(""); if (pattern.isEmpty()) break;
                String files = arguments.path("glob").asText(arguments.path("type").asText(""));
                return (name.equals("Grep") ? "Поиск в файлах: " : "Поиск файлов: ") + clip(pattern, 100) + (place.isEmpty() ? "" : " · в " + place) + (files.isEmpty() ? "" : " · " + files);
            }
            default -> { }
        }
        for (String key : SUBJECTS) {
            String value = arguments.path(key).isTextual() ? arguments.path(key).asText().strip() : "";
            if (!value.isEmpty()) return "Инструмент: " + name + " · " + clip(key.endsWith("path") ? shortPath(value) : value, 100);
        }
        return "Инструмент: " + name;
    }
    private static final java.util.List<String> SUBJECTS = java.util.List.of("title", "description", "query", "file_path", "path", "url", "message", "prompt", "goal", "text", "skill", "action");
    private static String clip(String text, int limit) { text = text.replaceAll("\\s+", " ").strip(); return text.length() > limit ? text.substring(0, limit) + "…" : text; }
    /** The file with its folder; the full path is in the unfolded step. */
    private static String shortPath(String path) {
        String[] parts = path.replace('\\', '/').split("/"); int count = parts.length;
        return count <= 2 ? path : parts[count - 2] + "/" + parts[count - 1];
    }
    private static String paths(JsonNode changes) {
        var paths = new ArrayList<String>(); for (var change : changes) paths.add(change.path("path").asText());
        return paths.isEmpty() ? "изменение" : String.join(", ", paths);
    }
    /** Hard line breaks keep a run of actions inside one paragraph instead of a gap per action. */
    public static String piece(boolean afterAction, String label) { return (afterAction ? "  \n" : "\n\n") + MARK + label; }
    /** With the tool call's id the line links to it, so a click shows the full command and its output. */
    public static String piece(boolean afterAction, String label, String itemId) {
        if (itemId == null || !itemId.matches("[A-Za-z0-9_.:-]{1,120}")) return piece(afterAction, label);
        return (afterAction ? "  \n" : "\n\n") + MARK + "[" + label.replaceAll("([\\\\\\[\\]()*_`<>])", "\\\\$1") + "](" + ACTION_LINK + itemId + ")";
    }
    public static final String ACTION_LINK = "tethium-action:";
    /** The text without the reports, for anything an agent reads. */
    public static String strip(String text) {
        if (!narrated(text)) return text;
        return LINE.matcher(THOUGHT.matcher(text).replaceAll("")).replaceAll("").replaceAll("\n{3,}", "\n\n").strip();
    }
    /**
     * What stays in the dialog: the output as it appeared, reports included. The result is added only when the output lacks it, so a
     * run without reports stores exactly what the executor returned.
     */
    public static String merge(String output, String result) {
        if (!narrated(output)) return result;
        String shown = output.strip();
        String said = squeeze(strip(shown)); if (result.isBlank() || said.contains(squeeze(result))) return shown;
        // The same words with something after them (an error at the end): only that is new. Adding all of it again would put a
        // second copy of the whole run under what the reader saw last.
        if (squeeze(result).startsWith(said)) { int at = 0; for (int left = said.length(); left > 0; at++) if (!Character.isWhitespace(result.charAt(at))) left--; result = result.substring(at).strip(); }
        return shown + "\n\n" + result;
    }
    /**
     * The message as it is shown: a thought before any other words becomes ordinary text. Claude often sends what it says before
     * its first tool call as thinking, so the direct answer to the person would otherwise be muted and folded away.
     */
    public static String spoken(String text) {
        if (!text.contains(THOUGHT_OPEN)) return text;
        for (int at = 0; at < text.length(); ) {
            int end = text.indexOf('\n', at); if (end < 0) return text; String line = text.substring(at, end).strip();
            if (line.equals(THOUGHT_OPEN)) {
                int close = text.indexOf("\n```", end), rest = close < 0 ? -1 : text.indexOf('\n', close + 1);
                return text.substring(0, at) + text.substring(end, close < 0 ? text.length() : close).strip() + "\n\n" + (rest < 0 ? "" : text.substring(rest).stripLeading());
            }
            if (!line.isEmpty() && !line.startsWith(MARK)) return text;
            at = end + 1;
        }
        return text;
    }
    private static boolean narrated(String text) { return text.contains(MARK) || text.contains(THOUGHT_OPEN); }
    private static String squeeze(String text) { return text.replaceAll("\\s+", ""); }
}
