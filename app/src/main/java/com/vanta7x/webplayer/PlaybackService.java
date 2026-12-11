package com.vanta7x.webplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

/**
 * Keeps Spotify audible while the app is in the background or the screen is off.
 *
 * <p>This service deliberately does NOT own the GeckoSession. MainActivity attaches
 * the session to its GeckoView as GeckoView expects; this service is a normal
 * media-playback foreground service that mirrors Gecko's MediaSession into an
 * Android MediaSession + notification and forwards notification controls back to
 * the page.
 */
public class PlaybackService extends Service {

    private static final String TAG = "WebPlayer";
    private static final String CHANNEL_ID = "spotify_playback";
    private static final int NOTIFICATION_ID = 1;
    private static final long IDLE_STOP_DELAY_MS = 10 * 60 * 1000L;

    private static final String ACTION_PREVIOUS = "com.vanta7x.webplayer.PREVIOUS";
    private static final String ACTION_TOGGLE = "com.vanta7x.webplayer.TOGGLE";
    private static final String ACTION_NEXT = "com.vanta7x.webplayer.NEXT";

    // Gecko media state, written on the UI thread by MainActivity's delegate.
    static org.mozilla.geckoview.MediaSession geckoSession;
    static String title = "";
    static String artist = "";
    static String album = "";
    static Bitmap artwork;
    static boolean playing;
    static long features;
    static double position;
    static double duration;
    static double playbackRate = 1;

    private static PlaybackService instance;

    private MediaSession mediaSession;
    private boolean foreground;

    // A foreground service keeps the process alive but does not keep the CPU or the radio awake.
    // Without these, the device suspends while the screen is off, streaming stalls and Spotify
    // reports every track as unavailable.
    @SuppressWarnings("deprecation")
    private PowerManager.WakeLock cpu;
    @SuppressWarnings("deprecation")
    private WifiManager.WifiLock wifi;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable stopIfIdle = () -> {
        if (!playing) {
            LogStore.log("SERVICE", "playback idle, stopping foreground service");
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    };

    /**
     * Called whenever Gecko reports a media state change. Starts the service if
     * playback has begun and no service is running yet.
     */
    static void poke(Context context) {
        if (instance != null) {
            instance.render();
        } else if (geckoSession != null) {
            try {
                context.startForegroundService(new Intent(context, PlaybackService.class));
            } catch (RuntimeException e) {
                // Starting a foreground service from the background can be
                // restricted on Android 12+. Playback itself keeps working; the
                // notification will appear next time the app is in the foreground.
                Log.w(TAG, "Could not start playback service", e);
                LogStore.log("SERVICE", "could not start: " + e);
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        LogStore.init(this);
        instance = this;

        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Playback",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Spotify playback controls");
        manager.createNotificationChannel(channel);

        mediaSession = new MediaSession(this, "Web Player");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                if (geckoSession != null) {
                    geckoSession.play();
                }
            }

            @Override
            public void onPause() {
                if (geckoSession != null) {
                    geckoSession.pause();
                }
            }

            @Override
            public void onSkipToNext() {
                if (geckoSession != null) {
                    geckoSession.nextTrack();
                }
            }

            @Override
            public void onSkipToPrevious() {
                if (geckoSession != null) {
                    geckoSession.previousTrack();
                }
            }

            @Override
            public void onSeekTo(long positionMs) {
                if (geckoSession != null) {
                    geckoSession.seekTo(positionMs / 1000.0, false);
                }
            }
        });
        mediaSession.setActive(true);

        cpu = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "webplayer:play");
        // HIGH_PERF keeps Wi-Fi up while the screen is off; it is deprecated but still the one
        // that stops the radio from power-saving mid-stream.
        wifi = getSystemService(WifiManager.class)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "webplayer:play");

        LogStore.log("SERVICE", "created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();

        if (geckoSession != null && action != null) {
            LogStore.log("SERVICE", "notification action " + action);
            switch (action) {
                case ACTION_PREVIOUS:
                    geckoSession.previousTrack();
                    break;
                case ACTION_NEXT:
                    geckoSession.nextTrack();
                    break;
                case ACTION_TOGGLE:
                    if (playing) {
                        geckoSession.pause();
                    } else {
                        geckoSession.play();
                    }
                    break;
                default:
                    break;
            }
        }

        render();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void render() {
        if (geckoSession == null) {
            LogStore.log("SERVICE", "no active Gecko media session, stopping service");
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }

        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE;

        if ((features & org.mozilla.geckoview.MediaSession.Feature.NEXT_TRACK) != 0) {
            actions |= PlaybackState.ACTION_SKIP_TO_NEXT;
        }
        if ((features & org.mozilla.geckoview.MediaSession.Feature.PREVIOUS_TRACK) != 0) {
            actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        }
        if ((features & org.mozilla.geckoview.MediaSession.Feature.SEEK_TO) != 0) {
            actions |= PlaybackState.ACTION_SEEK_TO;
        }

        long durationMs = Double.isFinite(duration) ? (long) (duration * 1000) : -1;

        mediaSession.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
                .build());

        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(
                        playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        Double.isFinite(position) ? (long) (position * 1000) : 0,
                        playing ? (float) playbackRate : 0f)
                .build());

        mediaSession.setActive(true);

        Notification notification = buildNotification();

        if (!foreground) {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            foreground = true;
            LogStore.log("SERVICE", "entered foreground, playing=" + playing);
        } else {
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification);
        }

        if (playing) {
            if (!cpu.isHeld()) {
                cpu.acquire();
                LogStore.log("SERVICE", "wake lock acquired");
            }
            if (!wifi.isHeld()) {
                wifi.acquire();
            }
        } else {
            if (cpu.isHeld()) {
                cpu.release();
                LogStore.log("SERVICE", "wake lock released");
            }
            if (wifi.isHeld()) {
                wifi.release();
            }
        }

        handler.removeCallbacks(stopIfIdle);
        if (!playing) {
            handler.postDelayed(stopIfIdle, IDLE_STOP_DELAY_MS);
        }
    }

    private Notification buildNotification() {
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                0,
                new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Action previous = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_previous),
                "Previous",
                actionIntent(ACTION_PREVIOUS, 1)).build();

        Notification.Action toggle = new Notification.Action.Builder(
                Icon.createWithResource(
                        this,
                        playing ? android.R.drawable.ic_media_pause
                                : android.R.drawable.ic_media_play),
                playing ? "Pause" : "Play",
                actionIntent(ACTION_TOGGLE, 2)).build();

        Notification.Action next = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_next),
                "Next",
                actionIntent(ACTION_NEXT, 3)).build();

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title.isEmpty() ? "Web Player" : title)
                .setContentText(artist)
                .setLargeIcon(artwork)
                .setContentIntent(contentIntent)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(playing)
                .setOnlyAlertOnce(true)
                .addAction(previous)
                .addAction(toggle)
                .addAction(next)
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .build();
    }

    private PendingIntent actionIntent(String action, int requestCode) {
        Intent intent = new Intent(this, PlaybackService.class).setAction(action);
        return PendingIntent.getService(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Swiping the app away from recents is an intentional stop, like any
        // other media player.
        LogStore.log("SERVICE", "task removed, pausing");
        if (geckoSession != null) {
            geckoSession.pause();
        }
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        LogStore.log("SERVICE", "destroyed");
        handler.removeCallbacks(stopIfIdle);
        if (cpu != null && cpu.isHeld()) {
            cpu.release();
        }
        if (wifi != null && wifi.isHeld()) {
            wifi.release();
        }
        mediaSession.release();
        instance = null;
        super.onDestroy();
    }
}
