package dev.tethium.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.core.DiffText;
import java.awt.Color;

/** Paints the colours the core sends with a diff ({start, length, kind} triples over its text). */
final class DiffColors {
    private DiffColors() {}
    private static final Color CODE = new Color(0xd1dafa);
    static final Color ADDED = new Color(0x1f3a2a), REMOVED = new Color(0x45262b), ADDED_WORD = new Color(0x2f6e49), REMOVED_WORD = new Color(0x7d3740);
    interface Run { void run(int from, int to, Color text, Color back); }

    /** Pieces of the text with one look each, in order; the colours may reach beyond a shortened text. */
    static void runs(String shown, JsonNode colors, Run run) {
        int length = shown.length(); var fore = new byte[length]; var back = new byte[length];
        for (int i = 0; i + 2 < colors.size(); i += 3) {
            int from = colors.get(i).asInt(), to = Math.min(length, from + colors.get(i + 1).asInt()); byte kind = (byte) colors.get(i + 2).asInt();
            if (from < 0 || from >= to) continue;
            if (kind == DiffText.ADDED || kind == DiffText.REMOVED) { java.util.Arrays.fill(back, from, to, kind); fore[from] = kind; }
            else if (kind == DiffText.ADDED_WORD || kind == DiffText.REMOVED_WORD) java.util.Arrays.fill(back, from, to, kind);
            else java.util.Arrays.fill(fore, from, to, kind);
        }
        for (int from = 0; from < length; ) {
            int to = from + 1; while (to < length && fore[to] == fore[from] && back[to] == back[from]) to++;
            run.run(from, to, text(fore[from]), back(back[from])); from = to;
        }
    }
    private static Color back(int kind) {
        return switch (kind) { case DiffText.ADDED -> ADDED; case DiffText.REMOVED -> REMOVED; case DiffText.ADDED_WORD -> ADDED_WORD; case DiffText.REMOVED_WORD -> REMOVED_WORD; default -> null; };
    }
    static Color text(int kind) {
        return switch (kind) {
            case DiffText.ADDED -> new Color(0x7ee2a0); case DiffText.REMOVED -> new Color(0xff9a9a); case DiffText.META -> Theme.MUTED;
            case DiffText.COMMENT -> new Color(0x8a93a5); case DiffText.STRING -> new Color(0xe3c78a); case DiffText.NUMBER -> new Color(0xf0a878);
            case DiffText.KEYWORD -> new Color(0xc79bf5); case DiffText.TYPE -> new Color(0x7cc7ee); default -> CODE;
        };
    }
    static String html(String shown, JsonNode colors) {
        // A block per line: Swing's HTML drops a line break next to a tag even inside <pre>, and this way the background is as wide as the block.
        var out = new StringBuilder("<div class='diff'>"); var line = new StringBuilder(); var side = new Color[1];
        runs(shown, colors, (from, to, text, back) -> {
            for (int at = from; at <= to; ) {
                int end = shown.indexOf('\n', at); boolean breaks = end >= 0 && end < to; if (!breaks) end = to;
                if (end > at) {
                    line.append("<span style='color:").append(Theme.hex(text)); if (back == ADDED_WORD || back == REMOVED_WORD) line.append(";background-color:").append(Theme.hex(back));
                    line.append("'>").append(Theme.escape(shown.substring(at, end))).append("</span>"); if (side[0] == null) side[0] = back; // the sign comes first and has the look of its line
                }
                if (!breaks) break;
                endLine(out, line, side); at = end + 1;
            }
        });
        endLine(out, line, side); return out.append("</div>").toString();
    }
    private static void endLine(StringBuilder out, StringBuilder line, Color[] side) {
        String look = side[0] == null ? "same" : side[0].equals(ADDED) ? "added" : "removed";
        out.append("<div class='").append(look).append("'><pre>").append(line.isEmpty() ? "&nbsp;" : line).append("</pre></div>"); line.setLength(0); side[0] = null;
    }
}
