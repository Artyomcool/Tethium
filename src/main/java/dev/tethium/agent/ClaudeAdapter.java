package dev.tethium.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.tethium.json.Json;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/** Claude Code in print mode with streaming JSON on both pipes. Tool activity is normalised to the
 * same item events Codex produces, so the host, history and GUI need no provider-specific branches. */
public final class ClaudeAdapter implements AgentAdapter {
    private final List<String> executable;
    public ClaudeAdapter() { this(System.getenv().getOrDefault("TETHIUM_CLAUDE", "claude")); }
    public ClaudeAdapter(String executable) { this(List.of(executable)); }
    public ClaudeAdapter(List<String> executable) { this.executable = List.copyOf(executable); }
    /** Each Tethium run is a fresh print-mode process, so Claude Code's own waiting mechanisms end with the turn. */
    static final String CLAUDE_INSTRUCTIONS = " Each Tethium run is a separate claude process: background shell tasks, Monitor watches and scheduled wakeups do not survive the end of your turn, and a turn ended to wait for them only restarts you with the wait lost. Never end a turn to wait for a background job or event. Wait in the foreground instead: a polling loop with sleep inside one tool call up to its timeout, repeated as needed. If a job will take hours, finish the turn with a short status and let the next run check it. Before every command that may run longer than a minute, and at least every few minutes of work, write one short line in the user's language saying what you are doing and what you are waiting for: it is the only progress the user sees in Tethium.";
    /** Sessions without an explicit model run on Opus: the account default (Fable) weighs several times more in the weekly quota. */
    public static final String DEFAULT_MODEL = "opus";
    /** TETHIUM_CLAUDE_MODEL, then the model from the user's Claude Code settings, then Opus. */
    public static String defaultModel() {
        String configured = System.getenv("TETHIUM_CLAUDE_MODEL");
        if (configured != null && !configured.isBlank()) return configured;
        Path settings = Path.of(System.getProperty("user.home"), ".claude", "settings.json");
        try { if (Files.isRegularFile(settings)) { String model = Json.MAPPER.readTree(settings.toFile()).path("model").asText(null); if (model != null && !model.isBlank()) return model; } }
        catch (Exception unreadable) { }
        return DEFAULT_MODEL;
    }
    /**
     * How long an ended turn waits for Claude Code to take a message sent meanwhile. Once taken, it is answered without this limit.
     * Generous, because giving up loses the user's message: a minute was not enough for a conversation of 360 thousand tokens.
     */
    static Duration unreadWait = Duration.ofMinutes(10);
    @Override public Provider provider() { return Provider.CLAUDE; }
    @Override public List<String> executable() { return executable; }

