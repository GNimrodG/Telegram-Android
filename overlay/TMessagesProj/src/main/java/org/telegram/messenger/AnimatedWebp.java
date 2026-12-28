package org.telegram.messenger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Puts WebP pictures of the same size together into one animated WebP file. Android can show such files, also in
 * notifications, but only write single pictures.
 * The format: <a href="https://developers.google.com/speed/webp/docs/riff_container">WebP container specification</a>.
 */
final class AnimatedWebp {

    private static final int RIFF_HEADER = 12;
    private static final int CHUNK_HEADER = 8;
    private static final int FLAG_ANIMATION = 0x02;
    private static final int FLAG_ALPHA = 0x10;
    /** The frame replaces the one before it, instead of being drawn over it. */
    private static final int FRAME_REPLACES = 0x02;

    private final int width;
    private final int height;
    private final ByteArrayOutputStream frames = new ByteArrayOutputStream();
    private int frameCount;

    AnimatedWebp(int width, int height) {
        if (width < 1 || height < 1 || width > 1 << 14 || height > 1 << 14) {
            throw new IllegalArgumentException(width + "x" + height);
        }
        this.width = width;
        this.height = height;
    }

    int getFrameCount() {
        return frameCount;
    }

    /** Adds a complete WebP file, as Bitmap.compress writes it, as the next frame. */
    void addFrame(byte[] webp, int durationMs) throws IOException {
        byte[] picture = pictureChunks(webp);
        writeChunkHeader(frames, "ANMF", 16 + picture.length);
        write24(frames, 0);
        write24(frames, 0);
        write24(frames, width - 1);
        write24(frames, height - 1);
        write24(frames, Math.max(1, Math.min(durationMs, 0xffffff)));
        frames.write(FRAME_REPLACES);
        frames.write(picture);
        frameCount++;
    }

    /** Writes the file. The animation repeats forever. */
    void writeTo(OutputStream out) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        writeChunkHeader(head, "VP8X", 10);
        write32(head, FLAG_ANIMATION | FLAG_ALPHA);
        write24(head, width - 1);
        write24(head, height - 1);
        writeChunkHeader(head, "ANIM", 6);
        write32(head, 0); // transparent background
        head.write(0); // no limit to the repetitions
        head.write(0);

        writeChunkHeader(out, "RIFF", 4 + head.size() + frames.size());
        out.write("WEBP".getBytes(StandardCharsets.US_ASCII));
        head.writeTo(out);
        frames.writeTo(out);
    }

    /** The chunks with the picture itself: its colors, and its transparency when that is separate. */
    private static byte[] pictureChunks(byte[] webp) throws IOException {
        if (webp.length < RIFF_HEADER || !"RIFF".equals(name(webp, 0)) || !"WEBP".equals(name(webp, 8))) {
            throw new IOException("not a WebP file");
        }
        ByteArrayOutputStream picture = new ByteArrayOutputStream(webp.length);
        boolean hasColors = false;
        int at = RIFF_HEADER;
        while (at + CHUNK_HEADER <= webp.length) {
            String name = name(webp, at);
            long size = read32(webp, at + 4);
            long padded = size + (size & 1);
            if (at + CHUNK_HEADER + size > webp.length) {
                throw new IOException("the WebP file is cut off");
            }
            boolean colors = "VP8 ".equals(name) || "VP8L".equals(name);
            if (colors || "ALPH".equals(name)) {
                picture.write(webp, at, (int) (CHUNK_HEADER + size));
                if (padded != size) {
                    picture.write(0);
                }
                hasColors |= colors;
            }
            at = (int) Math.min(webp.length, at + CHUNK_HEADER + padded);
        }
        if (!hasColors) {
            throw new IOException("no picture in the WebP file");
        }
        return picture.toByteArray();
    }

    private static String name(byte[] data, int at) {
        return new String(data, at, 4, StandardCharsets.US_ASCII);
    }

    private static long read32(byte[] data, int at) {
        return (data[at] & 0xffL) | (data[at + 1] & 0xffL) << 8 | (data[at + 2] & 0xffL) << 16 | (data[at + 3] & 0xffL) << 24;
    }

    private static void writeChunkHeader(OutputStream out, String name, int size) throws IOException {
        out.write(name.getBytes(StandardCharsets.US_ASCII));
        write32(out, size);
    }

    private static void write32(OutputStream out, int value) throws IOException {
        write24(out, value);
        out.write(value >>> 24);
    }

    private static void write24(OutputStream out, int value) throws IOException {
        out.write(value);
        out.write(value >>> 8);
        out.write(value >>> 16);
    }
}
