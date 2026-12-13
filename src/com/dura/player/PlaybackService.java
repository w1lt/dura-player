package com.dura.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Plays the queue in the background (works with the flip closed / screen off). */
public class PlaybackService extends Service {
    interface Listener {
        void onChanged();
    }

    class LocalBinder extends Binder {
        PlaybackService get() {
            return PlaybackService.this;
        }
    }

    static final int REPEAT_OFF = 0, REPEAT_ALL = 1, REPEAT_ONE = 2;
    private static final String CHANNEL = "playback";
    private static final int NOTIF_ID = 1;

    private final IBinder binder = new LocalBinder();
    private final Handler h = new Handler(Looper.getMainLooper());
    private android.content.SharedPreferences prefs;
    private boolean userStarted;   // false while we only restored the last session (no notification until you press play)
    private final Runnable saver = new Runnable() {
        @Override
        public void run() {
            if (isPlaying()) {
                saveState();
                h.postDelayed(this, 5000);
            }
        }
    };
    private final Random rnd = new Random();
    private List<Song> queue = new ArrayList<>();
    private int[] order = new int[0];
    private int pos = -1;
    private boolean shuffle;
    private int repeat = REPEAT_OFF;
    private MediaPlayer mp;
    private AudioManager am;
    private MediaSession session;
    private Listener listener;
    private boolean focusPaused;
    private int errorStreak;

