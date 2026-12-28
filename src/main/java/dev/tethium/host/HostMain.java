package dev.tethium.host;

import dev.tethium.json.Json;
import dev.tethium.agent.*;
import java.lang.management.ManagementFactory;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class HostMain {
    /** Set while the core runs; the deadlock test needs its real locks. */
    static volatile HostService current;
    public static void main(String[] args) throws Exception {
        Path data = AppPaths.data(); Files.createDirectories(data);
        // A stuck core started this one and is about to stop: its lock is free only after that.
        var stuck = ProcessHandle.of(Long.getLong("tethium.takeover", -1L));
        if (stuck.isPresent()) try { stuck.get().onExit().get(60, TimeUnit.SECONDS); } catch (java.util.concurrent.TimeoutException e) { System.err.println("The stuck core did not stop"); }
        try (var channel = FileChannel.open(data.resolve("host.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE); var lock = channel.tryLock()) {
            if (lock == null) return;
            var account=new CodexAccountClient(data);
            var quota = new CodexQuotaService(Boolean.getBoolean("tethium.probe") ? null : account::readRateLimits,Boolean.getBoolean("tethium.probe")?null:account::consumeReset,Boolean.getBoolean("tethium.probe")?null:new ClaudeAccountClient()::readUsage);
            try (var host = new HostService(data, java.util.List.of(new CodexAdapter(), new ClaudeAdapter()), quota, Boolean.getBoolean("tethium.standby"), null)) {
                var done = new CountDownLatch(1); host.onShutdown(done::countDown);
                Path temporary = data.resolve("host.json.tmp");
                Json.MAPPER.writeValue(temporary.toFile(), host.descriptor());
                Files.move(temporary, data.resolve("host.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                Runtime.getRuntime().addShutdownHook(new Thread(done::countDown));
                current = host;
                try (var watchdog = new CoreWatchdog(data, host.gates(), Long.getLong("tethium.watchdog.stall", 20_000L), () -> replace(data))) { done.await(); }
            } finally { Files.deleteIfExists(data.resolve("host.json")); }
        }
    }
    /** Starts the same build again and stops at once: an ordinary shutdown would wait for the very locks that are stuck. SQLite drops the open transaction. */
    private static void replace(Path data) {
        var command = new ArrayList<>(List.of(AppPaths.javaExecutable(true)));
        // Never standby: whatever update had put this core on hold will not come back to release its successor.
        for (String option : ManagementFactory.getRuntimeMXBean().getInputArguments())
            if (!option.startsWith("-Dtethium.standby=") && !option.startsWith("-Dtethium.takeover=")) command.add(option);
        command.addAll(List.of("-Dtethium.takeover=" + ProcessHandle.current().pid(), "-cp", HostClient.absoluteClasspath(), HostMain.class.getName()));
        try { new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(data.resolve("host.log").toFile())).start(); }
        catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        Runtime.getRuntime().halt(3);
    }
}
