package dev.tethium.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.core.DiffText;
import dev.tethium.core.FilePatch;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;

/** Two versions of a file laid against each other: rows of equal, changed, added and removed lines, with the changed words inside a line. */
final class DiffModel {
    /** Line indexes, -1 for none; marks are {from, to} pairs of the changed characters, null when the whole line is new to its side. */
    record Row(int left, int right, int[] leftMarks, int[] rightMarks, int block) { boolean changed() { return block >= 0; } }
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
    final List<Row> rows = new ArrayList<>();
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
        var ids = new HashMap<String, Integer>(); var a = ids(left.raw.subList(part.left, part.leftEnd), ids, ignoreSpaces); var b = ids(right.raw.subList(part.right, part.rightEnd), ids, ignoreSpaces);
        var changes = changes(a, b); slide(changes, a, b, part);
        int i = 0, j = 0;
        for (var change : changes) {
            while (i < change[0]) same(part.left + i++, part.right + j++);
            int first = rows.size(); pair(part.left + change[0], part.left + change[1], part.right + change[2], part.right + change[3]);
            blocks.add(new int[]{first, rows.size()}); removed += change[1] - change[0]; added += change[3] - change[2]; i = change[1]; j = change[3];
        }
        while (i < a.length) same(part.left + i++, part.right + j++);
    }
    private void same(int l, int r) { rows.add(new Row(l, r, null, null, -1)); }
    private static int[] ids(List<String> lines, HashMap<String, Integer> ids, boolean ignoreSpaces) {
        var result = new int[lines.size()]; for (int i = 0; i < result.length; i++) result[i] = ids.computeIfAbsent(ignoreSpaces ? lines.get(i).replaceAll("\\s+", "") : lines.get(i), k -> ids.size()); return result;
    }
    /** Changed ranges {left from, left to, right from, right to}: the shortest edit by Myers, or one big change when the texts have little in common. */
    static List<int[]> changes(int[] a, int[] b) {
        int start = 0, endA = a.length, endB = b.length;
        while (start < endA && start < endB && a[start] == b[start]) start++;
        while (endA > start && endB > start && a[endA - 1] == b[endB - 1]) { endA--; endB--; }
        int n = endA - start, m = endB - start; var deleted = new BitSet(); var inserted = new BitSet();
        if (n == 0 || m == 0) { deleted.set(start, endA); inserted.set(start, endB); }
        else {
            int limit = Math.min(n + m, 3000), zero = limit + 1, reached = -1; var v = new int[2 * limit + 3]; var trace = new ArrayList<int[]>();
            search:
            for (int d = 0; d <= limit; d++) {
                trace.add(Arrays.copyOfRange(v, zero - d - 1, zero + d + 2));
                for (int k = -d; k <= d; k += 2) {
                    int x = k == -d || k != d && v[zero + k - 1] < v[zero + k + 1] ? v[zero + k + 1] : v[zero + k - 1] + 1, y = x - k;
                    while (x < n && y < m && a[start + x] == b[start + y]) { x++; y++; }
                    v[zero + k] = x; if (x >= n && y >= m) { reached = d; break search; }
                }
            }
            if (reached < 0) { deleted.set(start, endA); inserted.set(start, endB); }
            else for (int d = reached, x = n, y = m; d > 0; d--) {
                var before = trace.get(d); int k = x - y, middle = d + 1;
                int from = k == -d || k != d && before[middle + k - 1] < before[middle + k + 1] ? k + 1 : k - 1, oldX = before[middle + from], oldY = oldX - from;
                if (from == k + 1) { if (oldY >= 0 && oldY < m) inserted.set(start + oldY); } else if (oldX >= 0 && oldX < n) deleted.set(start + oldX);
                x = oldX; y = oldY;
            }
        }
        var result = new ArrayList<int[]>(); int i = 0, j = 0;
        while (i < a.length || j < b.length) {
            if (!deleted.get(i) && !inserted.get(j)) { i++; j++; continue; }
            int[] change = {i, i, j, j}; while (deleted.get(i) || inserted.get(j)) { while (deleted.get(i)) i++; while (inserted.get(j)) j++; } change[1] = i; change[3] = j; result.add(change);
        }
        return result;
    }
    /** An added or removed piece that could begin a few lines earlier or later is put where it begins least indented, as a person would see it. */
    private void slide(List<int[]> changes, int[] a, int[] b, Part part) {
        for (int c = 0; c < changes.size(); c++) {
            var change = changes.get(c); boolean adds = change[0] == change[1]; if (!adds && change[2] != change[3]) continue;
            int[] side = adds ? b : a; int from = adds ? change[2] : change[0], to = adds ? change[3] : change[1]; var lines = adds ? right.text : left.text; int base = adds ? part.right : part.left;
            int up = 0, down = 0, roomUp = c == 0 ? from : from - changes.get(c - 1)[adds ? 3 : 1], roomDown = (c + 1 == changes.size() ? side.length : changes.get(c + 1)[adds ? 2 : 0]) - to;
            while (up < roomUp && up < 100 && side[from - 1 - up] == side[to - 1 - up]) up++; while (down < roomDown && down < 100 && side[from + down] == side[to + down]) down++;
            if (up + down == 0) continue;
            int best = 0, bestScore = Integer.MAX_VALUE;
            for (int shift = -up; shift <= down; shift++) {
                String first = lines.get(base + from + shift), last = lines.get(base + to + shift - 1); boolean blankBefore = from + shift == 0 || lines.get(base + from + shift - 1).isBlank();
                int score = (first.isBlank() ? 1000 : indent(first)) * 4 - (last.isBlank() ? 2 : 0) - (blankBefore ? 2 : 0); if (score <= bestScore) { best = shift; bestScore = score; }
            }
            for (int i = 0; i < 4; i++) change[i] += best;
        }
    }
    static int indent(String line) { int i = 0; while (i < line.length() && line.charAt(i) == ' ') i++; return i; }

    /** Puts similar old and new lines of one change side by side. */
    private void pair(int a, int aEnd, int b, int bEnd) {
        int n = aEnd - a, m = bEnd - b, block = blocks.size(); int i = a, j = b;
        if (n > 0 && m > 0 && (long) n * m <= 6000) {
            var alike = new double[n][m]; var best = new double[n + 1][m + 1]; var wordsA = new ArrayList<HashMap<String, Integer>>(); var wordsB = new ArrayList<HashMap<String, Integer>>();
            for (int x = 0; x < n; x++) wordsA.add(words(left.text.get(a + x))); for (int y = 0; y < m; y++) wordsB.add(words(right.text.get(b + y)));
            for (int x = n - 1; x >= 0; x--) for (int y = m - 1; y >= 0; y--) { double s = alike(wordsA.get(x), wordsB.get(y)); alike[x][y] = s < .4 ? 0 : s; best[x][y] = Math.max(alike[x][y] > 0 ? alike[x][y] + best[x + 1][y + 1] : 0, Math.max(best[x + 1][y], best[x][y + 1])); }
            for (int x = 0, y = 0; x < n && y < m; ) {
                if (alike[x][y] > 0 && best[x][y] == alike[x][y] + best[x + 1][y + 1]) { loose(i, a + x, j, b + y, block); alignedRow(a + x, b + y, block); i = a + ++x; j = b + ++y; }
                else if (best[x][y] == best[x + 1][y]) x++; else y++;
            }
        }
        loose(i, aEnd, j, bEnd, block);
    }
    private void loose(int a, int aEnd, int b, int bEnd, int block) { while (a < aEnd || b < bEnd) rows.add(new Row(a < aEnd ? a++ : -1, b < bEnd ? b++ : -1, null, null, block)); }
    private void alignedRow(int l, int r, int block) {
        String a = left.text.get(l), b = right.text.get(r); var tokensA = tokens(a); var tokensB = tokens(b); var ids = new HashMap<String, Integer>();
        var marksA = new ArrayList<int[]>(); var marksB = new ArrayList<int[]>();
        for (var change : changes(ids(tokensA, ids, false), ids(tokensB, ids, false))) { mark(marksA, tokensA, change[0], change[1]); mark(marksB, tokensB, change[2], change[3]); }
        rows.add(new Row(l, r, joined(a, marksA), joined(b, marksB), block));
    }
    private static void mark(List<int[]> marks, List<String> tokens, int from, int to) {
        if (from == to) return; int start = 0; for (int i = 0; i < from; i++) start += tokens.get(i).length(); int end = start; for (int i = from; i < to; i++) end += tokens.get(i).length(); marks.add(new int[]{start, end});
    }
    /** Marks with only a space or one sign between them read better as one. */
    private static int[] joined(String line, List<int[]> marks) {
        var result = new ArrayList<int[]>();
        for (var mark : marks) { if (!result.isEmpty() && (mark[0] - result.getLast()[1] <= 1 || line.substring(result.getLast()[1], mark[0]).isBlank())) result.getLast()[1] = mark[1]; else result.add(mark); }
        return result.stream().flatMapToInt(Arrays::stream).toArray();
    }
    /** Words, runs of spaces and single signs. */
    static List<String> tokens(String line) {
        var tokens = new ArrayList<String>();
        for (int i = 0; i < line.length(); ) { int from = i; char c = line.charAt(i++); if (word(c)) while (i < line.length() && word(line.charAt(i))) i++; else if (c == ' ') while (i < line.length() && line.charAt(i) == ' ') i++; tokens.add(line.substring(from, i)); }
        return tokens;
    }
    static boolean word(char c) { return c == '_' || Character.isLetterOrDigit(c); }
    private static HashMap<String, Integer> words(String line) { var words = new HashMap<String, Integer>(); for (String token : tokens(line)) if (!token.isBlank()) words.merge(token, token.length(), Integer::sum); return words; }
    private static double alike(HashMap<String, Integer> a, HashMap<String, Integer> b) {
        int common = 0, total = 0; for (var e : a.entrySet()) { total += e.getValue(); common += 2 * Math.min(e.getValue(), b.getOrDefault(e.getKey(), 0)); } for (int size : b.values()) total += size;
        return total == 0 ? 1 : (double) common / total;
    }
}