    private final AudioManager.OnAudioFocusChangeListener focusListener = new AudioManager.OnAudioFocusChangeListener() {
        @Override
        public void onAudioFocusChange(int change) {
            if (mp == null) return;
            try {
                switch (change) {
                    case AudioManager.AUDIOFOCUS_LOSS:
                        if (mp.isPlaying()) mp.pause();
                        focusPaused = false;
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                        if (mp.isPlaying()) {
                            mp.pause();
                            focusPaused = true;
                        }
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                        mp.setVolume(0.3f, 0.3f);
                        break;
                    case AudioManager.AUDIOFOCUS_GAIN:
                        mp.setVolume(1f, 1f);
                        if (focusPaused) {
                            mp.start();
                            focusPaused = false;
                        }
                        break;
                    default:
                        break;
                }
            } catch (IllegalStateException ignored) {
            }
            update();
        }
    };

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (isPlaying()) togglePlay();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("player", MODE_PRIVATE);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW));
        registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));

        session = new MediaSession(this, "DuraPlayer");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                if (!isPlaying()) togglePlay();
            }

            @Override
            public void onPause() {
                if (isPlaying()) togglePlay();
            }

            @Override
            public void onSkipToNext() {
                next();
            }

            @Override
            public void onSkipToPrevious() {
                prev();
            }
        });
        session.setActive(true);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        try {
            sendBroadcast(new Intent("com.dura.player.NOW_PLAYING").putExtra("playing", false));
        } catch (Throwable ignored) {
        }
        saveState();
        h.removeCallbacks(saver);
        releasePlayer();
        try {
            unregisterReceiver(noisy);
        } catch (Exception ignored) {
        }
        session.release();
        super.onDestroy();
    }

    // ---- public API (call on the UI thread) ----

    void setListener(Listener l) {
        listener = l;
    }

    void setQueue(List<Song> songs, int start) {
        if (songs.isEmpty()) return;
        queue = new ArrayList<>(songs);
        buildOrder(Math.max(0, Math.min(start, queue.size() - 1)));
        userStarted = true;
        startService(new Intent(this, PlaybackService.class));
        playCurrent();
    }

    /** Remember what was playing so the next launch can pick up where you left off. */
    private void saveState() {
        if (prefs == null || queue.isEmpty() || pos < 0 || pos >= order.length) return;
        StringBuilder sb = new StringBuilder();
        for (Song s : queue) sb.append(s.path).append('\n');
        prefs.edit().putString("queue", sb.toString()).putInt("idx", order[pos]).putInt("posMs", position())
                .putBoolean("shuffle", shuffle).putInt("repeat", repeat).apply();
    }

    /**
     * Restores the saved queue, song and position (paused) if nothing is loaded yet.
     * Songs that no longer exist are dropped. Returns true if something was restored.
     */
    boolean restore(List<Song> library) {
        if (current() != null || prefs == null) return false;
        String q = prefs.getString("queue", null);
        if (q == null || q.length() == 0) return false;
        java.util.Map<String, Song> byPath = new java.util.HashMap<>();
        for (Song s : library) byPath.put(s.path, s);
        String[] paths = q.split("\n");
        int savedIdx = prefs.getInt("idx", 0);
        String curPath = (savedIdx >= 0 && savedIdx < paths.length) ? paths[savedIdx] : null;
        List<Song> list = new ArrayList<>();
        int newIdx = -1;
        for (String p : paths) {
            Song s = byPath.get(p);
            if (s == null) continue;
            if (p.equals(curPath)) newIdx = list.size();
            list.add(s);
        }
        if (list.isEmpty() || newIdx < 0) return false;
        queue = list;
        shuffle = prefs.getBoolean("shuffle", false);
        repeat = prefs.getInt("repeat", REPEAT_OFF);
        buildOrder(newIdx);
        userStarted = false;
        playCurrent(false, prefs.getInt("posMs", 0));
        return current() != null;
    }

    Song current() {
        return (pos >= 0 && pos < order.length) ? queue.get(order[pos]) : null;
    }

    boolean isPlaying() {
        try {
            return mp != null && mp.isPlaying();
        } catch (IllegalStateException e) {
            return false;
        }
    }

    int position() {
        try {
            return mp == null ? 0 : mp.getCurrentPosition();
        } catch (IllegalStateException e) {
            return 0;
        }
    }

    int duration() {
        try {
            return mp == null ? 0 : mp.getDuration();
        } catch (IllegalStateException e) {
            return 0;
        }
    }

    boolean shuffleOn() {
        return shuffle;
    }

    int repeatMode() {
        return repeat;
    }

    private void markStarted() {
        if (!userStarted) {
            userStarted = true;
            startService(new Intent(this, PlaybackService.class));
        }
    }

    void togglePlay() {
        if (mp == null) return;
        markStarted();
        try {
            if (mp.isPlaying()) {
                mp.pause();
            } else if (requestFocus()) {
                mp.start();
            }
        } catch (IllegalStateException ignored) {
        }
        focusPaused = false;
        update();
    }

    void next() {
        advance(false);
    }

    void prev() {
        if (queue.isEmpty()) return;
        if (position() > 3000) {
            seekTo(0);
        } else if (pos > 0) {
            pos--;
            playCurrent();
        } else if (repeat == REPEAT_ALL) {
            pos = order.length - 1;
            playCurrent();
        } else {
            seekTo(0);
        }
    }

    void seekBy(int ms) {
        seekTo(position() + ms);
    }

    void seekTo(int ms) {
        if (mp == null) return;
        try {
            mp.seekTo(Math.max(0, Math.min(ms, duration())));
        } catch (IllegalStateException ignored) {
        }
        update();
    }

    void toggleShuffle() {
        shuffle = !shuffle;
        if (!queue.isEmpty() && pos >= 0) buildOrder(order[pos]);
        update();
    }

    void cycleRepeat() {
        repeat = (repeat + 1) % 3;
        update();
    }

    // ---- internals ----

    private void buildOrder(int currentIdx) {
        int n = queue.size();
        order = new int[n];
        if (!shuffle) {
            for (int i = 0; i < n; i++) order[i] = i;
            pos = currentIdx;
        } else {
            List<Integer> rest = new ArrayList<>();
            for (int i = 0; i < n; i++) if (i != currentIdx) rest.add(i);
            Collections.shuffle(rest, rnd);
            order[0] = currentIdx;
            for (int i = 0; i < rest.size(); i++) order[i + 1] = rest.get(i);
            pos = 0;
        }
    }

    private boolean requestFocus() {
        int r = am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        return r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void releasePlayer() {
        if (mp != null) {
            try {
                mp.release();
            } catch (Exception ignored) {
            }
            mp = null;
        }
    }

    private void playCurrent() {
        playCurrent(true, 0);
    }

    /** start=false loads the song paused (used when restoring the last session), seeking to seekMs. */
    private void playCurrent(boolean start, int seekMs) {
        Song s = current();
        if (s == null) return;
        if (start) markStarted();
        releasePlayer();
        MediaPlayer p = new MediaPlayer();
        try {
            p.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            p.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            p.setDataSource(s.path);
            p.prepare();
        } catch (Exception e) {
            try {
                p.release();
            } catch (Exception ignored) {
            }
            errorStreak++;
            if (errorStreak < queue.size()) {
                advance(true);
            } else {
                errorStreak = 0;
                update();
            }
            return;
        }
        errorStreak = 0;
        mp = p;
        p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer m) {
                advance(true);
            }
        });
        p.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer m, int what, int extra) {
                advance(true);
                return true;
            }
        });
        focusPaused = false;
        if (seekMs > 0) {
            try {
                p.seekTo(Math.min(seekMs, p.getDuration()));
            } catch (IllegalStateException ignored) {
            }
        }
        if (start && requestFocus()) p.start();
        update();
    }

    private void advance(boolean auto) {
        if (queue.isEmpty()) return;
        if (auto && repeat == REPEAT_ONE) {
            playCurrent();
            return;
        }
        if (pos + 1 < order.length) {
            pos++;
            playCurrent();
        } else if (repeat == REPEAT_ALL || !auto) {
            buildOrder(shuffle ? rnd.nextInt(queue.size()) : 0);
            playCurrent();
        } else {
            // reached the end of the queue: stop on the first song, ready to play again
            pos = 0;
            if (shuffle) buildOrder(order[0]);
            playCurrent();
            if (mp != null) {
                try {
                    if (mp.isPlaying()) mp.pause();
                } catch (IllegalStateException ignored) {
                }
            }
            update();
        }
    }

    private void update() {
        Song s = current();
        boolean playing = isPlaying();
        PlaybackState.Builder b = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(playing ? PlaybackState.STATE_PLAYING : (s != null ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_STOPPED),
                        position(), 1f);
        session.setPlaybackState(b.build());

        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (s == null || !userStarted) {
            stopForeground(true);
        } else {
            PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP), 0);
            Notification n = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(playing ? android.R.drawable.ic_media_play : android.R.drawable.ic_media_pause)
                    .setContentTitle(s.title)
                    .setContentText(s.artist)
                    .setContentIntent(pi)
                    .setOnlyAlertOnce(true)
                    .build();
            if (playing) {
                startForeground(NOTIF_ID, n);
            } else {
                stopForeground(false);
                nm.notify(NOTIF_ID, n);
            }
        }
        try {   // tell other Dura apps (the outside-screen display) what is playing
            sendBroadcast(new Intent("com.dura.player.NOW_PLAYING")
                    .putExtra("playing", playing && s != null && userStarted)
                    .putExtra("title", s == null ? "" : s.title)
                    .putExtra("artist", s == null ? "" : s.artist));
        } catch (Throwable ignored) {
        }
        saveState();
        h.removeCallbacks(saver);
        if (playing) h.postDelayed(saver, 5000);
        if (listener != null) listener.onChanged();
    }
}
