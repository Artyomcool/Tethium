package dev.tethium.cli;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * `tethium-replace`: the same replacement across many files, described in a plain text file. Text is taken literally from
 * the file, so nothing passes through a shell and nothing needs escaping. Dry run by default; --apply writes all or nothing.
 */
public final class ReplaceCli {
    private static final String HELP = """
            tethium-replace — the same edit across many files, from a spec file (write it with your file tool).
              tethium-replace spec.txt            dry run: what would change, per file and per block
              tethium-replace spec.txt --apply    write; nothing is written if any block fails its check
            Spec file:
              files: src/**/*.java, scripts/*.ps1      globs from the current directory (several, comma-separated)
              exclude: **/build/**                     optional
              === find                                 literal text, may span lines, taken exactly as written
              old text
              === with
              new text
              === find regex                           Java regex (multiline); $1 etc. in the replacement
              foo\\((\\w+)\\)
              === with
              bar($1)
              === find x3                              "xN": the block must match exactly N times in total
            The text of a block runs to the line before the next "===" line. Line endings follow each file (CRLF or LF);
            the encoding and a UTF-8 BOM are kept. A block that matches nothing fails the run.
            """;

    record Block(String find, String with, boolean regex, int expect, int line) {}

    public static void main(String[] argv) {
        var out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        try { System.exit(run(argv, out)); }
        catch (IllegalArgumentException | IOException e) { out.flush(); System.err.println("tethium-replace: " + e.getMessage()); System.exit(2); }
    }

