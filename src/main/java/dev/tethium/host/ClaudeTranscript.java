package dev.tethium.host;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.json.Json;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * One tool call found in Claude Code's own journals (~/.claude/projects/&lt;project&gt;/&lt;conversation&gt;.jsonl). They hold the full
 * input, the output and the patch of every edit, so Tethium need not store them a second time. Claude Code deletes old journals itself.
 */
final class ClaudeTranscript {
    private ClaudeTranscript() {}
    /** The result is missing while the call is still running; both parts are "missing" nodes rather than null. */
    record Step(JsonNode input, JsonNode result, String output, boolean failed) {}
    private static final int CHUNK = 4 << 20, LONGEST_LINE = 64 << 20;
    /** Other journals of the project are searched too (the session may have changed its conversation), but not without end. */
    private static final long OTHERS = 1_500_000_000L;

    static Step find(Path claudeHome, String conversation, String toolId) throws IOException {
        Path projects = claudeHome.resolve("projects");
        if (conversation == null || !conversation.matches("[A-Za-z0-9-]{8,80}") || !toolId.matches("[A-Za-z0-9_-]{1,120}") || !Files.isDirectory(projects)) return null;
        Path own = null;
        try (var folders = Files.newDirectoryStream(projects)) { for (Path folder : folders) if (Files.isRegularFile(folder.resolve(conversation + ".jsonl"))) { own = folder.resolve(conversation + ".jsonl"); break; } }
        if (own == null) return null;
        var step = search(own, toolId); if (step != null) return step;
        // Steps of subagents are in files of their own next to the conversation.
        var others = new ArrayList<Path>();
        Path folder = own.resolveSibling(conversation);
        if (Files.isDirectory(folder)) try (var files = Files.walk(folder)) { files.filter(f -> f.toString().endsWith(".jsonl")).forEach(others::add); }
        var siblings = new ArrayList<Path>(); try (var files = Files.newDirectoryStream(own.getParent(), "*.jsonl")) { for (Path file : files) if (!file.equals(own)) siblings.add(file); }
        siblings.sort(Comparator.comparingLong((Path f) -> f.toFile().lastModified()).reversed()); others.addAll(siblings);
        long read = 0;
        for (Path file : others) { read += Files.size(file); if (read > OTHERS) return null; step = search(file, toolId); if (step != null) return step; }
        return null;
    }
    /** From the end back: a clicked step is usually a recent one, and its result comes after its call. */
    private static Step search(Path path, String toolId) throws IOException {
        byte[] needle = ("\"" + toolId + "\"").getBytes(StandardCharsets.UTF_8);
        JsonNode result = null; String output = ""; boolean failed = false;
        try (var file = new RandomAccessFile(path.toFile(), "r")) {
            long before = file.length();
            while (true) {
                long hit = lastIndexOf(file, needle, before);
                if (hit < 0) return result == null ? null : new Step(Json.MAPPER.missingNode(), result, output, failed);
                long start = lastIndexOf(file, new byte[]{'\n'}, hit) + 1; before = start;
                JsonNode line; try { line = Json.parse(line(file, start)); } catch (Exception broken) { continue; }
                // Service lines ("api-request-blob" and the like) repeat the call after its result.
                if (!Set.of("user", "assistant").contains(line.path("type").asText())) continue;
                for (var block : line.path("message").path("content")) {
                    if (block.path("type").asText().equals("tool_result") && block.path("tool_use_id").asText().equals(toolId)) {
                        result = line.path("toolUseResult"); output = output(result, block.path("content")); failed = block.path("is_error").asBoolean();
                    } else if (block.path("type").asText().equals("tool_use") && block.path("id").asText().equals(toolId))
                        return new Step(block.path("input"), result == null ? Json.MAPPER.missingNode() : result, output, failed);
                }
            }
        }
    }
    private static String output(JsonNode result, JsonNode content) {
        if (result.has("stdout")) { String out = result.path("stdout").asText().stripTrailing(), err = result.path("stderr").asText().strip(); return out + (out.isEmpty() || err.isEmpty() ? "" : "\n") + err; }
        String text = content.asText("");
        if (content.isArray()) { var parts = new StringJoiner("\n"); for (var part : content) if (part.path("type").asText().equals("text")) parts.add(part.path("text").asText()); text = parts.toString(); }
        return text.replaceAll("</?tool_use_error>", "").replace("\r\n", "\n");
    }
    private static String line(RandomAccessFile file, long start) throws IOException {
        var bytes = new java.io.ByteArrayOutputStream(); var buffer = new byte[1 << 16]; file.seek(start);
        for (int count; (count = file.read(buffer)) > 0; ) {
            int end = 0; while (end < count && buffer[end] != '\n') end++;
            bytes.write(buffer, 0, end); if (end < count) break;
            if (bytes.size() > LONGEST_LINE) throw new IOException("line too long");
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
    /** Start of the last occurrence that ends at or before the given place; -1 when there is none. */
    static long lastIndexOf(RandomAccessFile file, byte[] needle, long before) throws IOException {
        // Looking for a line start is usually short, so chunks begin small and grow.
        int size = 1 << 16; var buffer = new byte[0]; long end = before;
        while (end >= needle.length) {
            long start = Math.max(0, end - size); int length = (int) (end - start);
            if (buffer.length < length) buffer = new byte[length];
            file.seek(start); file.readFully(buffer, 0, length);
            for (int i = length - needle.length; i >= 0; i--) {
                if (buffer[i] != needle[0]) continue;
                int same = 1; while (same < needle.length && buffer[i + same] == needle[same]) same++;
                if (same == needle.length) return start + i;
            }
            if (start == 0) return -1;
            end = start + needle.length - 1; size = Math.min(CHUNK, size * 4);
        }
        return -1;
    }
}
