package dev.tethium.cli;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/**
 * `tethium-read`: several files or line ranges in one command, numbered, so an agent reads in one step what it would
 * otherwise page through a hundred lines per shell call.
 */
public final class ReadCli {
    private static final String HELP = """
            tethium-read — read several files or line ranges in one call, with line numbers.
              tethium-read src/A.java src/B.lua:120-260 notes.md:1-40,300-340 'scripts/*.ps1' log.txt:-50
            Spec: FILE whole file | FILE:A-B lines A..B | FILE:A- from A | FILE:-N last N lines | several ranges with commas.
            Globs (* ? ** {a,b}) expand relative to the current directory.
            Options: --plain without line numbers; --max-lines N total cap (default 6000); --file-lines N per whole file (default 2500).
            A whole file over the per-file cap shows its head and says how to ask for the rest. Binary files are skipped.
            """;

    public static void main(String[] argv) throws IOException {
        var out = new PrintStream(new FileOutputStream(FileDescriptor.out), false, StandardCharsets.UTF_8);
        int code;
        try { code = run(argv, out); } catch (IllegalArgumentException e) { out.flush(); System.err.println("tethium-read: " + e.getMessage()); code = 2; }
        out.flush(); System.exit(code);
    }

    record Range(int from, int to, int last) {}

    static int run(String[] argv, PrintStream out) throws IOException {
        boolean numbers = true; int maxLines = 6000, fileLines = 2500; var specs = new ArrayList<String>();
        for (int i = 0; i < argv.length; i++) {
            switch (argv[i]) {
                case "-h", "--help" -> { out.print(HELP); return 0; }
                case "--plain" -> numbers = false;
                case "--max-lines" -> maxLines = Integer.parseInt(next(argv, ++i));
                case "--file-lines" -> fileLines = Integer.parseInt(next(argv, ++i));
                default -> specs.add(argv[i]);
            }
        }
        if (specs.isEmpty()) { out.print(HELP); return 2; }
        int budget = maxLines, failures = 0;
        for (String spec : specs) {
            for (var target : expand(spec)) {
                if (budget <= 0) { out.println("==> [вывод достиг --max-lines " + maxLines + "; остальное запросите отдельно: " + target.path + "] <=="); failures++; continue; }
                budget -= print(target, numbers, fileLines, budget, out);
                if (target.missing) failures++;
            }
        }
        return failures == 0 ? 0 : 1;
    }
    private static String next(String[] argv, int i) { if (i >= argv.length) throw new IllegalArgumentException("нет значения у " + argv[i - 1]); return argv[i]; }

    static final class Target { Path path; List<Range> ranges; boolean missing; String label; }

    /** FILE[:ranges]; a colon after a drive letter is part of the path. */
    static List<Target> expand(String spec) throws IOException {
        String file = spec, ranges = null;
        int colon = spec.lastIndexOf(':');
        if (colon > 1 && spec.substring(colon + 1).matches("[0-9,\\- ]+")) { file = spec.substring(0, colon); ranges = spec.substring(colon + 1); }
        var parsed = ranges == null ? List.<Range>of() : parse(ranges);
        var result = new ArrayList<Target>();
        if (file.contains("*") || file.contains("?") || file.contains("{")) {
            var matches = glob(file);
            if (matches.isEmpty()) { var t = new Target(); t.label = file; t.path = Path.of("."); t.missing = true; t.ranges = parsed; result.add(t); }
            for (var p : matches) { var t = new Target(); t.path = p; t.label = p.toString().replace('\\', '/'); t.ranges = parsed; result.add(t); }
        } else { var t = new Target(); t.path = Path.of(file); t.label = file; t.ranges = parsed; result.add(t); }
        return result;
    }
    static List<Range> parse(String text) {
        var list = new ArrayList<Range>();
        for (String part : text.split(",")) {
            part = part.strip(); if (part.isEmpty()) continue;
            if (part.startsWith("-")) { list.add(new Range(0, 0, Integer.parseInt(part.substring(1)))); continue; }
            String[] ab = part.split("-", -1);
            int a = Integer.parseInt(ab[0]);
            int b = ab.length == 1 ? a : ab[1].isEmpty() ? Integer.MAX_VALUE : Integer.parseInt(ab[1]);
            if (a < 1 || b < a) throw new IllegalArgumentException("неверный диапазон " + part);
            list.add(new Range(a, b, 0));
        }
        return list;
    }
    static List<Path> glob(String pattern) throws IOException {
        String normalized = pattern.replace('\\', '/');
        int slash = 0; for (int i = 0; i < normalized.length(); i++) { char c = normalized.charAt(i); if (c == '*' || c == '?' || c == '{') break; if (c == '/') slash = i + 1; }
        final int cut = slash;
        Path base = Path.of(cut == 0 ? "." : normalized.substring(0, cut));
        // "**/" means zero or more directories, as in git and shells; Java's glob needs at least one, so also try without it.
        String rest = normalized.substring(cut);
        var matchers = new ArrayList<PathMatcher>(List.of(FileSystems.getDefault().getPathMatcher("glob:" + rest)));
        if (rest.contains("**/")) matchers.add(FileSystems.getDefault().getPathMatcher("glob:" + rest.replace("**/", "")));
        if (!Files.isDirectory(base)) return List.of();
        try (Stream<Path> walk = Files.walk(base)) {
            return walk.filter(Files::isRegularFile).filter(p -> { var r = base.relativize(p); for (var m : matchers) if (m.matches(r)) return true; return false; })
                    .filter(p -> { for (var part : base.relativize(p)) if (part.toString().equals(".git") || part.toString().equals("node_modules")) return false; return true; })
                    .map(p -> cut == 0 ? base.relativize(p) : p).sorted().toList();
        }
    }

