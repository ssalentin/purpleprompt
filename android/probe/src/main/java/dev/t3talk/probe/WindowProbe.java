package dev.t3talk.probe;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

/**
 * Test-only UI reader targeting its own process. Talk keeps its real process, intent filters and
 * tasks. Unlike "uiautomator dump", this can see non-focusable windows while the clock is ticking.
 */
public final class WindowProbe extends Instrumentation {
    private String label;
    private String alternate;
    private boolean click;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        label = args.getString("label", "");
        alternate = args.getString("alternate", label);
        click = "true".equals(args.getString("click"));
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        UiAutomation ui = getUiAutomation();
        AccessibilityServiceInfo info = ui.getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        ui.setServiceInfo(info);
        long deadline = SystemClock.uptimeMillis() + 4200;
        do {
            for (AccessibilityWindowInfo window : ui.getWindows()) {
                Rect hit = find(window.getRoot());
                if (hit != null) {
                    result.putString("center", hit.centerX() + "," + hit.centerY());
                    finish(Activity.RESULT_OK, result);
                    return;
                }
            }
            SystemClock.sleep(120);
        } while (SystemClock.uptimeMillis() < deadline);
        result.putString("center", "absent");
        finish(Activity.RESULT_CANCELED, result);
    }

    private boolean matches(CharSequence value) {
        return value != null && (label.contentEquals(value) || alternate.contentEquals(value));
    }

    private Rect find(AccessibilityNodeInfo node) {
        if (node == null || !"dev.t3talk.debug".contentEquals(String.valueOf(node.getPackageName()))) return null;
        if (node.isVisibleToUser() && (matches(node.getText()) || matches(node.getContentDescription()))) {
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            if (!bounds.isEmpty()) {
                // A temporary SystemUI clipboard chip can cover a visible button.
                // Ask the named app control to handle the click instead of tapping the chip.
                if (click) {
                    AccessibilityNodeInfo control = node;
                    while (control != null && !control.isClickable()) control = control.getParent();
                    if (control == null || !control.isEnabled() ||
                        !control.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return null;
                }
                return bounds;
            }
        }
        for (int i = 0; i < node.getChildCount(); ++i) {
            Rect found = find(node.getChild(i));
            if (found != null) return found;
        }
        return null;
    }
}
