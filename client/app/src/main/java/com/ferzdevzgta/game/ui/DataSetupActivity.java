package com.ferzdevzgta.game.ui;

import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;

import com.ferzdevzgta.game.R;
import com.ferzdevzgta.game.data.CacheDownloader;
import com.ferzdevzgta.game.data.CacheManifest;
import com.ferzdevzgta.game.data.DataEndpoint;
import com.ferzdevzgta.game.servers.GameConfig;
import com.ferzdevzgta.game.servers.ServerEndpoint;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Replaces Play Asset Delivery. It works for a sideloaded APK, which the old
 * DownloaderActivity (Play Core) never did.
 *
 * Flow: read manifest-<variant>.json next to the game data -> verify the tree on
 * disk -> download only what is missing or wrong -> verify again. A player who
 * has no data at all and one who has a half-copied directory go through the same
 * screen.
 */
public class DataSetupActivity extends AppCompatActivity {

    private static final String GTA = "/storage/emulated/0/GTA";
    private static final String TAG = "DataSetup";
    /**
     * One line per sync run, then one line per file that did not make it. Beside logcat.txt so
     * the same share button carries both.
     */
    private static final String SYNC_LOG = GTA + "/logcat/data-sync.log";
    /** ~4000 runs of headroom, then the file starts over: a phone log is read for the last run. */
    private static final long SYNC_LOG_MAX_BYTES = 256 * 1024;
    /** Enough to name the cause without turning the card into a second log. */
    private static final int MAX_FAILURES_SHOWN = 5;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean(false);

    private String variant = "full";
    /** Last endpoint read from settings.ini, or {@link DataEndpoint#DEFAULT}. Display only. */
    private volatile String endpoint = DataEndpoint.DEFAULT;
    private TextView statusText;
    private TextView detail;
    private TextView sourceText;
    private TextView overallText;
    private TextView fileText;
    private LinearLayout pillSlot;
    private ProgressBar progress;
    private Button syncButton;
    private LinearLayout variantSwitch;
    private LinearLayout errorCard;
    private TextView errorCount;
    private TextView errorList;
    private Button retryButton;

