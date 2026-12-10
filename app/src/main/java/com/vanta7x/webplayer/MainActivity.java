package com.vanta7x.webplayer;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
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
    private static boolean sLoaded;

    private GeckoView view;
    private GeckoSession session;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        session = getOrCreateSession();

        view = new GeckoView(this);
        setContentView(view);
        view.setSession(session);

        if (!sLoaded) {
            session.loadUri(START_URL);
            sLoaded = true;
        }

        // GeckoView marks the session inactive when its surface is released.
        // Keep the page active so audio/streaming continues in the background.
        view.post(() -> session.setActive(true));

        requestNotificationPermission();
    }

    private GeckoSession getOrCreateSession() {
        if (sSession != null && sSession.isOpen()) {
            Log.i(TAG, "Reusing existing GeckoSession");
            return sSession;
        }

        Log.i(TAG, "Creating GeckoSession");
        GeckoRuntime runtime = GeckoRuntime.getDefault(this);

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

    @Override
    protected void onStop() {
        super.onStop();

        // The surface may be destroyed slightly after onStop. If audio is still
        // playing, re-activate the session so Gecko does not freeze the page.
        if (view != null && session != null && PlaybackService.playing) {
            view.postDelayed(() -> {
                if (session.isOpen() && PlaybackService.playing) {
                    session.setActive(true);
                }
            }, 1000);
        }
    }

    @Override
    protected void onDestroy() {
        // Detach the session from this view without closing it. The service and
        // static reference keep it (and any playback) alive.
        if (view != null && view.getSession() == session) {
            view.releaseSession();
        }

        if (session != null && session.isOpen() && PlaybackService.playing) {
            session.setActive(true);
        }

        super.onDestroy();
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
            PlaybackService.poke(context);
        }

        @Override
        public void onDeactivated(GeckoSession session, MediaSession mediaSession) {
            Log.i(TAG, "Media session deactivated");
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
            PlaybackService.poke(context);
        }

        @Override
        public void onPause(GeckoSession session, MediaSession mediaSession) {
            Log.i(TAG, "Playback paused");
            PlaybackService.playing = false;
            session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT);
            PlaybackService.poke(context);
        }

        @Override
        public void onStop(GeckoSession session, MediaSession mediaSession) {
            PlaybackService.playing = false;
            session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT);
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
