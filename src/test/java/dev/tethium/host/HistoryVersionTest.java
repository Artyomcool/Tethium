package dev.tethium.host;

import dev.tethium.agent.*;
import dev.tethium.json.Json;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;

/** The window reloads the history only when its version changes, so a list must never carry a version newer than its messages. */
@Timeout(90)
class HistoryVersionTest {
    @TempDir Path root;
    @Test void aListNeverClaimsMessagesItDoesNotHave() throws Exception {
        var adapter = new AgentAdapter() {
            public Provider provider() { return Provider.CODEX; }
            public Result run(Request request, Consumer<Event> events, Cancellation cancel) { return new Result("t", Status.COMPLETED, "done"); }
        };
        try (var host = new HostService(root.resolve("data"), adapter); var c = new HostClient(host.descriptor())) {
            String p = c.post("/projects", Json.object("path", Files.createDirectories(root.resolve("own")).toString())).path("id").asText();
            String s = c.post("/sessions", Json.object("projectId", p, "title", "Гонка")).path("id").asText();
            var finished = new AtomicBoolean(); var checked = new AtomicInteger(); var stale = new java.util.concurrent.ConcurrentLinkedQueue<String>(); var readers = new ArrayList<Thread>();
            for (int i = 0; i < 4; i++) { String path = i % 2 == 0 ? "/history/index?gallery=true&session=" + s : "/history/page?gallery=true&count=12&session=" + s + "&first=";
                readers.add(Thread.ofPlatform().start(() -> { try (var reader = new HostClient(host.descriptor())) {
                    while (!finished.get()) {
                        // The page is asked from the end, as the window does while following the conversation.
                        String target = path; if (path.endsWith("first=")) target += Math.max(0, reader.get("/history/index?gallery=true&session=" + s).path("entries").size() - 6);
                        var list = reader.get(target); long claimed = Long.parseLong(list.path("version").asText().split("-")[0]), last = 0;
                        for (var row : list.path("entries")) last = Math.max(last, row.path("sequence").asLong());
                        if (list.path("entries").size() < 12 && claimed > last) stale.add(target.substring(0, 14) + " claims " + claimed + ", has " + last);
                        checked.incrementAndGet();
                    }
                } catch (Exception e) { stale.add(e.toString()); } })); }
            for (int i = 0; i < 250; i++) c.post("/sessions/" + s + "/run", Json.object("prompt", "message " + i));
            Thread.sleep(2000); finished.set(true); for (var reader : readers) reader.join();
            assertTrue(checked.get() > 50, "checked " + checked);
            assertTrue(stale.isEmpty(), stale.size() + " of " + checked + ": " + stale.stream().limit(5).toList());
        }
    }
}