    // Progress bookkeeping. Written by the worker that runs sync(), read to paint the screen.
    // Bytes, not files: one 500 MB archive must move the bar as much as 500 small ones.
    private volatile long pendingBytes;
    private volatile long completedBytes;
    private volatile long syncStartNanos;
    /** Fallback when there is no byte total to draw: the file the bar is currently inside. */
    private volatile int currentIndex;
    private volatile int currentCount;
    private volatile long currentFileDone;
    private volatile long currentFileSize;
    /** Set once CacheDownloader.Progress reports {@code onOverall(done, total)}. */
    private volatile boolean externalTotals;
    private volatile long externalDone;
    private final Map<String, Long> sizeByPath = new HashMap<>();
    private final Set<String> pendingPaths = new HashSet<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.paintWindow(this);
        // The variant is chosen before the layout so the segmented control opens on the tree the
        // user actually installed; resetting to `full` made a lite tree look 71 files broken.
        variant = initialVariant();
        setContentView(buildUi());
        Ui.applyInsets(this, findViewById(android.R.id.content));
        // Same single-thread executor as verifyOnly, so the default endpoint is on disk before the
        // first manifest fetch looks at settings.ini.
        worker.execute(this::recordEndpoint);
        chooseVariant(variant);
    }

    /** Saved choice first, then the tree that is on disk, then lite (the pack this project ships). */
    private String initialVariant() {
        String saved = DataEndpoint.readKey(new File(GTA, "SAMP/settings.ini"), "download", "variant");
        if ("full".equals(saved) || "lite".equals(saved)) {
            return saved;
        }
        if (new File(GTA, "manifest-lite.json").isFile()) {
            return "lite";
        }
        return new File(GTA, "manifest-full.json").isFile() ? "full" : "lite";
    }

    private ScrollView buildUi() {
        LinearLayout root = Ui.column(this);

        root.addView(Ui.eyebrow(this, getString(R.string.app_name)));
        Ui.gap(this, root, 6);
        root.addView(Ui.title(this, getString(R.string.data_title)));
        Ui.gap(this, root, 8);
        root.addView(Ui.body(this, getString(R.string.data_intro)));

        // Variant
        Ui.gap(this, root, 20);
        LinearLayout variantCard = Ui.card(this);
        variantCard.addView(Ui.section(this, getString(R.string.data_section_variant)));
        variantSwitch = Ui.segmented(this,
                new String[]{getString(R.string.data_variant_full), getString(R.string.data_variant_lite)},
                "lite".equals(variant) ? 1 : 0,
                index -> chooseVariant(index == 0 ? "full" : "lite"));
        variantCard.addView(variantSwitch, Ui.fill());
        root.addView(variantCard, Ui.fill(0, this));

        // Status
        Ui.gap(this, root, 12);
        LinearLayout statusCard = Ui.card(this);
        LinearLayout statusHeader = Ui.row(this);
        TextView statusLabel = Ui.section(this, getString(R.string.data_section_status));
        statusLabel.setPadding(0, 0, 0, 0);
        statusHeader.addView(statusLabel, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        pillSlot = new LinearLayout(this);
        pillSlot.setOrientation(LinearLayout.HORIZONTAL);
        statusHeader.addView(pillSlot);
        statusCard.addView(statusHeader);
        Ui.gap(this, statusCard, 8);
        statusText = Ui.body(this, getString(R.string.data_status_idle));
        statusCard.addView(statusText);

        // Overall line. Percent of the bytes this run has to move, how far along, and the average
        // speed since the run started, so one screenshot says what is happening and why it is slow.
        overallText = Ui.body(this, "");
        overallText.setTextColor(Ui.TEXT);
        overallText.setTextSize(16f);
        overallText.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        overallText.setVisibility(View.GONE);
        statusCard.addView(overallText, Ui.fill(6, this));

        progress = Ui.progress(this);
        statusCard.addView(progress);
        // Which file the current MB belongs to. Wraps rather than truncates: long paths are common.
        fileText = Ui.mono(this, "");
        fileText.setVisibility(View.GONE);
        statusCard.addView(fileText);
        detail = Ui.mono(this, "");
        statusCard.addView(detail);
        // Where the data comes from. Shown as the URL itself so it reads the same in both locales.
        Ui.gap(this, statusCard, 6);
        sourceText = Ui.mono(this, "");
        sourceText.setAlpha(0.75f);
        statusCard.addView(sourceText);
        root.addView(statusCard, Ui.fill());

        // Failure panel. Hidden until a sync ends short: it names the count, the first paths with
        // their reason, and the one action that helps. Never reused for the "nothing to do" state.
        Ui.gap(this, root, 12);
        errorCard = Ui.card(this);
        errorCard.setVisibility(View.GONE);
        errorCard.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        TextView errorTitle = Ui.body(this, getString(R.string.data_error_title));
        errorTitle.setTextColor(Ui.ERR);
        errorTitle.setTextSize(15f);
        errorTitle.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        errorCard.addView(errorTitle);
        Ui.gap(this, errorCard, 6);
        errorCount = Ui.body(this, "");
        errorCount.setTextColor(Ui.TEXT);
        errorCard.addView(errorCount);
        Ui.gap(this, errorCard, 6);
        errorList = Ui.mono(this, "");
        errorList.setTextIsSelectable(true);
        errorCard.addView(errorList);
        Ui.gap(this, errorCard, 6);
        errorCard.addView(Ui.label(this, getString(R.string.data_error_hint)));
        Ui.gap(this, errorCard, 12);
        retryButton = Ui.button(this, getString(R.string.data_action_retry), Ui.SECONDARY, R.drawable.ic_refresh);
        retryButton.setOnClickListener(v -> sync());
        errorCard.addView(retryButton, Ui.fill());
        root.addView(errorCard, Ui.fill());

        // Primary action
        Ui.gap(this, root, 16);
        syncButton = Ui.button(this, getString(R.string.data_action_sync), Ui.PRIMARY, R.drawable.ic_download);
        root.addView(syncButton, Ui.fill());

        // Secondary actions, two per row so nothing is narrower than a thumb
        Ui.gap(this, root, 8);
        LinearLayout rowA = Ui.row(this);
        Button verifyButton = Ui.button(this, getString(R.string.data_action_verify), Ui.SECONDARY, R.drawable.ic_check);
        Button logButton = Ui.button(this, getString(R.string.data_action_share_log), Ui.SECONDARY, R.drawable.ic_log);
        rowA.addView(verifyButton, Ui.weight(this, 1f, 8f));
        rowA.addView(logButton, Ui.weight(this, 1f, 0f));
        root.addView(rowA, Ui.fill());

        Ui.gap(this, root, 8);
        LinearLayout rowB = Ui.row(this);
        Button serversButton = Ui.button(this, getString(R.string.home_action_server), Ui.SECONDARY, R.drawable.ic_server);
        Button settingsButton = Ui.button(this, getString(R.string.home_action_settings), Ui.SECONDARY, R.drawable.ic_settings);
        rowB.addView(serversButton, Ui.weight(this, 1f, 8f));
        rowB.addView(settingsButton, Ui.weight(this, 1f, 0f));
        root.addView(rowB, Ui.fill());

        // Play
        Ui.gap(this, root, 20);
        Button playButton = Ui.button(this, getString(R.string.data_action_play), Ui.PRIMARY, R.drawable.ic_play);
        root.addView(playButton, Ui.fill());

        // Language, reachable on the first run before any data exists
        Ui.gap(this, root, 20);
        LinearLayout languageCard = Ui.card(this);
        languageCard.addView(Ui.section(this, getString(R.string.settings_section_language)));
        languageCard.addView(Ui.languageSwitch(this), Ui.fill());
        Ui.gap(this, languageCard, 8);
        languageCard.addView(Ui.label(this, getString(R.string.language_note)));
        root.addView(languageCard, Ui.fill());

        verifyButton.setOnClickListener(v -> verifyOnly());
        logButton.setOnClickListener(v -> shareLog());
        serversButton.setOnClickListener(v ->
                startActivity(new Intent(this, ServerBrowserActivity.class)));
        settingsButton.setOnClickListener(v ->
                startActivity(new Intent(this, UiSettingsActivity.class)));
        syncButton.setOnClickListener(v -> sync());
        playButton.setOnClickListener(v -> play());

        return Ui.scroll(this, root);
    }

    private void play() {
        try {
            GameConfig.ensureSettings();
        } catch (IOException failure) {
            setStatus(getString(R.string.servers_write_failed, failure.getMessage()), Ui.ERR, 0, 0);
            return;
        }
        ServerEndpoint target = GameConfig.readServer();
        if (target == null || "127.0.0.1".equals(target.host())) {
            // No server chosen yet: pick one instead of booting into a dead connection.
            startActivity(new Intent(this, ServerBrowserActivity.class));
            return;
        }
        startActivity(new Intent(this, com.ferzdevzgta.game.SAMP.class));
        finish();
    }

    private void chooseVariant(String v) {
        variant = v;
        // Persist the choice so the next launch opens on the same tree instead of reverting and
        // reporting a lite install as 71 missing files.
        worker.execute(() -> {
            try {
                DataEndpoint.writeKey(new File(GTA, "SAMP/settings.ini"), "download", "variant", v);
            } catch (IOException ignored) {
                // a read-only tree only costs the selection, never the download
            }
        });
        refreshSource();
        verifyOnly();
    }

    private File manifestFile() {
        return new File(GTA, "manifest-" + variant + ".json");
    }

    private File settingsIni() {
        return new File(GTA, "SAMP/settings.ini");
    }

    /**
     * Stores the default endpoint in settings.ini the first time the screen runs, so the native
     * client and every tool that reads that file see the same address the downloader used.
     * Worker thread; a failure only means the value stays in memory for this session.
     */
    private void recordEndpoint() {
        File ini = settingsIni();
        try {
            if (DataEndpoint.readFrom(ini) == null) {
                DataEndpoint.writeTo(ini, DataEndpoint.DEFAULT);
            }
        } catch (IOException | IllegalArgumentException failure) {
            Log.w(TAG, "cannot store [download] url: " + failure.getMessage());
        }
        endpoint = endpointOnDisk();
        ui.post(this::refreshSource);
    }

    /**
     * The endpoint to download from: the {@code [download] url} override when it is usable, the
     * shipped default otherwise. Never null and never throws, so the screen always has an address
     * to show. Worker thread — it reads settings.ini.
     */
    private String endpointOnDisk() {
        String stored = DataEndpoint.readFrom(settingsIni());
        if (stored != null) {
            try {
                return DataEndpoint.normalize(stored);
            } catch (IllegalArgumentException unusable) {
                Log.w(TAG, "ignoring [download] url: " + unusable.getMessage());
            }
        }
        return DataEndpoint.DEFAULT;
    }

    /** Footer line under the status: the directory the next file is fetched from. */
    private void refreshSource() {
        if (sourceText == null) {
            return;
        }
        String shown;
        try {
            shown = DataEndpoint.baseUrl(endpoint, variant);
        } catch (IllegalArgumentException unusable) {
            shown = DataEndpoint.DEFAULT;
        }
        sourceText.setText(shown);
    }

    /**
     * The manifest for the current variant, from disk when it is there and from the endpoint when
     * it is not. A file that does not parse is replaced once, so a truncated copy heals itself
     * instead of blocking the screen until the user deletes it by hand.
     */
    private CacheManifest readManifest() throws IOException {
        endpoint = endpointOnDisk();
        ui.post(this::refreshSource);
        File f = manifestFile();
        if (!f.isFile() || f.length() == 0) {
            DataEndpoint.fetchManifest(endpoint, variant, f);
        }
        try {
            return parseManifest(f);
        } catch (IllegalArgumentException broken) {
            DataEndpoint.fetchManifest(endpoint, variant, f);
            try {
                return parseManifest(f);
            } catch (IllegalArgumentException stillBroken) {
                throw new IOException(DataEndpoint.manifestUrl(endpoint, variant)
                        + " is not a valid manifest: " + stillBroken.getMessage(), stillBroken);
            }
        }
    }

    private static CacheManifest parseManifest(File f) throws IOException {
        byte[] raw = Files.readAllBytes(f.toPath());
        return CacheManifest.parse(new String(raw, StandardCharsets.UTF_8));
    }

    private void verifyOnly() {
        if (busy.get()) {
            return;
        }
        hideFailures();
        resetOverall();
        setStatus(getString(R.string.data_status_checking), Ui.MUTED, Ui.MUTED, 0);
        worker.execute(() -> {
            try {
                CacheManifest m = readManifest();
                java.util.List<String> problems = m.verify(new File(GTA));
                int total = m.entries().size();
                String text = problems.isEmpty()
                        ? getString(R.string.data_status_ok, total, megabytes(m.totalBytes()))
                        : getString(R.string.data_status_broken, problems.size(), total);
                StringBuilder sb = new StringBuilder();
                int shown = 0;
                for (String p : problems) {
                    if (shown++ == 40) {
                        sb.append("… ").append(problems.size() - 40).append(" more\n");
                        break;
                    }
                    sb.append(p).append('\n');
                }
                final boolean clean = problems.isEmpty();
                ui.post(() -> {
                    setStatus(text, clean ? Ui.OK : Ui.ERR, clean ? Ui.OK : Ui.ERR,
                            clean ? 1000 : 0);
                    setDetail(sb.length() == 0 ? "" : sb.toString());
                    syncButton.setEnabled(true);
                });
            } catch (Exception ex) {
                ui.post(() -> {
                    // The message names the manifest URL and the HTTP status; never a stacktrace.
                    setStatus(getString(R.string.data_status_failed), Ui.ERR, Ui.ERR, 0);
                    setDetail(ex.getMessage() == null ? ex.toString() : ex.getMessage());
                    syncButton.setEnabled(true);
                });
            }
        });
    }

    private void sync() {
        if (!busy.compareAndSet(false, true)) {
            return;
        }
        syncButton.setEnabled(false);
        retryButton.setEnabled(false);
        hideFailures();
        resetOverall();
        setDetail("");
        setStatus(getString(R.string.data_status_prepare), Ui.MUTED, Ui.MUTED, 0);

        worker.execute(() -> {
            try {
                // Read the override once, on this thread, so a change made in settings.ini while
                // the app was open is picked up on the next Sync instead of after a restart.
                endpoint = endpointOnDisk();
                final String base = endpoint;
                ui.post(this::refreshSource);
                CacheManifest m = readManifest();
                File root = new File(GTA);
                List<String> missing = m.verify(root);
                if (missing.isEmpty()) {
                    appendSyncLog("nothing_to_do", base, null, new ArrayList<>());
                    ui.post(() -> {
                        setStatus(getString(R.string.data_status_nothing_to_do, m.entries().size()),
                                Ui.OK, Ui.OK, 1000);
                        done();
                    });
                    return;
                }
                // Which bytes this run actually owes. Already-valid files are excluded, so 100%
                // means "the missing part is on disk", not "the whole manifest was fetched".
                prepareTotals(m, missing);
                syncStartNanos = System.nanoTime();
                CacheDownloader downloader = new CacheDownloader(
                        DataEndpoint.baseUrl(base, variant), m, root, Thread::sleep);
                CacheDownloader.Result result = downloader.sync(progressAdapter());
                List<String> after = m.verify(root);
                final boolean clean = after.isEmpty() && result.ok();
                appendSyncLog(clean ? "ok" : "partial", base, result, after);
                ui.post(() -> {
                    if (clean) {
                        setStatus(getString(R.string.data_status_done, result.summary()),
                                Ui.OK, Ui.OK, 1000);
                        // Every byte arrived; the last onOverall may lag by up to 1 MB.
                        externalDone = pendingBytes;
                        publishOverall(pendingBytes);
                        hideFailures();
                    } else {
                        setStatus(getString(R.string.data_status_partial, result.summary(), after.size()),
                                Ui.ERR, Ui.ERR, 0);
                        // The bar keeps the truth: the bytes that did land, not 100%.
                        publishOverall(stoppedBytes());
                        showFailures(result.failures, after);
                    }
                    done();
                });
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                ui.post(() -> {
                    setStatus(getString(R.string.data_status_cancelled), Ui.MUTED, Ui.MUTED, 0);
                    done();
                });
            } catch (Exception ex) {
                final String message = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                // The message names the manifest URL and the HTTP status; never a stacktrace.
                appendSyncLog("failed: " + message, endpoint, null, new ArrayList<>());
                ui.post(() -> {
                    setStatus(getString(R.string.data_status_failed), Ui.ERR, Ui.ERR, 0);
                    setDetail("");
                    showFatalFailure(message);
                    done();
                });
            }
        });
    }

    private void done() {
        busy.set(false);
        syncButton.setEnabled(true);
        if (retryButton != null) {
            retryButton.setEnabled(true);
        }
        if (variantSwitch != null) {
            variantSwitch.setAlpha(1f);
        }
    }

    /**
     * Sums the bytes of the files this run has to fetch, so the bar can be drawn against real
     * work instead of a file count. Worker thread.
     */
    private void prepareTotals(CacheManifest m, List<String> missing) {
        sizeByPath.clear();
        pendingPaths.clear();
        completedBytes = 0;
        pendingBytes = 0;
        for (CacheManifest.Entry entry : m.entries()) {
            sizeByPath.put(entry.path, entry.size);
        }
        for (String problem : missing) {
            String path = pathOfProblem(problem);
            Long size = sizeByPath.get(path);
            if (size != null) {
                pendingPaths.add(path);
                pendingBytes += size;
            }
        }
        // A manifest of only empty files has no bytes to draw. publishOverall() falls back to
        // "file i of n" then, which is the same fallback used before a byte total exists.
        currentIndex = 0;
        currentCount = missing.size();
        currentFileDone = 0;
        currentFileSize = 0;
        externalTotals = false;
        externalDone = 0;
    }

    /**
     * {@link CacheDownloader.Progress}, built as a proxy rather than as an implementation.
     *
     * <p>That interface is still being extended by another lane. A proxy keeps this file
     * compiling when a new method is added, routes the four callbacks that exist today, and
     * already consumes {@code onTotalProgress(done, total)} if that is the shape that lands.
     * Unknown callbacks are ignored rather than fatal.
     */
    private CacheDownloader.Progress progressAdapter() {
        return (CacheDownloader.Progress) Proxy.newProxyInstance(
                CacheDownloader.Progress.class.getClassLoader(),
                new Class<?>[]{CacheDownloader.Progress.class},
                (proxy, method, args) -> dispatchProgress(proxy, method.getName(), args));
    }

    private Object dispatchProgress(Object proxy, String name, Object[] args) {
        try {
            // Object methods are proxied too; returning null for hashCode() would throw.
            if ("toString".equals(name)) {
                return TAG + ".Progress";
            }
            if ("hashCode".equals(name)) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(name)) {
                return proxy == (args == null ? null : args[0]);
            }
            if (args == null || args.length == 0) {
                return null;
            }
            switch (name) {
                case "onFileStart":
                    if (args.length >= 3) {
                        onFileStart((String) args[0], ((Number) args[1]).intValue(),
                                ((Number) args[2]).intValue());
                    }
                    break;
                case "onFileProgress":
                    if (args.length >= 3) {
                        onFileProgress((String) args[0], ((Number) args[1]).longValue(),
                                ((Number) args[2]).longValue());
                    }
                    break;
                case "onFileDone":
                    if (args.length >= 2) {
                        onFileDone((String) args[0], Boolean.TRUE.equals(args[1]));
                    }
                    break;
                case "onStatus":
                    final String note = String.valueOf(args[0]);
                    ui.post(() -> setDetail(note));
                    break;
                case "onOverall":
                case "onTotalProgress":
                    // The downloader reports package-wide progress itself; that total wins over
                    // the manifest estimate below.
                    if (args.length >= 2) {
                        onOverall(((Number) args[0]).longValue(),
                                ((Number) args[1]).longValue());
                    }
                    break;
                default:
                    break;
            }
        } catch (RuntimeException ignored) {
            // Bookkeeping for the screen must never abort a transfer that is going fine.
        }
        return null;
    }

    private void onFileStart(String path, int index, int count) {
        currentIndex = index;
        currentCount = count;
        currentFileDone = 0;
        currentFileSize = 0;
        final String line = getString(R.string.data_progress_current, path);
        final String statusLine = getString(R.string.data_status_file, index, count);
        ui.post(() -> {
            fileText.setText(line);
            fileText.setVisibility(View.VISIBLE);
            setStatus(statusLine, Ui.TEXT, Ui.ACCENT, -1);
        });
        publishOverall(completedBytes);
    }

    private void onFileProgress(String path, long done, long size) {
        if (size <= 0) {
            return;
        }
        currentFileDone = done;
        currentFileSize = size;
        publishOverall(completedBytes + done);
    }

    private void onFileDone(String path, boolean downloaded) {
        currentFileDone = 0;
        currentFileSize = 0;
        if (!downloaded || !pendingPaths.contains(path)) {
            return;
        }
        Long size = sizeByPath.get(path);
        if (size != null) {
            completedBytes += size;
        }
        publishOverall(completedBytes);
    }

    /**
     * Package-wide progress from the downloader: {@code done/total} over the whole manifest,
     * including files that were already valid. It replaces the local estimate the moment it
     * arrives, so a resumed run starts at the right percentage instead of near zero.
     */
    private void onOverall(long done, long total) {
        if (total <= 0) {
            return;
        }
        externalTotals = true;
        externalDone = done;
        pendingBytes = total;
        publishOverall(done);
    }

    /** Bytes to show if the run stops here: the downloader's own count when it reported one. */
    private long stoppedBytes() {
        return externalTotals ? externalDone : completedBytes;
    }

    /**
     * The one line the screen exists for: {@code 42% · 283.4 MB / 673.0 MB · 2.4 MB/s}. Speed is
     * the average since the run started, so it does not jitter with every chunk. With no byte
     * total to draw it reports {@code 42% · file 340 / 812} instead of a stuck bar.
     */
    private void publishOverall(long doneBytes) {
        if (pendingBytes <= 0) {
            int count = Math.max(1, currentCount);
            int index = Math.max(1, Math.min(currentIndex, count));
            long portion = currentFileSize > 0
                    ? Math.min(1000, currentFileDone * 1000 / currentFileSize) : 0;
            int permille = (int) Math.min(1000, ((index - 1) * 1000 + portion) / count);
            paint(getString(R.string.data_progress_files, permille / 10, index, count), permille);
            return;
        }
        long total = pendingBytes;
        // Once the downloader reports its own total, its byte count is the only one that includes
        // files already valid, so the local per-file arithmetic must not override it.
        long done = Math.max(0, Math.min(externalTotals ? externalDone : doneBytes, total));
        int permille = (int) Math.min(1000, done * 1000 / total);
        long seconds = Math.max(0, (System.nanoTime() - syncStartNanos) / 1_000_000_000L);
        final String line = seconds < 1 || done < (1 << 20)
                ? getString(R.string.data_progress_overall_nospeed, permille / 10,
                        megabytes(done), megabytes(total))
                : getString(R.string.data_progress_overall, permille / 10,
                        megabytes(done), megabytes(total), rate(done, seconds));
        paint(line, permille);
    }

    private void paint(String line, int permille) {
        ui.post(() -> {
            if (overallText == null || progress == null) {
                return;
            }
            overallText.setText(line);
            overallText.setVisibility(View.VISIBLE);
            progress.setProgress(permille);
            progress.setContentDescription(getString(R.string.data_progress_bar, permille / 10));
        });
    }

    private void resetOverall() {
        if (overallText != null) {
            overallText.setText("");
            overallText.setVisibility(View.GONE);
        }
        if (fileText != null) {
            fileText.setText("");
            fileText.setVisibility(View.GONE);
        }
    }

    /** Hidden by default; shown only when a run ends with files it could not fetch. */
    private void showFailures(List<String> failures, List<String> unfinished) {
        Map<String, String> rows = new LinkedHashMap<>();
        for (String failure : failures) {
            rows.put(pathOfFailure(failure), failure);
        }
        for (String problem : unfinished) {
            String path = pathOfProblem(problem);
            if (!rows.containsKey(path)) {
                rows.put(path, path + ": " + reasonOfProblem(problem));
            }
        }
        StringBuilder text = new StringBuilder();
        int shown = 0;
        for (String row : rows.values()) {
            if (shown == MAX_FAILURES_SHOWN) {
                break;
            }
            text.append(row).append('\n');
            shown++;
        }
        if (rows.size() > shown) {
            text.append(getString(R.string.data_error_more, rows.size() - shown));
        } else if (text.length() > 0) {
            text.setLength(text.length() - 1);
        }
        int count = rows.size();
        errorCount.setText(getResources().getQuantityString(R.plurals.data_error_count, count, count));
        errorList.setText(text.toString());
        errorList.setVisibility(text.length() == 0 ? View.GONE : View.VISIBLE);
        errorCard.setVisibility(View.VISIBLE);
    }

    private void hideFailures() {
        if (errorCard != null) {
            errorCard.setVisibility(View.GONE);
        }
    }

    /**
     * A run that never reached the files (manifest missing, endpoint unreachable) still gets the
     * same panel: one reason, the same button. Otherwise the player sees "Failed" and nothing else.
     */
    private void showFatalFailure(String reason) {
        errorCount.setText(getString(R.string.data_error_manifest));
        errorList.setText(reason == null ? "" : reason);
        errorList.setVisibility(reason == null || reason.isEmpty() ? View.GONE : View.VISIBLE);
        errorCard.setVisibility(View.VISIBLE);
    }

    /**
     * CacheManifest.verify() prefixes each problem with its cause ({@code missing}, {@code size},
     * {@code sha256}); strip it so the path can be counted and de-duplicated.
     */
    private static String pathOfProblem(String problem) {
        if (problem.startsWith("missing ")) {
            return problem.substring("missing ".length());
        }
        if (problem.startsWith("sha256 ")) {
            return problem.substring("sha256 ".length());
        }
        if (problem.startsWith("size ")) {
            String rest = problem.substring("size ".length());
            int cut = rest.lastIndexOf(" (");
            return cut > 0 ? rest.substring(0, cut) : rest;
        }
        return problem;
    }

    /** "path: reason" as produced by the downloader. */
    private static String pathOfFailure(String failure) {
        int sep = failure.indexOf(": ");
        return sep > 0 ? failure.substring(0, sep) : failure;
    }

    /** The cause in words a player can act on, not the raw verify prefix. */
    private String reasonOfProblem(String problem) {
        if (problem.startsWith("missing ")) {
            return getString(R.string.data_error_reason_missing);
        }
        if (problem.startsWith("sha256 ")) {
            return getString(R.string.data_error_reason_hash);
        }
        if (problem.startsWith("size ")) {
            int open = problem.indexOf(" (");
            if (open >= 0 && problem.endsWith(")")) {
                return problem.substring(open + 2, problem.length() - 1);
            }
        }
        return problem;
    }

    /**
     * Appends one line per run plus one line per failure to {@code GTA/logcat/data-sync.log}.
     * Worker thread only: it opens a file. A log that cannot be written never fails the sync.
     */
    private void appendSyncLog(String outcome, String endpointUsed, CacheDownloader.Result result,
                               List<String> unfinished) {
        File log = new File(SYNC_LOG);
        try {
            File dir = log.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                Log.w(TAG, "cannot create " + dir);
                return;
            }
            if (log.isFile() && log.length() > SYNC_LOG_MAX_BYTES && !log.delete()) {
                Log.w(TAG, "cannot trim " + log);
            }
            StringBuilder text = new StringBuilder();
            text.append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.ROOT).format(new Date()));
            text.append(" | variant=").append(variant);
            text.append(" | endpoint=").append(endpointUsed == null ? "?" : endpointUsed);
            text.append(" | result=").append(outcome);
            if (result != null) {
                text.append(" | downloaded=").append(result.downloaded);
                text.append(" | skipped=").append(result.skipped);
                text.append(" | bytes=").append(megabytes(result.bytes));
                text.append(" | failures=").append(result.failures.size());
            }
            text.append('\n');
            if (result != null) {
                for (String failure : result.failures) {
                    text.append("  fail ").append(failure).append('\n');
                }
            }
            if (unfinished != null) {
                for (String problem : unfinished) {
                    text.append("  left ").append(problem).append('\n');
                }
            }
            try (BufferedWriter out = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(log, true), StandardCharsets.UTF_8))) {
                out.write(text.toString());
            }
        } catch (IOException | RuntimeException failure) {
            Log.w(TAG, "cannot write " + SYNC_LOG + ": " + failure.getMessage());
        }
    }

    /** Bytes over seconds since the run started, one decimal above 1 MB/s. */
    private static String rate(long bytes, long seconds) {
        double mbps = bytes / 1048576.0 / Math.max(1, seconds);
        return String.format(Locale.ROOT, mbps < 1 ? "%.2f MB/s" : "%.1f MB/s", mbps);
    }

    /**
     * One status line plus one badge. The badge word comes from the tone, so the text can stay
     * a full sentence with numbers in it.
     */
    private void setStatus(String text, int textColour, int tone, int permille) {
        if (statusText != null) {
            statusText.setText(text);
            statusText.setTextColor(textColour);
        }
        if (pillSlot != null) {
            pillSlot.removeAllViews();
            pillSlot.addView(Ui.pill(this, toneWord(tone), tone));
        }
        if (progress != null && permille >= 0) {
            progress.setProgress(permille);
        }
    }

    private String toneWord(int tone) {
        if (tone == Ui.OK) {
            return getString(R.string.data_state_ok);
        }
        if (tone == Ui.ERR) {
            return getString(R.string.data_state_error);
        }
        if (tone == Ui.MUTED) {
            return getString(R.string.data_state_idle);
        }
        return getString(R.string.data_state_work);
    }

    private void setDetail(String text) {
        if (detail != null) {
            detail.setText(text == null ? "" : text);
        }
    }

    /**
     * Shares the engine log and the sync log together. Either one is enough to send on its own,
     * so a phone that has never run the game can still share why the download failed.
     */
    private void shareLog() {
        List<Uri> attachments = new ArrayList<>();
        addShareFile(attachments, new File(GTA, "logcat.txt"));
        addShareFile(attachments, new File(SYNC_LOG));
        if (attachments.isEmpty()) {
            Toast.makeText(this, R.string.data_no_log, Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            if (attachments.size() == 1) {
                send.putExtra(Intent.EXTRA_STREAM, attachments.get(0));
            } else {
                send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(attachments));
            }
            send.putExtra(Intent.EXTRA_SUBJECT, "SA-MP FerzDevZ log");
            send.putExtra(Intent.EXTRA_TEXT, header());
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, getString(R.string.data_action_share_log)));
        } catch (Exception ex) {
            Toast.makeText(this, ex.getMessage() == null ? "share failed" : ex.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    /** Adds a file that exists; a missing or unreadable one is skipped, never fatal. */
    private void addShareFile(List<Uri> into, File file) {
        if (file == null || !file.isFile() || file.length() == 0) {
            return;
        }
        try {
            into.add(FileProvider.getUriForFile(this, getPackageName() + ".provider", file));
        } catch (Exception ex) {
            Log.w(TAG, "cannot share " + file.getName() + ": " + ex.getMessage());
        }
    }

    private String header() {
        return String.format(Locale.ROOT,
                "app %s | android %d | %s %s | abi %s",
                appVersion(), android.os.Build.VERSION.SDK_INT,
                android.os.Build.MANUFACTURER, android.os.Build.MODEL,
                android.os.Build.SUPPORTED_ABIS.length > 0 ? android.os.Build.SUPPORTED_ABIS[0] : "?");
    }

    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private static String megabytes(long bytes) {
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.shutdownNow();
        ui.removeCallbacksAndMessages(null);
    }
}
