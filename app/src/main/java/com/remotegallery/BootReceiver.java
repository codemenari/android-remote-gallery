package com.remotegallery;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Restores the owner session after a reboot or an app update, as long as the
 * owner has already paired and has not revoked the session.
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        Log.d("RemoteGallery", "BootReceiver: " + action);
        if (!SessionStore.isPaired(context)) {
            Log.d("RemoteGallery", "BootReceiver: not paired, ignored");
            return;
        }
        ReconnectReceiver.schedule(context);
        SessionService.start(context, ReconnectReceiver.ACTION);
        Log.d("RemoteGallery", "BootReceiver: session service requested");
    }
}
