package com.dura.player;

import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class Library {
    private Library() {
    }

    static String clean(String s) {
        if (s == null || s.length() == 0 || "<unknown>".equals(s)) return "Unknown";
        return s;
    }

    /** Reads the phone's media database (fast). Songs whose file no longer exists are skipped. */
    static List<Song> load(Context c) {
        List<Song> out = new ArrayList<>();
        String[] proj = {MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.TRACK,
                MediaStore.Audio.Media.DURATION};
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj,
                    MediaStore.Audio.Media.IS_MUSIC + "!=0", null, null);
            if (cur != null) {
                while (cur.moveToNext()) {
                    String path = cur.getString(4);
                    if (path == null || !new File(path).exists()) continue;
                    Song s = new Song();
                    s.id = cur.getLong(0);
                    s.title = clean(cur.getString(1));
                    s.artist = clean(cur.getString(2));
                    s.album = clean(cur.getString(3));
                    s.path = path;
                    s.track = cur.getInt(5) % 1000;
                    s.duration = cur.getLong(6);
                    out.add(s);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cur != null) cur.close();
        }
        Collections.sort(out, new Comparator<Song>() {
            @Override
            public int compare(Song a, Song b) {
                return a.title.compareToIgnoreCase(b.title);
            }
        });
        return out;
    }

    /** Asks Android to (re)index every audio file in the Music folder of each storage volume, then calls done on the UI thread. */
    static void rescan(final Context c, final Runnable done) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<String> files = new ArrayList<>();
                File[] dirs = c.getExternalFilesDirs(null);
                if (dirs != null) {
                    for (File d : dirs) {
                        if (d == null) continue;
                        String p = d.getAbsolutePath();
                        int i = p.indexOf("/Android/");
                        if (i < 0) continue;
                        walk(new File(p.substring(0, i), "Music"), files, 0);
                    }
                }
                if (!files.isEmpty()) {
                    final CountDownLatch latch = new CountDownLatch(files.size());
                    MediaScannerConnection.scanFile(c, files.toArray(new String[0]), null,
                            new MediaScannerConnection.OnScanCompletedListener() {
                                @Override
                                public void onScanCompleted(String path, android.net.Uri uri) {
                                    latch.countDown();
                                }
                            });
                    try {
                        latch.await(90, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                new Handler(Looper.getMainLooper()).post(done);
            }
        }).start();
    }

    private static void walk(File dir, List<String> out, int depth) {
        File[] kids = dir.listFiles();
        if (kids == null || depth > 6) return;
        for (File f : kids) {
            if (f.isDirectory()) {
                walk(f, out, depth + 1);
            } else {
                String n = f.getName().toLowerCase();
                if (n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".flac") || n.endsWith(".ogg")
                        || n.endsWith(".opus") || n.endsWith(".wav") || n.endsWith(".aac")) {
                    out.add(f.getAbsolutePath());
                }
            }
        }
    }
}
