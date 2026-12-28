package dev.tethium.host;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.management.HotSpotDiagnosticMXBean;
import dev.tethium.json.Json;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Notices a core whose threads wait for each other forever and lets a fresh core take over; workers keep running and are picked
 * up from their journals. Only a proven cycle of owned locks counts: a core that is merely slow is never restarted.
 *
 * Lock order in the core: HostService, then SessionStore, then locks whose holder calls neither. Tool calls run inside a store
 * transaction, so a class they reach that also calls the store must use the store's monitor instead of its own.
 */
final class CoreWatchdog implements AutoCloseable {
    private static final int KEPT_DUMPS = 10;
    private final Path dumps;
    private final List<Object> gates;
    private final long stallMillis;
    private final Runnable recover;
    private final Thread thread;
    private volatile boolean closed;

    CoreWatchdog(Path data, List<Object> gates, long stallMillis, Runnable recover) {
        this.dumps = data.resolve("diagnostics/core-locks"); this.gates = List.copyOf(gates); this.stallMillis = stallMillis; this.recover = recover;
        // Platform threads: a stuck core may have no carrier left for a virtual one.
        thread = Thread.ofPlatform().daemon().name("core-watchdog").start(this::watch);
    }
    private void watch() {
        try {
            while (!closed) {
                var probe = Thread.ofPlatform().daemon().name("core-watchdog-probe").start(() -> pass(0));
                boolean reported = false;
                while (!probe.join(java.time.Duration.ofMillis(stallMillis))) {
                    if (closed) return;
                    try {
                        Path file = dump(); var cycle = cycle(Json.MAPPER.readTree(file.toFile()));
                        if (cycle.isEmpty()) { if (reported) Files.deleteIfExists(file); else System.err.println("Core is slow: its main locks are held for over " + stallMillis + " ms, no deadlock; threads in " + file); reported = true; continue; }
                        // The same threads in the same cycle twice: monitors have no timeout, this cannot resolve itself.
                        TimeUnit.SECONDS.sleep(1); Path again = dump(); boolean same = cycle(Json.MAPPER.readTree(again.toFile())).equals(cycle); Files.deleteIfExists(again);
                        if (!same || closed) continue;
                        System.err.println("Core deadlock: threads " + cycle + " wait for each other, a new core takes over; threads in " + file);
                        recover.run();
                    } catch (IOException | RuntimeException e) { System.err.println("Core watchdog: " + e); }
                }
                TimeUnit.MILLISECONDS.sleep(Math.min(5_000, stallMillis));
            }
        } catch (InterruptedException ignored) { }
    }
    private void pass(int index) { if (index < gates.size()) synchronized (gates.get(index)) { pass(index + 1); } }
    private Path dump() throws IOException {
        Files.createDirectories(dumps);
        try (var files = Files.list(dumps)) { for (Path old : files.sorted(Comparator.reverseOrder()).skip(KEPT_DUMPS - 1).toList()) Files.deleteIfExists(old); }
        Path file = dumps.resolve(System.currentTimeMillis() + ".json").toAbsolutePath();
        // The usual thread dump leaves virtual threads out, and those do nearly all of the core's work.
        ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class).dumpThreads(file.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON);
        return file;
    }
    /** Ids of the threads that wait for each other in a circle, empty when there is none. */
    static Set<String> cycle(JsonNode dump) {
        var owners = new HashMap<String, String>(); var waits = new HashMap<String, String>();
        for (var container : dump.path("threadDump").path("threadContainers")) for (var thread : container.path("threads")) {
            String id = thread.path("tid").asText();
            for (var frame : thread.path("monitorsOwned")) for (var lock : frame.path("locks")) if (lock.isTextual()) owners.put(lock.asText(), id);
            if (thread.path("blockedOn").isTextual()) waits.put(id, thread.path("blockedOn").asText());
        }
        for (String start : waits.keySet()) {
            var seen = new LinkedHashSet<String>(); String at = start;
            while (at != null && seen.add(at)) at = waits.containsKey(at) ? owners.get(waits.get(at)) : null;
            if (at != null && at.equals(start) && seen.size() > 1) return new TreeSet<>(seen);
        }
        return Set.of();
    }
    @Override public void close() { closed = true; thread.interrupt(); }
}
