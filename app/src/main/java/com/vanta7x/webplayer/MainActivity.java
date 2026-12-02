package com.vanta7x.webplayer;

import android.app.Activity;
import android.os.Bundle;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;

public class MainActivity extends Activity {
    private GeckoSession session;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        GeckoView view = new GeckoView(this);
        setContentView(view);

        GeckoRuntime runtime = GeckoRuntime.getDefault(this);

        GeckoSessionSettings settings = new GeckoSessionSettings.Builder()
                .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_DESKTOP)
                .viewportMode(GeckoSessionSettings.VIEWPORT_MODE_DESKTOP)
                .build();

        session = new GeckoSession(settings);

        session.setPermissionDelegate(
                new GeckoSession.PermissionDelegate() {
                    @Override
                    public GeckoResult<Integer> onContentPermissionRequest(
                            GeckoSession session,
                            GeckoSession.PermissionDelegate.ContentPermission perm) {

                        if (perm.permission ==
                                GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS) {
                            return GeckoResult.fromValue(
                                    GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW);
                        }

                        return GeckoResult.fromValue(
                                GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
                    }
                }
        );

        session.open(runtime);
        view.setSession(session);
        session.loadUri("https://open.spotify.com");
    }
}
