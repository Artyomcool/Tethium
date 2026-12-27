package dev.tethium.host;

import dev.tethium.agent.AgentAdapter.Event;
import dev.tethium.json.Json;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RunActivityTest {
    @Test void preparationAndConnectionReplaceWaitingForWorkerDetail() {
        var activity = new RunActivity();
        assertEquals("Ожидает свободного исполнителя", activity.snapshot().path("detail").asText());
        activity.preparingContext();
        assertEquals("Читает историю разговора", activity.snapshot().path("detail").asText());
        assertEquals("Подключение Codex", activity.accept(new Event("connecting", "", Json.object())));
        assertEquals("Запускает Codex и подключает разговор", activity.snapshot().path("detail").asText());
    }
    @Test void progressTracksConcurrentActionsWithoutExposingReasoning() {
        var activity = new RunActivity();
        activity.accept(new Event("item/started", "", Json.object("params", Json.object("item", Json.object("id", "r", "type", "reasoning", "text", "PRIVATE")))));
        activity.accept(event("item/started", "one", "echo hello", null));
        activity.accept(event("item/started", "two", "echo other", null));
        activity.accept(event("item/completed", "one", "echo hello", 0));
        activity.accept(event("item/completed", "one", "echo hello", 0));
        var state = activity.snapshot();
        assertEquals(1, state.path("completedActions").asInt());
        assertEquals(1, state.path("pendingActions").asInt());
        assertTrue(state.path("detail").asText().contains("echo other"));
        assertFalse(state.toString().contains("PRIVATE"));
        activity.accept(event("item/completed", "two", "echo other", 1));
        assertTrue(activity.snapshot().path("detail").asText().startsWith("Ошибка"));
    }
    @Test void everyLineSaysWhoIsBeingWaitedFor() {
        var activity = new RunActivity(); activity.accept(new Event("connecting", "Claude", Json.object()));
        assertEquals("Ждём Claude", activity.accept(new Event("conversation", "id", Json.object())));
        assertEquals("Claude получил запрос, читает разговор и ещё не начал отвечать", activity.snapshot().path("detail").asText());
        var compaction = Json.object("params", Json.object("item", Json.object("type", "contextCompaction", "id", "c")));
        assertEquals("Сжимает разговор", activity.accept(new Event("item/started", "", compaction))); assertTrue(activity.snapshot().path("detail").asText().startsWith("Claude сжимает разговор"));
        assertEquals("Ждём Claude", activity.accept(new Event("item/completed", "", compaction))); assertEquals(0, activity.snapshot().path("completedActions").asInt());
        assertEquals("Обдумывает", activity.accept(new Event("thinking","PRIVATE", Json.object()))); assertEquals("Claude думает", activity.snapshot().path("detail").asText());
        activity.accept(event("item/started", "one", "echo hello", null)); assertEquals("Команда: echo hello", activity.snapshot().path("detail").asText());
        activity.accept(event("item/completed", "one", "echo hello", 0)); assertEquals("Готово · Команда: echo hello — Claude решает, что делать дальше", activity.snapshot().path("detail").asText());
        assertNull(activity.accept(new Event("text", "\n\n", Json.object()))); activity.accept(new Event("text", "Да", Json.object())); assertEquals("Пишет ответ", activity.snapshot().path("detail").asText());
    }
    private static Event event(String type, String id, String command, Integer code) {
        return new Event(type, "", Json.object("params", Json.object("item", Json.object("type", "commandExecution", "id", id, "command", command, "exitCode", code))));
    }
}
