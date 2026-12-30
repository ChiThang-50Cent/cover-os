package dev.vmn.coverlauncher;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Decisions read from one {@link #COMMAND} dump. No android.* here, so real dumps can be tested on a desktop JVM. */
final class Snapshot {
    static final String COMMAND = "dumpsys device_state; dumpsys window policy; dumpsys activity activities";
    static final String STOCK_HOME = "com.android.systemui.subscreen.SubHomeActivity";
    /** Matches the full class name and its {@code pkg/.Class} short form. */
    static final String USB_DIALOG = ".usb.UsbDebuggingActivity";

    private static final Pattern FOLDED = Pattern.compile("mCommittedState=.*name=['\"]?CLOSED");
    private static final Pattern KEYGUARD_SHOWING = Pattern.compile("(?m)^ *showing=true *$");
    private static final Pattern KEYGUARD_SWIPE_ONLY = Pattern.compile("(?m)^ *secure=false *$");
    private static final Pattern TOP_STOCK_HOME = Pattern.compile(
            "topResumedActivity=ActivityRecord\\{[^\\n]*com\\.android\\.systemui/(?:com\\.android\\.systemui)?"
                    + "\\.subscreen\\.SubHomeActivity ");
    private static final Pattern HEADERS = Pattern.compile(
            "(?m)^Display #(\\d+)\\b[^\\n]*|^  \\* Task\\{[0-9a-fA-F]+ #(\\d+) type=(\\w+)[^\\n]*");
    private static final Pattern HISTORY = Pattern.compile(
            "(?m)^\\s*\\* Hist\\s+#\\d+: ActivityRecord\\{[^\\n]*? u\\d+ ([A-Za-z0-9._]+/[A-Za-z0-9._$]+) t(\\d+)\\b");
    private static final Pattern DIALOG_COMPONENT = Pattern.compile(
            "com\\.android\\.systemui/(?:com\\.android\\.systemui)?\\.usb\\.UsbDebuggingActivity");
    private static final Pattern TOP_DIALOG = Pattern.compile(
            "topResumedActivity=ActivityRecord\\{[^\\n]*" + DIALOG_COMPONENT + " t(\\d+)\\b");
    private static final Pattern DISPLAY = Pattern.compile(
            "^\\s*mBaseDisplayInfo=DisplayInfo\\{[^\\n]*?displayId (\\d+),[^\\n]*? real (\\d+) x (\\d+),[^\\n]*? type INTERNAL,",
            Pattern.MULTILINE);

    private final String text;

    Snapshot(String text) {
        this.text = text;
    }

    /** False when a dumpsys failed, so its missing lines must not be read as state. */
    boolean isComplete() {
        return text.contains("mCommittedState=") && text.contains("ACTIVITY MANAGER ACTIVITIES");
    }

    boolean isFolded() {
        return FOLDED.matcher(text).find();
    }

    /** Never true for a PIN/pattern lock. */
    boolean isSwipeKeyguardShowing() {
        return KEYGUARD_SHOWING.matcher(text).find() && KEYGUARD_SWIPE_ONLY.matcher(text).find();
    }

    boolean isStockHomeOnTop(int coverId) {
        int start = text.indexOf("Display #" + coverId + " ");
        if (start < 0) return false;
        int end = text.indexOf("\nDisplay #", start + 1);
        return TOP_STOCK_HOME.matcher(text).region(start, end < 0 ? text.length() : end).find();
    }

    /** What to do about a live USB debugging dialog. */
    static final class UsbPlan {
        /** Root commands to run in order; empty when the dialog must be left where it is. */
        final List<String> commands;
        /** Why the dialog cannot be moved to the cover, or null. */
        final String blocked;

        private UsbPlan(List<String> commands, String blocked) {
            this.commands = commands;
            this.blocked = blocked;
        }
    }

    /** Null unless the phone is folded and a dialog is live, including one already on the cover. */
    UsbPlan usbPlan(int coverId) {
        if (!isFolded()) return null;
        Matcher headers = HEADERS.matcher(text);
        int displayId = -1;
        int rootTaskId = -1;
        int start = 0;
        String taskType = null;
        while (headers.find()) {
            if (rootTaskId >= 0) {
                UsbPlan plan = planTask(start, headers.start(), displayId, rootTaskId, taskType, coverId);
                if (plan != null) return plan;
            }
            if (headers.group(1) != null) {
                displayId = Integer.parseInt(headers.group(1));
                rootTaskId = -1;
            } else {
                rootTaskId = Integer.parseInt(headers.group(2));
                taskType = headers.group(3);
                start = headers.end();
            }
        }
        return rootTaskId < 0 ? null : planTask(start, text.length(), displayId, rootTaskId, taskType, coverId);
    }

    /** Null when the root task printed between {@code start} and {@code end} holds no dialog. */
    private UsbPlan planTask(int start, int end, int displayId, int rootTaskId, String taskType, int coverId) {
        Matcher history = HISTORY.matcher(text).region(start, end);
        int dialogTask = -1;
        boolean otherActivity = false;
        while (history.find()) {
            if (DIALOG_COMPONENT.matcher(history.group(1)).matches()) dialogTask = Integer.parseInt(history.group(2));
            else otherActivity = true;
        }
        if (dialogTask < 0) return null;
        // A wake transition or launcher crash can put Samsung HOME above a pending dialog.
        // Focus its existing task instead of recreating the Activity or its key Intent.
        String focus = "am task focus " + dialogTask;
        if (displayId != coverId) {
            // Never move a HOME stack or cover the confirmation with our launcher.
            if (!"standard".equals(taskType) || otherActivity) {
                return new UsbPlan(List.of(), "task " + rootTaskId + " type=" + taskType + " display=" + displayId);
            }
            return new UsbPlan(List.of("am display move-stack " + rootTaskId + " " + coverId, focus), null);
        }
        Matcher top = TOP_DIALOG.matcher(text);
        while (top.find()) {
            if (Integer.parseInt(top.group(1)) == dialogTask) return new UsbPlan(List.of(), null);
        }
        return new UsbPlan(List.of(focus), null);
    }

    /**
     * The smallest non-default internal display in a {@code dumpsys display} dump, or -1. That dump includes
     * hidden displays; virtual ones (for example scrcpy) must never be selected.
     */
    static int coverDisplay(String displayDump) {
        Matcher m = DISPLAY.matcher(displayDump);
        int cover = -1;
        long bestArea = Long.MAX_VALUE;
        while (m.find()) {
            int id = Integer.parseInt(m.group(1));
            long area = Long.parseLong(m.group(2)) * Long.parseLong(m.group(3));
            if (id != 0 && area < bestArea) {
                bestArea = area;
                cover = id;
            }
        }
        return cover;
    }
}
