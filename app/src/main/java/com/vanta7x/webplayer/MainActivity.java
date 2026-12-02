package com.vanta7x.webplayer;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;

import org.mozilla.geckoview.GeckoView;

public class MainActivity extends Activity {

    private GeckoView view;
    private PlaybackService playbackService;
    private boolean bound = false;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            PlaybackService.LocalBinder localBinder =
                    (PlaybackService.LocalBinder) binder;

            playbackService = localBinder.getService();

            view.setSession(playbackService.getSession());
            bound = true;
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            playbackService = null;
            bound = false;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        view = new GeckoView(this);
        setContentView(view);

        Intent serviceIntent = new Intent(this, PlaybackService.class);

        startForegroundService(serviceIntent);

        bindService(
                serviceIntent,
                connection,
                Context.BIND_AUTO_CREATE
        );
    }

    @Override
    protected void onDestroy() {
        if (view != null && view.getSession() != null) {
            view.releaseSession();
        }

        if (bound) {
            unbindService(connection);
            bound = false;
        }

        super.onDestroy();
    }
}
