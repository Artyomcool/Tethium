package dev.tethium.host;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.core.SessionStore;
import dev.tethium.images.ImageBilling;
import dev.tethium.json.Json;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(90)
class CoreDeadlockTest {
    @TempDir Path dir;

    /** A tool call holds the store while a reader is on its way in; the call must still get through. */
    private static void toolCallPasses(SessionStore store, Callable<?> reader, Callable<?> tool) throws Exception {
        var held = new CountDownLatch(1); var reading = new CompletableFuture<Thread>();
        var call = CompletableFuture.runAsync(() -> {
            try { store.transaction(() -> {
                held.countDown(); var thread = reading.get();
                while (thread.getState() != Thread.State.BLOCKED) Thread.sleep(5);
                return tool.call();
            }); } catch (Exception e) { throw new CompletionException(e); }
        }, task -> Thread.ofPlatform().daemon().start(task));
        held.await();
        var read = new CompletableFuture<Object>();
        reading.complete(Thread.ofPlatform().daemon().start(() -> { try { read.complete(reader.call()); } catch (Exception e) { read.completeExceptionally(e); } }));
        call.get(10, TimeUnit.SECONDS); read.get(10, TimeUnit.SECONDS);
    }
    @Test void anImageIsRecordedWhileTheWindowReadsTheQuota() throws Exception {
        // Not try-with-resources: after a deadlock close() would wait for the same lock and hang the test instead of failing it.
        var store = new SessionStore(dir.resolve("t.db"));
        var images = new ImageBilling(dir, store); images.configure(Json.object("apiKey", "sk-test", "monthlyLimit", 5));
        String id = images.reserve("s", Json.object("size", "1024x1024")).path("reservation").asText();
        toolCallPasses(store, images::state, () -> images.record("p", "s", Json.object("reservation", id, "count", 1)));
        assertEquals(1, images.state().path("images").asInt());
        store.close();
    }
    @Test void anAgentPutsWorkOffWhileTheListIsChecked() throws Exception {
        var store = new SessionStore(dir.resolve("t.db"));
        Path root = Files.createDirectories(dir.resolve("repo")); String project = store.project(root), session = store.create(project, null, "Логика", root).id();
        var backlog = new Backlog(store, () -> Json.object("buckets", List.of()), Json::object, s -> false, () -> { });
        toolCallPasses(store, backlog::tick, () -> backlog.addFromAgent(session, project, Json.object("title", "Позже", "prompt", "Сделай")));
        assertEquals(1, backlog.state(null).path("tasks").size());
        store.close();
    }
    @Test void onlyACircleOfOwnedLocksIsADeadlock() throws Exception {
        String waiting = "{\"tid\":1,\"blockedOn\":\"A@1\",\"monitorsOwned\":[{\"depth\":1,\"locks\":[\"B@2\"]}]}";
        assertEquals(Set.of(), CoreWatchdog.cycle(dump(waiting, "{\"tid\":2,\"monitorsOwned\":[{\"depth\":1,\"locks\":[\"A@1\"]}]}")), "the owner is still working");
        assertEquals(Set.of("1", "2"), CoreWatchdog.cycle(dump(waiting, "{\"tid\":2,\"blockedOn\":\"B@2\",\"monitorsOwned\":[{\"depth\":1,\"locks\":[null,\"A@1\"]}]}", "{\"tid\":3,\"blockedOn\":\"A@1\"}")));
    }
    private static JsonNode dump(String... threads) throws Exception { return Json.parse("{\"threadDump\":{\"threadContainers\":[{\"threads\":[" + String.join(",", threads) + "]}]}}"); }

    @Test void aDeadlockedCoreIsReplacedByAFreshOne() throws Exception {
        Path data = Files.createDirectories(dir.resolve("data")), log = data.resolve("host.log"); long successor = -1;
        var stuck = new ProcessBuilder(AppPaths.javaExecutable(true), "--enable-native-access=ALL-UNNAMED", "-Dtethium.data=" + data, "-Dtethium.probe=true", "-Dtethium.standby=true", "-Dtethium.watchdog.stall=2000",
                "-cp", System.getProperty("tethium.test.classpath", System.getProperty("java.class.path")), StuckCoreFixture.class.getName()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(stuck.waitFor(40, TimeUnit.SECONDS), "the stuck core stops itself: " + Files.readString(log)); assertEquals(3, stuck.exitValue(), Files.readString(log));
            JsonNode state = null; long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (state == null && System.nanoTime() < until) {
                try { var host = Json.MAPPER.readTree(data.resolve("host.json").toFile()); if (host.path("pid").asLong() != stuck.pid()) { successor = host.path("pid").asLong(); try (var client = new HostClient(host)) { state = client.get("/state"); assertFalse(client.get("/health").path("draining").asBoolean(), "nobody is left to release a standby"); } } }
                catch (java.io.IOException notYet) { }
                Thread.sleep(100);
            }
            assertNotNull(state, "the successor answers: " + Files.readString(log));
            assertTrue(Files.readString(log).contains("Core deadlock"), Files.readString(log));
        } finally {
            stuck.destroyForcibly();
            if (successor > 0) { var process = ProcessHandle.of(successor); process.ifPresent(ProcessHandle::destroyForcibly); if (process.isPresent()) process.get().onExit().get(10, TimeUnit.SECONDS); }
        }
    }
}
