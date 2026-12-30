package dev.vmn.coverlauncher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Log;
import android.view.Display;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps the cover display usable: draws the edge-gesture strips, injects Back/Home through root,
 * and replaces Samsung's stock cover home with {@link LauncherActivity} whenever that home comes up.
 */
public final class CoverService extends Service implements DisplayManager.DisplayListener {
    static final String EXTRA_SHOW = "show";

    private static final String TAG = "CoverLauncher";
    private static final String CHANNEL = "cover";
    private static final long MIN_RELAUNCH_MS = 1500; // stops a crash-looping launcher from spinning
    private static final long UNLOCK_DELAY_MS = 800; // let the wake/fold transition finish before checking
    private static final long HEALTH_INTERVAL_MS = 5000;

    private HandlerThread thread;
    private Handler worker;
    private Handler main;
    private DisplayManager dm;
    private PowerManager power;
    private EdgeGestures gestures;
    private volatile boolean running = true;
    private volatile Process watcher;
    private long lastLaunch;
    private final Runnable unlockTask = this::reconcileSafely;
    private final AtomicBoolean healthBusy = new AtomicBoolean();
    private final Runnable healthTask = this::checkHealth;
    private AtomicFile heartbeat;

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(getString(R.string.notif_text))
                .setStyle(new Notification.BigTextStyle().bigText(getString(R.string.notif_text)))
                .setOngoing(true)
                .build();
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);

        thread = new HandlerThread("cover-worker");
        thread.start();
        worker = new Handler(thread.getLooper());
        main = new Handler(getMainLooper());
        dm = getSystemService(DisplayManager.class);
        power = getSystemService(PowerManager.class);
        dm.registerDisplayListener(this, worker);

        main.post(this::attachGestures);
        new Thread(this::watchStockHome, "cover-watcher").start();
        heartbeat = new AtomicFile(new File(getFilesDir(), "heartbeat"));
        main.post(healthTask);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getBooleanExtra(EXTRA_SHOW, false)) worker.post(this::showLauncher);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        main.removeCallbacks(healthTask);
        worker.removeCallbacksAndMessages(null);
        Process p = watcher;
        if (p != null) p.destroy();
        dm.unregisterDisplayListener(this);
        main.post(this::detachGestures);
        thread.quitSafely();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDisplayAdded(int id) {
        main.post(this::attachGestures);
    }

    @Override
    public void onDisplayChanged(int id) {
    }

    @Override
    public void onDisplayRemoved(int id) {
        if (id == Launch.cachedCoverId()) main.post(this::detachGestures);
    }

    /**
     * Blocks on system events; the health tick also reconciles missed events and restart state.
     * <ul>
     * <li>Samsung's cover home became the top activity: start our launcher (an app in front is never disturbed).</li>
     * <li>Screen toggled or keyguard shown: if the phone is folded and awake, swipe the keyguard away.</li>
     * </ul>
     */
    private void watchStockHome() {
        while (running) {
            try {
                Process p = new ProcessBuilder("su", "-c",
                        "exec logcat -b events -T 1 -s wm_on_top_resumed_gained_called wm_create_activity wm_new_intent"
                                + " screen_toggled wm_set_keyguard_shown")
                        .redirectErrorStream(true).start();
                watcher = p;
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    for (String line; running && (line = r.readLine()) != null; ) {
                        if (line.contains("wm_on_top_resumed_gained_called")) {
                            if (line.contains(Snapshot.STOCK_HOME) || line.contains(Snapshot.USB_DIALOG)) {
                                worker.post(this::reconcileSafely);
                            }
                        } else if (line.contains("wm_create_activity") || line.contains("wm_new_intent")) {
                            if (line.contains(Snapshot.USB_DIALOG)) worker.postDelayed(this::reconcileSafely, 200);
                        } else {
                            worker.removeCallbacks(unlockTask);
                            worker.postDelayed(unlockTask, UNLOCK_DELAY_MS);
                        }
                    }
                }
                p.destroy();
            } catch (IOException e) {
                Log.e(TAG, "event watcher failed", e);
            }
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * Only a responsive main loop, worker, root shell and event watcher publish health.
     * Screen off: nothing to repair until an event, so just prove the root shell answers.
     */
    private void checkHealth() {
        if (!running) return;
        if (healthBusy.compareAndSet(false, true)) {
            worker.post(() -> {
                try {
                    if (power.isInteractive()) reconcile();
                    else Root.run("true");
                    Process p = watcher;
                    if (p != null && p.isAlive()) writeHeartbeat();
                } catch (IOException e) {
                    Log.e(TAG, "health check failed", e);
                } finally {
                    healthBusy.set(false);
                }
            });
        }
        main.postDelayed(healthTask, HEALTH_INTERVAL_MS);
    }

    private void writeHeartbeat() throws IOException {
        FileOutputStream out = heartbeat.startWrite();
        try {
            out.write((SystemClock.elapsedRealtime() / 1000 + "\n").getBytes(StandardCharsets.US_ASCII));
            heartbeat.finishWrite(out);
        } catch (IOException e) {
            heartbeat.failWrite(out);
            throw e;
        }
    }

    private void reconcileSafely() {
        try {
            reconcile();
        } catch (IOException e) {
            Log.e(TAG, "cover reconciliation failed", e);
        }
    }

    /** Reconcile existing state too, so restart or a missed log event cannot strand a dialog. */
    private void reconcile() throws IOException {
        Snapshot state = new Snapshot(Root.run(Snapshot.COMMAND));
        if (!state.isComplete()) throw new IOException("incomplete cover state dump");
        // Samsung's cover keyguard must be checked through its actual window policy.
        // Only dismiss a swipe lock while folded and awake; never a PIN/pattern.
        if (state.isFolded() && power.isInteractive() && state.isSwipeKeyguardShowing()) {
            Root.run("wm dismiss-keyguard");
            Log.i(TAG, "dismissed cover keyguard");
        }
        int coverId = Launch.coverId();
        if (!UsbDebugging.route(state, coverId) && state.isStockHomeOnTop(coverId)) launchLauncher(coverId);
    }

    private void showLauncher() {
        try {
            int coverId = Launch.coverId();
            Snapshot state = new Snapshot(Root.run(Snapshot.COMMAND));
            if (!UsbDebugging.route(state, coverId)) launchLauncher(coverId);
        } catch (IOException e) {
            Log.e(TAG, "showLauncher failed", e);
        }
    }

    private void launchLauncher(int coverId) throws IOException {
        long now = SystemClock.elapsedRealtime();
        if (now - lastLaunch < MIN_RELAUNCH_MS) return;
        lastLaunch = now;
        Log.i(TAG, "starting cover launcher");
        Launch.root(new ComponentName(this, LauncherActivity.class), coverId);
        main.postDelayed(this::attachGestures, 800);
    }

    private void attachGestures() {
        if (gestures != null) return;
        Display cover = dm.getDisplay(Launch.cachedCoverId());
        if (cover == null) return;
        try {
            gestures = new EdgeGestures(this, cover, new EdgeGestures.Listener() {
                @Override
                public void onBack() {
                    worker.post(() -> inject("input -d " + cover.getDisplayId() + " keyevent 4"));
                }

                @Override
                public void onHome() {
                    worker.post(CoverService.this::showHome);
                }
            });
        } catch (RuntimeException e) {
            Log.e(TAG, "cannot draw gesture strips (overlay permission missing?)", e);
        }
    }

    private void detachGestures() {
        if (gestures != null) gestures.detach();
        gestures = null;
    }

    /** Home gesture: unlike {@link #showLauncher} this is user intent, so it is never rate limited. */
    private void showHome() {
        try {
            Launch.root(new ComponentName(this, LauncherActivity.class), Launch.coverId());
        } catch (IOException e) {
            Log.e(TAG, "home failed", e);
        }
    }

    private void inject(String cmd) {
        try {
            Root.run(cmd);
        } catch (IOException e) {
            Log.e(TAG, "root command failed: " + cmd, e);
        }
    }
}
