package dev.tethium.host;

import dev.tethium.agent.*;
import dev.tethium.json.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;

/** A parent's "now" neither stops nor holds its child sessions: their work and queues go on. */
class InterruptionHoldTest {
    @TempDir Path root;
    private static boolean running(HostClient c, String s) throws Exception { return c.get("/state?session=" + s).path("sessions").get(0).path("running").asBoolean(); }
    @Test void aParentsNowLeavesChildrenRunning() throws Exception {
        var adapter = new AgentAdapter() {
            public Provider provider() { return Provider.CODEX; }
            public Result run(Request r, Consumer<Event> events, Cancellation cancel) throws Exception {
                events.accept(new Event("text", "работаю", Json.object())); while (!cancel.isCancelled()) Thread.sleep(20); return new Result("c", Status.CANCELLED, "стоп");
            }
        };
        try (var host = new HostService(root, adapter); var client = new HostClient(host.descriptor())) {
            String p = client.post("/projects", Json.object("path", root.toString())).path("id").asText();
            String parent = client.post("/sessions", Json.object("projectId", p, "title", "Логика")).path("id").asText();
            String child = client.post("/sessions", Json.object("projectId", p, "title", "Интерпретатор", "parentId", parent)).path("id").asText();
            client.post("/sessions/" + child + "/run", Json.object("prompt", "линия", "requestId", "r0"));
            for (int i = 0; i < 100 && !running(client, child); i++) Thread.sleep(50);
            client.post("/sessions/" + parent + "/interrupt", Json.object("prompt", "срочно", "requestId", "i1"));
            for (int i = 0; i < 100 && !running(client, parent); i++) Thread.sleep(50);
            assertTrue(running(client, parent), "an idle parent starts the urgent message at once");
            Thread.sleep(300);
            assertTrue(running(client, child), "the child keeps working");
            client.post("/sessions/" + child + "/stop", Json.object()); client.post("/sessions/" + parent + "/stop", Json.object());
        }
    }
}