    /** Claude Code deletes its own transcripts after a month (cleanupPeriodDays), so a session left alone that long has nothing to resume. */
    private static final class ConversationLost extends Exception { }
    private static boolean lost(String text) { return text.contains("No conversation found with session ID"); }
    @Override public Result run(Request request, Consumer<Event> events, Cancellation cancellation) throws Exception {
        try { return runTurn(request, events, cancellation); }
        catch (ConversationLost gone) {
            if (cancellation.isCancelled()) return new Result(request.conversationId(), Status.CANCELLED, "");
            events.accept(new Event("system", "thread-reset", Json.object("reason", "Claude Code no longer has the conversation " + request.conversationId())));
            String note = "\nTethium: your previous Claude conversation " + request.conversationId() + " no longer exists on this computer, so this is a new one with no memory of it. "
                    + "Rebuild the picture from session_history of your own session and from your notes and files before acting.\n";
            return runTurn(new Request(request.directory(), note + request.prompt(), null, request.model(), request.toolsUrl(), request.toolsToken(), request.timeout(),
                    request.access(), request.requests(), request.reasoningEffort(), request.images()), events, cancellation);
        }
    }
    private Result runTurn(Request request, Consumer<Event> events, Cancellation cancellation) throws Exception {
        events.accept(new Event("connecting", "Claude", Json.object()));
        boolean fullAccess = "danger-full-access".equals(request.access());
        var command = new ArrayList<>(executable);
        command.addAll(List.of("-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose", "--include-partial-messages", "--replay-user-messages",
                "--permission-prompt-tool", "stdio", "--permission-mode", fullAccess ? "bypassPermissions" : "default", "--no-chrome",
                "--append-system-prompt", DEVELOPER_INSTRUCTIONS + CLAUDE_INSTRUCTIONS));
        String conversation = request.conversationId();
        if (conversation != null) command.addAll(List.of("--resume", conversation));
        else { conversation = UUID.randomUUID().toString(); command.addAll(List.of("--session-id", conversation)); }
        command.addAll(List.of("--model", request.model() != null ? request.model() : defaultModel()));
        if (request.reasoningEffort() != null) command.addAll(List.of("--effort", request.reasoningEffort()));
        var environment = new HashMap<String, String>();
        environment.put("CLAUDECODE", null); // Tethium itself may be driven from a Claude Code session; the child is not nested.
        // Narration hook: after N tool calls without text the model is reminded to tell the user what it does and why.
        Path hookDir = hookDirectory(); Path hookSettings = hookDir == null ? null : NarrationHook.settings(hookDir);
        if (hookSettings != null) {
            command.addAll(List.of("--settings", hookSettings.toString()));
            environment.put("TETHIUM_HOOK_DIR", hookDir.toString()); environment.put("TETHIUM_NARRATE_EVERY", Integer.toString(NarrationHook.every())); environment.put("TETHIUM_NARRATE_TEXT", NarrationHook.REMINDER);
            NarrationHook.reset(hookDir, conversation);
        }
        boolean[] toolSinceText = {false};
        Path configFile = null;
        if (request.toolsUrl() != null) {
            // Windows command lines cannot carry the JSON intact, so it goes through a private file.
            // The secret is expanded from the child environment, never placed in the file or on the command line.
            var config = Json.object("mcpServers", Json.object("tethium", Json.object("type", "http", "url", request.toolsUrl().toString(),
                    "headers", Json.object("Authorization", "Bearer ${TETHIUM_MCP_TOKEN}"))));
            configFile = Files.createTempFile("tethium-mcp-", ".json");
            Json.MAPPER.writeValue(configFile.toFile(), config);
            command.addAll(List.of("--mcp-config", configFile.toString(), "--allowedTools", "mcp__tethium__*"));
            environment.put("TETHIUM_MCP_TOKEN", request.toolsToken());
            environment.put("TETHIUM_TOOLS_URL", request.toolsUrl().toString()); environment.put("TETHIUM_TOOLS_AUTH", request.toolsToken());
        }
        var text = new StringBuilder();
        String turn = UUID.randomUUID().toString();
        JsonNode[] stale = {null}; // the empty result Claude Code emits for an interrupted background task before answering
        try (var process = new JsonProcess(command, request.directory(), environment)) {
            cancellation.onCancel(process::stop);
            if (cancellation.isCancelled()) return new Result(request.conversationId(), Status.CANCELLED, "");
            try { process.send(Json.object("type", "user", "message", Json.object("role", "user", "content", content(request.prompt(), request.images())))); }
            catch (java.io.IOException closed) {
                // It may leave before reading the prompt at all; the reason is on its stderr a moment later.
                for (int i = 0; request.conversationId() != null && i < 20 && !lost(process.diagnostic()); i++) Thread.sleep(100);
                if (request.conversationId() != null && lost(process.diagnostic())) throw new ConversationLost();
                throw closed;
            }
            // "Now" from the user: Claude Code takes a message sent mid-turn at its next tool boundary and echoes it back
            // (--replay-user-messages). Until every such message is echoed, a result does not end the run.
            var steered = new ArrayList<String>(); boolean[] closing = {false};
            // While Claude reads or compacts the conversation there is nothing to interrupt but that work, and it would start from
            // the beginning: in a long conversation every "now" cost minutes. The interrupt then waits for the first word.
            boolean[] reading = {true}, interruptLater = {false};
            cancellation.onSteer(message -> {
                synchronized (steered) {
                    if (closing[0] || !process.isAlive()) return false;
                    // "Now" interrupts what the model is doing: the interrupted turn ends and the same process, same conversation,
                    // takes the message right away instead of after a long command finishes.
                    try {
                        steered.add(message.text()); process.send(Json.object("type", "user", "message", Json.object("role", "user", "content", content(message.text(), message.images()))));
                        if (reading[0]) interruptLater[0] = true;
                        else process.send(Json.object("type", "control_request", "request_id", UUID.randomUUID().toString(), "request", Json.object("subtype", "interrupt")));
                        return true;
                    }
                    catch (Exception failed) { steered.remove(message.text()); return false; }
                }
            });
            long resultWaitSince = 0;
            cancellation.onCancel(() -> {
                try { process.send(Json.object("type", "control_request", "request_id", UUID.randomUUID().toString(), "request", Json.object("subtype", "interrupt"))); }
                catch (Exception ignored) { process.stop(); }
            });
            boolean announced = false, answered = false;
            ObjectNode compaction = null; long compactionStarted = 0;
            var started = new HashMap<String, ObjectNode>();
            var thinking = new HashMap<Integer, String>();
            var usage = new long[4];
            long deadline = System.nanoTime() + request.timeout().toNanos(), cancelDeadline = Long.MAX_VALUE;
            while (System.nanoTime() < deadline) {
                if (cancellation.isCancelled() && cancelDeadline == Long.MAX_VALUE) cancelDeadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                if (System.nanoTime() > cancelDeadline) return new Result(conversation, Status.CANCELLED, text.toString());
                // A result arrived while a mid-turn message was still unread; it gets its own turn, but never wait for ever.
                if (resultWaitSince != 0 && System.nanoTime() - resultWaitSince > unreadWait.toNanos()) { synchronized (steered) { closing[0] = true; } events.accept(new Event("finished", "completed", Json.object())); return new Result(conversation, Status.COMPLETED, text.toString()); }
                var message = process.next(Duration.ofMillis(250));
                if (message == null) continue;
                String type = Json.text(message, "type");
                if (!type.equals("result") && !type.equals("user") && !type.equals("system")) resultWaitSince = 0;
                switch (type) {
                    case "system" -> {
                        String subtype = Json.text(message, "subtype");
                        if (subtype.equals("init")) {
                            String id = message.path("session_id").asText(conversation);
                            if (!announced || !id.equals(conversation)) { conversation = id; announced = true; events.accept(new Event("conversation", id, Json.object("session_id", id, "model", message.path("model").asText(null)))); }
                        } else if (subtype.equals("compact_boundary")) {
                            long now = System.currentTimeMillis();
                            if (compaction == null) {
                                compaction = Json.object("id", "compaction-" + UUID.randomUUID(), "type", "contextCompaction"); compactionStarted = now;
                                events.accept(new Event("item/started", "", Json.object("method", "item/started", "params", Json.object("item", compaction, "startedAtMs", now))));
                            }
                            events.accept(new Event("item/completed", "", Json.object("method", "item/completed", "params", Json.object("item", compaction, "startedAtMs", compactionStarted, "completedAtMs", now))));
                            compaction = null;
                        } else if (subtype.equals("status")) {
                            // "compacting" is repeated while the summary is written; "requesting" is a request without its first word yet.
                            String status = message.path("status").asText();
                            if (status.equals("compacting") || status.equals("requesting")) synchronized (steered) { reading[0] = true; }
                            if (status.equals("compacting") && compaction == null) {
                                compaction = Json.object("id", "compaction-" + UUID.randomUUID(), "type", "contextCompaction"); compactionStarted = System.currentTimeMillis();
                                events.accept(new Event("item/started", "", Json.object("method", "item/started", "params", Json.object("item", compaction, "startedAtMs", compactionStarted))));
                            }
                        } else events.accept(new Event(type, subtype, message));
                    }
                    case "stream_event" -> {
                        var event = message.path("event"); String kind = Json.text(event, "type");
                        answered = true;
                        // Not at message_start: a message taken into this very request is echoed around it and must not be cut off.
                        if (kind.startsWith("content_block")) {
                            compaction = null; // a compaction that failed has no boundary
                            synchronized (steered) {
                                reading[0] = false;
                                if (interruptLater[0]) { interruptLater[0] = false; if (!steered.isEmpty()) process.send(Json.object("type", "control_request", "request_id", UUID.randomUUID().toString(), "request", Json.object("subtype", "interrupt"))); }
                            }
                        }
                        if (kind.equals("content_block_delta") && event.path("delta").path("type").asText().equals("text_delta")) {
                            String chunk = Json.text(event.path("delta"), "text"); text.append(chunk); events.accept(new Event("text", chunk, message));
                            if (toolSinceText[0] && hookSettings != null) { toolSinceText[0] = false; NarrationHook.reset(hookDir, conversation); }
                        } else if (kind.equals("content_block_delta") && event.path("delta").path("type").asText().equals("thinking_delta")) {
                            // Shown muted in the live answer only; never part of the stored message.
                            events.accept(new Event("thinking", Json.text(event.path("delta"), "thinking"), message));
                        } else if (kind.equals("content_block_start")) {
                            String block = event.path("content_block").path("type").asText();
                            if (block.equals("text") && !text.isEmpty() && !text.toString().endsWith("\n\n")) { text.append("\n\n"); events.accept(new Event("text", "\n\n", message)); }
                            if (block.equals("thinking")) { String id = "thinking-" + UUID.randomUUID(); thinking.put(event.path("index").asInt(), id); events.accept(item("item/started", Json.object("id", id, "type", "reasoning"))); }
                        } else if (kind.equals("content_block_stop")) {
                            String id = thinking.remove(event.path("index").asInt());
                            if (id != null) events.accept(item("item/completed", Json.object("id", id, "type", "reasoning", "status", "completed")));
                        }
                    }
                    case "assistant" -> {
                        answered = true;
                        var payload = message.path("message");
                        for (var block : payload.path("content")) if (block.path("type").asText().equals("tool_use") && !block.path("name").asText().equals("AskUserQuestion")) {
                            var item = toolItem(block); started.put(item.path("id").asText(), item); events.accept(item("item/started", item)); toolSinceText[0] = true;
                        }
                        var last = usage(payload.path("usage"));
                        if (last != null) {
                            for (int i = 0; i < 4; i++) usage[i] += last[i];
                            events.accept(new Event("thread/tokenUsage/updated", "", Json.object("params", Json.object("threadId", conversation + "#" + turn,
                                    "tokenUsage", Json.object("total", breakdown(usage), "last", breakdown(last))))));
                        }
                    }
                    case "user" -> {
                        if (message.path("isReplay").asBoolean()) for (var block : message.path("message").path("content")) if (block.path("type").asText().equals("text")) synchronized (steered) {
                            // Taken: from here on this is an ordinary turn. In a long conversation its first word may take minutes, and
                            // ending the run after one of them left the user's question without any answer.
                            if (steered.remove(block.path("text").asText()) && steered.isEmpty()) resultWaitSince = 0;
                        }
                        for (var block : message.path("message").path("content")) if (block.path("type").asText().equals("tool_result")) {
                            var item = started.remove(block.path("tool_use_id").asText());
                            if (item != null) { item = item.deepCopy(); item.put("status", block.path("is_error").asBoolean() ? "failed" : "completed"); events.accept(item("item/completed", item)); }
                        }
                    }
                    case "control_request" -> process.send(control(message, request, cancellation, events));
                    case "control_response" -> { }
                    case "result" -> {
                        synchronized (steered) { interruptLater[0] = false; } // the turn is over by itself: an unread message is next
                        boolean success = !message.path("is_error").asBoolean() && message.path("subtype").asText().equals("success");
                        if (success && message.path("num_turns").asInt(-1) == 0 && !answered && !cancellation.isCancelled()) {
                            // Resuming after an interrupted background task: Claude Code first closes that stale turn with an
                            // empty result and only then answers our prompt. Ending the run here would answer nothing at all.
                            stale[0] = message; continue;
                        }
                        if (!success && !answered && request.conversationId() != null && (lost(message.toString()) || lost(process.diagnostic()))) throw new ConversationLost();
                        // A turn closed by our own interrupt for "now" (or any turn ending while such a message is unread) is not the end:
                        // the same process answers the message next. Its "interrupted" error is not part of the answer.
                        if (!cancellation.isCancelled()) {
                            boolean unread; synchronized (steered) { unread = !steered.isEmpty(); if (!unread) closing[0] = true; }
                            if (unread) { resultWaitSince = System.nanoTime(); if (!text.isEmpty() && !text.toString().endsWith("\n\n")) { text.append("\n\n"); events.accept(new Event("text", "\n\n", message)); } continue; }
                        }
                        if (text.isEmpty()) text.append(Json.text(message, "result"));
                        // Stopped by the user: what Claude Code reports about the interruption is no part of the answer.
                        if (!success && !cancellation.isCancelled()) {
                            for (var error : message.path("errors")) text.append(text.isEmpty() ? "" : "\n").append(error.asText());
                            if (text.isEmpty()) { String diagnostic = process.diagnostic().strip(); text.append(diagnostic.isEmpty() ? "Claude завершил ход с ошибкой (" + message.path("subtype").asText() + ")." : diagnostic); }
                        }
                        if (cancellation.isCancelled()) { events.accept(new Event("finished", "interrupted", message)); return new Result(conversation, Status.CANCELLED, text.toString()); }
                        events.accept(new Event("finished", success ? "completed" : "failed", message));
                        return new Result(conversation, success ? Status.COMPLETED : Status.FAILED, text.toString());
                    }
                    default -> events.accept(new Event(type, "", message));
                }
            }
            throw new java.util.concurrent.TimeoutException("Claude turn timed out");
        } catch (Exception failure) {
            if (cancellation.isCancelled()) return new Result(conversation, Status.CANCELLED, text.toString());
            if (stale[0] != null && failure instanceof java.io.IOException) {
                // The process left after the empty turn without answering: report that turn as before instead of an error.
                events.accept(new Event("finished", "completed", stale[0])); return new Result(conversation, Status.COMPLETED, text.toString());
            }
            // The same end without any result: the message of JsonProcess carries the stderr.
            if (request.conversationId() != null && text.isEmpty() && failure instanceof java.io.IOException && lost(String.valueOf(failure.getMessage()))) throw new ConversationLost();
            throw failure;
        } finally {
            if (configFile != null) Files.deleteIfExists(configFile);
        }
    }

