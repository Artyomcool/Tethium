package dev.tethium.host;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.core.DiffText;
import dev.tethium.json.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** An unfolded edit shows its diff, whoever made it. */
class StepDiffTest {
    @TempDir Path home;
    private static List<String> colored(DiffText diff, int kind) {
        var found = new ArrayList<String>(); JsonNode c = diff.colors();
        for (int i = 0; i < c.size(); i += 3) if (c.get(i + 2).asInt() == kind) found.add(diff.text().substring(c.get(i).asInt(), Math.min(diff.text().length(), c.get(i).asInt() + c.get(i + 1).asInt())).strip());
        return found;
    }
    @Test void codexUpdateAndAddedFile() throws Exception {
        var diff = new DiffText();
        diff.codex(Json.parse("{\"path\":\"C:/a/A.java\",\"kind\":{\"type\":\"update\",\"move_path\":null},\"diff\":\"@@ -1,2 +1,2 @@\\r\\n class A {\\r\\n-  int x = 1; // old\\r\\n+  String x = \\\"1\\\";\\r\\n\"}"));
        diff.codex(Json.parse("{\"path\":\"b.lua\",\"kind\":{\"type\":\"add\"},\"diff\":\"local a = 1\\n-- note\\n\"}"));
        assertEquals("Изменён C:/a/A.java\n@@ -1,2 +1,2 @@\n class A {\n-  int x = 1; // old\n+  String x = \"1\";\n\nНовый файл b.lua\n+local a = 1\n+-- note", diff.text());
        assertEquals(List.of("+  String x = \"1\";", "+local a = 1", "+-- note"), colored(diff, DiffText.ADDED));
        assertEquals(List.of("-  int x = 1; // old"), colored(diff, DiffText.REMOVED));
        assertEquals(List.of("class", "int", "local"), colored(diff, DiffText.KEYWORD));
        assertEquals(List.of("// old", "-- note"), colored(diff, DiffText.COMMENT));
        assertEquals(List.of("\"1\""), colored(diff, DiffText.STRING));
    }
    /** A passage replaced as a whole shows only what really changed. */
    @Test void onlyChangedLinesAndWordsAreColoured() throws Exception {
        var diff = new DiffText(); diff.claude("A.java", Json.object("old_string", "int f(int v) {\n    return g(v, 8);\n}", "new_string", "int f(int v) {\n    return g(v, 16);\n}\n"), Json.parse("null"));
        assertEquals("Изменён A.java\n int f(int v) {\n-    return g(v, 8);\n+    return g(v, 16);\n }", diff.text());
        assertEquals(List.of("8"), colored(diff, DiffText.REMOVED_WORD)); assertEquals(List.of("16"), colored(diff, DiffText.ADDED_WORD));
    }
    @Test void aBlockCommentReachesOverLinesOfItsOwnSideOnly() throws Exception {
        var diff = new DiffText();
        diff.codex(Json.parse("{\"path\":\"A.java\",\"kind\":\"update\",\"diff\":\"@@ -1 +1 @@\\n-/* gone\\n+int a;\\n+/* new\\n+int b;\\n+*/ int c;\\n\"}"));
        assertEquals(List.of("/* gone", "/* new", "int b;", "*/"), colored(diff, DiffText.COMMENT));
        assertEquals(List.of("int", "int"), colored(diff, DiffText.KEYWORD));
    }
    private static String call(String id, String input) { return "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"id\":\"" + id + "\",\"input\":" + input + "}]}}\n"; }
    private static String result(String id, String extra) { return "{\"type\":\"user\",\"message\":{\"content\":[{\"tool_use_id\":\"" + id + "\",\"type\":\"tool_result\",\"content\":\"done\"}]}" + extra + "}\n"; }
    @Test void claudeStepsComeFromItsJournal() throws Exception {
        String conversation = "f2c2a664-9017-4396-a84f-112e7b1ad1ff"; var project = Files.createDirectories(home.resolve("projects/C--x"));
        Files.writeString(project.resolve(conversation + ".jsonl"), call("toolu_1", "{\"old_string\":\"a\",\"new_string\":\"b\"}")
                + result("toolu_1", ",\"toolUseResult\":{\"structuredPatch\":[{\"oldStart\":3,\"oldLines\":1,\"newStart\":3,\"newLines\":1,\"lines\":[\"-a\",\"+b\"]}]}")
                + "{\"note\":\"" + "x".repeat(200_000) + "\"}\n" + call("toolu_2", "{\"content\":\"one\\ntwo\\n\"}") + result("toolu_2", ",\"toolUseResult\":{\"type\":\"create\",\"content\":\"one\\ntwo\\n\",\"structuredPatch\":[]}")
                + call("toolu_3", "{\"command\":\"ls\"}") + result("toolu_3", ",\"toolUseResult\":{\"stdout\":\"file\",\"stderr\":\"\"}") + call("toolu_3", "{\"command\":\"ls\"}").replace("\"type\":\"assistant\"", "\"type\":\"api-request-blob\"") + call("toolu_4", "{\"old_string\":\"p\",\"new_string\":\"q\"}"));
        Files.writeString(project.resolve("older-one.jsonl"), call("toolu_0", "{\"command\":\"pwd\"}") + result("toolu_0", ""));
        assertEquals("Изменён x.txt\n@@ -3,1 +3,1 @@\n-a\n+b", text(conversation, "toolu_1"));
        assertEquals("Новый файл x.txt\n+one\n+two", text(conversation, "toolu_2"));
        assertEquals("file", ClaudeTranscript.find(home, conversation, "toolu_3").output());
        assertEquals("Изменён x.txt\n-p\n+q", text(conversation, "toolu_4"), "still running");
        assertEquals("done", ClaudeTranscript.find(home, conversation, "toolu_0").output(), "an earlier conversation of the project");
        assertNull(ClaudeTranscript.find(home, conversation, "toolu_9"));
    }
    private String text(String conversation, String id) throws Exception { var step = ClaudeTranscript.find(home, conversation, id); var diff = new DiffText(); diff.claude("x.txt", step.input(), step.result()); return diff.text(); }
}
