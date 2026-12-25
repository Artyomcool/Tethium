package dev.tethium.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import dev.tethium.json.Json;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What a step changed in files, as plain diff text plus colours: triples {start, length, kind} over that text, so the desktop and the
 * phone show the same without knowing any language. The text alone stays readable for a client that ignores the colours.
 */
public final class DiffText {
    public static final int ADDED = 1, REMOVED = 2, META = 3, COMMENT = 4, STRING = 5, NUMBER = 6, KEYWORD = 7, TYPE = 8, ADDED_WORD = 9, REMOVED_WORD = 10;
    private static final int LIMIT = 60000;
    private final StringBuilder text = new StringBuilder();
    private final ArrayNode colors = Json.MAPPER.createArrayNode();
    private Syntax syntax = Syntax.PLAIN;
    private Highlighter before = new Highlighter(Syntax.PLAIN), after = new Highlighter(Syntax.PLAIN);
    private boolean full;

    public String text() { return text.toString().stripTrailing(); }
    public JsonNode colors() { return colors; }
    public boolean isEmpty() { return text.isEmpty(); }

    /** One change as Codex stores it: a unified diff for an update, the bare file text for an added or deleted file. */
    public void codex(JsonNode change) {
        var kind = change.path("kind"); String type = kind.isObject() ? kind.path("type").asText() : kind.asText(), path = change.path("path").asText();
        file(type, path, kind.path("move_path").asText(""));
        String diff = change.path("diff").asText("").replace("\r\n", "\n");
        if (type.equals("add") || type.equals("delete")) { whole(type.equals("add") ? '+' : '-', diff); return; }
        if (diff.isBlank()) return; var lines = new ArrayList<String>();
        for (String line : diff.stripTrailing().split("\n", -1)) {
            if (line.startsWith("Moved to: ")) continue;
            if (!line.startsWith("@@")) { lines.add(line); continue; }
            piece(lines); lines.clear(); restart(); meta(line);
        }
        piece(lines);
    }
    /** One edit of Claude: the patch from its own journal when there is one, else the replaced and the new text it asked for. */
    public void claude(String path, JsonNode input, JsonNode result) {
        boolean created = result.path("type").asText().equals("create"), patched = !result.path("structuredPatch").isEmpty();
        boolean writes = input.has("content");
        file(created || writes && !result.isObject() ? "add" : "update", path, "");
        if (patched) {
            for (var hunk : result.path("structuredPatch")) {
                restart(); meta("@@ -" + hunk.path("oldStart").asInt() + "," + hunk.path("oldLines").asInt() + " +" + hunk.path("newStart").asInt() + "," + hunk.path("newLines").asInt() + " @@");
                var lines = new ArrayList<String>(); for (var line : hunk.path("lines")) lines.add(line.asText().replace("\r", "")); piece(lines);
            }
        } else if (created || writes && !result.isObject()) whole('+', result.path("content").asText(input.path("content").asText("")));
        else if (writes) meta("Содержимое не изменилось");
        else {
            var edits = input.path("edits").isArray() ? input.path("edits") : Json.MAPPER.createArrayNode().add(input);
            for (var edit : edits) { var lines = signed('-', edit.path("old_string").asText("")); lines.addAll(signed('+', edit.path("new_string").asText(edit.path("new_source").asText("")))); restart(); piece(lines); }
        }
    }
    public void file(String kind, String path, String movedTo) {
        if (!text.isEmpty()) add("");
        meta(switch (kind) { case "add" -> "Новый файл "; case "delete" -> "Удалён "; default -> "Изменён "; } + path + (movedTo.isBlank() ? "" : " → " + movedTo));
        syntax = Syntax.of(movedTo.isBlank() ? path : movedTo); restart();
    }
    private void restart() { before = new Highlighter(syntax); after = new Highlighter(syntax); }
    private void whole(char sign, String body) { restart(); for (String line : signed(sign, body)) { if (full) return; line(line, null); } }
    private static List<String> signed(char sign, String body) {
        var lines = new ArrayList<String>(); if (body.isEmpty()) return lines;
        body = body.replace("\r\n", "\n"); if (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
        for (String line : body.split("\n", -1)) lines.add(sign + line); return lines;
    }
    /** Lines with their signs. An agent often replaces a passage as a whole, so both sides are compared again: only what differs is coloured, down to the words. */
    private void piece(List<String> lines) {
        var before = new ArrayList<String>(); var after = new ArrayList<String>(); boolean plain = false; long size = 0;
        for (String line : lines) {
            char sign = line.isEmpty() ? ' ' : line.charAt(0); String code = line.isEmpty() ? "" : line.substring(1); size += line.length();
            if (sign == '\\') plain = true; if (sign != '+') before.add(code); if (sign != '-') after.add(code);
        }
        if (plain || before.isEmpty() || after.isEmpty() || size > 4 * LIMIT) { for (String line : lines) if (line.startsWith("\\")) meta(line); else line(line, null); return; }
        var rows = LineDiff.compare(before, after);
        for (int i = 0; i < rows.size() && !full; ) {
            var row = rows.get(i); if (!row.changed()) { line(" " + before.get(row.left()), null); i++; continue; }
            int end = i; while (end < rows.size() && rows.get(end).block() == row.block()) end++;
            for (var r : rows.subList(i, end)) if (r.left() >= 0) line("-" + before.get(r.left()), r.leftMarks());
            for (var r : rows.subList(i, end)) if (r.right() >= 0) line("+" + after.get(r.right()), r.rightMarks());
            i = end;
        }
    }
    /** @param marks {from, to} pairs of the changed characters after the sign, or null */
    private void line(String line, int[] marks) {
        int start = text.length(); if (!add(line)) return;
        char sign = line.isEmpty() ? ' ' : line.charAt(0); String code = line.isEmpty() ? "" : line.substring(1);
        if (sign == '+' || sign == '-') color(start, line.length() + 1, sign == '+' ? ADDED : REMOVED);
        if (marks != null) for (int i = 0; i < marks.length; i += 2) color(start + 1 + marks[i], marks[i + 1] - marks[i], sign == '+' ? ADDED_WORD : REMOVED_WORD);
        // A comment or text block opened in removed lines does not reach into the added ones, and the other way round.
        if (sign == '-') before.line(code, start + 1, this::color);
        else { if (sign != '+') before.line(code, start + 1, null); after.line(code, start + 1, this::color); }
    }
    private void meta(String line) { int start = text.length(); if (add(line)) color(start, line.length(), META); }
    private boolean add(String line) {
        if (full) return false;
        if (text.length() + line.length() > LIMIT) { full = true; text.append("… (обрезано)\n"); return false; }
        text.append(line).append('\n'); return true;
    }
    private void color(int start, int length, int kind) { colors.add(start).add(length).add(kind); }
    private interface Sink { void color(int start, int length, int kind); }
    /** Colours of a whole file, one array of {start, length, kind} triples per line; null for a line without any. */
    public static int[][] colors(String path, List<String> lines) {
        var highlighter = new Highlighter(Syntax.of(path)); var result = new int[lines.size()][]; var found = new int[1][]; var size = new int[1];
        found[0] = new int[96];
        Sink sink = (start, length, kind) -> {
            if (size[0] + 3 > found[0].length) found[0] = java.util.Arrays.copyOf(found[0], found[0].length * 2);
            found[0][size[0]++] = start; found[0][size[0]++] = length; found[0][size[0]++] = kind;
        };
        for (int i = 0; i < result.length; i++) { size[0] = 0; highlighter.line(lines.get(i), 0, sink); if (size[0] > 0) result[i] = java.util.Arrays.copyOf(found[0], size[0]); }
        return result;
    }

    /** Just enough of a language to colour it: words, comments and strings. */
    private record Syntax(Set<String> keywords, List<String> comments, String open, String close, String quotes, boolean triple, boolean types, boolean markup) {
        static final Syntax PLAIN = new Syntax(Set.of(), List.of(), null, null, "", false, false, false);
        private static Set<String> words(String words) { return Set.of(words.split(" ")); }
        private static Syntax c(String words) { return new Syntax(words(words), List.of("//"), "/*", "*/", "\"'`", true, true, false); }
        private static Syntax hash(String words, boolean types) { return new Syntax(words(words), List.of("#"), null, null, "\"'", true, types, false); }
        private static final Syntax JAVA = c("abstract assert boolean break byte case catch char class const continue default do double else enum extends final finally float for if implements import instanceof int interface long native new null package private protected public record return sealed short static strictfp super switch synchronized this throw throws transient true false try var void volatile while yield permits def in as is fun val when object override open internal companion data lateinit suspend");
        private static final Syntax SCRIPT = c("abstract any as async await boolean break case catch class const continue debugger declare default delete do else enum export extends false finally for from function get if implements import in instanceof interface keyof let namespace never new null number of private protected public readonly return set static string super switch this throw true try type typeof undefined unknown var void while with yield");
        private static final Syntax NATIVE = c("alignas alignof asm auto bool break case catch char class const constexpr const_cast continue decltype default define defined delete do double dynamic_cast elif else endif enum explicit extern false final float for friend goto if ifdef ifndef include inline int long mutable namespace new noexcept nullptr NULL operator override pragma private protected public register reinterpret_cast return short signed sizeof static static_assert static_cast struct switch template this thread_local throw true try typedef typeid typename undef union unsigned using virtual void volatile wchar_t while");
        private static final Syntax SHARP = c("abstract as async await base bool break byte case catch char checked class const continue decimal default delegate do double else enum event explicit extern false finally fixed float for foreach get goto if implicit in init int interface internal is lock long namespace new null object operator out override params partial private protected public readonly record ref return sbyte sealed set short sizeof static string struct switch this throw true try typeof uint ulong unchecked unsafe ushort using var virtual void volatile when where while yield");
        private static final Syntax MODERN = c("as async await break chan const continue crate default defer dyn else enum extern fallthrough false fn for func go goto if impl import in interface let loop map match mod move mut nil package pub range ref return select self Self static struct super switch trait true type unsafe use var where while guard protocol extension init throws throw try catch");
        private static final Syntax PYTHON = hash("False None True and as assert async await break class continue def del elif else except finally for from global if import in is lambda match case nonlocal not or pass raise return try while with yield self", true);
        private static final Syntax SHELL = hash("if then else elif fi for while until do done case esac in function return exit local export readonly set unset shift break continue source true false param foreach switch try catch finally throw begin process end", false);
        private static final Syntax CONFIG = hash("true false null yes no on off", false);
        private static final Syntax RUBY = hash("alias and begin break case class def do else elsif end ensure false for if in module next nil not or redo rescue retry return self super then true undef unless until when while yield require attr_reader attr_accessor", true);
        private static final Syntax LUA = new Syntax(words("and break do else elseif end false for function goto if in local nil not or repeat return self then true until while"), List.of("--"), "--[[", "]]", "\"'", false, false, false);
        private static final Syntax SQL = new Syntax(words("add all alter and as asc begin between by case check column commit conflict create cross default delete desc distinct do drop else end exists foreign from full group having if in index inner insert integer into is join key left like limit not null offset on or order outer primary references replace returning right rollback select set table text then trigger union unique update using values view when where with"), List.of("--"), "/*", "*/", "'\"", false, false, false);
        private static final Syntax CSS = new Syntax(words("important media import keyframes"), List.of(), "/*", "*/", "\"'", false, false, false);
        private static final Syntax JSON = new Syntax(words("true false null"), List.of("//"), "/*", "*/", "\"", false, false, false);
        private static final Syntax MARKUP = new Syntax(Set.of(), List.of(), "<!--", "-->", "\"'", false, false, true);
        private static final Map<Syntax, String> FILES = Map.ofEntries(
                Map.entry(JAVA, "java kt kts groovy gradle scala dart"), Map.entry(SCRIPT, "js jsx mjs cjs ts tsx mts"), Map.entry(NATIVE, "c cc cpp cxx h hh hpp hxx inl m mm glsl hlsl vert frag ino proto"),
                Map.entry(SHARP, "cs"), Map.entry(MODERN, "go rs swift zig"), Map.entry(PYTHON, "py pyi pyw"), Map.entry(SHELL, "sh bash zsh ps1 psm1 dockerfile"),
                Map.entry(CONFIG, "yml yaml toml ini conf cfg properties cmake makefile mk gitignore env"), Map.entry(RUBY, "rb"), Map.entry(LUA, "lua"), Map.entry(SQL, "sql"), Map.entry(CSS, "css scss less"),
                Map.entry(JSON, "json jsonc jsonl json5"), Map.entry(MARKUP, "xml html htm svg xaml xsl xsd vue plist csproj iml"));
        static Syntax of(String path) {
            String name = path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1).toLowerCase(Locale.ROOT), extension = name.substring(name.lastIndexOf('.') + 1);
            for (var entry : FILES.entrySet()) if (Set.of(entry.getValue().split(" ")).contains(extension)) return entry.getKey();
            return PLAIN;
        }
    }

