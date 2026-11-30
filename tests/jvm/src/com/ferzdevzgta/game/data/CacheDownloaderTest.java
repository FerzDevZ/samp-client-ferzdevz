package com.ferzdevzgta.game.data;

import com.ferzdevzgta.game.Check;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Download, resume, skip, retry, corruption. Against a real HTTP server. */
public final class CacheDownloaderTest {

    private static final class Recorder implements CacheDownloader.Progress {
        final List<String> events = new ArrayList<>();
        int overallEvents;
        long lastOverallDone = -1;
        long lastOverallTotal = -1;

        public void onFileStart(String path, int index, int count) {
            events.add("start " + path + " " + index + "/" + count);
        }

        public void onFileProgress(String path, long done, long size) {
            events.add("progress " + path + " " + done + "/" + size);
        }

        public void onFileDone(String path, boolean downloaded) {
            events.add("done " + path + (downloaded ? " downloaded" : " skipped"));
        }

        public void onOverall(long doneBytes, long totalBytes) {
            overallEvents++;
            lastOverallDone = doneBytes;
            lastOverallTotal = totalBytes;
        }

        public void onStatus(String message) {
            events.add("status " + message);
        }
    }

    private static final CacheDownloader.Sleeper NO_SLEEP = millis -> { };

    public static void run() throws Exception {
        File serverRoot = Fixture.tempDir("srv");
        File local = Fixture.tempDir("dst");
        Fixture.write(serverRoot, "data/handling.cfg", Fixture.bytes(200_000, 7));
        Fixture.write(serverRoot, "audio/radio/x.ogg", Fixture.bytes(120_000, 9));
        // Larger than one MiB so the overall-progress cadence is observable.
        Fixture.write(serverRoot, "big/gta3.img", Fixture.bytes(3 * 1024 * 1024 + 512 * 1024, 11));
        String[] paths = {"data/handling.cfg", "audio/radio/x.ogg"};
        byte[] handling = Fixture.bytes(200_000, 7);

        try (Fixture.Server srv = new Fixture.Server(serverRoot)) {
            CacheManifest m = CacheManifest.parse(Fixture.manifestFor(serverRoot, paths));

            // 1. cold run downloads both
            Recorder rec = new Recorder();
            CacheDownloader d = new CacheDownloader(srv.baseUrl(), m, local, NO_SLEEP);
            CacheDownloader.Result r = d.sync(rec);
            Check.ok("cold run succeeds: " + r.summary(), r.ok());
            Check.eq("cold run downloaded", 2, r.downloaded);
            Check.eq("cold run skipped nothing", 0, r.skipped);
            Check.eq("bytes transferred", 320_000L, r.bytes);
            Check.ok("tree verifies after download", m.isComplete(local));
            Check.eq("two HTTP requests for two files", 2, srv.requests.get());
            Check.eq("no .part files left behind", 0, partFiles(local));
            Check.eq("overall progress ends at the package size", 320_000L, rec.lastOverallDone);
            Check.eq("overall progress reports the package total", 320_000L, rec.lastOverallTotal);
            Check.ok("overall progress fires for each finished file", rec.overallEvents >= 2);

            // 2. warm run touches nothing
            srv.requests.set(0);
            Recorder warm = new Recorder();
            CacheDownloader.Result r2 = new CacheDownloader(srv.baseUrl(), m, local, NO_SLEEP).sync(warm);
            Check.eq("warm run downloaded nothing", 0, r2.downloaded);
            Check.eq("warm run skipped both", 2, r2.skipped);
            Check.eq("warm run made no requests", 0, srv.requests.get());
            Check.eq("warm overall progress still reaches the total", 320_000L, warm.lastOverallDone);

            // 3. interrupted transfer resumes instead of restarting
            File half = new File(local, "data/handling.cfg");
            byte[] full = Files.readAllBytes(half.toPath());
            Files.write(new File(local, "data/handling.cfg.part").toPath(),
                    java.util.Arrays.copyOfRange(full, 0, 50_000));
            Files.delete(half.toPath());
            srv.requests.set(0);
            srv.ranged.set(0);
            CacheDownloader.Result r3 = new CacheDownloader(srv.baseUrl(), m, local, NO_SLEEP).sync(new Recorder());
            Check.eq("resume downloaded the one broken file", 1, r3.downloaded);
            Check.eq("resume used a Range request", 1, srv.ranged.get());
            Check.eq("resume transferred only the tail", 150_000L, r3.bytes);
            Check.ok("resumed file verifies", m.isComplete(local));

            // 4. a corrupted response is retried, then reported, never kept
            Files.delete(new File(local, "audio/radio/x.ogg").toPath());
            srv.corrupt = true;
            srv.requests.set(0);
            Recorder bad = new Recorder();
            CacheDownloader.Result r4 = new CacheDownloader(srv.baseUrl(), m, local, NO_SLEEP).sync(bad);
            Check.eq("attempts equal the retry budget", CacheDownloader.MAX_ATTEMPTS, srv.requests.get());
            Check.ok("corrupt file reported as failure", !r4.ok());
            Check.eq("one failure recorded", 1, r4.failures.size());
            Check.ok("failure names the file", r4.failures.get(0).contains("x.ogg"));
            Check.ok("no corrupt file left on disk", !new File(local, "audio/radio/x.ogg").isFile());
            Check.ok("retry was recorded", bad.events.stream().anyMatch(e -> e.startsWith("status retry")));
            srv.corrupt = false;

            // 5. overall progress ticks at least once per MiB on a large file
            File bigLocal = Fixture.tempDir("big");
            CacheManifest bigm = CacheManifest.parse(
                    Fixture.manifestFor(serverRoot, new String[]{"big/gta3.img"}));
            Recorder bigRec = new Recorder();
            srv.requests.set(0);
            CacheDownloader.Result rb = new CacheDownloader(srv.baseUrl(), bigm, bigLocal, NO_SLEEP).sync(bigRec);
            Check.ok("large file downloads", rb.ok() && bigm.isComplete(bigLocal));
            long bigSize = new File(serverRoot, "big/gta3.img").length();
            Check.eq("overall progress reaches the large file size", bigSize, bigRec.lastOverallDone);
            Check.ok("overall progress fires at least once per MiB: " + bigRec.overallEvents,
                    bigRec.overallEvents >= (int) (bigSize / (1024 * 1024)));

            // 6. a .part already at full size is renamed, not downloaded again
            File partLocal = Fixture.tempDir("part");
            CacheManifest one = CacheManifest.parse(Fixture.manifestFor(serverRoot, new String[]{paths[0]}));
            Fixture.write(partLocal, "data/handling.cfg.part", handling);
            srv.requests.set(0);
            srv.ranged.set(0);
            CacheDownloader.Result rp = new CacheDownloader(srv.baseUrl(), one, partLocal, NO_SLEEP)
                    .sync(new Recorder());
            Check.eq("full .part made no HTTP request", 0, srv.requests.get());
            Check.eq("full .part counted as completed", 1, rp.downloaded);
            Check.ok("full .part renamed and verifies", one.isComplete(partLocal));
            Check.eq("full .part leaves no .part file", 0, partFiles(partLocal));

            // 7. a 200 answer to Range means the server ignored it: restart from byte 0
            File restartLocal = Fixture.tempDir("restart");
            Fixture.write(restartLocal, "data/handling.cfg.part",
                    java.util.Arrays.copyOfRange(handling, 0, 50_000));
            srv.ignoreRange = true;
            srv.requests.set(0);
            srv.ranged.set(0);
            CacheDownloader.Result rr = new CacheDownloader(srv.baseUrl(), one, restartLocal, NO_SLEEP)
                    .sync(new Recorder());
            Check.eq("ignored Range: one request", 1, srv.requests.get());
            Check.eq("ignored Range: server honoured nothing", 0, srv.ranged.get());
            Check.eq("ignored Range: whole body transferred", 200_000L, rr.bytes);
            Check.ok("ignored Range: truncated and rewritten, file verifies", one.isComplete(restartLocal));
            Check.eq("ignored Range: no .part left", 0, partFiles(restartLocal));
            srv.ignoreRange = false;

            // 8. 404 fails fast with the status code in the message
            File missing = Fixture.tempDir("missing");
            CacheManifest m404 = CacheManifest.parse(Fixture.manifestFor(serverRoot, new String[]{paths[0]}));
            Files.deleteIfExists(new File(missing, "data/handling.cfg").toPath());
            srv.requests.set(0);
            java.nio.file.Files.deleteIfExists(new File(serverRoot, "data/handling.cfg").toPath());
            CacheDownloader.Result r5 = new CacheDownloader(srv.baseUrl(), m404, missing, NO_SLEEP).sync(new Recorder());
            Check.ok("404 reported", !r5.ok());
            Check.ok("404 mentions the code", r5.failures.get(0).contains("404"));
        }

        // 9. retry budget is big enough for a slow multi-hundred-MB transfer
        Check.eq("five attempts", 5, CacheDownloader.MAX_ATTEMPTS);

        // 10. backoff grows and stays jittered
        long b1 = CacheDownloader.backoffMillis(1);
        long b2 = CacheDownloader.backoffMillis(2);
        long b3 = CacheDownloader.backoffMillis(3);
        Check.ok("backoff grows: " + b1 + " < " + b2 + " < " + b3, b1 < b2 && b2 < b3);
        Check.ok("backoff has jitter", b3 >= 2000 && b3 < 2250);
        long min = Long.MAX_VALUE;
        for (int i = 0; i < 50; i++) {
            min = Math.min(min, CacheDownloader.backoffMillis(1));
        }
        Check.ok("jitter varies across calls", min < 750);
        long capped = CacheDownloader.backoffMillis(20);
        Check.ok("backoff is capped: " + capped,
                capped < CacheDownloader.BACKOFF_CAP_MILLIS + 250);

        // 11. read timeout grows with the file, so a 270 MB transfer is not cut at 30 s
        Check.eq("small file keeps the short read timeout", 60_000,
                CacheDownloader.readTimeoutMillis(CacheDownloader.LARGE_FILE_BYTES - 1));
        Check.eq("large file gets the long read timeout", 120_000,
                CacheDownloader.readTimeoutMillis(CacheDownloader.LARGE_FILE_BYTES));
        Check.ok("large timeout is longer than small",
                CacheDownloader.READ_TIMEOUT_MILLIS_LARGE > CacheDownloader.READ_TIMEOUT_MILLIS);

        // 12. path encoding keeps the separators but escapes the rest
        Check.eq("encode keeps slashes", "data/handling.cfg", CacheDownloader.encodePath("data/handling.cfg"));
        Check.eq("encode escapes space", "a%20b/c%23d", CacheDownloader.encodePath("a b/c#d"));
    }

    private static int partFiles(File root) {
        File[] all = root.listFiles();
        int n = 0;
        if (all == null) {
            return 0;
        }
        for (File f : all) {
            if (f.isDirectory()) {
                n += partFiles(f);
            } else if (f.getName().endsWith(".part")) {
                n++;
            }
        }
        return n;
    }
}
