package dev.tethium.host;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.core.FilePatch;
import dev.tethium.json.Json;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;

/**
 * The files of an edit, whole, for the diff window. Codex keeps only the changed pieces and Claude the original only sometimes, so the
 * rest of the file is found again: the file on disk with this session's later edits taken back, else a version from git.
 */
final class StepFiles {
    private static final long LARGEST = 30_000_000, SEARCH_MS = 6000;
    interface Steps { ClaudeTranscript.Step find(String itemId) throws Exception; }
    /** Later edits of the session that name the file, newest first. */
    interface Later { List<JsonNode> edits(String fileName) throws Exception; }
    private final Steps steps; private final Later later; private final Path directory; private final boolean git;
    /** @param git whether to look through git too, which takes seconds; without it such a file is marked {@code gitLeft} */
    StepFiles(Steps steps, Later later, String directory, boolean git) { this.git = git; this.steps = steps; this.later = later; this.directory = Path.of(directory == null || directory.isBlank() ? "." : directory); }

    JsonNode of(JsonNode item) throws Exception {
        var files = Json.MAPPER.createArrayNode(); var step = item.path("id").asText().startsWith("toolu_") ? steps.find(item.path("id").asText()) : null;
        for (var change : item.path("changes")) files.add(file(change, step));
        return files;
    }
    private static String kind(JsonNode change) { var kind = change.path("kind"); return kind.isObject() ? kind.path("type").asText() : kind.asText(); }
    private static List<FilePatch.Hunk> hunks(JsonNode change, ClaudeTranscript.Step step) {
        if (change.has("diff")) return kind(change).equals("update") ? FilePatch.unified(change.path("diff").asText()) : List.of();
        return step == null ? List.of() : FilePatch.claude(step.result().path("structuredPatch"));
    }
    private JsonNode file(JsonNode change, ClaudeTranscript.Step step) {
        String path = change.path("path").asText(), moved = change.path("kind").path("move_path").asText(""), kind = kind(change);
        var result = Json.object("path", path, "movedTo", moved, "kind", kind, "source", "exact");
        if (change.has("diff") && !kind.equals("update")) { result.put(kind.equals("delete") ? "before" : "after", change.path("diff").asText()); return result; }
        var hunks = hunks(change, step);
        if (step != null) {
            var outcome = step.result(); boolean writes = step.input().has("content");
            result.put("kind", writes && !outcome.path("type").asText().equals("update") ? "add" : "update");
            if (writes && hunks.isEmpty()) { String text = step.input().path("content").asText(); result.put("after", text); if (outcome.path("type").asText().equals("update")) result.put("before", text); return result; }
            if (outcome.path("originalFile").isTextual() && !hunks.isEmpty()) {
                var before = FilePatch.lines(outcome.path("originalFile").asText()); var places = FilePatch.locate(before, hunks, false);
                if (places != null) return whole(result, FilePatch.flip(before, hunks, places, false), hunks, "exact", "");
            }
            if (hunks.isEmpty()) hunks = asked(step.input());
        }
        result.set("hunks", FilePatch.json(hunks)); result.put("source", "none");
        // An edit that failed changed nothing, so there is no file to look for.
        if (hunks.isEmpty() || step != null && (step.failed() || step.result().path("structuredPatch").isEmpty())) return result;
        try {
            Path file = directory.resolve(moved.isBlank() ? path : moved).normalize();
            if (fromDisk(result, file, hunks) || git && fromGit(result, file, hunks)) result.remove("hunks"); else if (!git) result.put("gitLeft", true);
        } catch (Exception e) { System.err.println("Step file " + path + ": " + e.getMessage()); }
        return result;
    }
    /** What a call without a patch asked for; its place in the file is unknown. */
    private static List<FilePatch.Hunk> asked(JsonNode input) {
        var hunks = new ArrayList<FilePatch.Hunk>(); var edits = input.path("edits").isArray() ? input.path("edits") : Json.MAPPER.createArrayNode().add(input);
        for (var edit : edits) {
            var lines = new ArrayList<String>(); String old = edit.path("old_string").asText(""), fresh = edit.path("new_string").asText(edit.path("new_source").asText(""));
            if (!old.isEmpty()) for (String line : FilePatch.lines(old)) lines.add("-" + line); if (!fresh.isEmpty()) for (String line : FilePatch.lines(fresh)) lines.add("+" + line);
            if (!lines.isEmpty()) hunks.add(new FilePatch.Hunk(0, 0, lines));
        }
        return hunks;
    }
    /** The whole new text goes out once; the window takes the edit back itself to get the old one. */
    private static JsonNode whole(com.fasterxml.jackson.databind.node.ObjectNode result, List<String> after, List<FilePatch.Hunk> hunks, String source, String version) {
        var places = FilePatch.locate(after, hunks, true); if (places == null) { result.set("hunks", FilePatch.json(hunks)); result.put("source", "none"); return result; }
        result.put("after", String.join("\n", after)); result.set("edits", FilePatch.json(hunks)); result.set("places", Json.MAPPER.valueToTree(places));
        result.put("source", source); result.put("version", version); return result;
    }
    private boolean fromDisk(com.fasterxml.jackson.databind.node.ObjectNode result, Path file, List<FilePatch.Hunk> hunks) throws Exception {
        if (!Files.isRegularFile(file) || Files.size(file) > LARGEST) return false;
        long until = System.currentTimeMillis() + SEARCH_MS; String name = file.getFileName().toString();
        var text = FilePatch.lines(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        List<String> found = FilePatch.locate(text, hunks, true) == null ? null : text; boolean all = true;
        search:
        for (var edit : later.edits(name)) {
            var step = edit.path("id").asText().startsWith("toolu_") ? steps.find(edit.path("id").asText()) : null; if (step != null && step.failed()) continue;
            for (var change : edit.path("changes")) {
                String target = change.path("kind").path("move_path").asText(""); if (target.isBlank()) target = change.path("path").asText();
                if (!directory.resolve(target).normalize().equals(file)) continue;
                var undo = hunks(change, step); var places = undo.isEmpty() ? null : FilePatch.locate(text, undo, true);
                if (places == null || System.currentTimeMillis() > until) { all = false; break search; }
                text = new ArrayList<>(FilePatch.flip(text, undo, places, true)); if (FilePatch.locate(text, hunks, true) != null) found = text;
            }
        }
        if (found == null) return false;
        whole(result, found, hunks, all && found == text ? "then" : "now", ""); return result.has("after");
    }
    private static boolean fromGit(com.fasterxml.jackson.databind.node.ObjectNode result, Path file, List<FilePatch.Hunk> hunks) throws Exception {
        Path folder = file.getParent(); if (folder == null || !Files.isDirectory(folder)) return false;
        long until = System.currentTimeMillis() + SEARCH_MS; String name = file.getFileName().toString(), log;
        try { log = ProjectGit.git(folder, false, "log", "-n", "40", "--format=%H", "--", name); } catch (java.io.IOException noRepository) { return false; }
        for (String commit : log.strip().split("\\s+")) {
            if (commit.isBlank() || System.currentTimeMillis() > until) return false;
            String content; try { content = ProjectGit.git(folder, false, "show", commit + ":./" + name); } catch (java.io.IOException deletedThere) { continue; }
            if (content.contains("\n… вывод обрезан")) return false;
            var text = FilePatch.lines(content); boolean after = true; var places = FilePatch.locate(text, hunks, true);
            if (places == null) { after = false; places = FilePatch.locate(text, hunks, false); }
            if (places == null) continue;
            whole(result, after ? text : FilePatch.flip(text, hunks, places, false), hunks, "git", commit.substring(0, Math.min(8, commit.length()))); return result.has("after");
        }
        return false;
    }
}