    static int run(String[] argv, PrintStream out) throws IOException {
        String spec = null; boolean apply = false;
        for (String a : argv) { if (a.equals("-h") || a.equals("--help")) { out.print(HELP); return 0; } else if (a.equals("--apply")) apply = true; else spec = a; }
        if (spec == null) { out.print(HELP); return 2; }
        var lines = ReadCli.text(Files.readAllBytes(Path.of(spec))).lines().toList();
        var globs = new ArrayList<String>(); var excludes = new ArrayList<String>(); var blocks = new ArrayList<Block>();
        int i = 0;
        for (; i < lines.size() && !lines.get(i).startsWith("==="); i++) {
            String l = lines.get(i).strip();
            if (l.startsWith("files:")) for (String g : l.substring(6).split(",")) { if (!g.isBlank()) globs.add(g.strip()); }
            else if (l.startsWith("exclude:")) for (String g : l.substring(8).split(",")) { if (!g.isBlank()) excludes.add(g.strip()); }
            else if (!l.isEmpty() && !l.startsWith("#")) throw new IllegalArgumentException("строка " + (i + 1) + ": ожидается files:, exclude: или === find");
        }
        if (globs.isEmpty()) throw new IllegalArgumentException("нет строки files:");
        while (i < lines.size()) {
            String head = lines.get(i).strip(); int at = i + 1;
            var m = Pattern.compile("===\\s*find(\\s+regex)?(?:\\s+x(\\d+))?\\s*").matcher(head);
            if (!m.matches()) throw new IllegalArgumentException("строка " + at + ": ожидается \"=== find\"");
            var find = new ArrayList<String>(); i++;
            while (i < lines.size() && !lines.get(i).startsWith("===")) find.add(lines.get(i++));
            if (i >= lines.size() || !lines.get(i).strip().equals("=== with")) throw new IllegalArgumentException("строка " + at + ": после блока find нужен \"=== with\"");
            var with = new ArrayList<String>(); i++;
            while (i < lines.size() && !lines.get(i).startsWith("===")) with.add(lines.get(i++));
            if (find.isEmpty() || String.join("\n", find).isEmpty()) throw new IllegalArgumentException("строка " + at + ": пустой find");
            blocks.add(new Block(String.join("\n", find), String.join("\n", with), m.group(1) != null, m.group(2) == null ? -1 : Integer.parseInt(m.group(2)), at));
        }
        if (blocks.isEmpty()) throw new IllegalArgumentException("нет ни одного блока === find");

        var files = new TreeSet<Path>();
        var excluded = excludes.stream().map(g -> FileSystems.getDefault().getPathMatcher("glob:" + g.replace('\\', '/'))).toList();
        for (String g : globs) {
            boolean pattern = g.contains("*") || g.contains("?") || g.contains("{");
            for (Path p : pattern ? ReadCli.glob(g) : Files.isRegularFile(Path.of(g)) ? List.of(Path.of(g)) : List.<Path>of())
                if (excluded.stream().noneMatch(x -> x.matches(Path.of(p.toString().replace('\\', '/'))))) files.add(p);
        }
        if (files.isEmpty()) throw new IllegalArgumentException("files: не нашли ни одного файла");

        int[] totals = new int[blocks.size()]; var changed = new LinkedHashMap<Path, byte[]>(); var report = new StringBuilder();
        for (Path file : files) {
            byte[] bytes = Files.readAllBytes(file); if (ReadCli.binary(bytes)) continue;
            boolean bom = bytes.length >= 3 && (bytes[0] & 255) == 0xEF && (bytes[1] & 255) == 0xBB && (bytes[2] & 255) == 0xBF;
            String text = ReadCli.text(bytes), eol = text.contains("\r\n") ? "\r\n" : "\n", result = text;
            var counts = new ArrayList<String>();
            for (int b = 0; b < blocks.size(); b++) {
                var block = blocks.get(b); int n;
                if (block.regex) {
                    var matcher = Pattern.compile(block.find, Pattern.MULTILINE).matcher(result); n = 0; while (matcher.find()) n++;
                    if (n > 0) result = Pattern.compile(block.find, Pattern.MULTILINE).matcher(result).replaceAll(block.with.replace("\n", eol));
                } else {
                    String find = block.find.replace("\n", eol), with = block.with.replace("\n", eol);
                    n = count(result, find); if (n > 0) result = result.replace(find, with);
                }
                totals[b] += n; if (n > 0) counts.add("#" + (b + 1) + "×" + n);
            }
            if (!result.equals(text)) {
                boolean utf8 = Arrays.equals(text.getBytes(StandardCharsets.UTF_8), Arrays.copyOfRange(bytes, bom ? 3 : 0, bytes.length));
                byte[] body = result.getBytes(utf8 ? StandardCharsets.UTF_8 : java.nio.charset.Charset.forName("windows-1251"));
                if (bom) { byte[] withBom = new byte[body.length + 3]; withBom[0] = (byte) 0xEF; withBom[1] = (byte) 0xBB; withBom[2] = (byte) 0xBF; System.arraycopy(body, 0, withBom, 3, body.length); body = withBom; }
                changed.put(file, body); report.append("  ").append(file.toString().replace('\\', '/')).append("  ").append(String.join(" ", counts)).append('\n');
            }
        }
        boolean ok = true;
        out.println((apply ? "Правка" : "Пробный прогон") + ": файлов просмотрено " + files.size() + ", изменится " + changed.size());
        out.print(report);
        for (int b = 0; b < blocks.size(); b++) {
            var block = blocks.get(b); String status;
            if (totals[b] == 0) { status = "НЕ НАЙДЕН"; ok = false; }
            else if (block.expect >= 0 && totals[b] != block.expect) { status = "найдено " + totals[b] + ", ожидалось " + block.expect; ok = false; }
            else status = "замен " + totals[b];
            out.println("блок #" + (b + 1) + " (строка " + block.line + (block.regex ? ", regex" : "") + "): " + status);
        }
        if (!ok) { out.println(apply ? "Ничего не записано: исправьте блоки выше." : "С --apply ничего не будет записано, пока блоки выше не исправлены."); return 1; }
        if (!apply) { out.println("Для записи: tethium-replace " + spec + " --apply"); return 0; }
        for (var e : changed.entrySet()) {
            Path tmp = e.getKey().resolveSibling(e.getKey().getFileName() + ".tethium-replace.tmp");
            Files.write(tmp, e.getValue()); Files.move(tmp, e.getKey(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        out.println("Записано файлов: " + changed.size());
        return 0;
    }
    private static int count(String text, String find) { int n = 0; for (int at = text.indexOf(find); at >= 0; at = text.indexOf(find, at + find.length())) n++; return n; }
}