    private static JsonNode content(String prompt, List<Path> images) throws Exception {
        var blocks = Json.MAPPER.createArrayNode();
        blocks.add(Json.object("type", "text", "text", prompt));
        for (var image : images) {
            String name = image.getFileName().toString().toLowerCase(Locale.ROOT);
            String media = name.endsWith(".png") ? "image/png" : name.endsWith(".jpg") || name.endsWith(".jpeg") ? "image/jpeg" : name.endsWith(".gif") ? "image/gif" : name.endsWith(".webp") ? "image/webp" : null;
            if (media == null || !Files.isRegularFile(image)) { blocks.add(Json.object("type", "text", "text", "Attached file: " + image.toAbsolutePath())); continue; }
            blocks.add(Json.object("type", "image", "source", Json.object("type", "base64", "media_type", media, "data", Base64.getEncoder().encodeToString(Files.readAllBytes(image)))));
        }
        return blocks;
    }
    /** Hook files live in the Tethium data directory; without one (tests, probes) the hook is skipped. */
    private static Path hookDirectory() {
        try { String data = System.getProperty("tethium.data"); if (data == null || data.isBlank()) { String local = System.getenv("LOCALAPPDATA"); if (local == null) return null; data = Path.of(local, "Tethium").toString(); } return Path.of(data, "hooks"); }
        catch (Exception e) { return null; }
    }
    private static Event item(String method, ObjectNode item) { return new Event(method, "", Json.object("method", method, "params", Json.object("item", item))); }
    /** Codex item vocabulary, so RunActivity and the activity log describe Claude tools the same way. */
    static ObjectNode toolItem(JsonNode block) {
        String name = block.path("name").asText(); var input = block.path("input");
        var item = Json.object("id", block.path("id").asText(), "name", name);
        switch (name) {
            case "Bash", "PowerShell" -> {
                // The model's own one-line description reads better in the status line than a long shell command.
                item.put("type", "commandExecution"); String description = input.path("description").asText("").strip();
                item.put("command", description.isEmpty() ? input.path("command").asText(name) : description); item.put("detail", input.path("command").asText(""));
            }
            case "Edit", "Write", "MultiEdit", "NotebookEdit" -> {
                item.put("type", "fileChange");
                item.set("changes", Json.MAPPER.createArrayNode().add(Json.object("path", input.path("file_path").asText(input.path("notebook_path").asText("")), "kind", name.equals("Write") ? "add" : "update")));
            }
            case "WebSearch", "WebFetch" -> { item.put("type", "webSearch"); item.put("query", input.path("query").asText(input.path("url").asText(""))); }
            default -> {
                if (name.startsWith("mcp__")) { item.put("type", "mcpToolCall"); var parts = name.split("__", 3); item.put("server", parts.length > 1 ? parts[1] : ""); item.put("tool", parts.length > 2 ? parts[2] : name); }
                else { item.put("type", "dynamicToolCall"); item.put("tool", name); }
                item.set("arguments", capped(input));
            }
        }
        return item;
    }
    /** Arguments are stored with the step, twice; a page of generated text in one of them is cut. */
    private static JsonNode capped(JsonNode input) {
        if (!input.isObject()) return Json.object();
        var result = (ObjectNode) input.deepCopy();
        for (var field : input.properties()) if (field.getValue().isTextual() && field.getValue().asText().length() > 4000) result.put(field.getKey(), field.getValue().asText().substring(0, 4000) + "…");
        return result;
    }
    private static long[] usage(JsonNode usage) {
        if (!usage.isObject()) return null;
        long input = usage.path("input_tokens").asLong(), creation = usage.path("cache_creation_input_tokens").asLong(), cached = usage.path("cache_read_input_tokens").asLong(), output = usage.path("output_tokens").asLong();
        return new long[]{input + creation + cached + output, input + creation + cached, cached, output};
    }
    private static JsonNode breakdown(long[] values) {
        return Json.object("totalTokens", values[0], "inputTokens", values[1], "cachedInputTokens", values[2], "outputTokens", values[3], "reasoningOutputTokens", 0);
    }
    /** Permission prompts and AskUserQuestion arrive as control requests; both map onto the Codex request shapes the GUI already renders. */
    private static JsonNode control(JsonNode message, Request request, Cancellation cancellation, Consumer<Event> events) throws Exception {
        String id = message.path("request_id").asText(); var control = message.path("request");
        if (!control.path("subtype").asText().equals("can_use_tool")) return response(Json.object("subtype", "error", "request_id", id, "error", "Unsupported control request: " + control.path("subtype").asText()));
        String tool = control.path("tool_name").asText(); var input = control.path("input");
        JsonNode decision;
        if (tool.equals("AskUserQuestion")) {
            var questions = Json.MAPPER.createArrayNode(); int index = 0;
            for (var question : input.path("questions")) {
                var options = Json.MAPPER.createArrayNode(); for (var option : question.path("options")) options.add(Json.object("label", option.path("label").asText(), "description", option.path("description").asText("")));
                questions.add(Json.object("id", "q" + index++, "header", question.path("header").asText(""), "question", question.path("question").asText(), "options", options, "multiSelect", question.path("multiSelect").asBoolean(false)));
            }
            var params = Json.object("questions", questions);
            events.accept(new Event("request", "item/tool/requestUserInput", Json.object("id", id, "method", "item/tool/requestUserInput", "params", params)));
            var answer = request.requests() == null ? null : request.requests().handle("item/tool/requestUserInput", params, cancellation);
            if (answer == null) decision = Json.object("behavior", "deny", "message", "No user is available to answer; continue with your best judgement and state your assumptions.");
            else {
                var answers = Json.object(); index = 0;
                for (var question : input.path("questions")) {
                    var given = answer.path("answers").path("q" + index++).path("answers"); var joined = new StringJoiner(", ");
                    for (var value : given) if (!value.asText().isBlank()) joined.add(value.asText());
                    if (joined.length() > 0) answers.put(question.path("question").asText(), joined.toString());
                }
                var updated = (ObjectNode) input.deepCopy(); updated.set("answers", answers);
                decision = Json.object("behavior", "allow", "updatedInput", updated);
            }
        } else {
            var params = Json.object("command", tool + " " + input.toString(), "tool", tool, "input", input);
            events.accept(new Event("request", "item/commandExecution/requestApproval", Json.object("id", id, "method", "item/commandExecution/requestApproval", "params", params)));
            var answer = request.requests() == null ? null : request.requests().handle("item/commandExecution/requestApproval", params, cancellation);
            boolean allowed = answer != null && answer.path("decision").asText().startsWith("accept");
            decision = allowed ? Json.object("behavior", "allow", "updatedInput", input) : Json.object("behavior", "deny", "message", "The user declined this action in Tethium.");
        }
        return response(Json.object("subtype", "success", "request_id", id, "response", decision));
    }
    private static JsonNode response(JsonNode body) { return Json.object("type", "control_response", "response", body); }
}
