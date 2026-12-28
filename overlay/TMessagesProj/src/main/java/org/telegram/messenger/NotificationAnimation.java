package org.telegram.messenger;

import android.graphics.Bitmap;
import android.os.Build;
import android.os.SystemClock;

import org.telegram.ui.Components.AnimatedFileNative;
import org.telegram.ui.Components.RLottieNative;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Turns a GIF (which Telegram keeps as a video) or an animated sticker into an animated WebP: the system can play that
 * in a notification, unlike the original. Small, and only the first seconds, because it has to be ready quickly.
 */
final class NotificationAnimation {

    private static final int MAX_SIDE = 320;
    private static final int FRAME_MS = 66;
    /** Slightly less, because the times in a video are rounded. */
    private static final int MIN_FRAME_MS = 60;
    private static final int MAX_LENGTH_MS = 4000;
    /** On a slow phone the animation gets shorter instead of late. */
    private static final int MAX_WORK_MS = 2500;
    private static final int QUALITY = 70;
    private static final int MAX_VIDEO_SIDE = 1920;
    private static final int VECTOR_STICKER_FPS = 60;

    private final long giveUpAt = SystemClock.elapsedRealtime() + MAX_WORK_MS;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private AnimatedWebp animation;

    private NotificationAnimation() {
    }

    /** Converts the file, and returns whether that worked. Takes up to some seconds. */
    static boolean convert(File source, String mimeType, File target, int account) {
        try {
            NotificationAnimation work = new NotificationAnimation();
            if ("application/x-tgsticker".equals(mimeType)) {
                work.readVectorSticker(source);
            } else {
                work.readVideo(source, "video/webm".equals(mimeType), account);
            }
            return work.animation != null && work.save(target);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            FileLog.e(e);
            return false;
        }
    }

    private void readVectorSticker(File file) throws IOException {
        RLottieNative sticker = isGzip(file)
                ? RLottieNative.createFromRawJson(ImageLoader.decompressGzip(file))
                : RLottieNative.createFromFile(file.getAbsolutePath());
        if (sticker == null) {
            return;
        }
        Bitmap bitmap = Bitmap.createBitmap(MAX_SIDE, MAX_SIDE, Bitmap.Config.ARGB_8888);
        try {
            int fps = sticker.getFps() > 0 ? sticker.getFps() : VECTOR_STICKER_FPS;
            for (int time = 0; time < MAX_LENGTH_MS && hasTime(); time += FRAME_MS) {
                int frame = time * fps / 1000;
                if (frame >= Math.max(1, sticker.getFrameCount())) {
                    break;
                }
                if (sticker.getFrame(frame, bitmap, true) >= 0 && (animation != null || !isEmpty(bitmap))) {
                    add(compress(bitmap), MAX_SIDE, MAX_SIDE, FRAME_MS);
                }
            }
        } finally {
            sticker.recycle();
            bitmap.recycle();
        }
    }

    private void readVideo(File file, boolean transparent, int account) throws IOException {
        int[] info = new int[8]; // 0: width, 1: height, 3: the time of the frame in milliseconds
        AnimatedFileNative video = AnimatedFileNative.createDecoderFrom(file.getAbsolutePath(), info, account, 0, null, false);
        if (video == null) {
            return;
        }
        try {
            int width = info[0];
            int height = info[1];
            if (width > 0 && height > 0 && width <= MAX_VIDEO_SIDE && height <= MAX_VIDEO_SIDE) {
                float scale = Math.min(1f, (float) MAX_SIDE / Math.max(width, height));
                int smallWidth = Math.max(1, Math.round(width * scale));
                int smallHeight = Math.max(1, Math.round(height * scale));
                // The decoder can write a smaller picture, but not one with transparency.
                Bitmap bitmap = Bitmap.createBitmap(transparent ? width : smallWidth, transparent ? height : smallHeight, Bitmap.Config.ARGB_8888);
                try {
                    readFrames(video, info, bitmap, smallWidth, smallHeight);
                } finally {
                    bitmap.recycle();
                }
            }
        } finally {
            video.recycle();
        }
    }

    private void readFrames(AnimatedFileNative video, int[] info, Bitmap bitmap, int width, int height) throws IOException {
        // A frame is shown until the next one, so it can only be added when the time of that one is known.
        byte[] frame = null;
        int shownAt = 0;
        while (hasTime() && video.getVideoFrame(bitmap, false, 0, 0, false) != 0 && info[3] < MAX_LENGTH_MS) {
            int time = info[3];
            if (frame != null && time - shownAt < MIN_FRAME_MS) {
                continue;
            }
            Bitmap small = Bitmap.createScaledBitmap(bitmap, width, height, true);
            byte[] next = frame == null && isEmpty(small) ? null : compress(small);
            if (small != bitmap) {
                small.recycle();
            }
            if (frame != null) {
                add(frame, width, height, time - shownAt);
            }
            frame = next;
            shownAt = time;
        }
        if (frame != null) {
            add(frame, width, height, FRAME_MS);
        }
    }

    private boolean hasTime() {
        // At least one frame, however slow the phone is.
        return animation == null || SystemClock.elapsedRealtime() < giveUpAt;
    }

    private byte[] compress(Bitmap bitmap) throws IOException {
        buffer.reset();
        if (!bitmap.compress(webp(), QUALITY, buffer)) {
            throw new IOException("could not write a frame");
        }
        return buffer.toByteArray();
    }

    private void add(byte[] frame, int width, int height, int duration) throws IOException {
        if (animation == null) {
            animation = new AnimatedWebp(width, height);
        }
        animation.addFrame(frame, duration);
    }

    @SuppressWarnings("deprecation")
    private static Bitmap.CompressFormat webp() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
    }

    /** Some stickers start empty, and a phone that does not play animations shows the first frame. */
    private static boolean isEmpty(Bitmap bitmap) {
        int[] row = new int[bitmap.getWidth()];
        for (int y = 0; y < bitmap.getHeight(); y += 4) {
            bitmap.getPixels(row, 0, row.length, 0, y, row.length, 1);
            for (int pixel : row) {
                if (pixel >>> 24 > 32) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isGzip(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return in.read() == 0x1f && in.read() == 0x8b;
        }
    }

    /** Through a second file, so that the system never reads a half-written one. */
    private boolean save(File target) throws IOException {
        File part = new File(target.getPath() + ".part");
        try (FileOutputStream out = new FileOutputStream(part)) {
            animation.writeTo(out);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        }
        return part.renameTo(target);
    }
}
