package dev.tethium.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.core.DiffText;
import dev.tethium.core.FilePatch;
import dev.tethium.core.LineDiff;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

/** Two versions of a file for the diff window: rows of both, numbers, colours and the places of the changes. */
final class DiffModel {
    /** One version: text with tabs as spaces, line numbers (0 unknown) and colours. */
    static final class Side {
        final List<String> raw; final List<String> text; final int[] numbers; final int[][] colors;
        Side(String path, List<String> raw, int[] numbers) { this.raw = raw; this.numbers = numbers; text = raw.stream().map(DiffModel::spaces).toList(); colors = DiffText.colors(path, text); }
        /** The place in the line as it is in the file, where a tab is one character. */
        int rawIndex(int line, int column) {
            String s = raw.get(line); if (s.indexOf('\t') < 0) return Math.min(column, s.length());
            int at = 0; for (int i = 0; i < s.length(); i++) { if (at >= column) return i; at += s.charAt(i) == '\t' ? 4 - at % 4 : 1; } return s.length();
        }
    }
    private record Part(int left, int leftEnd, int right, int rightEnd) {}
    final Side left, right;
    final List<LineDiff.Row> rows = new ArrayList<>();
    /** First row and the row after the last of every change. */
    final List<int[]> blocks = new ArrayList<>();
    /** Rows before which an unknown part of the file is missing. */
    final BitSet breaks = new BitSet();
    final boolean whole;
    int added, removed;

    /** Reads what the core sent about one file. */
    static DiffModel of(JsonNode file, boolean ignoreSpaces) {
        String path = file.path("movedTo").asText().isBlank() ? file.path("path").asText() : file.path("movedTo").asText();
        if (file.has("hunks")) {
            var hunks = hunks(file.path("hunks")); var left = new ArrayList<String>(); var right = new ArrayList<String>(); var parts = new ArrayList<Part>(); var leftNumbers = new ArrayList<Integer>(); var rightNumbers = new ArrayList<Integer>();
            for (var hunk : hunks) {
                var a = hunk.side(false); var b = hunk.side(true); parts.add(new Part(left.size(), left.size() + a.size(), right.size(), right.size() + b.size())); left.addAll(a); right.addAll(b);
                for (int i = 0; i < a.size(); i++) leftNumbers.add(hunk.oldStart() > 0 ? hunk.oldStart() + i : 0); for (int i = 0; i < b.size(); i++) rightNumbers.add(hunk.newStart() > 0 ? hunk.newStart() + i : 0);
            }
            return new DiffModel(new Side(path, left, leftNumbers.stream().mapToInt(i -> i).toArray()), new Side(path, right, rightNumbers.stream().mapToInt(i -> i).toArray()), parts, false, ignoreSpaces);
        }
        List<String> after = file.has("after") ? FilePatch.lines(file.path("after").asText()) : List.of(), before = file.has("before") ? FilePatch.lines(file.path("before").asText()) : List.of();
        if (file.has("edits")) { var places = new int[file.path("places").size()]; for (int i = 0; i < places.length; i++) places[i] = file.path("places").get(i).asInt(); before = FilePatch.flip(after, hunks(file.path("edits")), places, true); }
        return new DiffModel(path, before, after, ignoreSpaces);
    }
    private static List<FilePatch.Hunk> hunks(JsonNode list) {
        var hunks = new ArrayList<FilePatch.Hunk>(); for (var hunk : list) { var lines = new ArrayList<String>(); for (var line : hunk.path("lines")) lines.add(line.asText()); hunks.add(new FilePatch.Hunk(hunk.path("oldStart").asInt(), hunk.path("newStart").asInt(), lines)); } return hunks;
    }
    DiffModel(String path, List<String> before, List<String> after, boolean ignoreSpaces) {
        this(numbered(path, withoutLastBreak(before)), numbered(path, withoutLastBreak(after)), null, true, ignoreSpaces);
    }
    private static List<String> withoutLastBreak(List<String> lines) { return !lines.isEmpty() && lines.getLast().isEmpty() ? lines.subList(0, lines.size() - 1) : lines; }
    private static Side numbered(String path, List<String> lines) { var numbers = new int[lines.size()]; Arrays.setAll(numbers, i -> i + 1); return new Side(path, lines, numbers); }
    private DiffModel(Side left, Side right, List<Part> parts, boolean whole, boolean ignoreSpaces) {
        this.left = left; this.right = right; this.whole = whole;
        if (parts == null) parts = List.of(new Part(0, left.raw.size(), 0, right.raw.size()));
        for (var part : parts) {
            if (!rows.isEmpty()) breaks.set(rows.size());
            compare(part, ignoreSpaces);
        }
    }
    private static String spaces(String line) {
        if (line.indexOf('\t') < 0) return line;
        var out = new StringBuilder(); for (int i = 0; i < line.length(); i++) { char c = line.charAt(i); if (c != '\t') out.append(c); else do out.append(' '); while (out.length() % 4 != 0); } return out.toString();
    }
    private void compare(Part part, boolean ignoreSpaces) {
        int first = blocks.size();
        for (var row : LineDiff.compare(left.raw.subList(part.left, part.leftEnd), right.raw.subList(part.right, part.rightEnd), left.text.subList(part.left, part.leftEnd), right.text.subList(part.right, part.rightEnd), ignoreSpaces)) {
            int l = row.left() < 0 ? -1 : row.left() + part.left, r = row.right() < 0 ? -1 : row.right() + part.right, block = row.changed() ? row.block() + first : -1;
            rows.add(new LineDiff.Row(l, r, row.leftMarks(), row.rightMarks(), block)); if (block < 0) continue;
            if (block == blocks.size()) blocks.add(new int[]{rows.size() - 1, 0}); blocks.getLast()[1] = rows.size(); if (l >= 0) removed++; if (r >= 0) added++;
        }
    }
}
