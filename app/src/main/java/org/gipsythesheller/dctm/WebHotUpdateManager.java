package org.gipsythesheller.dctm;

import android.content.Context;
import android.net.Uri;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Web front-end hot-update manager.
 *
 * Downloads a signed-by-SHA-256 zip bundle from GitHub Pages, verifies its
 * digest, extracts it safely into app-private storage and atomically switches
 * the active version pointer. MainActivity serves files from the active hot
 * directory first, falling back to the APK's bundled assets. Updating the APK
 * (versionCode change) automatically invalidates any hot directory left over
 * from the previous APK version.
 */
public class WebHotUpdateManager {
    public static final String MANIFEST_URL =
            "https://gipsy-the-sheller.github.io/android-web-update/latest.json";
    public static final String BUNDLED_BUILD_FILE = "web-build.json";

    private static final String HOT_DIR_NAME = "web-hot";
    private static final String VERSIONS_DIR_NAME = "versions";
    private static final String ACTIVE_FILE_NAME = "active.json";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;
    private static final long MAX_MANIFEST_BYTES = 128L * 1024L;
    private static final long MAX_BUNDLE_BYTES = 60L * 1024L * 1024L;
    private static final long MAX_UNZIPPED_BYTES = 180L * 1024L * 1024L;
    private static final int MAX_ZIP_ENTRIES = 4000;

    private static final Set<String> ALLOWED_HOSTS = new HashSet<>(Arrays.asList(
            "gipsy-the-sheller.github.io"
    ));
    private static final Set<String> ALLOWED_ROOTS = new HashSet<>(Arrays.asList(
            "assets", "cv", "dctm", "works", "yrplot", "zjxc", "biowasm"
    ));
    private static final Set<String> ALLOWED_ROOT_FILES = new HashSet<>(Arrays.asList(
            "bhl.svg", "favicon.ico", "open-access.svg"
    ));
    private static final Set<String> BUSY_STATES = new HashSet<>(Arrays.asList(
            "checking", "downloading", "extracting", "applying"
    ));

    private final Context appContext;
    private final File rootDir;
    private final File versionsDir;
    private final File activeFile;
    private final Object lock = new Object();

    private volatile File activeRoot;

    private String bundledVersion = "";
    private String activeVersion = "";
    private String activeSha = "";
    private String previousVersion = "";
    private String previousSha = "";
    private String previousDir = "";
    private String state = "idle";
    private String error = "";
    private String remoteVersion = "";
    private int minAppVersionCode = 0;
    private boolean requiresAppUpdate = false;
    private String lastCheckAt = "";
    private String updatedAt = "";
    private int downloadPercent = -1;
    private boolean checking = false;

    public WebHotUpdateManager(Context context) {
        appContext = context.getApplicationContext();
        rootDir = new File(appContext.getFilesDir(), HOT_DIR_NAME);
        versionsDir = new File(rootDir, VERSIONS_DIR_NAME);
        activeFile = new File(rootDir, ACTIVE_FILE_NAME);
        bundledVersion = readBundledVersion();
        loadActiveFromDisk();
    }

    /* ---------- status ---------- */

    public String getStatusJson() {
        synchronized (lock) {
            JSONObject o = new JSONObject();
            try {
                o.put("supported", true);
                o.put("appVersion", BuildConfig.VERSION_NAME);
                o.put("appVersionCode", BuildConfig.VERSION_CODE);
                o.put("bundledVersion", bundledVersion);
                o.put("activeVersion", activeRoot != null ? activeVersion : "");
                o.put("activeSha256", activeRoot != null ? activeSha : "");
                o.put("previousVersion", previousVersion);
                o.put("remoteVersion", remoteVersion);
                o.put("state", state);
                o.put("busy", checking || BUSY_STATES.contains(state));
                o.put("error", error);
                o.put("requiresAppUpdate", requiresAppUpdate);
                o.put("minAppVersionCode", minAppVersionCode);
                o.put("lastCheckAt", lastCheckAt);
                o.put("updatedAt", updatedAt);
                o.put("downloadPercent", downloadPercent);
                o.put("manifestUrl", MANIFEST_URL);
            } catch (Exception e) {
                return "{\"supported\":true,\"state\":\"error\",\"error\":\"status serialization failed\"}";
            }
            return o.toString();
        }
    }

    /* ---------- serving ---------- */

