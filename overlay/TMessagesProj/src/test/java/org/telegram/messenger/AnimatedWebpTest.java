package org.telegram.messenger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class AnimatedWebpTest {
    @Test public void keepsOnlyThePictureOfEachFrame() throws IOException {
        AnimatedWebp animation = new AnimatedWebp(320, 200);
        animation.addFrame(webp(chunk("VP8X", 10), chunk("ALPH", 3), chunk("VP8 ", 6), chunk("EXIF", 4)), 66);
        byte[] file = write(animation);

        assertEquals(file.length - 8, file[4] & 0xff | (file[5] & 0xff) << 8);
        assertEquals("VP8X", text(file, 12));
        assertEquals("ANIM", text(file, 30));
        assertEquals("ANMF", text(file, 44));
        // width - 1, height - 1 and the duration
        assertArrayEquals(new byte[]{63, 1, 0, (byte) 199, 0, 0, 66, 0, 0}, Arrays.copyOfRange(file, 58, 67));
        assertEquals("ALPH", text(file, 68));
        assertEquals("VP8 ", text(file, 80)); // after the byte that makes the odd ALPH even
        assertEquals(94, file.length);
    }

    @Test public void refusesWhatIsNoPicture() {
        AnimatedWebp animation = new AnimatedWebp(10, 10);
        byte[] cutOff = Arrays.copyOf(webp(chunk("VP8 ", 100)), 60);
        byte[] noPicture = webp(chunk("EXIF", 4));
        assertThrows(IOException.class, () -> animation.addFrame(new byte[20], 66));
        assertThrows(IOException.class, () -> animation.addFrame(cutOff, 66));
        assertThrows(IOException.class, () -> animation.addFrame(noPicture, 66));
        assertEquals(0, animation.getFrameCount());
    }

    private static byte[] write(AnimatedWebp animation) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        animation.writeTo(out);
        return out.toByteArray();
    }

    private static byte[] webp(byte[]... chunks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'});
        for (byte[] chunk : chunks) {
            out.writeBytes(chunk);
        }
        return out.toByteArray();
    }

    private static byte[] chunk(String name, int size) {
        byte[] chunk = new byte[8 + size + (size & 1)];
        System.arraycopy(name.getBytes(StandardCharsets.US_ASCII), 0, chunk, 0, 4);
        chunk[4] = (byte) size;
        return chunk;
    }

    private static String text(byte[] data, int at) {
        return new String(data, at, 4, StandardCharsets.US_ASCII);
    }
}
