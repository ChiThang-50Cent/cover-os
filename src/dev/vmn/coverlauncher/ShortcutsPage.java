package dev.vmn.coverlauncher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** One 4x2 page of phone controls, for what the broken main display can no longer reach. */
final class ShortcutsPage extends LinearLayout {
    private static final String TAG = "CoverLauncher";
    private static final int COLS = 4;
    private static final int GLYPH_INSET_DP = 14; // 24-unit glyphs would look oversized at the full app icon size
    private static final int FLASH_MS = 2000;

    // Process-wide, so work that outlives an activity instance still finishes and in order (torch unregister).
    private static final Executor ROOT = Executors.newSingleThreadExecutor();
    /** Camera and audio calls: kept apart so the torch never waits behind a slow root command. */
    private static final Executor LOCAL = Executors.newSingleThreadExecutor();

    private interface Action {
        /** Runs off the main thread; {@code on} is the wanted toggle state. Returns text to flash, or null. */
        String run(boolean on) throws Exception;
    }

    /** One tile. A plain action behaves as a toggle that is always off; a confirm text of 0 means none. */
    private final class Shortcut {
        final int label;
        final boolean toggle;
        final int confirmOn;
        final int confirmOff;
        final Executor executor;
        final Action action;
        final ImageView icon;
        final TextView text;
        final Runnable endFlash = () -> flash(null);
        Boolean on; // null: a toggle whose state is not known (yet)
        String flash;

        Shortcut(int iconRes, int label, boolean toggle, int confirmOn, int confirmOff, Executor executor,
                Action action) {
            this.label = label;
            this.toggle = toggle;
            this.confirmOn = confirmOn;
            this.confirmOff = confirmOff;
            this.executor = executor;
            this.action = action;
            on = toggle ? null : Boolean.FALSE;
            icon = new ImageView(activity);
            icon.setImageResource(iconRes);
            int inset = activity.dp(GLYPH_INSET_DP);
            icon.setPadding(inset, inset, inset, inset);
            text = activity.oneLine(null, 15, Color.WHITE);
            show();
        }

        void setOn(Boolean value) {
            on = value;
            show();
        }

        void flash(String message) {
            flash = message;
            show();
            text.removeCallbacks(endFlash);
            if (message != null) text.postDelayed(endFlash, FLASH_MS);
        }

        private void show() {
            String name = activity.getString(label);
            text.setText(flash != null ? flash
                    : !toggle || on == null ? name
                    : activity.getString(on ? R.string.sc_on_fmt : R.string.sc_off_fmt, name));
            int color = Boolean.TRUE.equals(on) ? LauncherActivity.ACTIVE_COLOR : Color.WHITE;
            text.setTextColor(color);
            icon.setImageTintList(ColorStateList.valueOf(color));
        }

        void tap() {
            if (on == null) { // never guess which way to switch
                refresh();
                return;
            }
            boolean target = !on;
            int confirm = target ? confirmOn : confirmOff;
            if (confirm == 0) {
                start(target);
                return;
            }
            int button = !toggle ? label : target ? R.string.sc_turn_on : R.string.sc_turn_off;
            // The plain actions that ask first are the ones that take the phone down.
            activity.confirm(confirm, button, !toggle, () -> start(target));
        }

        private void start(boolean target) {
            executor.execute(() -> {
                try {
                    String message = action.run(target);
                    if (message != null) activity.runOnUiThread(() -> flash(message));
                } catch (Exception e) {
                    fail(this, e);
                }
                if (executor == ROOT) activity.runOnUiThread(ShortcutsPage.this::refresh);
            });
        }
    }

    private final LauncherActivity activity;
    private final CameraManager cameras;
    private final AudioManager audio;
    private final WifiManager wifiManager;
    private final Shortcut torch;
    private final Shortcut wifi;
    private final Shortcut adb;
    private boolean started;
    private volatile String torchId; // written on LOCAL, read by the callback on the main thread