    /** Returns a file inside the active hot version, or null to fall back to APK assets. */
    public File findHotFile(String path) {
        File root = activeRoot;
        if (root == null || path == null || path.isEmpty()) {
            return null;
        }
        String decoded = Uri.decode(path);
        if (path.startsWith("/") || path.contains("..") || path.contains("\\") || path.indexOf('\0') >= 0 ||
                decoded == null || decoded.contains("..") || decoded.contains("\\") || decoded.indexOf('\0') >= 0) {
            return null;
        }
        try {
            String rootCanon = root.getCanonicalPath();
            File candidate = new File(root, path);
            String canonical = candidate.getCanonicalPath();
            if (!canonical.startsWith(rootCanon + File.separator)) {
                return null;
            }
            return candidate.isFile() ? candidate : null;
        } catch (Exception e) {
            return null;
        }
    }

    /* ---------- check / download / apply ---------- */

    public boolean startCheck() {
        synchronized (lock) {
            if (checking) {
                return false;
            }
            checking = true;
            state = "checking";
            error = "";
            remoteVersion = "";
            requiresAppUpdate = false;
            minAppVersionCode = 0;
            downloadPercent = -1;
        }
        Thread worker = new Thread(this::runCheck, "dctm-web-hot-update");
        worker.setDaemon(true);
        worker.start();
        return true;
    }

    private void runCheck() {
        File tmpZip = null;
        File staging = null;
        try {
            JSONObject manifest = fetchManifest();
            validateManifestHeader(manifest);
            final String remote = manifest.getString("version").trim();
            final int minCode = manifest.optInt("min_app_version_code", 0);
            synchronized (lock) {
                remoteVersion = remote;
                minAppVersionCode = minCode;
                lastCheckAt = Instant.now().toString();
            }
            if (minCode > BuildConfig.VERSION_CODE) {
                synchronized (lock) {
                    requiresAppUpdate = true;
                    state = "skipped";
                }
                return;
            }
            synchronized (lock) {
                if (remote.equals(activeRoot != null ? activeVersion : "")) {
                    state = "up-to-date";
                    return;
                }
                if (activeRoot == null && !bundledVersion.isEmpty() && remote.equals(bundledVersion)) {
                    state = "up-to-date";
                    return;
                }
            }

            JSONObject bundle = manifest.getJSONObject("bundle");
            String bundleUrl = bundle.getString("url").trim();
            String expectedSha = normalizeSha(bundle.getString("sha256"));
            long expectedBytes = bundle.getLong("bytes");
            if (expectedBytes <= 0 || expectedBytes > MAX_BUNDLE_BYTES) {
                throw new IOException("invalid bundle size");
            }
            URL url = parseAllowedHttpsUrl(bundleUrl);

            synchronized (lock) {
                state = "downloading";
                downloadPercent = 0;
            }
            rootDir.mkdirs();
            tmpZip = new File(rootDir, "download-" + UUID.randomUUID() + ".zip.tmp");
            downloadVerified(url, expectedBytes, expectedSha, tmpZip, remote);

            synchronized (lock) {
                state = "extracting";
                downloadPercent = 100;
            }
            mkdirsChecked(versionsDir);
            staging = new File(versionsDir, ".staging-" + UUID.randomUUID());
            mkdirsChecked(staging);
            extractZip(tmpZip, staging);

            synchronized (lock) {
                state = "applying";
            }
            String safeVersion = sanitizeVersion(remote);
            if (safeVersion.isEmpty()) {
                throw new IOException("invalid version name");
            }
            File target = new File(versionsDir, safeVersion);
            deleteRecursive(target);
            if (!staging.renameTo(target)) {
                throw new IOException("cannot activate extracted bundle");
            }
            staging = null;

            String prevDir = "";
            String prevVersion = "";
            String prevSha = "";
            synchronized (lock) {
                if (activeRoot != null) {
                    prevDir = relativeVersionDir(activeRoot);
                    prevVersion = activeVersion;
                    prevSha = activeSha;
                }
            }
            String now = Instant.now().toString();
            JSONObject active = new JSONObject();
            active.put("schema_version", 1);
            active.put("app_version_code", BuildConfig.VERSION_CODE);
            active.put("version", remote);
            active.put("sha256", expectedSha);
            active.put("dir", VERSIONS_DIR_NAME + "/" + safeVersion);
            active.put("updated_at", now);
            if (!prevDir.isEmpty()) {
                JSONObject previous = new JSONObject();
                previous.put("dir", prevDir);
                previous.put("version", prevVersion);
                previous.put("sha256", prevSha);
                active.put("previous", previous);
            }
            writeAtomic(activeFile, active.toString(2).getBytes(StandardCharsets.UTF_8));

            Set<String> keep = new HashSet<>();
            keep.add(safeVersion);
            synchronized (lock) {
                activeRoot = target;
                activeVersion = remote;
                activeSha = expectedSha;
                if (!prevDir.isEmpty()) {
                    previousDir = prevDir;
                    previousVersion = prevVersion;
                    previousSha = prevSha;
                    keep.add(new File(prevDir).getName());
                } else {
                    previousDir = "";
                    previousVersion = "";
                    previousSha = "";
                }
                updatedAt = now;
                downloadPercent = 100;
                error = "";
                state = "updated";
            }
            cleanupVersions(keep);
        } catch (Exception e) {
            deleteRecursive(staging);
            if (tmpZip != null) {
                //noinspection ResultOfMethodCallIgnored
                tmpZip.delete();
            }
            synchronized (lock) {
                state = isOfflineError(e) ? "offline" : "error";
                error = safeErrorMessage(e);
                downloadPercent = -1;
            }
        } finally {
            synchronized (lock) {
                checking = false;
            }
        }
    }

