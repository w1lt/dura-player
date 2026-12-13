package com.dura.player;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Loads the cover art embedded in each song file, so every single keeps its OWN art (never one per album). */
final class Art {
    interface Callback {
        void got(Bitmap b);
    }

    private static final LruCache<String, Bitmap> CACHE = new LruCache<>(6);
    private static final ExecutorService EX = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private Art() {
    }

    static void load(final String path, final int size, final Callback cb) {
        Bitmap hit = CACHE.get(path);
        if (hit != null) {
            cb.got(hit);
            return;
        }
        EX.execute(new Runnable() {
            @Override
            public void run() {
                final Bitmap b = decode(path, size);
                if (b != null) CACHE.put(path, b);
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        cb.got(b);
                    }
                });
            }
        });
    }

    // ---- small thumbnails for list rows (separate cache + thread so they never delay Now Playing art) ----
    private static final LruCache<String, Bitmap> THUMBS = new LruCache<>(400);
    private static final java.util.Set<String> NO_ART = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private static final ExecutorService EX_THUMB = Executors.newSingleThreadExecutor();

    static void loadThumb(final String path, final int size, final Callback cb) {
        Bitmap hit = THUMBS.get(path);
        if (hit != null) {
            cb.got(hit);
            return;
        }
        if (NO_ART.contains(path)) return;
        EX_THUMB.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap b = decode(path, size);
                if (b != null) {
                    Bitmap s = Bitmap.createScaledBitmap(b, size, size, true);
                    if (s != b) b.recycle();
                    b = s;
                    THUMBS.put(path, b);
                } else {
                    NO_ART.add(path);
                }
                final Bitmap res = b;
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        if (res != null) cb.got(res);
                    }
                });
            }
        });
    }

    private static Bitmap decode(String path, int size) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(path);
            byte[] d = r.getEmbeddedPicture();
            if (d == null) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(d, 0, d.length, o);
            int s = 1;
            while (o.outWidth / (s * 2) >= size && o.outHeight / (s * 2) >= size) s *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = s;
            return BitmapFactory.decodeByteArray(d, 0, d.length, o);
        } catch (Exception e) {
            return null;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }
}
