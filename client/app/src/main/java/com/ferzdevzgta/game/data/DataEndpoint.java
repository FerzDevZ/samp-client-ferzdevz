package com.ferzdevzgta.game.data;

import com.ferzdevzgta.game.settings.IniFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Where the game data comes from: one HTTP host, one manifest per variant.
 *
 * <p>The host is a plain directory listing served over HTTP ({@code python -m http.server} or nginx
 * on the same machine that ran {@code bin/build-cache.sh}). It holds
 * {@code manifest-<variant>.json} at the root and one directory per variant. So a single base URL
 * is all the app needs:
 *
 * <pre>
 *   endpoint                 http://host:8000/
 *   manifestUrl(endpoint)    http://host:8000/manifest-full.json
 *   baseUrl(endpoint)        http://host:8000/full/          (for CacheDownloader)
 * </pre>
 *
 * <p>The endpoint is stored in {@code GTA/SAMP/settings.ini} as {@code [download] url}, so a player
 * on another tailnet, or a mirror on the LAN, only edits one line. {@link #DEFAULT} is the host this
 * build ships with; when the key is absent the app writes the default there once and then reads it
 * back like any other override.
 *
 * <p>No Android imports: {@code tests/jvm} compiles this class with plain javac and exercises it
 * against a real HTTP server on 127.0.0.1.
 *
 * <p>Android note: the app's network security config refuses cleartext HTTP globally, and this
 * endpoint is http:// by contract. {@code res/xml/network_security_config.xml} therefore needs a
 * {@code <domain-config cleartextTrafficPermitted="true">} entry for the cache host, or every fetch
 * here fails with "Cleartext HTTP traffic to ... not permitted" — a message this class reports
 * verbatim, with the URL.
 */
public final class DataEndpoint {

    /** The Tailscale host that serves the data tree. Overridable through {@code [download] url}. */
    public static final String DEFAULT = "http://100.89.100.22:8000/";

    /** A manifest is a few hundred kilobytes; anything past this is not a manifest. */
    public static final long MAX_MANIFEST_BYTES = 32L * 1024 * 1024;

    public static final int CONNECT_TIMEOUT_MS = 10_000;
    public static final int READ_TIMEOUT_MS = 30_000;

    static final String MANIFEST_PREFIX = "manifest-";

    private DataEndpoint() {
    }

    // ------------------------------------------------------------------ urls

    /**
     * Trims, checks the scheme and ends the URL with exactly one {@code /}.
     *
     * <p>Every URL this class hands out is built from the result, so a stored value of
     * {@code "  http://host:8000// "} and {@code "http://host:8000"} produce the same request.
     * Anything that is not an absolute http or https URL is refused here rather than at connect
     * time, where the failure would be {@code MalformedURLException} with no hint about which line
     * of settings.ini is wrong.
     *
     * @throws IllegalArgumentException when the value is empty, has another scheme or no host
     */
    public static String normalize(String endpoint) {
        String raw = endpoint == null ? "" : endpoint.trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("download endpoint is empty");
        }
        int sep = raw.indexOf("://");
        if (sep <= 0) {
            throw new IllegalArgumentException("download endpoint is not an absolute URL: " + raw);
        }
        String scheme = raw.substring(0, sep).toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException(
                    "download endpoint must be http or https, not \"" + scheme + "\": " + raw);
        }
        String rest = raw.substring(sep + 3).trim();
        int end = rest.length();
        while (end > 0 && rest.charAt(end - 1) == '/') {
            end--;
        }
        rest = rest.substring(0, end);
        if (rest.isEmpty()) {
            throw new IllegalArgumentException("download endpoint has no host: " + raw);
        }
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c <= ' ' || c == '\u007f') {
                throw new IllegalArgumentException("download endpoint contains a space: " + raw);
            }
        }
        return scheme + "://" + rest + "/";
    }

    /** {@code <endpoint>manifest-<variant>.json} */
    public static String manifestUrl(String endpoint, String variant) {
        return normalize(endpoint) + MANIFEST_PREFIX + requireVariant(variant) + ".json";
    }

    /**
     * {@code <endpoint><variant>/} — the base URL for {@link CacheDownloader}, whose paths are
     * relative to the variant directory.
     */
    public static String baseUrl(String endpoint, String variant) {
        return normalize(endpoint) + requireVariant(variant) + "/";
    }

    /**
     * A variant becomes part of a URL path, so it may not carry a separator, a dot or a scheme.
     * The two values in use are {@code full} and {@code lite}.
     */
    static String requireVariant(String variant) {
        String v = variant == null ? "" : variant.trim();
        if (v.isEmpty()) {
            throw new IllegalArgumentException("data variant is empty");
        }
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) {
                throw new IllegalArgumentException("invalid data variant: " + variant);
            }
        }
        return v;
    }

    // -------------------------------------------------------------- download

    /**
     * Downloads {@code <endpoint>manifest-<variant>.json} into {@code dest}.
     *
     * <p>Only a 200 is accepted; a 3xx is not followed silently onto a different host and a 404 is
     * reported with the URL it asked for, because "Manifest not found" without an address is what
     * sends players looking in the wrong folder. The body is written to {@code <name>.part} in the
     * destination directory and renamed on success, so a killed process leaves either the previous
     * manifest or none — never half a JSON document that the parser would then reject.
     *
     * @throws IOException on a network failure, a non-200 status, an oversize body or a failed write
     * @throws IllegalArgumentException when the endpoint or variant is unusable
     */
    public static void fetchManifest(String endpoint, String variant, File dest) throws IOException {
        String url = manifestUrl(endpoint, variant);
        File target = dest.getAbsoluteFile();
        File parent = target.getParentFile();
        if (parent == null) {
            throw new IOException("no directory for " + target);
        }
        if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create " + parent);
        }
        File part = new File(parent, target.getName() + ".part");

        HttpURLConnection c = null;
        boolean written = false;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Accept-Encoding", "identity");

            int code;
            try {
                code = c.getResponseCode();
            } catch (IOException unreachable) {
                throw withUrl(unreachable, url);
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code + " from " + url);
            }
            long declared = declaredLength(c);
            if (declared > MAX_MANIFEST_BYTES) {
                throw new IOException("manifest at " + url + " is " + declared
                        + " bytes, over the " + MAX_MANIFEST_BYTES + " byte limit");
            }

            long total = 0;
            try (InputStream in = c.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_MANIFEST_BYTES) {
                        // A chunked response has no Content-Length to check up front; stop at the
                        // limit instead of filling the SD card with an error page.
                        throw new IOException("manifest at " + url + " is over the "
                                + MAX_MANIFEST_BYTES + " byte limit");
                    }
                    out.write(buf, 0, n);
                }
                out.flush();
                try {
                    out.getFD().sync();
                } catch (java.io.SyncFailedException notSupported) {
                    // Emulated storage answers fsync with EINVAL; the rename still decides.
                }
            } catch (IOException failure) {
                throw withUrl(failure, url);
            }
            if (total == 0) {
                throw new IOException("manifest at " + url + " is empty");
            }
            if (!part.renameTo(target)) {
                throw new IOException("cannot move manifest into place: " + target);
            }
            written = true;
        } finally {
            if (c != null) {
                c.disconnect();
            }
            if (!written) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
            }
        }
    }

    private static long declaredLength(HttpURLConnection c) {
        String raw = c.getHeaderField("Content-Length");
        if (raw == null || raw.trim().isEmpty()) {
            return -1;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException notANumber) {
            return -1;
        }
    }

    /** Adds the URL to a connection failure once, so the screen can show it verbatim. */
    private static IOException withUrl(IOException failure, String url) {
        String message = failure.getMessage();
        if (message != null && message.contains(url)) {
            return failure;
        }
        return new IOException((message == null ? failure.getClass().getSimpleName() : message)
                + " (" + url + ")", failure);
    }

    // -------------------------------------------------------- settings.ini IO

    /**
     * Reads {@code [download] url} from a settings file, or null when the file, the section or the
     * key is missing. The value is returned as stored; {@link #normalize(String)} is what decides
     * whether it is usable, so a broken line on disk does not make this method throw.
     */
    public static String readFrom(File ini) {
        if (ini == null || !ini.isFile()) {
            return null;
        }
        try {
            String value = IniFile.read(ini).get("download", "url", null);
            if (value == null) {
                return null;
            }
            value = value.trim();
            return value.isEmpty() ? null : value;
        } catch (IOException unreadable) {
            return null;
        }
    }

    /**
     * Writes {@code [download] url} into a settings file, keeping every other line byte for byte.
     *
     * <p>Uses {@link IniFile} for the read and for the atomic write, but not for the mutation:
     * {@code IniFile.set} formats a line as {@code key = value}, while this key is documented and
     * grepped as {@code url=...} by the build tooling and the tests. The newline style of the file
     * is detected from the bytes on disk so a CRLF file stays CRLF.
     *
     * @throws IllegalArgumentException when {@code endpoint} is not an http/https URL
     */
    public static void writeTo(File ini, String endpoint) throws IOException {
        String value = normalize(endpoint);
        File target = ini.getAbsoluteFile();
        boolean exists = target.isFile() && target.length() > 0;
        List<String> lines = new ArrayList<>(exists ? IniFile.read(target).lines() : new ArrayList<>());
        String newline = exists && hasCrLf(target) ? "\r\n" : "\n";

        String line = "url=" + value;
        int section = indexOfSection(lines, "download");
        if (section < 0) {
            if (!lines.isEmpty() && !lines.get(lines.size() - 1).trim().isEmpty()) {
                lines.add("");
            }
            lines.add("[download]");
            lines.add(line);
        } else {
            int keyAt = -1;
            int insertAt = section + 1;
            for (int i = section + 1; i < lines.size(); i++) {
                String t = lines.get(i).trim();
                if (t.startsWith("[")) {
                    break;
                }
                int eq = t.indexOf('=');
                if (eq > 0 && t.substring(0, eq).trim().equalsIgnoreCase("url")) {
                    keyAt = i;
                    break;
                }
                if (!t.isEmpty()) {
                    insertAt = i + 1;
                }
            }
            if (keyAt >= 0) {
                lines.set(keyAt, line);
            } else {
                lines.add(insertAt, line);
            }
        }

        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            sb.append(l).append(newline);
        }
        IniFile.atomicWrite(target, sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Reads one key from one section of an ini file, or null when either the file, the section
     * or the key is absent. Used for {@code [download] variant} so the Data screen opens on the
     * tree the user actually installed instead of resetting to the default every launch.
     */
    public static String readKey(File ini, String section, String key) {
        try {
            if (ini == null || !ini.isFile()) {
                return null;
            }
            List<String> lines = IniFile.read(ini).lines();
            int at = indexOfSection(lines, section);
            if (at < 0) {
                return null;
            }
            for (int i = at + 1; i < lines.size(); i++) {
                String t = lines.get(i).trim();
                if (t.startsWith("[")) {
                    break;
                }
                int eq = t.indexOf('=');
                if (eq > 0 && t.substring(0, eq).trim().equalsIgnoreCase(key)) {
                    String value = t.substring(eq + 1).trim();
                    return value.isEmpty() ? null : value;
                }
            }
        } catch (IOException ignored) {
            // an unreadable ini is the same as a missing key here
        }
        return null;
    }

    /** Writes one key into one section, creating either as needed, without touching other lines. */
    public static void writeKey(File ini, String section, String key, String value) throws IOException {
        if (ini == null || value == null) {
            return;
        }
        File target = ini.getAbsoluteFile();
        boolean exists = target.isFile() && target.length() > 0;
        List<String> lines = new ArrayList<>(exists ? IniFile.read(target).lines() : new ArrayList<>());
        String newline = exists && hasCrLf(target) ? "\r\n" : "\n";
        String line = key + "=" + value;

        int at = indexOfSection(lines, section);
        if (at < 0) {
            if (!lines.isEmpty() && !lines.get(lines.size() - 1).trim().isEmpty()) {
                lines.add("");
            }
            lines.add("[" + section + "]");
            lines.add(line);
        } else {
            int insertAt = at + 1;
            boolean replaced = false;
            for (int i = at + 1; i < lines.size(); i++) {
                String t = lines.get(i).trim();
                if (t.startsWith("[")) {
                    break;
                }
                int eq = t.indexOf('=');
                if (eq > 0 && t.substring(0, eq).trim().equalsIgnoreCase(key)) {
                    lines.set(i, line);
                    replaced = true;
                    break;
                }
                if (!t.isEmpty()) {
                    insertAt = i + 1;
                }
            }
            if (!replaced) {
                lines.add(insertAt, line);
            }
        }

        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            out.append(lines.get(i));
            if (i + 1 < lines.size()) {
                out.append(newline);
            }
        }
        out.append(newline);
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create " + parent);
        }
        IniFile.atomicWrite(target, out.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static int indexOfSection(List<String> lines, String section) {
        String want = "[" + section.toLowerCase(Locale.ROOT) + "]";
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).trim().toLowerCase(Locale.ROOT).equals(want)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean hasCrLf(File f) {
        try {
            byte[] raw = Files.readAllBytes(f.toPath());
            for (int i = 1; i < raw.length; i++) {
                if (raw[i - 1] == '\r' && raw[i] == '\n') {
                    return true;
                }
            }
        } catch (IOException unreadable) {
            // fall back to the platform newline the writer used
        }
        return false;
    }
}