    public boolean reset() {
        synchronized (lock) {
            if (checking) {
                return false;
            }
            deleteRecursive(rootDir);
            activeRoot = null;
            activeVersion = "";
            activeSha = "";
            previousDir = "";
            previousVersion = "";
            previousSha = "";
            remoteVersion = "";
            requiresAppUpdate = false;
            minAppVersionCode = 0;
            downloadPercent = -1;
            lastCheckAt = "";
            updatedAt = "";
            error = "";
            state = "idle";
            return true;
        }
    }

    /* ---------- manifest / download / zip ---------- */

    private JSONObject fetchManifest() throws Exception {
        URL url = new URL(MANIFEST_URL + "?t=" + System.currentTimeMillis());
        HttpURLConnection conn = openConnection(url);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("manifest HTTP " + code);
            }
            byte[] bytes = readLimited(conn.getInputStream(), MAX_MANIFEST_BYTES);
            return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        } finally {
            conn.disconnect();
        }
    }

    private void validateManifestHeader(JSONObject manifest) throws Exception {
        if (manifest.optInt("schema_version", 0) != 1) {
            throw new IOException("unsupported manifest schema");
        }
        if (!"dctm-web".equals(manifest.optString("kind", ""))) {
            throw new IOException("unexpected manifest kind");
        }
        String version = manifest.optString("version", "").trim();
        if (!version.matches("[A-Za-z0-9._-]{1,80}")) {
            throw new IOException("invalid manifest version");
        }
        if (manifest.optJSONObject("bundle") == null) {
            throw new IOException("manifest missing bundle");
        }
    }

    private void downloadVerified(URL url, long expectedBytes, String expectedSha,
                                  File outFile, String version) throws Exception {
        HttpURLConnection conn = openConnection(url);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("bundle HTTP " + code);
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long total = 0;
            long lastUpdate = 0;
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = new BufferedInputStream(conn.getInputStream());
                 OutputStream out = new FileOutputStream(outFile)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_BUNDLE_BYTES) {
                        throw new IOException("bundle too large");
                    }
                    out.write(buf, 0, n);
                    digest.update(buf, 0, n);
                    long now = System.currentTimeMillis();
                    if (now - lastUpdate > 180 || total >= expectedBytes) {
                        lastUpdate = now;
                        synchronized (lock) {
                            if (remoteVersion.equals(version)) {
                                downloadPercent = (int) Math.min(99, total * 100 / expectedBytes);
                            }
                        }
                    }
                }
            }
            if (total != expectedBytes) {
                //noinspection ResultOfMethodCallIgnored
                outFile.delete();
                throw new IOException("bundle size mismatch");
            }
            String gotSha = toHex(digest.digest());
            if (!gotSha.equals(expectedSha)) {
                //noinspection ResultOfMethodCallIgnored
                outFile.delete();
                throw new IOException("bundle SHA-256 mismatch");
            }
        } finally {
            conn.disconnect();
        }
    }

    private void extractZip(File zipFile, File staging) throws Exception {
        String stagingCanon = staging.getCanonicalPath();
        int count = 0;
        long totalBytes = 0;
        byte[] buf = new byte[64 * 1024];
        try (ZipInputStream zis = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                count++;
                if (count > MAX_ZIP_ENTRIES) {
                    throw new IOException("too many zip entries");
                }
                String name = entry.getName();
                if (name == null) {
                    throw new IOException("invalid zip entry");
                }
                if (name.contains("\\") || name.startsWith("/") || name.indexOf('\0') >= 0 ||
                        name.contains("//") || name.equals("..") || name.startsWith("../") ||
                        name.contains("/../") || name.endsWith("/..")) {
                    throw new IOException("unsafe zip entry: " + name);
                }
                while (name.startsWith("./")) {
                    name = name.substring(2);
                }
                if (name.isEmpty()) {
                    continue;
                }
                boolean isDir = entry.isDirectory() || name.endsWith("/");
                String clean = isDir && !name.endsWith("/") ? name + "/" : name;
                validateZipPath(clean);
                File out = new File(staging, clean);
                String canon = out.getCanonicalPath();
                if (!canon.equals(stagingCanon) && !canon.startsWith(stagingCanon + File.separator)) {
                    throw new IOException("zip entry escapes target directory");
                }
                if (isDir) {
                    mkdirsChecked(out);
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null) {
                    mkdirsChecked(parent);
                }
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    int n;
                    while ((n = zis.read(buf)) > 0) {
                        totalBytes += n;
                        if (totalBytes > MAX_UNZIPPED_BYTES) {
                            throw new IOException("bundle expands beyond limit");
                        }
                        fos.write(buf, 0, n);
                    }
                }
                zis.closeEntry();
            }
        }
        if (!new File(staging, "dctm/index.html").isFile()) {
            throw new IOException("bundle missing dctm/index.html");
        }
    }

    private static void validateZipPath(String path) throws IOException {
        int slash = path.indexOf('/');
        if (slash < 0) {
            if (!ALLOWED_ROOT_FILES.contains(path)) {
                throw new IOException("unexpected file in bundle: " + path);
            }
            return;
        }
        String first = path.substring(0, slash);
        if (!ALLOWED_ROOTS.contains(first)) {
            throw new IOException("unexpected directory in bundle: " + first);
        }
    }

    /* ---------- active pointer / cleanup ---------- */

    private void loadActiveFromDisk() {
        synchronized (lock) {
            if (!activeFile.isFile()) {
                cleanupVersions(new HashSet<>());
                return;
            }
            try {
                String text = new String(Files.readAllBytes(activeFile.toPath()), StandardCharsets.UTF_8);
                JSONObject o = new JSONObject(text);
                if (o.optInt("app_version_code", -1) != BuildConfig.VERSION_CODE) {
                    // APK was upgraded: discard hot files produced for an older native shell.
                    clearActiveFile();
                    cleanupVersions(new HashSet<>());
                    return;
                }
                String dirRel = o.optString("dir", "");
                String version = o.optString("version", "");
                String sha = o.optString("sha256", "");
                File dir = resolveVersionDir(dirRel);
                if (dir == null || !new File(dir, "dctm/index.html").isFile() ||
                        sanitizeVersion(version).isEmpty()) {
                    clearActiveFile();
                    cleanupVersions(new HashSet<>());
                    return;
                }
                if (!bundledVersion.isEmpty() && version.equals(bundledVersion)) {
                    clearActiveFile();
                    cleanupVersions(new HashSet<>());
                    return;
                }
                activeRoot = dir;
                activeVersion = version;
                activeSha = sha;
                updatedAt = o.optString("updated_at", "");

                Set<String> keep = new HashSet<>();
                keep.add(dir.getName());
                JSONObject prev = o.optJSONObject("previous");
                if (prev != null) {
                    File prevFile = resolveVersionDir(prev.optString("dir", ""));
                    if (prevFile != null && new File(prevFile, "dctm/index.html").isFile()) {
                        previousDir = relativeVersionDir(prevFile);
                        previousVersion = prev.optString("version", "");
                        previousSha = prev.optString("sha256", "");
                        keep.add(prevFile.getName());
                    }
                }
                cleanupVersions(keep);
            } catch (Exception e) {
                activeRoot = null;
                activeVersion = "";
                activeSha = "";
                clearActiveFile();
                cleanupVersions(new HashSet<>());
            }
        }
    }

    private void clearActiveFile() {
        activeRoot = null;
        activeVersion = "";
        activeSha = "";
        previousDir = "";
        previousVersion = "";
        previousSha = "";
        //noinspection ResultOfMethodCallIgnored
        activeFile.delete();
    }

    private File resolveVersionDir(String dirRel) {
        if (dirRel == null || dirRel.isEmpty() || dirRel.contains("..") || dirRel.contains("\\")) {
            return null;
        }
        String prefix = VERSIONS_DIR_NAME + "/";
        if (!dirRel.startsWith(prefix)) {
            return null;
        }
        String name = dirRel.substring(prefix.length());
        if (name.isEmpty() || name.contains("/") || sanitizeVersion(name).isEmpty()) {
            return null;
        }
        return new File(versionsDir, name);
    }

    private String relativeVersionDir(File dir) {
        return VERSIONS_DIR_NAME + "/" + dir.getName();
    }

    private void cleanupVersions(Set<String> keep) {
        File[] files = versionsDir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (!keep.contains(f.getName())) {
                deleteRecursive(f);
            }
        }
    }

    private String readBundledVersion() {
        try (InputStream in = appContext.getAssets().open(BUNDLED_BUILD_FILE)) {
            byte[] bytes = readLimited(in, MAX_MANIFEST_BYTES);
            JSONObject o = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            String version = o.optString("version", "").trim();
            return sanitizeVersion(version).isEmpty() ? BuildConfig.VERSION_NAME : version;
        } catch (Exception e) {
            return BuildConfig.VERSION_NAME;
        }
    }

    /* ---------- helpers ---------- */

    private static HttpURLConnection openConnection(URL url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setUseCaches(false);
        conn.setRequestProperty("Accept", "application/json, application/zip, */*");
        conn.setRequestProperty("Cache-Control", "no-cache");
        conn.setRequestProperty("User-Agent",
                "DCTMAndroid/" + BuildConfig.VERSION_NAME + " (WebView hot update)");
        return conn;
    }

    private static URL parseAllowedHttpsUrl(String raw) throws Exception {
        URL url = new URL(raw);
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("bundle URL must use HTTPS");
        }
        String host = url.getHost() == null ? "" : url.getHost().toLowerCase(Locale.ROOT);
        if (!ALLOWED_HOSTS.contains(host)) {
            throw new IOException("bundle URL host not allowed");
        }
        if (url.getUserInfo() != null || (url.getPort() != -1 && url.getPort() != 443)) {
            throw new IOException("bundle URL not allowed");
        }
        return url;
    }

    private static byte[] readLimited(InputStream in, long limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > limit) {
                throw new IOException("response too large");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String normalizeSha(String raw) throws IOException {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("sha256:")) {
            s = s.substring("sha256:".length());
        }
        if (!s.matches("[0-9a-f]{64}")) {
            throw new IOException("invalid bundle SHA-256");
        }
        return s;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static String sanitizeVersion(String version) {
        String v = version == null ? "" : version.trim();
        if (v.isEmpty() || v.length() > 80) {
            return "";
        }
        return v.matches("[A-Za-z0-9._-]+") ? v : "";
    }

    private static void mkdirsChecked(File dir) throws IOException {
        if (dir.isDirectory()) {
            return;
        }
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("cannot create directory");
        }
    }

    private static void writeAtomic(File target, byte[] data) throws IOException {
        File parent = target.getParentFile();
        if (parent != null) {
            mkdirsChecked(parent);
        }
        File tmp = new File(parent, target.getName() + "." + UUID.randomUUID() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.getFD().sync();
        }
        try {
            Files.move(tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursive(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static boolean isOfflineError(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 6) {
            if (cur instanceof UnknownHostException || cur instanceof ConnectException ||
                    cur instanceof SocketTimeoutException || cur instanceof NoRouteToHostException ||
                    cur instanceof SocketException) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String m = msg.toLowerCase(Locale.ROOT);
                if (m.contains("timeout") || m.contains("failed to connect") ||
                        m.contains("unable to resolve host") || m.contains("network is unreachable")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String safeErrorMessage(Throwable t) {
        if (t == null) {
            return "unknown error";
        }
        String msg = t.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            return t.getClass().getSimpleName();
        }
        if (msg.length() > 240) {
            msg = msg.substring(0, 240);
        }
        return msg;
    }
}
