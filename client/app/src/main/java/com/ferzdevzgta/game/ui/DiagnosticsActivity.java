package com.ferzdevzgta.game.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;

import com.ferzdevzgta.game.R;
import com.ferzdevzgta.game.SAMP;
import com.ferzdevzgta.game.data.CacheManifest;
import com.ferzdevzgta.game.diag.Report;
import com.ferzdevzgta.game.log.CrashHandler;
import com.ferzdevzgta.game.log.SessionGuard;
import com.ferzdevzgta.game.servers.GameConfig;
import com.ferzdevzgta.game.servers.ServerEndpoint;
import com.ferzdevzgta.game.ui.dialog.DialogManager;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Answers "why did it not start" on the phone that failed.
 *
 * <p>Every value here is read from the device, not from a build script: the two native libraries,
 * the five JNI entry points the client calls, the data tree, the manifest and the connection
 * settings. The report can be copied or shared, which is the difference between a bug report that
 * can be acted on and one that cannot.
 *
 * <p>The gathering runs on one worker thread and lands on the UI in a single post. It used to run
 * in {@code onCreate}: a walk of up to 20 000 files, the whole log read twice and a manifest parse
 * on the main thread, repeated on every rotation, which is an ANR waiting for a slow SD card.
 */
public class DiagnosticsActivity extends AppCompatActivity {

    private static final String GTA_ROOT = "/storage/emulated/0/GTA";
    private static final int WALK_LIMIT = 20000;

    /**
     * How much of logcat.txt is read. The log is capped at 2 MiB and a crash is the last thing
     * written before the process dies, so the newest block is inside the tail. Reading the whole
     * file once here beats reading it twice on the main thread.
     */
    private static final int TAIL_BYTES = 256 * 1024;

    private final List<String> report = new ArrayList<>();

    private LinearLayout card;
    private LinearLayout pillSlot;
    private LinearLayout crashSlot;
    private TextView tailView;
    private File log;

