package com.ferzdevzgta.game.data;

import com.ferzdevzgta.game.Check;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Contract of {@link DataEndpoint}: URL normalisation, manifest/base URL
 * composition, a real manifest download over an HTTP server on 127.0.0.1, and
 * the {@code [download] url} round trip through a {@code .ini} file.
 *
 * Every check runs against the production class, never a stand-in. One test
 * method per behaviour; each one names the input it exercised so a failure
 * reads as a sentence.
 */
public final class DataEndpointTest {

    private static final String HOST = "http://example.test:8000";
    private static final long LIMIT_32_MB = 32L * 1024L * 1024L;

    public static void run() {
        each("DEFAULT constant", DataEndpointTest::defaultConstantIsTheTailscaleEndpoint);
        each("normalize appends one slash", DataEndpointTest::normalizeAppendsExactlyOneSlash);
        each("normalize collapses slashes", DataEndpointTest::normalizeCollapsesRepeatedSlashes);
        each("normalize trims space", DataEndpointTest::normalizeTrimsSurroundingSpace);
        each("normalize rejects other schemes", DataEndpointTest::normalizeRejectsNonHttpScheme);
        each("manifestUrl composes", DataEndpointTest::manifestUrlComposesForEachVariant);
        each("manifestUrl without trailing slash", DataEndpointTest::manifestUrlWorksWithoutTrailingSlash);
        each("baseUrl composes", DataEndpointTest::baseUrlComposesForEachVariant);
        each("baseUrl without trailing slash", DataEndpointTest::baseUrlWorksWithoutTrailingSlash);
        each("fetchManifest writes the body", DataEndpointTest::fetchManifestWritesTheServedBytes);
        each("fetchManifest reports 404", DataEndpointTest::fetchManifestReports404WithTheUrl);
        each("fetchManifest 404 leaves no file", DataEndpointTest::fetchManifestLeavesNoFileAfter404);
        each("fetchManifest caps the body", DataEndpointTest::fetchManifestRejectsABodyOver32Mb);
        each("writeTo/readFrom round trip", DataEndpointTest::writeToThenReadFromRoundTrips);
        each("writeTo keeps other sections", DataEndpointTest::writeToKeepsOtherSectionsIntact);
        each("readFrom without url", DataEndpointTest::readFromReturnsNullWhenTheKeyIsAbsent);
        each("readFrom without section", DataEndpointTest::readFromReturnsNullWhenTheSectionIsAbsent);
    }

    /** Runs one behaviour in isolation: an unexpected throw becomes one named failure. */
    private static void each(String name, Check.Body body) {
        try {
            body.run();
            Check.ok("DataEndpoint " + name + " completed", true);
        } catch (Exception e) {
            Check.ok("DataEndpoint " + name + " threw "
                    + e.getClass().getName() + " <" + e.getMessage() + ">", false);
        }
    }

    // ------------------------------------------------------------ constants

    private static void defaultConstantIsTheTailscaleEndpoint() {
        Check.eq("DEFAULT is the tailscale cache host",
                "http://100.89.100.22:8000/", DataEndpoint.DEFAULT);
    }

    // ------------------------------------------------------------ normalize

    private static void normalizeAppendsExactlyOneSlash() {
        Check.eq("normalize adds the missing slash", HOST + "/", DataEndpoint.normalize(HOST));
    }

    private static void normalizeCollapsesRepeatedSlashes() {
        Check.eq("normalize keeps a single slash unchanged", HOST + "/", DataEndpoint.normalize(HOST + "/"));
        Check.eq("normalize collapses two slashes to one", HOST + "/", DataEndpoint.normalize(HOST + "//"));
    }

    private static void normalizeTrimsSurroundingSpace() {
        Check.eq("normalize trims trailing space", HOST + "/", DataEndpoint.normalize(HOST + " "));
        Check.eq("normalize trims leading space", HOST + "/", DataEndpoint.normalize("  " + HOST));
        Check.eq("normalize trims space after the slash", HOST + "/", DataEndpoint.normalize(HOST + "/  "));
    }

    private static void normalizeRejectsNonHttpScheme() {
        for (String bad : new String[]{"ftp://example.test:8000/", "file:///tmp/cache/", "ws://example.test/"}) {
            Check.Body call = () -> DataEndpoint.normalize(bad);
            expectThrows("normalize(" + bad + ") rejects", IllegalArgumentException.class, call);
        }
    }

    // -------------------------------------------------------- manifestUrl

    private static void manifestUrlComposesForEachVariant() {
        Check.eq("manifestUrl full", HOST + "/manifest-full.json",
                DataEndpoint.manifestUrl(HOST + "/", "full"));
        Check.eq("manifestUrl lite", HOST + "/manifest-lite.json",
                DataEndpoint.manifestUrl(HOST + "/", "lite"));
    }