    private final CameraManager.TorchCallback torchCallback = new CameraManager.TorchCallback() {
        @Override
        public void onTorchModeChanged(String id, boolean enabled) {
            if (id.equals(torchId)) torch.setOn(enabled);
        }

        @Override
        public void onTorchModeUnavailable(String id) {
            if (id.equals(torchId)) torch.setOn(false);
        }
    };
    private final BroadcastReceiver wifiReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            refresh();
        }
    };

    ShortcutsPage(LauncherActivity a) {
        super(a);
        activity = a;
        cameras = a.getSystemService(CameraManager.class);
        audio = a.getSystemService(AudioManager.class);
        wifiManager = a.getApplicationContext().getSystemService(WifiManager.class);

        torch = new Shortcut(R.drawable.ic_sc_torch, R.string.sc_torch, true, 0, 0, LOCAL, this::setTorch);
        wifi = new Shortcut(R.drawable.ic_sc_wifi, R.string.sc_wifi, true, 0, R.string.sc_wifi_off_confirm, ROOT,
                on -> root("svc wifi " + (on ? "enable" : "disable")));
        adb = new Shortcut(R.drawable.ic_sc_adb, R.string.sc_adb, true,
                R.string.sc_adb_on_confirm, R.string.sc_adb_off_confirm, ROOT,
                on -> root((on ? "settings put global adb_enabled 1 && setprop service.adb.tcp.port 5555"
                        : "setprop service.adb.tcp.port 0") + " && setprop ctl.restart adbd"));
        Shortcut[] grid = {
            new Shortcut(R.drawable.ic_sc_lock, R.string.sc_lock, false, 0, 0, ROOT,
                    on -> root("input keyevent 223")),
            torch,
            wifi,
            adb,
            new Shortcut(R.drawable.ic_sc_volume_down, R.string.sc_volume_down, false, 0, 0, LOCAL,
                    on -> adjustVolume(AudioManager.ADJUST_LOWER)),
            new Shortcut(R.drawable.ic_sc_volume_up, R.string.sc_volume_up, false, 0, 0, LOCAL,
                    on -> adjustVolume(AudioManager.ADJUST_RAISE)),
            // These two stay in the right half: see LauncherActivity.buildConfirm.
            new Shortcut(R.drawable.ic_sc_reboot, R.string.sc_reboot, false, R.string.sc_reboot_confirm, 0, ROOT,
                    on -> root("svc power reboot")),
            new Shortcut(R.drawable.ic_sc_power, R.string.sc_power_off, false, R.string.sc_power_off_confirm, 0, ROOT,
                    on -> root("svc power shutdown")),
        };

        setOrientation(VERTICAL);
        int edge = a.dp(LauncherActivity.EDGE_DP);
        setPadding(edge, 0, edge, a.dp(LauncherActivity.BOTTOM_DP));
        LinearLayout row = null;
        for (int i = 0; i < grid.length; i++) {
            if (i % COLS == 0) {
                row = new LinearLayout(a);
                addView(row, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            }
            Shortcut s = grid[i];
            View cell = a.newCell(s.icon, s.text);
            cell.setOnClickListener(v -> s.tap());
            row.addView(cell, new LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        }
    }

    void onStart() {
        started = true;
        activity.registerReceiver(wifiReceiver, new IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION));
        refresh();
    }

    void onStop() {
        started = false;
        activity.unregisterReceiver(wifiReceiver);
        // Same thread as registration, so it always runs after any registration still queued.
        LOCAL.execute(() -> cameras.unregisterTorchCallback(torchCallback));
    }

    /** Re-reads every toggle. Does nothing while stopped, so the torch callback cannot be registered again then. */
    void refresh() {
        if (!started) return;
        ROOT.execute(this::readRadios);
        LOCAL.execute(this::watchTorch);
    }

    private void readRadios() {
        boolean wifiOn = wifiManager.isWifiEnabled();
        activity.runOnUiThread(() -> wifi.setOn(wifiOn));
        try {
            boolean adbOn = Root.run("getprop service.adb.tcp.port").trim().matches("[1-9]\\d*");
            activity.runOnUiThread(() -> adb.setOn(adbOn));
        } catch (IOException e) {
            activity.runOnUiThread(() -> adb.setOn(null));
            fail(adb, e);
        }
    }

    /** Registering again replaces the earlier registration and reports the current state again. */
    private void watchTorch() {
        try {
            if (torchId == null) torchId = findTorch();
            cameras.registerTorchCallback(activity.getMainExecutor(), torchCallback);
        } catch (Exception e) {
            fail(torch, e);
        }
    }

    private String findTorch() throws CameraAccessException, IOException {
        for (String id : cameras.getCameraIdList()) {
            CameraCharacteristics c = cameras.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (Boolean.TRUE.equals(c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))
                    && facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
        }
        throw new IOException("no back camera with a flash");
    }

    private String setTorch(boolean on) throws CameraAccessException {
        cameras.setTorchMode(torchId, on);
        return null;
    }

    private String adjustVolume(int direction) {
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0);
        int percent = Math.round(100f * audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        return activity.getString(R.string.sc_volume_fmt, percent);
    }

    /** {@link Root#run} does not report exit codes, so success has to be echoed. */
    private static String root(String cmd) throws IOException {
        String out = Root.run(cmd + " && echo ok").trim();
        if (!out.endsWith("ok")) throw new IOException(cmd + ": " + out);
        return null;
    }

    private void fail(Shortcut s, Exception e) {
        Log.e(TAG, "shortcut failed: " + activity.getString(s.label), e);
        activity.runOnUiThread(() -> s.flash(activity.getString(R.string.close_failed)));
    }
}
