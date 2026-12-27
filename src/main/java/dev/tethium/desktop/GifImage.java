package dev.tethium.desktop;

import java.awt.Image;
import java.awt.Toolkit;
import javax.swing.ImageIcon;

/** A moving GIF for painting with an image observer: AWT keeps the time and puts the frames together. */
final class GifImage {
    private GifImage() {}

    /** The animation, its first frame loaded, or null when the bytes are not a GIF of several frames. */
    static Image moving(byte[] bytes) {
        byte[] gif = bytes.clone();
        if (frames(gif) < 2) return null;
        var image = Toolkit.getDefaultToolkit().createImage(gif);
        return new ImageIcon(image).getIconWidth() > 0 ? image : null;
    }

    /**
     * Counts the frames; 0 when this is not a GIF. A pause shorter than 20 ms becomes 100 ms, as in browsers: files made without
     * a pause would otherwise flicker as fast as the processor allows.
     */
    static int frames(byte[] gif) {
        if (gif.length < 13 || gif[0] != 'G' || gif[1] != 'I' || gif[2] != 'F') return 0;
        int at = 13 + table(gif[10]), count = 0;
        while (at + 1 < gif.length) {
            int kind = gif[at] & 255;
            if (kind == 0x21) {
                if ((gif[at + 1] & 255) == 0xF9 && at + 5 < gif.length && (gif[at + 4] & 255) < 2 && gif[at + 5] == 0) gif[at + 4] = 10;
                at = afterBlocks(gif, at + 2);
            } else if (kind == 0x2C && at + 9 < gif.length) {
                count++; at = afterBlocks(gif, at + 10 + table(gif[at + 9]) + 1);
            } else break;
        }
        return count;
    }
    private static int table(byte flags) { return (flags & 0x80) == 0 ? 0 : 3 << ((flags & 7) + 1); }
    private static int afterBlocks(byte[] gif, int at) {
        while (at < gif.length && gif[at] != 0) at += 1 + (gif[at] & 255);
        return at + 1;
    }
}
