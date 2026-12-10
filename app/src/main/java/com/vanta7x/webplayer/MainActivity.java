package com.vanta7x.webplayer;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.io.IOException;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.MediaSession;

public class MainActivity extends Activity {

    private static final String TAG = "WebPlayer";
    private static final String START_URL = "https://open.spotify.com";
    private static final int REQUEST_NOTIFICATIONS = 1;

    /*
     * GeckoView is designed around a GeckoSession that is attached to a GeckoView.
     * The session lives for as long as the process, so it can keep playing while
     * the Activity is in the background and be re-attached if the Activity is ever
     * recreated. The PlaybackService only owns the Android media session and the
     * foreground notification; it never owns or moves the GeckoSession.
     */
    private static GeckoSession sSession;
    private static GeckoRuntime sRuntime;
    private static boolean sLoaded;
    private static boolean sViewShowing;

    private GeckoView view;
    private GeckoSession session;

    private AlertDialog powerSaveDialog;
    private boolean powerSaveDeclined;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        session = getOrCreateSession();

        view = new GeckoView(this);
        setContentView(view);
        view.setSession(session);
        sViewShowing = true;

        if (!sLoaded) {
            session.loadUri(START_URL);
            sLoaded = true;
        }

        requestNotificationPermission();
    }

    private GeckoSession getOrCreateSession() {
        if (sSession != null && sSession.isOpen()) {
            Log.i(TAG, "Reusing existing GeckoSession");
            return sSession;
        }

        Log.i(TAG, "Creating GeckoSession");
        GeckoRuntime runtime = getRuntime();

        GeckoSessionSettings settings = new GeckoSessionSettings.Builder()
                .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_DESKTOP)
                .viewportMode(GeckoSessionSettings.VIEWPORT_MODE_DESKTOP)
                .suspendMediaWhenInactive(false)
                .build();

        GeckoSession s = new GeckoSession(settings);
        s.setPermissionDelegate(new SpotifyPermissionDelegate());
        s.setMediaSessionDelegate(
                new SpotifyMediaSessionDelegate(getApplicationContext()));
        s.setContentDelegate(new GeckoSession.ContentDelegate() {
            @Override
            public void onCrash(GeckoSession session) {
                Log.e(TAG, "Gecko content process crashed");
            }

            @Override
            public void onKill(GeckoSession session) {
                Log.e(TAG, "Gecko content process was killed");
            }
        });
        s.open(runtime);

        sSession = s;
        sLoaded = false;
        return s;
    }

    /**
     * The runtime is created once per process. The config file pins Gecko's autoplay policy to
     * "allow": Spotify calls play() after a network round-trip, so without an explicit user
     * gesture Gecko blocks the next track once the app is backgrounded, which the web player
     * reports by skipping through the queue with "Spotify can't play this right now".
     */
    private GeckoRuntime getRuntime() {
        if (sRuntime != null) {
            return sRuntime;
        }

        GeckoRuntimeSettings.Builder builder = new GeckoRuntimeSettings.Builder()
                .consoleOutput(true);

        File config = new File(getFilesDir(), "geckoview-config.yaml");
        try {
            java.nio.file.Files.write(
                    config.toPath(),
                    ("prefs:\n"
                            + "  media.autoplay.default: 0\n"
                            + "  media.autoplay.blocking_policy: 0\n").getBytes());
            builder.configFilePath(config.getAbsolutePath());
        } catch (IOException e) {
            Log.w(TAG, "Could not write GeckoView config", e);
        }

        sRuntime = GeckoRuntime.create(this, builder.build());
        return sRuntime;
    }

    /**
     * Ask GeckoView not to deactivate the session when its surface disappears (Home button,
     * screen off). An inactive session is flushed and put under memory pressure, which can tear
     * down the streaming pipeline: playback breaks and Spotify then skips every track.
     *
     * <p>Uses {@code setKeepActive}, the API GeckoView exposes for keeping a session active
     * without a visible window. GeckoView never deactivates it while the flag is set, so the
     * helper also re-asserts {@link GeckoSession#setActive} in case the session was already
     * deactivated (a track change can briefly drop the media session).
     */
    private static void setKeepActive(GeckoSession s, boolean keep) {
        if (s == null || !s.isOpen()) {
            return;
        }

        try {
            s.getSessionPictureInPicture().setKeepActive(keep);
            if (keep) {
                s.setActive(true);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not keep session active", t);
        }
    }

    /**
     * Playback is over and no GeckoView is showing the session, so let Gecko reclaim it. With a
     * view attached the view manages this itself when it goes away.
     */
    private static void deactivateIfHidden(GeckoSession s) {
        if (s == null || !s.isOpen() || sViewShowing) {
            return;
        }

        try {
            s.getSessionPictureInPicture().setKeepActive(false);
            s.setActive(false);
        } catch (Throwable t) {
            Log.w(TAG, "Could not deactivate session", t);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        checkPowerSave();
    }

    @Override
    protected void onStop() {
        super.onStop();

        if (powerSaveDialog != null) {
            powerSaveDialog.dismiss();
            powerSaveDialog = null;
        }
    }

    @Override
    protected void onDestroy() {
        // Detach the session from this view without closing it. The service and
        // static reference keep it (and any playback) alive.
        if (view != null && view.getSession() == session) {
            view.releaseSession();
            sViewShowing = false;
        }

        super.onDestroy();
    }

    /**
     * Battery saver throttles background work and can cut audio even with a foreground service.
     * The app cannot turn it off itself (that needs WRITE_SECURE_SETTINGS), so warn while it is
     * on and jump straight to the system screen. "Not now" is remembered until it is switched off
     * and on again.
     */
    private void checkPowerSave() {
        PowerManager powerManager = getSystemService(PowerManager.class);
        if (powerManager == null || !powerManager.isPowerSaveMode()) {
            powerSaveDeclined = false;
            if (powerSaveDialog != null) {
                powerSaveDialog.dismiss();
                powerSaveDialog = null;
            }
            return;
        }

        if (powerSaveDeclined || powerSaveDialog != null || isFinishing() || isDestroyed()) {
            return;
        }

        powerSaveDialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Battery saver is on")
                .setMessage("Battery saver can stop background playback. Turn it off while "
                        + "listening so music keeps playing.")
                .setPositiveButton("Open settings", (dialog, which) ->
                        startActivity(new Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)))
                .setNegativeButton("Not now", (dialog, which) -> powerSaveDeclined = true)
                .setOnDismissListener(dialog -> powerSaveDialog = null)
                .show();
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATIONS);
        }
    }

    /**
     * Static so the delegate cannot keep a destroyed Activity alive: the session
     * outlives the Activity.
     */
    private static final class SpotifyPermissionDelegate
            implements GeckoSession.PermissionDelegate {

        @Override
        public GeckoResult<Integer> onContentPermissionRequest(
                GeckoSession session,
                GeckoSession.PermissionDelegate.ContentPermission perm) {

            // Widevine/DRM is required for Spotify playback.
            if (perm.permission ==
                    GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS) {
                return GeckoResult.fromValue(
                        GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW);
            }

            // The web player calls play() after a network round-trip, by which
            // point the original user gesture is gone. Allow autoplay so playback
            // can also continue to the next track in the background.
            if (perm.permission ==
                    GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE ||
                    perm.permission ==
                            GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE) {
                return GeckoResult.fromValue(
                        GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW);
            }

            return GeckoResult.fromValue(
                    GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
        }
    }

    private static final class SpotifyMediaSessionDelegate
            implements MediaSession.Delegate {

        private final Context context;

        SpotifyMediaSessionDelegate(Context context) {
            this.context = context;
        }

        @Override
        public void onActivated(GeckoSession session, MediaSession mediaSession) {
            Log.i(TAG, "Media session activated");
            PlaybackService.geckoSession = mediaSession;
            setKeepActive(session, true);
            PlaybackService.poke(context);
        }

        @Override
        public void onDeactivated(GeckoSession session, MediaSession mediaSession) {
            Log.i(TAG, "Media session deactivated");
            deactivateIfHidden(session);
            if (PlaybackService.geckoSession == mediaSession) {
                PlaybackService.geckoSession = null;
                PlaybackService.playing = false;
                PlaybackService.poke(context);
            }
        }

        @Override
        public void onMetadata(
                GeckoSession session,
                MediaSession mediaSession,
                MediaSession.Metadata metadata) {

            PlaybackService.title = metadata.title == null ? "" : metadata.title;
            PlaybackService.artist = metadata.artist == null ? "" : metadata.artist;
            PlaybackService.album = metadata.album == null ? "" : metadata.album;
            PlaybackService.artwork = null;

            if (metadata.artwork != null) {
                metadata.artwork.getBitmap(512).accept(
                        bitmap -> {
                            PlaybackService.artwork = bitmap;
                            PlaybackService.poke(context);
                        },
                        error -> Log.w(TAG, "Could not decode artwork", error)
                );
            }

            PlaybackService.poke(context);
        }

        @Override
        public void onFeatures(
                GeckoSession session,
                MediaSession mediaSession,
                long features) {

            PlaybackService.features = features;
            PlaybackService.poke(context);
        }

        @Override
        public void onPlay(GeckoSession session, MediaSession mediaSession) {
            Log.i(TAG, "Playback started");
            PlaybackService.playing = true;
            session.setPriorityHint(GeckoSession.PRIORITY_HIGH);
            setKeepActive(session, true);
            PlaybackService.poke(context);
        }

        @Override
        public void onPause(GeckoSession session, MediaSession mediaSession) {
            Log.i(TAG, "Playback paused");
            PlaybackService.playing = false;
            session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT);
            setKeepActive(session, false);
            PlaybackService.poke(context);
        }

        @Override
        public void onStop(GeckoSession session, MediaSession mediaSession) {
            PlaybackService.playing = false;
            session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT);
            deactivateIfHidden(session);
            PlaybackService.poke(context);
        }

        @Override
        public void onPositionState(
                GeckoSession session,
                MediaSession mediaSession,
                MediaSession.PositionState state) {

            PlaybackService.position = state.position;
            PlaybackService.duration = state.duration;
            PlaybackService.playbackRate = state.playbackRate;
            PlaybackService.poke(context);
        }
    }
}
