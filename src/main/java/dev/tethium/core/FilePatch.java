package dev.tethium.core;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.json.Json;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Finds the pieces of a diff in a whole file and turns the file from one side of the edit into the other. Lines carry no line breaks. */
public final class FilePatch {
    private FilePatch() {}
    /** Starts are 1-based as in a unified diff, 0 when unknown; lines keep their ' ', '-' or '+' sign. */
    public record Hunk(int oldStart, int newStart, List<String> lines) {
        public List<String> side(boolean after) {
            var side = new ArrayList<String>();
            for (String line : lines) { char sign = line.isEmpty() ? ' ' : line.charAt(0); if (sign == ' ' || sign == (after ? '+' : '-')) side.add(line.isEmpty() ? "" : line.substring(1)); }
            return side;
        }
    }
    private static final Pattern HEAD = Pattern.compile("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@.*");

    public static List<Hunk> unified(String diff) {
        var hunks = new ArrayList<Hunk>(); List<String> lines = null;
        String text = diff.replace("\r\n", "\n"); int moved = text.lastIndexOf("\n\nMoved to: "); if (moved >= 0) text = text.substring(0, moved);
        if (text.endsWith("\n")) text = text.substring(0, text.length() - 1);
        for (String line : text.split("\n", -1)) {
            if (line.startsWith("@@")) { var head = HEAD.matcher(line); boolean numbers = head.matches(); lines = new ArrayList<>(); hunks.add(new Hunk(numbers ? Integer.parseInt(head.group(1)) : 0, numbers ? Integer.parseInt(head.group(2)) : 0, lines)); }
            else if (lines != null && !line.startsWith("\\")) lines.add(line);
        }
        return hunks;
    }
    public static List<Hunk> claude(JsonNode structuredPatch) {
        var hunks = new ArrayList<Hunk>();
        for (var hunk : structuredPatch) { var lines = new ArrayList<String>(); for (var line : hunk.path("lines")) if (!line.asText().startsWith("\\")) lines.add(line.asText().replace("\r", "")); hunks.add(new Hunk(hunk.path("oldStart").asInt(), hunk.path("newStart").asInt(), lines)); }
        return hunks;
    }
    /** 0-based places of all hunks in the file, or null when one of them is not there. */
    public static int[] locate(List<String> file, List<Hunk> hunks, boolean after) {
        var places = new int[hunks.size()]; int from = 0, drift = 0;
        for (int h = 0; h < places.length; h++) {
            var hunk = hunks.get(h); var wanted = hunk.side(after); int start = after ? hunk.newStart : hunk.oldStart;
            if (wanted.isEmpty()) { // nothing of this side is left: only the line number tells the place, and it names the line before
                int place = start + drift; if (hunk.oldStart == 0 && hunk.newStart == 0 || place < from || place > file.size()) return null;
                places[h] = place; from = place; continue;
            }
            int expected = start - 1 + drift, best = -1; boolean twice = false;
            for (int at = from; at + wanted.size() <= file.size(); at++) {
                if (best >= 0 && start > 0 && at - expected > Math.abs(best - expected)) break;
                if (!matches(file, at, wanted)) continue;
                if (best < 0) best = at; else { twice = true; if (Math.abs(at - expected) < Math.abs(best - expected)) best = at; }
            }
            if (best < 0 || start <= 0 && twice) return null;
            // Far from its place a couple of braces would match anywhere.
            if (start > 0 && best != expected && wanted.stream().filter(l -> l.strip().length() > 2).count() < 2 && Math.abs(best - expected) > 200) return null;
            places[h] = best; from = best + wanted.size(); if (start > 0) drift = best - (start - 1);
        }
        return places;
    }
    private static boolean matches(List<String> file, int at, List<String> wanted) {
        for (int i = 0; i < wanted.size(); i++) if (!file.get(at + i).equals(wanted.get(i))) return false;
        return true;
    }
    /** The file with every located hunk switched to its other side; `after` tells which side the file is on now. */
    public static List<String> flip(List<String> file, List<Hunk> hunks, int[] places, boolean after) {
        var result = new ArrayList<String>(file.size() + 16); int from = 0;
        for (int h = 0; h < places.length; h++) { result.addAll(file.subList(from, places[h])); result.addAll(hunks.get(h).side(!after)); from = places[h] + hunks.get(h).side(after).size(); }
        result.addAll(file.subList(from, file.size())); return result;
    }
    public static List<String> lines(String text) { return new ArrayList<>(List.of(text.replace("\r\n", "\n").split("\n", -1))); }

    public static JsonNode json(List<Hunk> hunks) {
        var list = Json.MAPPER.createArrayNode(); for (var hunk : hunks) list.add(Json.object("oldStart", hunk.oldStart, "newStart", hunk.newStart, "lines", hunk.lines)); return list;
    }
}
