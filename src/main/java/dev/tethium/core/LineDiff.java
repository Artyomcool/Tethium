package dev.tethium.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;

/** Two texts laid against each other: rows of equal, changed, added and removed lines, with the changed words inside a line. */
public final class LineDiff {
    /** Line indexes, -1 for none; marks are {from, to} pairs of the changed characters, null when the whole line is new to its side; block is -1 for an equal line. */
    public record Row(int left, int right, int[] leftMarks, int[] rightMarks, int block) { public boolean changed() { return block >= 0; } }
    /** A longer line is a minified file or data: its words are not compared. */
    private static final int LONGEST = 4000;
    private final List<String> left, right;
    private final List<Row> rows = new ArrayList<>();
    private int blocks;
    private LineDiff(List<String> left, List<String> right) { this.left = left; this.right = right; }

    public static List<Row> compare(List<String> before, List<String> after) { return compare(before, after, before, after, false); }
    /** The raw lines decide what is equal; marks are places in the shown ones, which may have their tabs as spaces. */
    public static List<Row> compare(List<String> rawBefore, List<String> rawAfter, List<String> before, List<String> after, boolean ignoreSpaces) {
        var diff = new LineDiff(before, after); var ids = new HashMap<String, Integer>(); var a = ids(rawBefore, ids, ignoreSpaces); var b = ids(rawAfter, ids, ignoreSpaces);
        var changes = changes(a, b); diff.slide(changes, a, b); int i = 0, j = 0;
        for (var change : changes) {
            while (i < change[0]) diff.same(i++, j++);
            diff.pair(change[0], change[1], change[2], change[3]); diff.blocks++; i = change[1]; j = change[3];
        }
        while (i < a.length) diff.same(i++, j++);
        return diff.rows;
    }
    private void same(int l, int r) { rows.add(new Row(l, r, null, null, -1)); }
    private static int[] ids(List<String> lines, HashMap<String, Integer> ids, boolean ignoreSpaces) {
        var result = new int[lines.size()]; for (int i = 0; i < result.length; i++) result[i] = ids.computeIfAbsent(ignoreSpaces ? lines.get(i).replaceAll("\\s+", "") : lines.get(i), k -> ids.size()); return result;
    }
    /** Changed ranges {left from, left to, right from, right to}: the shortest edit by Myers, or one big change when the texts have little in common. */
    private static List<int[]> changes(int[] a, int[] b) {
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
    private void slide(List<int[]> changes, int[] a, int[] b) {
        for (int c = 0; c < changes.size(); c++) {
            var change = changes.get(c); boolean adds = change[0] == change[1]; if (!adds && change[2] != change[3]) continue;
            int[] side = adds ? b : a; int from = adds ? change[2] : change[0], to = adds ? change[3] : change[1]; var lines = adds ? right : left;
            int up = 0, down = 0, roomUp = c == 0 ? from : from - changes.get(c - 1)[adds ? 3 : 1], roomDown = (c + 1 == changes.size() ? side.length : changes.get(c + 1)[adds ? 2 : 0]) - to;
            while (up < roomUp && up < 100 && side[from - 1 - up] == side[to - 1 - up]) up++; while (down < roomDown && down < 100 && side[from + down] == side[to + down]) down++;
            if (up + down == 0) continue;
            int best = 0, bestScore = Integer.MAX_VALUE;
            for (int shift = -up; shift <= down; shift++) {
                String first = lines.get(from + shift), last = lines.get(to + shift - 1); boolean blankBefore = from + shift == 0 || lines.get(from + shift - 1).isBlank();
                int score = (first.isBlank() ? 1000 : indent(first)) * 4 - (last.isBlank() ? 2 : 0) - (blankBefore ? 2 : 0); if (score <= bestScore) { best = shift; bestScore = score; }
            }
            for (int i = 0; i < 4; i++) change[i] += best;
        }
    }
    public static int indent(String line) { int i = 0; while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) i++; return i; }

    /** Puts similar old and new lines of one change side by side. */
    private void pair(int a, int aEnd, int b, int bEnd) {
        int n = aEnd - a, m = bEnd - b; int i = a, j = b;
        if (n > 0 && m > 0 && (long) n * m <= 6000) {
            var alike = new double[n][m]; var best = new double[n + 1][m + 1]; var wordsA = new ArrayList<HashMap<String, Integer>>(); var wordsB = new ArrayList<HashMap<String, Integer>>();
            for (int x = 0; x < n; x++) wordsA.add(words(left.get(a + x))); for (int y = 0; y < m; y++) wordsB.add(words(right.get(b + y)));
            for (int x = n - 1; x >= 0; x--) for (int y = m - 1; y >= 0; y--) { double s = alike(wordsA.get(x), wordsB.get(y)); alike[x][y] = s < .4 ? 0 : s; best[x][y] = Math.max(alike[x][y] > 0 ? alike[x][y] + best[x + 1][y + 1] : 0, Math.max(best[x + 1][y], best[x][y + 1])); }
            for (int x = 0, y = 0; x < n && y < m; ) {
                if (alike[x][y] > 0 && best[x][y] == alike[x][y] + best[x + 1][y + 1]) { loose(i, a + x, j, b + y); aligned(a + x, b + y); i = a + ++x; j = b + ++y; }
                else if (best[x][y] == best[x + 1][y]) x++; else y++;
            }
        }
        loose(i, aEnd, j, bEnd);
    }
    private void loose(int a, int aEnd, int b, int bEnd) { while (a < aEnd || b < bEnd) rows.add(new Row(a < aEnd ? a++ : -1, b < bEnd ? b++ : -1, null, null, blocks)); }
    private void aligned(int l, int r) {
        String a = left.get(l), b = right.get(r); if (a.length() > LONGEST || b.length() > LONGEST) { rows.add(new Row(l, r, null, null, blocks)); return; }
        var tokensA = tokens(a); var tokensB = tokens(b); var ids = new HashMap<String, Integer>(); var marksA = new ArrayList<int[]>(); var marksB = new ArrayList<int[]>();
        for (var change : changes(ids(tokensA, ids, false), ids(tokensB, ids, false))) { mark(marksA, tokensA, change[0], change[1]); mark(marksB, tokensB, change[2], change[3]); }
        rows.add(new Row(l, r, joined(a, marksA), joined(b, marksB), blocks));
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
    private static List<String> tokens(String line) {
        var tokens = new ArrayList<String>();
        for (int i = 0; i < line.length(); ) { int from = i; char c = line.charAt(i++); if (word(c)) while (i < line.length() && word(line.charAt(i))) i++; else if (c == ' ') while (i < line.length() && line.charAt(i) == ' ') i++; tokens.add(line.substring(from, i)); }
        return tokens;
    }
    public static boolean word(char c) { return c == '_' || Character.isLetterOrDigit(c); }
    private static HashMap<String, Integer> words(String line) { var words = new HashMap<String, Integer>(); for (String token : tokens(line)) if (!token.isBlank()) words.merge(token, token.length(), Integer::sum); return words; }
    private static double alike(HashMap<String, Integer> a, HashMap<String, Integer> b) {
        int common = 0, total = 0; for (var e : a.entrySet()) { total += e.getValue(); common += 2 * Math.min(e.getValue(), b.getOrDefault(e.getKey(), 0)); } for (int size : b.values()) total += size;
        return total == 0 ? 1 : (double) common / total;
    }
}