    /** Set when the Activity is gone; the worker may still finish, but must not touch views. */
    private volatile boolean stopped;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.paintWindow(this);
        setContentView(buildUi());
        Ui.applyInsets(this, findViewById(android.R.id.content));
        scan();
    }

    @Override
    protected void onDestroy() {
        stopped = true;
        super.onDestroy();
    }

    private ScrollView buildUi() {
        LinearLayout root = Ui.column(this);
        root.addView(Ui.eyebrow(this, getString(R.string.app_name)));
        Ui.gap(this, root, 6);
        root.addView(Ui.title(this, getString(R.string.diag_title)));
        Ui.gap(this, root, 6);
        root.addView(Ui.subtitle(this, getString(R.string.diag_intro)));

        Ui.gap(this, root, 18);
        card = Ui.card(this);
        root.addView(card, Ui.fill());

        Ui.gap(this, root, 14);
        pillSlot = Ui.column(this);
        root.addView(pillSlot, Ui.fill());

        Ui.gap(this, root, 18);
        LinearLayout actions = Ui.row(this);
        Button copy = Ui.button(this, getString(R.string.diag_copy), Ui.PRIMARY,
                R.drawable.ic_log);
        copy.setOnClickListener(v -> copyReport());
        actions.addView(copy, Ui.weight(this, 1f, 8f));
        Button share = Ui.button(this, getString(R.string.diag_share), Ui.SECONDARY,
                R.drawable.ic_log);
        share.setOnClickListener(v -> shareLog(log));
        actions.addView(share, Ui.weight(this, 1f, 0f));
        root.addView(actions, Ui.fill());

        // The report is copied before Discord opens: the player lands in the chat with the
        // evidence already on the clipboard, which is the difference between a usable report and
        // "it crashes".
        Ui.gap(this, root, 10);
        Button bug = Ui.button(this, getString(R.string.report_discord), Ui.SECONDARY,
                R.drawable.ic_report);
        bug.setOnClickListener(v -> reportToDiscord());
        root.addView(bug, Ui.fill());
        root.addView(Ui.label(this, getString(R.string.report_discord_note)), Ui.fill(8, this));

        // Filled by render() once the scan is done; it stays in the same place in the column.
        crashSlot = Ui.column(this);
        root.addView(crashSlot, Ui.fill());

        Ui.gap(this, root, 18);
        root.addView(Ui.section(this, getString(R.string.diag_log_title)));
        Ui.gap(this, root, 8);
        tailView = Ui.mono(this, "");
        tailView.setTextIsSelectable(true);
        LinearLayout logCard = Ui.card(this);
        logCard.addView(tailView, Ui.fill());
        root.addView(logCard, Ui.fill());

        return Ui.scroll(this, root);
    }

    /** One worker for the whole report, then one post to the UI. */
    private void scan() {
        log = new File(GTA_ROOT, "logcat.txt");
        new Thread(() -> {
            Snapshot snapshot = collect(log);
            runOnUiThread(() -> {
                if (stopped || isFinishing()) {
                    return;
                }
                render(snapshot);
            });
        }, "diagnostics").start();
    }

    private Snapshot collect(File log) {
        Snapshot s = new Snapshot();
        s.version = versionText();
        s.nativeLibs = nativeLibraryText();
        s.entryPoints = jniEntryPoints();
        s.dataTree = countTree(new File(GTA_ROOT, "data"));
        readManifest(s);

        ServerEndpoint target = GameConfig.readServer();
        if (target != null) {
            s.host = target.host();
            s.address = target.address();
        }

        s.logPresent = log.isFile();
        s.logLength = log.length();
        // A native crash never reaches the Java handler, so the marker file is the only evidence
        // that the previous game session did not close on purpose.
        s.unfinishedSince = SessionGuard.unfinishedSince(new File(GameConfig.SAMP_DIR),
                android.os.Process.myPid());

        if (s.logPresent) {
            try {
                s.tail = readTail(log, TAIL_BYTES);
            } catch (IOException unreadable) {
                Log.w("Diagnostics", "log tail: " + unreadable.getMessage());
                s.tailUnreadable = true;
            }
        }
        s.lastCrash = crashFrom(s.tail);
        return s;
    }

    private void render(Snapshot s) {
        int passed = 0;
        int total = 0;

        total++;
        passed += addCheck(card, R.string.diag_check_app, s.version != null, orMissing(s.version));

        total++;
        boolean nativeOk = s.nativeLibs.contains("2/2");
        passed += addCheck(card, R.string.diag_check_native, nativeOk, s.nativeLibs);

        total++;
        passed += addCheck(card, R.string.diag_check_jni, s.entryPoints == 5, s.entryPoints + "/5");

        total++;
        boolean dataOk = s.dataTree[0] > 0;
        passed += addCheck(card, R.string.diag_check_data, dataOk,
                s.dataTree[0] + " files, " + Report.bytes(s.dataTree[1]));

        total++;
        String manifest = "";
        if (s.manifestVariant != null) {
            manifest = s.manifestError
                    ? s.manifestVariant + ", " + getString(R.string.diag_unreadable)
                    : s.manifestVariant + ", " + s.manifestEntries + " entries, "
                            + Report.bytes(s.manifestBytes);
        }
        passed += addCheck(card, R.string.diag_check_manifest, !manifest.isEmpty(),
                manifest.isEmpty() ? getString(R.string.diag_missing) : manifest);

        total++;
        boolean targetOk = s.host != null && !"127.0.0.1".equals(s.host);
        passed += addCheck(card, R.string.diag_check_settings, targetOk,
                targetOk ? s.address : getString(R.string.diag_none));

        total++;
        passed += addCheck(card, R.string.diag_check_log, s.logPresent,
                s.logPresent ? Report.bytes(s.logLength) : getString(R.string.diag_missing));

        total++;
        boolean sessionOk = s.unfinishedSince < 0L;
        passed += addCheck(card, R.string.diag_check_session, sessionOk,
                sessionOk ? getString(R.string.diag_session_clean)
                        : getString(R.string.diag_session_unfinished, timeText(s.unfinishedSince)));

        total++;
        passed += addCheck(card, R.string.diag_check_crash, s.lastCrash.isEmpty(),
                s.lastCrash.isEmpty() ? getString(R.string.diag_none) : firstLine(s.lastCrash, 2));

        pillSlot.removeAllViews();
        pillSlot.addView(Ui.pill(this, Report.summary(passed, total),
                passed == total ? Ui.OK : Ui.WARN));

        if (!s.lastCrash.isEmpty()) {
            Ui.gap(this, crashSlot, 18);
            crashSlot.addView(Ui.section(this, getString(R.string.diag_crash_title)));
            Ui.gap(this, crashSlot, 8);
            LinearLayout crashCard = Ui.card(this);
            TextView crashText = Ui.mono(this, s.lastCrash);
            crashText.setTextColor(Ui.ERR);
            crashText.setTextIsSelectable(true);
            crashCard.addView(crashText, Ui.fill());
            crashSlot.addView(crashCard, Ui.fill());
        }

        if (!s.logPresent) {
            tailView.setText(getString(R.string.diag_none));
        } else if (s.tailUnreadable) {
            tailView.setText(getString(R.string.diag_unreadable));
        } else {
            tailView.setText(Report.tail(s.tail, 20));
        }
    }

    private int addCheck(LinearLayout card, int labelRes, boolean ok, String value) {
        String label = getString(labelRes);
        LinearLayout row = Ui.statusRow(this, label, value, ok ? Ui.OK : Ui.WARN);
        card.addView(row, Ui.fill());
        report.add(Report.block(label, ok, value));
        return ok ? 1 : 0;
    }

    private String orMissing(String value) {
        return value == null ? getString(R.string.diag_missing) : value;
    }

    /** versionName and versionCode, which the phone actually installed. */
    private String versionText() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            long code = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
                    ? info.getLongVersionCode() : info.versionCode;
            return info.versionName + " (" + code + ")";
        } catch (Exception e) {
            Log.w("Diagnostics", "version: " + e.getMessage());
            return null;
        }
    }

    /**
     * The two libraries the client loads, read from the directory Android actually extracted them
     * into. A missing arm64 build shows up here and nowhere else.
     */
    private String nativeLibraryText() {
        File dir = new File(getApplicationInfo().nativeLibraryDir);
        int found = 0;
        StringBuilder names = new StringBuilder();
        for (String name : new String[]{"libGame.so", "libsamp.so"}) {
            File candidate = new File(dir, name);
            if (candidate.isFile()) {
                found++;
                if (names.length() > 0) {
                    names.append(", ");
                }
                names.append(name).append(" ").append(Report.bytes(candidate.length()));
            }
        }
        return found + "/2 " + names;
    }

    /**
     * Counts the native methods declared by the three classes that own them. A declaration
     * without a symbol is not a proof of anything, so the number is reported as declared, and the
     * real proof is the game starting.
     */
    private int jniEntryPoints() {
        int count = 0;
        for (Class<?> owner : new Class<?>[]{SAMP.class, DialogManager.class, AttachEdit.class}) {
            for (Method method : owner.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isNative(method.getModifiers())) {
                    count++;
                }
            }
        }
        return count;
    }

    /** File count and total size under a directory, bounded so a wrong path cannot hang. */
    private long[] countTree(File dir) {
        long[] result = new long[]{0, 0};
        if (dir == null || !dir.isDirectory()) {
            return result;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return result;
        }
        for (File child : children) {
            if (result[0] >= WALK_LIMIT) {
                break;
            }
            if (child.isDirectory()) {
                long[] inner = countTree(child);
                result[0] += inner[0];
                result[1] += inner[1];
            } else {
                result[0]++;
                result[1] += child.length();
            }
        }
        return result;
    }

    /** "lite, 1234 entries" when either manifest is present. */
    private void readManifest(Snapshot s) {
        for (String variant : new String[]{"lite", "full"}) {
            File file = new File(GTA_ROOT, "manifest-" + variant + ".json");
            if (!file.isFile()) {
                continue;
            }
            s.manifestVariant = variant;
            try {
                CacheManifest manifest = CacheManifest.parse(
                        new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                s.manifestEntries = manifest.entries().size();
                s.manifestBytes = manifest.totalBytes();
            } catch (Exception e) {
                s.manifestError = true;
            }
            return;
        }
    }

    /** The first {@code count} lines of a block, for the one-line status row. */
    private String firstLine(String block, int count) {
        String[] lines = block.split("\n", -1);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(count, lines.length); i++) {
            if (lines[i].trim().isEmpty()) {
                continue;
            }
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append(lines[i].trim());
        }
        return out.toString();
    }

    /**
     * The last {@code maxBytes} of a file, decoded once. Seeking from the end keeps a 2 MiB log
     * from being copied into memory twice, and a partial first line is dropped so the output does
     * not start with half a timestamp.
     */
    private static String readTail(File file, int maxBytes) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            long start = Math.max(0L, length - maxBytes);
            byte[] buf = new byte[(int) (length - start)];
            raf.seek(start);
            raf.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            if (start > 0) {
                int nl = text.indexOf('\n');
                if (nl >= 0) {
                    text = text.substring(nl + 1);
                }
            }
            return text;
        }
    }

    /**
     * The newest crash block within text already in memory. Same markers as
     * {@link CrashHandler#lastCrash}, but that one re-reads the whole file and this screen has
     * already read the tail.
     */
    private static String crashFrom(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int start = text.lastIndexOf(CrashHandler.MARKER);
        if (start < 0) {
            return "";
        }
        String block = text.substring(start);
        int end = block.indexOf(CrashHandler.END);
        return end < 0 ? block.trim() : block.substring(0, end + CrashHandler.END.length()).trim();
    }

    /** "11 Feb 14:22", the phone's own zone, because a start time is read by a person. */
    private String timeText(long epochMillis) {
        return new java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault())
                .format(new java.util.Date(epochMillis));
    }

    private void reportToDiscord() {
        copyReport();
        if (!Ui.openUrl(this, Community.INVITE)) {
            showNote(getString(R.string.report_discord_missing));
        }
    }

    private void showNote(String message) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show();
    }

    private void copyReport() {
        try {
            StringBuilder text = new StringBuilder();
            text.append(getString(R.string.diag_title)).append('\n');
            for (String line : report) {
                text.append(line).append('\n');
            }
            ClipboardManager clipboard =
                    (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("report", text.toString()));
            }
            Toast.makeText(this, R.string.diag_copied, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Log.e("Diagnostics", "copy: " + e.getMessage());
        }
    }

    private void shareLog(File log) {
        try {
            if (log == null || !log.isFile()) {
                Toast.makeText(this, R.string.diag_no_log, Toast.LENGTH_SHORT).show();
                return;
            }
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".provider", log);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, getString(R.string.diag_share)));
        } catch (Exception e) {
            Log.e("Diagnostics", "share: " + e.getMessage());
        }
    }

    /** Everything the worker read, carried to the UI thread in one object. */
    private static final class Snapshot {
        String version;
        String nativeLibs = "";
        int entryPoints;
        long[] dataTree = new long[]{0, 0};
        String manifestVariant;
        boolean manifestError;
        int manifestEntries;
        long manifestBytes;
        String host;
        String address;
        boolean logPresent;
        long logLength;
        long unfinishedSince = -1L;
        String tail = "";
        boolean tailUnreadable;
        String lastCrash = "";
    }
}