    private static void manifestUrlWorksWithoutTrailingSlash() {
        Check.eq("manifestUrl full without trailing slash", HOST + "/manifest-full.json",
                DataEndpoint.manifestUrl(HOST, "full"));
        Check.eq("manifestUrl lite without trailing slash", HOST + "/manifest-lite.json",
                DataEndpoint.manifestUrl(HOST, "lite"));
        Check.eq("manifestUrl survives a double slash", HOST + "/manifest-full.json",
                DataEndpoint.manifestUrl(HOST + "//", "full"));
    }

    // ------------------------------------------------------------ baseUrl

    private static void baseUrlComposesForEachVariant() {
        Check.eq("baseUrl full", HOST + "/full/", DataEndpoint.baseUrl(HOST + "/", "full"));
        Check.eq("baseUrl lite", HOST + "/lite/", DataEndpoint.baseUrl(HOST + "/", "lite"));
    }

    private static void baseUrlWorksWithoutTrailingSlash() {
        Check.eq("baseUrl full without trailing slash", HOST + "/full/",
                DataEndpoint.baseUrl(HOST, "full"));
        Check.eq("baseUrl lite without trailing slash", HOST + "/lite/",
                DataEndpoint.baseUrl(HOST, "lite"));
    }

    // ------------------------------------------------------ fetchManifest

    /** Serves /ok/manifest-full.json, /huge/manifest-full.json and 404 elsewhere. */
    private static final class Server implements AutoCloseable {
        final HttpServer http;
        final byte[] small = "{\"variant\":\"full\",\"files\":[],\"total_bytes\":0}\n"
                .getBytes(StandardCharsets.UTF_8);

        Server() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/ok/manifest-full.json", ex -> serveSmall(ex, small));
            http.createContext("/huge/manifest-full.json", this::serveHuge);
            http.createContext("/", ex -> {
                ex.sendResponseHeaders(404, -1);
                ex.close();
            });
            http.start();
        }

        String url() {
            return "http://127.0.0.1:" + http.getAddress().getPort();
        }

        private void serveSmall(HttpExchange ex, byte[] body) throws IOException {
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        }

