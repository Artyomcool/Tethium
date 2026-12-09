package dev.tethium.desktop;

import java.awt.Desktop;
import java.net.URI;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Opens a file, folder or link in the system's own program without touching the Swing thread: on Linux
 * Desktop.open/browse can block for a long time (or for good) and froze the whole window; there xdg-open is used.
 */
final class OpenOutside {
    private OpenOutside() {}
    private static final boolean LINUX = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");

    static void open(Path path, Consumer<Exception> failed) { run(path.toAbsolutePath().toString(), () -> Desktop.getDesktop().open(path.toFile()), failed); }
    static void browse(URI uri, Consumer<Exception> failed) { run(uri.toString(), () -> Desktop.getDesktop().browse(uri), failed); }

    private interface Action { void run() throws Exception; }
    private static void run(String target, Action desktop, Consumer<Exception> failed) {
        Thread.ofVirtual().name("open-outside").start(() -> {
            try {
                if (LINUX) { new ProcessBuilder("xdg-open", target).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start(); return; }
                desktop.run();
            } catch (Exception e) {
                if (failed != null) javax.swing.SwingUtilities.invokeLater(() -> failed.accept(e));
            }
        });
    }
}
