package dev.tethium.host;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.agent.*;
import dev.tethium.json.Json;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.net.http.*;
import java.nio.file.Path;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;

/** A coordinator winds lanes down with session_pause: the lane's run finishes, nothing new starts, and only that pause can be lifted. */
@Timeout(30)
class SessionPauseToolTest {
    @TempDir Path root;
    record Started(AgentAdapter.Request request, Semaphore finish) {}
    private static JsonNode call(AgentAdapter.Request request, String name, JsonNode args) throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var body = Json.object("jsonrpc", "2.0", "id", 1, "method", "tools/call", "params", Json.object("name", name, "arguments", args));
            var response = http.send(HttpRequest.newBuilder(request.toolsUrl()).header("Authorization", "Bearer " + request.toolsToken()).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), HttpResponse.BodyHandlers.ofString());
            return Json.parse(response.body()).path("result");
        }
    }
    private static JsonNode session(HostClient c, String id) throws Exception { for (var s : c.get("/state").path("sessions")) if (s.path("id").asText().equals(id)) return s; throw new AssertionError(id); }

    @Test void aDeactivatedSessionIsBroughtBackAndTakesWork() throws Exception {
        var started = new LinkedBlockingQueue<Started>();
        var adapter = new AgentAdapter() {
            public Provider provider() { return Provider.CODEX; }
            public Result run(Request request, Consumer<Event> events, Cancellation cancel) throws Exception {
                var finish = new Semaphore(0); started.add(new Started(request, finish));
                while (!cancel.isCancelled() && !finish.tryAcquire(10, TimeUnit.MILLISECONDS)) { }
                return new Result("t", cancel.isCancelled() ? Status.CANCELLED : Status.COMPLETED, "ok");
            }
        };
        Path other = java.nio.file.Files.createDirectory(root.resolve("other")), own = java.nio.file.Files.createDirectory(root.resolve("own"));
        try (var host = new HostService(root, adapter); var c = new HostClient(host.descriptor())) {
            String p = c.post("/projects", Json.object("path", own.toString())).path("id").asText(), q = c.post("/projects", Json.object("path", other.toString())).path("id").asText();
            String coordinator = c.post("/sessions", Json.object("projectId", p, "title", "Координатор")).path("id").asText();
            String lane = c.post("/sessions", Json.object("projectId", p, "title", "Линия")).path("id").asText();
            String foreign = c.post("/sessions", Json.object("projectId", q, "title", "Чужая")).path("id").asText();
            c.post("/sessions/" + lane + "/active", Json.object("active", false)); c.post("/sessions/" + foreign + "/active", Json.object("active", false));
            c.post("/sessions/" + coordinator + "/run", Json.object("prompt", "coord")); var run = started.poll(5, TimeUnit.SECONDS).request();

            var refused = call(run, "session_delegate", Json.object("session_id", lane, "prompt", "work"));
            assertTrue(refused.path("isError").asBoolean() && refused.toString().contains("session_activate"), refused.toString());
            var activated = call(run, "session_activate", Json.object("session_id", lane));
            assertFalse(activated.path("isError").asBoolean(), activated.toString());
            assertTrue(session(c, lane).path("active").asBoolean());
            assertFalse(call(run, "session_delegate", Json.object("session_id", lane, "prompt", "work")).path("isError").asBoolean());
            assertTrue(started.poll(5, TimeUnit.SECONDS).request().prompt().endsWith("work"));

            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(100, 100, java.awt.image.BufferedImage.TYPE_INT_ARGB), "png", own.resolve("lane.png").toFile());
            var icon = call(run, "session_icon", Json.object("session_id", lane, "image", "lane.png"));
            assertFalse(icon.path("isError").asBoolean(), icon.toString());
            for (var project : c.get("/state").path("projects")) if (project.path("id").asText().equals(p)) {
                assertTrue(project.path("sessionIcons").path(lane).asText().startsWith("Линия.png:")); assertFalse(project.path("sessionIcons").has(coordinator));
            }
            assertEquals(64, javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(c.bytes("/session-icon.png?session=" + lane + "&size=64"))).getWidth());
            assertTrue(call(run, "session_icon", Json.object("session_id", foreign, "image", "lane.png")).path("isError").asBoolean());

            assertTrue(call(run, "session_activate", Json.object("session_id", foreign)).path("isError").asBoolean());
            assertFalse(session(c, foreign).path("active").asBoolean(), "another project's session stays as it was");
            c.post("/sessions/" + lane + "/stop", Json.object()); c.post("/sessions/" + coordinator + "/stop", Json.object());
        }
    }

    @Test void pauseLetsTheRunFinishAndHoldsTheQueueUntilTheSameCoordinatorResumes() throws Exception {
        var started = new LinkedBlockingQueue<Started>();
        var adapter = new AgentAdapter() {
            public Provider provider() { return Provider.CODEX; }
            public Result run(Request request, Consumer<Event> events, Cancellation cancel) throws Exception {
                var finish = new Semaphore(0); started.add(new Started(request, finish));
                while (!cancel.isCancelled() && !finish.tryAcquire(10, TimeUnit.MILLISECONDS)) { }
                return new Result("t", cancel.isCancelled() ? Status.CANCELLED : Status.COMPLETED, "ok");
            }
        };
        try (var host = new HostService(root, adapter); var c = new HostClient(host.descriptor())) {
            String p = c.post("/projects", Json.object("path", root.toString())).path("id").asText();
            String coordinator = c.post("/sessions", Json.object("projectId", p, "title", "Координатор")).path("id").asText();
            String lane = c.post("/sessions", Json.object("projectId", p, "title", "Линия", "parentId", coordinator)).path("id").asText();
            c.post("/sessions/" + lane + "/run", Json.object("prompt", "lane-1")); var laneRun = started.poll(5, TimeUnit.SECONDS);
            c.post("/sessions/" + coordinator + "/run", Json.object("prompt", "coord")); var coordRun = started.poll(5, TimeUnit.SECONDS);
            assertTrue(laneRun.request().prompt().endsWith("lane-1") && coordRun.request().prompt().endsWith("coord"));
            c.post("/sessions/" + lane + "/run", Json.object("prompt", "lane-2", "separate", true));

            var paused = call(coordRun.request(), "session_pause", Json.object("session_id", lane));
            assertFalse(paused.path("isError").asBoolean(), paused.toString());
            assertTrue(session(c, lane).path("running").asBoolean(), "the current run is not cut off");
            laneRun.finish().release();
            assertNull(started.poll(400, TimeUnit.MILLISECONDS), "nothing new starts on a paused lane");
            assertTrue(session(c, lane).path("queuePaused").asBoolean());

            assertFalse(call(coordRun.request(), "session_resume", Json.object("session_id", lane)).path("isError").asBoolean());
            assertTrue(started.poll(5, TimeUnit.SECONDS).request().prompt().endsWith("lane-2"), "the lane's queue goes on after resume");

            // A pause the user sets is theirs: the coordinator cannot lift it.
            c.post("/sessions/" + lane + "/queue-pause", Json.object());
            var refused = call(coordRun.request(), "session_resume", Json.object("session_id", lane));
            assertTrue(refused.path("isError").asBoolean(), refused.toString());
            assertTrue(session(c, lane).path("queuePaused").asBoolean());
            c.post("/sessions/" + lane + "/stop", Json.object()); c.post("/sessions/" + coordinator + "/stop", Json.object());
        }
    }
}