    /** Goes line by line; only an open block comment or text block is carried from one line to the next. */
    private static final class Highlighter {
        private final Syntax syntax; private String end; private int endKind;
        Highlighter(Syntax syntax) { this.syntax = syntax; }
        void line(String code, int base, Sink out) {
            if (syntax == Syntax.PLAIN) return;
            int i = 0, n = code.length();
            if (end != null) i = until(code, 0, 0, base, out);
            else if ("/*".equals(syntax.open)) {
                // A hunk may begin in the middle of a block comment, whose lines customarily start with a star.
                String stripped = code.strip();
                if (stripped.equals("*") || stripped.startsWith("* ") || stripped.startsWith("*/")) { int close = code.indexOf("*/"); int to = close < 0 ? n : close + 2; mark(out, base, 0, to, COMMENT); i = to; }
            }
            while (i < n) {
                char c = code.charAt(i);
                if (syntax.open != null && code.startsWith(syntax.open, i)) { end = syntax.close; endKind = COMMENT; i = until(code, i, i + syntax.open.length(), base, out); continue; }
                String comment = null; for (String start : syntax.comments) if (code.startsWith(start, i)) comment = start;
                if (comment != null && (!comment.equals("#") || i == 0 || Character.isWhitespace(code.charAt(i - 1)))) { mark(out, base, i, n, COMMENT); return; }
                if (syntax.triple && (code.startsWith("\"\"\"", i) || code.startsWith("'''", i))) { end = code.substring(i, i + 3); endKind = STRING; i = until(code, i, i + 3, base, out); continue; }
                if (syntax.quotes.indexOf(c) >= 0 && (!syntax.markup || i > 0 && code.charAt(i - 1) == '=')) {
                    int close = closing(code, i);
                    if (close > 0) {
                        int next = close; while (next < n && code.charAt(next) == ' ') next++;
                        mark(out, base, i, close, syntax == Syntax.JSON && next < n && code.charAt(next) == ':' ? TYPE : STRING); i = close; continue;
                    }
                    i++; continue;
                }
                if (syntax.markup) {
                    if (c == '<') { int to = i + 1; if (to < n && "/?!".indexOf(code.charAt(to)) >= 0) to++; int name = to; while (to < n && (word(code.charAt(to)) || "-:.".indexOf(code.charAt(to)) >= 0)) to++; if (to > name) mark(out, base, name, to, KEYWORD); i = Math.max(to, i + 1); }
                    else i++;
                    continue;
                }
                if (c == '@' && syntax.types && i + 1 < n && Character.isLetter(code.charAt(i + 1))) { int to = i + 1; while (to < n && word(code.charAt(to))) to++; mark(out, base, i, to, TYPE); i = to; continue; }
                if (c >= '0' && c <= '9') { int to = i + 1; while (to < n && (word(code.charAt(to)) || code.charAt(to) == '.' && to + 1 < n && Character.isDigit(code.charAt(to + 1)))) to++; mark(out, base, i, to, NUMBER); i = to; continue; }
                if (word(c)) {
                    int to = i + 1; while (to < n && word(code.charAt(to))) to++;
                    String word = code.substring(i, to);
                    if (syntax.keywords.contains(syntax == Syntax.SQL ? word.toLowerCase(Locale.ROOT) : word)) mark(out, base, i, to, KEYWORD);
                    else if (syntax.types && Character.isUpperCase(c) && word.chars().anyMatch(Character::isLowerCase)) mark(out, base, i, to, TYPE);
                    i = to; continue;
                }
                i++;
            }
        }
        private int until(String code, int from, int search, int base, Sink out) {
            int close = code.indexOf(end, search), to = close < 0 ? code.length() : close + end.length();
            mark(out, base, from, to, endKind); if (close >= 0) end = null; return to;
        }
        /** Index after the closing quote, or -1: a lone apostrophe or a string continued on another line is left alone. */
        private static int closing(String code, int open) {
            char quote = code.charAt(open);
            for (int i = open + 1; i < code.length(); i++) { char c = code.charAt(i); if (c == '\\') i++; else if (c == quote) return i + 1; }
            return -1;
        }
        private static boolean word(char c) { return c == '_' || c == '$' || Character.isLetterOrDigit(c); }
        private static void mark(Sink out, int base, int from, int to, int kind) { if (out != null && to > from) out.color(base + from, to - from, kind); }
    }
}
