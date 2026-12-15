package dev.tethium.images;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.agent.JsonProcess;
import dev.tethium.json.Json;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/**
 * Images from Codex's own generator, paid by the Codex plan quota instead of the API. Only tethium-image runs this: a
 * throwaway Codex thread with the generator switched on for this one call, asked to draw and do nothing else.
 */
final class CodexImages {
    private CodexImages() {}

    static List<String> generate(List<String> codex, String prompt, List<Path> references, Path out, int n, String size, String background) throws Exception {
        if (codex.isEmpty()) throw new IllegalStateException("Codex недоступен");
        var command = new ArrayList<>(codex);
        command.addAll(List.of("app-server", "--listen", "stdio://", "-c", "features.image_generation=true"));
        Path work = Files.createTempDirectory("tethium-image-codex");
        var environment = new HashMap<String, String>(); environment.put("JAVA_TOOL_OPTIONS", null);
        var saved = new ArrayList<String>();
        try (var process = new JsonProcess(command, work, environment)) {
            process.call("initialize", Json.object("clientInfo", Json.object("name", "tethium-image", "title", "Tethium image", "version", "0.1.0")), Duration.ofSeconds(30));
            process.send(Json.object("method", "initialized"));
            var thread = process.call("thread/start", Json.object("cwd", work.toString(), "approvalPolicy", "never", "sandbox", "read-only",
                    "config", Json.object("model_reasoning_effort", "low")), Duration.ofSeconds(60));
            String threadId = thread.path("thread").path("id").asText();
            String instruction = "Use your image generation tool exactly once to create the image described below, then stop: no other tools, no files, no text."
                    + (size == null || size.equals("auto") ? "" : " Size: " + size + " pixels.")
                    + ("transparent".equals(background) ? " Transparent background." : "")
                    + (references.isEmpty() ? "" : " The attached images are references to follow.")
                    + "\n\nImage: " + prompt;
            for (int i = 0; i < n; i++) {
                var input = Json.MAPPER.createArrayNode().add(Json.object("type", "text", "text", instruction, "text_elements", List.of()));
                for (var image : references) input.add(Json.object("type", "localImage", "path", image.toAbsolutePath().toString()));
                process.call("turn/start", Json.object("threadId", threadId, "input", input, "effort", "low"), Duration.ofSeconds(30));
                Path target = n == 1 ? out : numbered(out, i + 1);
                saved.add(awaitImage(process, threadId, target).toString());
            }
        } finally {
            try (var walk = Files.walk(work)) { walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } }); } catch (Exception ignored) { }
        }
        return saved;
    }

    private static Path awaitImage(JsonProcess process, String threadId, Path target) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMinutes(6).toNanos(); Path written = null; String failure = null;
        while (System.nanoTime() < deadline) {
            JsonNode message = process.next(Duration.ofMillis(500));
            if (message == null) continue;
            if (message.has("id") && message.has("method")) { process.send(Json.object("id", message.get("id"), "error", Json.object("code", -32601, "message", "Not available"))); continue; }
            String method = message.path("method").asText(); var params = message.path("params");
            if (params.has("threadId") && !threadId.equals(params.path("threadId").asText())) continue;
            if (method.equals("item/completed") && params.path("item").path("type").asText().equals("imageGeneration")) {
                var item = params.path("item");
                if (!item.path("failure").isMissingNode() && !item.path("failure").isNull()) { failure = item.path("failure").toString(); continue; }
                Files.createDirectories(target.toAbsolutePath().getParent());
                if (item.hasNonNull("savedPath") && Files.isRegularFile(Path.of(item.path("savedPath").asText()))) Files.copy(Path.of(item.path("savedPath").asText()), target, StandardCopyOption.REPLACE_EXISTING);
                else if (item.hasNonNull("result")) Files.write(target, Base64.getDecoder().decode(item.path("result").asText()));
                else { failure = "Codex не вернул изображение"; continue; }
                written = target;
            } else if (method.equals("turn/completed")) {
                if (written != null) return written;
                var turn = params.path("turn");
                throw new IllegalStateException(failure != null ? failure : "Codex закончил без изображения (" + turn.path("status").asText() + " " + turn.path("error").path("message").asText("") + ")");
            }
        }
        throw new java.util.concurrent.TimeoutException("Codex не сгенерировал изображение за 6 минут");
    }
    private static Path numbered(Path p, int i) {
        String name = p.getFileName().toString(); int dot = name.lastIndexOf('.');
        return p.resolveSibling(dot > 0 ? name.substring(0, dot) + "-" + i + name.substring(dot) : name + "-" + i);
    }
}
