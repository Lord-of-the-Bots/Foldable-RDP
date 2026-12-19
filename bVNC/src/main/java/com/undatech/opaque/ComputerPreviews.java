package com.undatech.opaque;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class ComputerPreviews {
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 2, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(96), new ThreadPoolExecutor.DiscardOldestPolicy());
    private static final LruCache<String, Bitmap> images = new LruCache<>(6 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getAllocationByteCount(); }
    };

    static void bind(ImageView view, String path, int target, int placeholder) {
        Object token = new Object();
        view.setTag(token);
        view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        view.setImageResource(placeholder);
        WeakReference<ImageView> ref = new WeakReference<>(view);
        workers.execute(() -> {
            File file = new File(path);
            long changed = file.lastModified();
            if (changed == 0 || !file.isFile()) return;
            String key = path + ":" + changed + ":" + target;
            Bitmap image = images.get(key);
            if (image == null) {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(path, options);
                options.inSampleSize = 1;
                while (Math.max(options.outWidth, options.outHeight) / (options.inSampleSize * 2) >= target)
                    options.inSampleSize *= 2;
                options.inJustDecodeBounds = false;
                image = BitmapFactory.decodeFile(path, options);
                if (image == null) return;
                images.put(key, image);
            }
            Bitmap result = image;
            ui.post(() -> {
                ImageView current = ref.get();
                if (current == null || current.getTag() != token) return;
                current.setScaleType(ImageView.ScaleType.FIT_CENTER);
                current.setImageBitmap(result);
            });
        });
    }
}