        /** 200 with a 33 MiB body: one mebibyte over the documented ceiling. */
        private void serveHuge(HttpExchange ex) throws IOException {
            long size = LIMIT_32_MB + 1024L * 1024L;
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, size);
            byte[] chunk = new byte[64 * 1024];
            Arrays.fill(chunk, (byte) 'x');
            try (OutputStream out = ex.getResponseBody()) {
                long sent = 0;
                while (sent < size) {
                    int n = (int) Math.min(chunk.length, size - sent);
                    out.write(chunk, 0, n);
                    sent += n;
                }
            } catch (IOException clientGaveUp) {
                // The client is expected to abort once the limit is crossed.
            }
        }

        public void close() {
            http.stop(0);
        }
    }

    private static void fetchManifestWritesTheServedBytes() throws Exception {
        File dir = Files.createTempDirectory("de-dest").toFile();
        dir.deleteOnExit();
        File dest = new File(dir, "manifest-full.json");
        try (Server srv = new Server()) {
            DataEndpoint.fetchManifest(srv.url() + "/ok", "full", dest);
        }
        Check.ok("fetchManifest created " + dest, dest.isFile());
        if (dest.isFile()) {
            Check.ok("fetchManifest wrote the served bytes exactly",
                    Arrays.equals("{\"variant\":\"full\",\"files\":[],\"total_bytes\":0}\n"
                                    .getBytes(StandardCharsets.UTF_8),
                            Files.readAllBytes(dest.toPath())));
        }
        Check.eq("fetchManifest leaves no temporary file behind", 1,
                dest.getParentFile().listFiles() == null ? 0 : dest.getParentFile().listFiles().length);
    }

    private static void fetchManifestReports404WithTheUrl() throws Exception {
        File dir = Files.createTempDirectory("de-404").toFile();
        dir.deleteOnExit();
        File dest = new File(dir, "manifest-full.json");
        String base;
        try (Server srv = new Server()) {
            base = srv.url() + "/gone";
            IOException failure = expectIOException("fetchManifest 404 throws IOException", () -> {
                DataEndpoint.fetchManifest(base, "full", dest);
                throw new IOException("fetchManifest returned normally on a 404");
            });
            String expectedUrl = base + "/manifest-full.json";
            String text = describe(failure);
            Check.ok("fetchManifest 404 message names " + expectedUrl + " (was: " + text + ")",
                    text.contains(expectedUrl));
        }
    }

    private static void fetchManifestLeavesNoFileAfter404() throws Exception {
        File dir = Files.createTempDirectory("de-404-file").toFile();
        dir.deleteOnExit();
        File dest = new File(dir, "manifest-full.json");
        try (Server srv = new Server()) {
            expectIOException("fetchManifest 404 throws IOException", () -> {
                DataEndpoint.fetchManifest(srv.url() + "/gone", "full", dest);
                throw new IOException("fetchManifest returned normally on a 404");
            });
        }
        Check.ok("a failed fetchManifest leaves no manifest at " + dest, !dest.exists());
    }

    private static void fetchManifestRejectsABodyOver32Mb() throws Exception {
        File dir = Files.createTempDirectory("de-huge").toFile();
        dir.deleteOnExit();
        File dest = new File(dir, "manifest-full.json");
        try (Server srv = new Server()) {
            IOException failure = expectIOException(
                    "fetchManifest rejects a 33 MiB body (limit 32 MiB)", () -> {
                        DataEndpoint.fetchManifest(srv.url() + "/huge", "full", dest);
                        throw new IOException("fetchManifest accepted a body over 32 MiB");
                    });
            String text = describe(failure);
            Check.ok("oversize rejection explains itself (was: " + text + ")", text.length() > 0);
        }
        Check.ok("an oversize manifest is not left on disk", !dest.exists());
    }

    // ------------------------------------------------- readFrom / writeTo

    private static void writeToThenReadFromRoundTrips() throws Exception {
        File ini = tempIni("[general]\nlanguage=en\n\n[download]\nurl=http://old.test:8000/\n");
        DataEndpoint.writeTo(ini, HOST + "/");
        Check.eq("readFrom returns what writeTo stored", HOST + "/", DataEndpoint.readFrom(ini));
    }

    private static void writeToKeepsOtherSectionsIntact() throws Exception {
        File ini = tempIni("[general]\nlanguage=en\nnickname=Player\n\n[download]\nurl=http://old.test:8000/\n");
        DataEndpoint.writeTo(ini, HOST + "/");
        List<String> lines = Files.readAllLines(ini.toPath(), StandardCharsets.UTF_8);
        Check.ok("the [general] header survives " + lines, lines.contains("[general]"));
        Check.ok("an unrelated key survives " + lines, lines.contains("nickname=Player"));
        Check.ok("the [download] header survives " + lines, lines.contains("[download]"));
        Check.eq("exactly one url line remains", 1L,
                lines.stream().filter(l -> l.trim().toLowerCase().startsWith("url=")).count());
        Check.eq("the url line holds the new endpoint", HOST + "/", DataEndpoint.readFrom(ini));
    }

    private static void readFromReturnsNullWhenTheKeyIsAbsent() throws Exception {
        File ini = tempIni("[general]\nlanguage=en\n\n[download]\nserver=example.test:7777\n");
        Check.eq("readFrom without a url key is null", null, DataEndpoint.readFrom(ini));
    }

    private static void readFromReturnsNullWhenTheSectionIsAbsent() throws Exception {
        File ini = tempIni("[general]\nlanguage=en\n");
        Check.eq("readFrom without a [download] section is null", null, DataEndpoint.readFrom(ini));
    }

    // ------------------------------------------------------------- helpers

    private static File tempIni(String content) throws IOException {
        File dir = Files.createTempDirectory("de-ini").toFile();
        dir.deleteOnExit();
        File ini = new File(dir, "server.ini");
        ini.deleteOnExit();
        Files.write(ini.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return ini;
    }

    /** Asserts the body throws {@code type}; returns the thrown instance or null. */
    private static <T extends Exception> T expectThrows(String what, Class<T> type, Check.Body body) {
        try {
            body.run();
        } catch (Exception e) {
            Check.ok(what + ", got " + e.getClass().getSimpleName() + " <" + e.getMessage() + ">",
                    type.isInstance(e));
            return type.isInstance(e) ? type.cast(e) : null;
        }
        Check.ok(what + ", but nothing was thrown", false);
        return null;
    }

    private static IOException expectIOException(String what, Check.Body body) {
        IOException e = expectThrows(what, IOException.class, body);
        return e;
    }

    /** Message plus every cause message, so a wrapped failure still names the URL. */
    private static String describe(Throwable t) {
        List<String> parts = new ArrayList<>();
        for (Throwable c = t; c != null && parts.size() < 8; c = c.getCause()) {
            if (c.getMessage() != null) {
                parts.add(c.getMessage());
            }
        }
        return String.join(" | ", parts);
    }
}