    /** Prints one target, returns the number of lines written. */
    static int print(Target t, boolean numbers, int fileLines, int budget, PrintStream out) {
        if (t.missing) { out.println("==> " + t.label + ": нет совпадений <=="); return 1; }
        if (!Files.isRegularFile(t.path)) { out.println("==> " + t.label + ": нет файла <=="); t.missing = true; return 1; }
        List<String> lines;
        try {
            byte[] bytes = Files.readAllBytes(t.path);
            if (binary(bytes)) { out.println("==> " + t.label + ": двоичный файл, " + bytes.length + " байт <=="); return 1; }
            lines = text(bytes).lines().toList();
        } catch (IOException e) { out.println("==> " + t.label + ": " + e.getMessage() + " <=="); t.missing = true; return 1; }
        int total = lines.size(), written = 0;
        var ranges = new ArrayList<Range>();
        if (t.ranges.isEmpty()) ranges.add(new Range(1, Math.min(total, fileLines), 0));
        else for (var r : t.ranges) ranges.add(r.last > 0 ? new Range(Math.max(1, total - r.last + 1), total, 0) : new Range(r.from, Math.min(r.to, total), 0));
        for (var r : ranges) {
            int from = r.from, to = Math.min(r.to, from + budget - written - 2);
            out.println("==> " + t.label + (from <= 1 && r.to >= total ? "" : " [" + from + "-" + Math.max(from, r.to) + "]") + " (" + total + " строк) <==");
            written++;
            if (from > total) { out.println("(за концом файла)"); written++; continue; }
            int width = Integer.toString(Math.max(1, r.to)).length();
            for (int i = from; i <= to; i++) {
                String line = lines.get(i - 1);
                if (numbers) { String n = Integer.toString(i); out.print(" ".repeat(Math.max(0, width - n.length()))); out.print(n); out.print('\t'); }
                out.println(line); written++;
            }
            if (to < r.to) { out.println("… обрезано по --max-lines; продолжение: " + t.label + ":" + (to + 1) + "-" + r.to); written++; break; }
            if (t.ranges.isEmpty() && total > fileLines) { out.println("… файл длиннее " + fileLines + " строк; продолжение: " + t.label + ":" + (fileLines + 1) + "-"); written++; }
        }
        return written;
    }
    static boolean binary(byte[] bytes) { int n = Math.min(bytes.length, 8000); for (int i = 0; i < n; i++) if (bytes[i] == 0) return true; return false; }
    /** UTF-8 (BOM dropped); bytes that are not valid UTF-8 fall back to the Windows code page. */
    static String text(byte[] bytes) {
        int start = bytes.length >= 3 && (bytes[0] & 255) == 0xEF && (bytes[1] & 255) == 0xBB && (bytes[2] & 255) == 0xBF ? 3 : 0;
        try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, start, bytes.length - start)).toString(); }
        catch (CharacterCodingException e) { return new String(bytes, start, bytes.length - start, Charset.forName("windows-1251")); }
    }
}
