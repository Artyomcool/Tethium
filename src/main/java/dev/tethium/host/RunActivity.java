package dev.tethium.host;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.agent.AgentAdapter;
import dev.tethium.json.Json;
import java.util.*;

/** Public execution activity only; reasoning content and tool payloads are never included. */
final class RunActivity {
    private final long startedAt;
    private long updatedAt;
    private final Map<String, String> pending = new LinkedHashMap<>();
    private final Set<String> completed = new HashSet<>();
    private final ArrayDeque<String> recent = new ArrayDeque<>();
    private String detail = "Ожидает свободного исполнителя", executor = "Исполнитель";
    RunActivity() { this(System.currentTimeMillis()); }
    RunActivity(long startedAt) { this.startedAt=startedAt;this.updatedAt=startedAt; }

    synchronized void preparingContext() {
        updatedAt = System.currentTimeMillis();
        detail = "Читает историю разговора";
    }

    synchronized String accept(AgentAdapter.Event event) {
        updatedAt = System.currentTimeMillis();
        if (event.type().equals("connecting")) { executor = event.text() == null || event.text().isBlank() ? "Codex" : event.text(); detail = "Запускает " + executor + " и подключает разговор"; return "Подключение " + executor; }
        // Every line says who is being waited for, so a long silence is not a riddle.
        if (event.type().equals("conversation")) { detail = executor + " получил запрос, читает разговор и ещё не начал отвечать"; return "Ждём " + executor; }
        if (event.type().equals("text")) {
            // A bare line break comes between two parts of an answer, also after a message sent "now" stopped the first one.
            boolean words = event.text() != null && !event.text().isBlank(); if (pending.isEmpty()) detail = words ? "Пишет ответ" : executor + " готовит продолжение ответа";
            return words ? "Отвечает" : null;
        }
        if (event.type().equals("thinking")) { if (pending.isEmpty()) detail = executor + " думает"; return pending.isEmpty() ? "Обдумывает" : null; }
        if (!event.type().equals("item/started") && !event.type().equals("item/completed")) return null;
        var item = event.raw().path("params").path("item");
        String type = item.path("type").asText(), id = item.path("id").asText();
        if (type.equals("contextCompaction")) {
            boolean begins = event.type().equals("item/started");
            detail = begins ? executor + " сжимает разговор: он стал слишком длинным. Это занимает до нескольких минут, затем начнётся ответ" : executor + " сжал разговор и продолжает";
            return begins ? "Сжимает разговор" : "Ждём " + executor;
        }
        String label = label(item);
        if (label.isEmpty()) { if (!type.equals("reasoning") || !pending.isEmpty()) return null; detail = executor + (event.type().equals("item/started") ? " думает" : " решает, что делать дальше"); return "Обдумывает"; }
        if (event.type().equals("item/started")) {
            pending.put(id, label); detail = label;
            return type.equals("commandExecution") ? "Выполняет команду" : type.equals("fileChange") ? "Изменяет файлы" : "Работает";
        }
        pending.remove(id);
        String status = item.path("status").asText();
        boolean failed = status.equals("failed") || (item.hasNonNull("exitCode") && item.path("exitCode").asInt() != 0);
        if (completed.add(id)) {
            recent.addLast((failed ? "Ошибка · " : "Готово · ") + label);
            while (recent.size() > 4) recent.removeFirst();
        }
        detail = pending.isEmpty() ? recent.getLast() + " — " + executor + " решает, что делать дальше" : pending.values().iterator().next();
        return pending.isEmpty() ? "Обдумывает" : "Работает";
    }
    /** One human line per tool call, shared by the status panel and the dialog. */
    static String label(JsonNode item) { return dev.tethium.core.ActionLines.label(item); }
    synchronized JsonNode snapshot() {
        return Json.object("startedAt", startedAt, "updatedAt", updatedAt, "detail", detail,
                "completedActions", completed.size(), "pendingActions", pending.size(), "recent", List.copyOf(recent));
    }
}
