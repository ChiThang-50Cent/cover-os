package dev.vmn.coverlauncher;

import android.util.Log;

import java.io.IOException;

/** Moves the existing native confirmation task, preserving its pending ADB key. */
final class UsbDebugging {
    private static final String TAG = "CoverLauncher";

    private UsbDebugging() {}

    /** Returns true for a live dialog while folded, including one already on the cover. */
    static boolean route(Snapshot snapshot, int coverId) throws IOException {
        Snapshot.UsbPlan plan = snapshot.usbPlan(coverId);
        if (plan == null) return false;
        if (plan.blocked != null) Log.w(TAG, "USB confirmation cannot move safely: " + plan.blocked);
        for (String command : plan.commands) {
            String result = Root.run(command);
            if (result.contains("Error:") || result.contains("Exception")) {
                throw new IOException("USB task routing failed: " + result.trim());
            }
            Log.i(TAG, "USB confirmation: " + command);
        }
        return true;
    }
}
