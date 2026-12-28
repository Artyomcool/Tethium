package dev.tethium.host;

import java.util.concurrent.CountDownLatch;

/** A real core that is driven into the deadlock of December 28: a run holds the store and wants a second lock, a reader the reverse. */
public final class StuckCoreFixture {
    public static void main(String[] args) throws Exception {
        Thread.ofPlatform().daemon().start(() -> {
            try {
                while (HostMain.current == null) Thread.sleep(50);
                Thread.sleep(1_500);
                Object store = HostMain.current.gates().get(1), other = new Object(); var both = new CountDownLatch(2);
                Thread.ofVirtual().start(() -> hold(store, other, both)); Thread.ofVirtual().start(() -> hold(other, store, both));
            } catch (InterruptedException ignored) { }
        });
        HostMain.main(args);
    }
    static void hold(Object first, Object second, CountDownLatch both) {
        synchronized (first) { both.countDown(); try { both.await(); } catch (InterruptedException e) { return; } synchronized (second) { both.countDown(); } }
    }
}
