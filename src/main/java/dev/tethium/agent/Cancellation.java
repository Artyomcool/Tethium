package dev.tethium.agent;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class Cancellation {
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicReference<Runnable> action = new AtomicReference<>();
    /** A user message for the work in progress: the executor takes it into its current turn instead of stopping. */
    public record Steer(String text, java.util.List<java.nio.file.Path> images) { public Steer { images = java.util.List.copyOf(images); } }
    private final AtomicReference<java.util.function.Predicate<Steer>> steering = new AtomicReference<>();
    /** The running executor's way to take a message mid-turn; the latest registration wins. */
    public void onSteer(java.util.function.Predicate<Steer> handler) { steering.set(handler); }
    /** True once the executor has accepted the message into its running turn; false when nothing can take it now. */
    public boolean steer(Steer message) { var handler = steering.get(); return handler != null && !isCancelled() && handler.test(message); }
    public boolean isCancelled() { return cancelled.get(); }
    public void cancel() {
        cancelled.set(true);
        runAction();
    }
    public void onCancel(Runnable callback) {
        action.set(callback);
        if (cancelled.get()) runAction();
    }
    private void runAction() {
        var callback = action.getAndSet(null);
        if (callback != null) callback.run();
    }
}

