package dev.vmn.coverlauncher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** Runs {@link Snapshot} over real dumps; args[0] is the fixture directory. */
final class ParserTest {
    private static final int COVER = 1;

    private static Path fixtures;
    private static int failures;

    public static void main(String[] args) throws IOException {
        fixtures = Path.of(args[0]);
        state();
        keyguard();
        usbDialog();
        displays();
        if (failures > 0) {
            System.err.println(failures + " parser check(s) failed");
            System.exit(1);
        }
        System.out.println("ParserTest passed");
    }

    private static void state() throws IOException {
        String home = fixture("stock_home.txt");
        check("folded", true, new Snapshot(home).isFolded());
        check("unfolded", false, new Snapshot(unfold(home)).isFolded());

        check("complete", true, new Snapshot(home).isComplete());
        check("activity dump missing", false,
                new Snapshot(home.substring(0, home.indexOf("ACTIVITY MANAGER"))).isComplete());
        check("device_state dump missing", false,
                new Snapshot(home.substring(home.indexOf("ACTIVITY MANAGER"))).isComplete());

        check("stock home on the cover", true, new Snapshot(home).isStockHomeOnTop(COVER));
        check("stock home, full class name", true, new Snapshot(replace(home,
                "/.subscreen.", "/com.android.systemui.subscreen.")).isStockHomeOnTop(COVER));
        check("stock home is not on display 0", false, new Snapshot(home).isStockHomeOnTop(0));
        check("no such display", false, new Snapshot(home).isStockHomeOnTop(9));
        check("launcher above stock home", false,
                new Snapshot(fixture("launcher_top.txt")).isStockHomeOnTop(COVER));
    }

    private static void keyguard() throws IOException {
        String hidden = fixture("launcher_top.txt");
        String swipe = replace(hidden, " showing=false\n", " showing=true\n");
        check("keyguard hidden", false, new Snapshot(hidden).isSwipeKeyguardShowing());
        check("swipe keyguard", true, new Snapshot(swipe).isSwipeKeyguardShowing());
        check("PIN keyguard", false,
                new Snapshot(replace(swipe, " secure=false\n", " secure=true\n")).isSwipeKeyguardShowing());
    }

    private static void usbDialog() throws IOException {
        check("no dialog", null, new Snapshot(fixture("launcher_top.txt")).usbPlan(COVER));

        String main = fixture("usb_main.txt");
        List<String> move = List.of("am display move-stack 708 1", "am task focus 708");
        checkPlan("dialog on display 0", move, false, main);
        checkPlan("dialog on display 0, full class name", move, false,
                replace(main, "/.usb.", "/com.android.systemui.usb."));
        check("dialog while unfolded", null, new Snapshot(unfold(main)).usbPlan(COVER));
        checkPlan("dialog in a HOME stack", List.of(), true, replace(main, "#708 type=standard", "#708 type=home"));
        String dialog = "    * Hist  #0: ActivityRecord{a359768 u0 com.android.systemui/.usb.UsbDebuggingActivity t708}\n";
        checkPlan("dialog sharing its stack", List.of(), true, replace(main, dialog,
                dialog + "    * Hist  #0: ActivityRecord{168d00c u0 com.example.notes/.app.main.MainActivity t697}\n"));

        String cover = fixture("usb_cover.txt");
        checkPlan("dialog on top of the cover", List.of(), false, cover);
        checkPlan("dialog buried on the cover", List.of("am task focus 706"), false, replace(cover,
                "topResumedActivity=ActivityRecord{6d22810 u0 com.android.systemui/.usb.UsbDebuggingActivity t706}",
                "topResumedActivity=ActivityRecord{6b4ffda u0 dev.vmn.coverlauncher/.LauncherActivity t705}"));
    }

    private static void displays() throws IOException {
        String dump = fixture("displays.txt");
        check("cover display", 1, Snapshot.coverDisplay(dump));
        String cover = dump.lines().filter(l -> l.contains("displayId 1,")).findFirst().orElseThrow();
        String scrcpy = replace(replace(replace(cover, "displayId 1,", "displayId 7,"),
                "real 512 x 260,", "real 320 x 200,"), "type INTERNAL,", "type VIRTUAL,");
        check("smaller virtual display", 1, Snapshot.coverDisplay(scrcpy + "\n" + dump));
        check("only main and virtual", -1, Snapshot.coverDisplay(replace(dump, cover, scrcpy)));
        check("empty dump", -1, Snapshot.coverDisplay(""));
    }

    private static String unfold(String dump) {
        return replace(dump, "name='CLOSED'", "name='OPENED'");
    }

    private static void checkPlan(String name, List<String> commands, boolean blocked, String dump) {
        Snapshot.UsbPlan plan = new Snapshot(dump).usbPlan(COVER);
        check(name + ": handled", true, plan != null);
        if (plan == null) return;
        check(name + ": commands", commands, plan.commands);
        check(name + ": blocked", blocked, plan.blocked != null);
    }

    private static void check(String name, Object expected, Object actual) {
        if (Objects.equals(expected, actual)) return;
        failures++;
        System.err.println("FAIL " + name + ": expected " + expected + ", got " + actual);
    }

    private static String fixture(String name) throws IOException {
        return Files.readString(fixtures.resolve(name));
    }

    /** Fails loudly when a new fixture no longer has the text a variant is built from. */
    private static String replace(String text, String from, String to) {
        if (!text.contains(from)) throw new AssertionError("fixture has no " + from);
        return text.replace(from, to);
    }
}
