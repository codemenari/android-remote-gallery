package com.remotegallery;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;

/**
 * Educational Accessibility Service. It only records text changes coming from
 * this app's own demo input field, never from other apps, and only while the
 * owner has explicitly enabled the "Ketikan" toggle.
 */
public class LogAccessibilityService extends AccessibilityService {

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (!SessionStore.getBool(this, SessionStore.KEYS_ENABLED)) return;
        if (event.getEventType() != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return;

        CharSequence packageName = event.getPackageName();
        if (packageName == null || !TextUtils.equals(packageName.toString(), getPackageName())) {
            return;
        }

        AccessibilityNodeInfo source = event.getSource();
        try {
            if (source != null && source.isPassword()) return;
        } finally {
            if (source != null) source.recycle();
        }

        List<CharSequence> texts = event.getText();
        if (texts == null || texts.isEmpty()) return;
        LogStore.append(this, String.valueOf(texts.get(0)));
    }

    @Override
    public void onInterrupt() {
        // No continuous feedback to interrupt.
    }

    public static boolean isEnabled(Context context) {
        String enabled = Settings.Secure.getString(
                context.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        String expected = context.getPackageName() + "/" + LogAccessibilityService.class.getName();
        for (String entry : enabled.split(":")) {
            if (expected.equalsIgnoreCase(entry.trim())) return true;
        }
        return false;
    }
}
