package dev.tethium.desktop;

import org.junit.jupiter.api.*;
import javax.imageio.*;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class GifImageTest {
    static byte[] gif(int delay, Color... colors) throws Exception {
        var out = new ByteArrayOutputStream(); var writer = ImageIO.getImageWritersByFormatName("gif").next();
        try (var stream = new MemoryCacheImageOutputStream(out)) {
            writer.setOutput(stream); writer.prepareWriteSequence(null);
            for (var color : colors) {
                var frame = new BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB); var g = frame.createGraphics(); g.setColor(color); g.fillRect(0, 0, 40, 30); g.dispose();
                var metadata = writer.getDefaultImageMetadata(new ImageTypeSpecifier(frame), null); String format = metadata.getNativeMetadataFormatName();
                var root = (IIOMetadataNode) metadata.getAsTree(format);
                var control = (IIOMetadataNode) root.getElementsByTagName("GraphicControlExtension").item(0); control.setAttribute("delayTime", Integer.toString(delay));
                metadata.setFromTree(format, root); writer.writeToSequence(new IIOImage(frame, null, metadata), null);
            }
            writer.endWriteSequence();
        }
        return out.toByteArray();
    }

    @Test void aGifOfSeveralFramesPlaysAndAStillOneStaysAnImage() throws Exception {
        var picture = ArtifactView.Picture.read(gif(0, Color.RED, Color.BLUE));
        assertEquals(40, picture.image().getWidth()); assertEquals(30, picture.image().getHeight());
        assertNotNull(picture.moving());
        // Painted the way the viewer does it: a frame, then another one after the notice about it.
        var seen = ConcurrentHashMap.<Integer>newKeySet(); var both = new CountDownLatch(1);
        var target = new BufferedImage(40, 30, BufferedImage.TYPE_INT_ARGB);
        java.awt.image.ImageObserver[] observer = new java.awt.image.ImageObserver[1];
        Runnable paint = () -> { synchronized (target) { var g = target.createGraphics(); g.drawImage(picture.moving(), 0, 0, observer[0]); g.dispose(); seen.add(target.getRGB(20, 15)); if (seen.contains(Color.RED.getRGB()) && seen.contains(Color.BLUE.getRGB())) both.countDown(); } };
        observer[0] = (image, flags, x, y, w, h) -> { ForkJoinPool.commonPool().execute(paint); return true; };
        paint.run();
        assertTrue(both.await(10, TimeUnit.SECONDS), "colours seen: " + seen);

        assertNull(ArtifactView.Picture.read(gif(10, Color.GREEN)).moving());
        assertNull(ArtifactView.Picture.read("not an image".getBytes()));
    }

    @Test void framesWithoutAPauseGetTheOneBrowsersUse() throws Exception {
        byte[] fast = gif(0, Color.RED, Color.BLUE, Color.GREEN), slow = gif(25, Color.RED, Color.BLUE), untouched = slow.clone();
        assertEquals(3, GifImage.frames(fast)); assertEquals(2, GifImage.frames(slow)); assertArrayEquals(untouched, slow);
        Path file = Files.createTempFile("gif-test", ".gif");
        try { Files.write(file, fast); try (var in = ImageIO.createImageInputStream(file.toFile())) {
            var reader = ImageIO.getImageReadersByFormatName("gif").next(); reader.setInput(in);
            for (int i = 0; i < 3; i++) { var root = (IIOMetadataNode) reader.getImageMetadata(i).getAsTree("javax_imageio_gif_image_1.0"); assertEquals("10", ((IIOMetadataNode) root.getElementsByTagName("GraphicControlExtension").item(0)).getAttribute("delayTime")); }
        } } finally { Files.deleteIfExists(file); }
        assertEquals(0, GifImage.frames(new byte[]{1, 2, 3}));
    }
}
