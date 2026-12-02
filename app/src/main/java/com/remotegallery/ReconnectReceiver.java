package com.remotegallery;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Wakes the owner app even when the OEM freezer suspends it, so the relay
 * socket can be re-established while the phone is locked.
 */
public class ReconnectReceiver extends BroadcastReceiver {

    static final String ACTION = "com.remotegallery.RECONNECT";
    static final long INTERVAL_MS = 30 * 1000;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!SessionStore.isPaired(context)) return;
        SessionService.start(context, ACTION);
        schedule(context);
    }

    static void schedule(Context context) {
        PendingIntent pending = pending(context);
        AlarmManager alarm = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarm == null) return;
        long next = System.currentTimeMillis() + INTERVAL_MS;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending);
        } else {
            alarm.setExact(AlarmManager.RTC_WAKEUP, next, pending);
        }
    }

    static void cancel(Context context) {
        AlarmManager alarm = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarm != null) alarm.cancel(pending(context));
    }

    private static PendingIntent pending(Context context) {
        Intent intent = new Intent(context, ReconnectReceiver.class).setAction(ACTION);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(context, 0, intent, flags);
    }
}
