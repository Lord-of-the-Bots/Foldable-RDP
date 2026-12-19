package com.iiordanov.bVNC.protocol;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import com.iiordanov.bVNC.DesktopSessions;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Save the last frame after the transport has stopped writing to it. */
final class DesktopPreviewWriter {
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Runnable refresh = DesktopSessions.changes::notifyChanged;
    private static final ThreadPoolExecutor writer = new ThreadPoolExecutor(
            0, 1, 15, TimeUnit.SECONDS, new ArrayBlockingQueue<>(10),
            new ThreadPoolExecutor.DiscardOldestPolicy());

    private DesktopPreviewWriter() {}

    static void enqueue(String path, Bitmap frame) {
        if (frame == null || frame.isRecycled()) return;
        // A queued job keeps only the bitmap and filename, never an Activity or canvas.
        writer.execute(() -> save(new File(path), frame));
    }

    private static void save(File target, Bitmap frame) {
        Bitmap preview = null;
        File temporary = null;
        try {
            double scale = Math.min(1, Math.min(720.0 / frame.getWidth(), 1920.0 / frame.getHeight()));
            preview = Bitmap.createScaledBitmap(frame, Math.max(1, (int) (scale * frame.getWidth())),
                    Math.max(1, (int) (scale * frame.getHeight())), true);
            temporary = File.createTempFile("preview", ".tmp", target.getParentFile());
            try (FileOutputStream stream = new FileOutputStream(temporary)) {
                if (!preview.compress(Bitmap.CompressFormat.PNG, 100, stream)) return;
            }
            if (!temporary.renameTo(target)) return;
            temporary = null;
            main.removeCallbacks(refresh);
            main.postDelayed(refresh, 100);
        } catch (IOException | RuntimeException | OutOfMemoryError unavailable) {
            Log.w("DesktopPreviewWriter", "Could not update desktop preview");
        } finally {
            if (temporary != null) temporary.delete();
            if (preview != null && preview != frame) preview.recycle();
        }
    }
}
