package io.github.najip.hyperlumen.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * In-app updater: the newest build of a channel (a GitHub release with the APK attached),
 * installed with root (pm install). Afterwards the app opens again and asks to restart System UI
 * and the launcher, so LSPosed loads the new build into them.
 *
 * The run is watched the way OhMyKeymint-webui-addon's updater is: one progress bar (download
 * to 60 %, then the install), a live output underneath, the download checked against the
 * SHA-256 GitHub publishes for the file and against being this app at all, and connection
 * trouble retried by itself. The output is a file (update.progress in the cache): this app
 * writes the download's lines, the root installer appends its own, and since installing
 * replaces this app mid-way, the file is also how the reopened app learns how it ended.
 *
 * The repo is public (since 2026-12-13): GitHub's API answers without a token, up to 60 requests
 * an hour, and no token is sent when none is set. Should it be private again, a fine-grained
 * personal access token with read-only "Contents" (and "Metadata") on this repo only is needed.
 * It's kept in this app's own private storage, never in the settings shared with System UI.
 *
 * Three channels, as in RKP-Mfr-Auto-Match and OhMyKeymint-webui-addon:
 *   ci       canary: the rolling pre-release of main, tag vX.Y.Z-canary-<commit>-b<run> (every push)
 *   pre      newest GitHub pre-release that is not a canary (vX.Y.Z-pre.N)
 *   release  latest GitHub release (vX.Y.Z)
 * Release notes end with "version: ..." and "versionCode: N" (written by the workflow). versionCode
 * is time based and always increasing, so "newer" is simply a higher one than the installed app's.
 */
final class Updater {
    static final String REPO = "Najip/HyperLumen";
    private static final String API = "https://api.github.com/repos/" + REPO;
    private static final String FILE = "updater";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_CHANNEL = "channel";
    static final String[] CHANNELS = {"ci", "pre", "release"};
    static final String[] CHANNEL_LABELS = {"Canary", "Pre-release", "Release"};

    static final class Build {
        long code, assetId, size;       // code = versionCode from the release notes (0 = not stated)
        String name, version, tag;      // APK file name, version (v0.0.1-canary-abc1234), release tag
        String sha;                     // "sha256:<hex>" as GitHub publishes it for the file, or ""
    }

    /** What a run reports while it works. Called on the worker thread. */
    interface Listener {
        /** One more line of output. */
        void line(String text);

        /** Download progress; total is 0 when GitHub didn't say. */
        void bytes(long have, long total);
    }

    static String channel(Context c) {
        return prefs(c).getString(KEY_CHANNEL, "ci");
    }

    static void setChannel(Context c, String ch) {
        prefs(c).edit().putString(KEY_CHANNEL, ch).apply();
    }

    static String token(Context c) {
        return prefs(c).getString(KEY_TOKEN, "");
    }

    static void setToken(Context c, String t) {
        prefs(c).edit().putString(KEY_TOKEN, t == null ? "" : t.trim()).apply();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static long installedCode(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    static String installedName(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    /** Newest build on the chosen channel. Network: call off the main thread. */
    static Build latest(Context c) throws Exception {
        String ch = channel(c);
        if ("release".equals(ch)) {
            JSONObject rel;
            try {
                rel = new JSONObject(get(c, API + "/releases/latest"));
            } catch (Exception e) {
                if (String.valueOf(e.getMessage()).startsWith("repo not found")) {
                    // /releases/latest is 404 both for "no release yet" and a bad token: tell them apart.
                    get(c, API);
                    return null;
                }
                throw e;
            }
            return fromRelease(rel);
        }
        // Canary builds are pre-releases too; the tag tells them apart. Newest first.
        boolean canary = "ci".equals(ch);
        JSONArray arr = new JSONArray(get(c, API + "/releases?per_page=30"));
        for (int i = 0; i < arr.length(); i++) {
            JSONObject r = arr.getJSONObject(i);
            if (r.optBoolean("draft") || !r.optBoolean("prerelease")) continue;
            if (r.optString("tag_name", "").contains("-canary-") != canary) continue;
            Build b = fromRelease(r);
            if (b != null) return b;
        }
        return null;
    }

    private static Build fromRelease(JSONObject rel) throws Exception {
        JSONArray assets = rel.getJSONArray("assets");
        for (int j = 0; j < assets.length(); j++) {
            JSONObject a = assets.getJSONObject(j);
            if (!a.getString("name").endsWith(".apk")) continue;
            Build b = new Build();
            b.tag = rel.getString("tag_name");
            b.assetId = a.getLong("id");
            b.name = a.getString("name");
            b.size = a.optLong("size");
            b.sha = a.optString("digest", "");
            String notes = rel.optString("body", "");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("versionCode:\\s*(\\d+)").matcher(notes);
            b.code = m.find() ? Long.parseLong(m.group(1)) : 0;
            m = java.util.regex.Pattern.compile("(?m)^version:\\s*(\\S+)").matcher(notes);
            b.version = m.find() ? m.group(1) : b.tag;
            return b;
        }
        return null;
    }

    /**
     * Download the release's APK to the app's cache and check it. GitHub answers with a
     * redirect to storage that must be fetched without our token.
     *
     * An IOException is connection trouble (the caller tries again); any other exception is
     * final (GitHub said no, the checksum is wrong, it isn't this app).
     */
    static File download(Context c, Build b, Listener l) throws Exception {
        l.line("- Downloading " + b.name + (b.size > 0 ? " (" + mb(b.size) + " MB)" : ""));
        l.line("  from GitHub release " + b.tag);
        HttpURLConnection con = open(c, API + "/releases/assets/" + b.assetId, true);
        // A release asset comes as the file itself when asked for octet-stream.
        con.setRequestProperty("Accept", "application/octet-stream");
        con.setInstanceFollowRedirects(false);
        int code = con.getResponseCode();
        if (code == 302 || code == 301 || code == 307) {
            String loc = con.getHeaderField("Location");
            con.disconnect();
            con = (HttpURLConnection) new URL(loc).openConnection();
            con.setConnectTimeout(15000);
            con.setReadTimeout(60000);
            code = con.getResponseCode();
        }
        if (code == 401 || code == 403) throw new Exception("GitHub refused the token (HTTP " + code + ")");
        if (code != 200) throw new Exception("download failed: HTTP " + code);
        long total = b.size > 0 ? b.size : con.getContentLengthLong();
        File raw = new File(c.getCacheDir(), "update.bin");
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        long have = 0, told = 0;
        try (InputStream in = con.getInputStream(); OutputStream out = new FileOutputStream(raw)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                md.update(buf, 0, n);
                have += n;
                long now = android.os.SystemClock.uptimeMillis();
                if (now - told >= 80) {
                    told = now;
                    l.bytes(have, total);
                }
            }
        } finally {
            con.disconnect();
        }
        l.bytes(have, total);
        if (total > 0 && have != total) {
            //noinspection ResultOfMethodCallIgnored
            raw.delete();
            throw new IOException("the download stopped early (" + have + " of " + total + " bytes)");
        }
        l.line("- Downloaded " + have + " bytes");

        // The SHA-256 GitHub publishes for this file, when it does.
        String want = b.sha == null ? "" : b.sha.replaceFirst("^sha256:", "").toLowerCase(java.util.Locale.ROOT);
        StringBuilder hex = new StringBuilder();
        for (byte x : md.digest()) hex.append(String.format("%02x", x & 0xff));
        String got = hex.toString();
        if (want.length() == 64) {
            if (!want.equals(got)) {
                //noinspection ResultOfMethodCallIgnored
                raw.delete();
                l.line("! SHA-256 does not match GitHub, the file was deleted");
                l.line("  GitHub:     " + want);
                l.line("  downloaded: " + got);
                throw new Exception("checksum mismatch");
            }
            l.line("- SHA-256 matches GitHub: " + got.substring(0, 16) + "...");
        } else {
            l.line("  (GitHub published no checksum for this file: not checked)");
        }

        // The file is the APK itself, or (an older kind of build) a zip with the APK inside.
        File apk = new File(c.getCacheDir(), "update.apk");
        //noinspection ResultOfMethodCallIgnored
        apk.delete();
        boolean direct = false, copied = false;
        try (ZipFile z = new ZipFile(raw)) {
            direct = z.getEntry("AndroidManifest.xml") != null;
            if (!direct) {
                for (java.util.Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements() && !copied; ) {
                    ZipEntry e = en.nextElement();
                    if (!e.getName().endsWith(".apk")) continue;
                    try (InputStream in = z.getInputStream(e); OutputStream out = new FileOutputStream(apk)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    copied = true;
                }
            }
        } catch (java.util.zip.ZipException e) {
            //noinspection ResultOfMethodCallIgnored
            raw.delete();
            l.line("! The download is not an APK (damaged file)");
            throw new Exception("damaged download");
        }
        if (direct) {
            if (!raw.renameTo(apk)) throw new Exception("could not save the APK");
        } else {
            //noinspection ResultOfMethodCallIgnored
            raw.delete();
            if (!copied) throw new Exception("no APK in the download");
        }

        // And that it is this app at all, before root is asked to install it.
        PackageInfo pi = c.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0);
        if (pi == null || !c.getPackageName().equals(pi.packageName)) {
            //noinspection ResultOfMethodCallIgnored
            apk.delete();
            l.line("! The file is not HyperLumen (wrong or damaged APK)");
            throw new Exception("not HyperLumen");
        }
        l.line("- Checked: it is HyperLumen " + pi.versionName + " (build " + pi.getLongVersionCode() + ")");
        return apk;
    }

    private static String mb(long bytes) {
        return String.valueOf(Math.round(bytes / 1024f / 1024f * 10) / 10f);
    }

    /** The run's live output: written by this app, then appended to by the root installer. */
    static File progressFile(Context c) {
        return new File(c.getCacheDir(), "update.progress");
    }

    static String readProgress(Context c) {
        File f = progressFile(c);
        if (!f.isFile()) return "";
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8 * 1024];
            int n;
            while ((n = in.read(buf)) > 0 && bo.size() < 64 * 1024) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /** How the last run ended, by its output: "ok", "failed", or "" (none, or it never finished). */
    static String result(String progress) {
        if (progress.contains("\nRESULT=ok")) return "ok";
        if (progress.contains("\nRESULT=failed")) return "failed";
        return "";
    }

    /**
     * Install with root. Runs detached, because installing replaces this app and ends its
     * process: copy to /data/local/tmp (pm can read it there), install, clean up, and open the
     * app again. Every step is appended to the progress file (which starts as soFar, the
     * download's lines), and the last line says how it ended: RESULT=ok or RESULT=failed.
     *
     * System UI and the launcher are not restarted here any more: the reopened app sees that
     * they still run the previous build and asks.
     *
     * Returns su's exit code: 0 = root was granted and the installer is running.
     */
    static int install(Context c, File apk, String soFar) throws Exception {
        File prog = progressFile(c);
        // Made by this app, so it stays this app's file: root only appends to it.
        try (OutputStream out = new FileOutputStream(prog)) {
            out.write(soFar.getBytes("UTF-8"));
        }
        String tmp = "/data/local/tmp/hyperlumen-update.apk";
        File sh = new File(apk.getParentFile(), "update.sh");
        String script = "P='" + prog.getAbsolutePath() + "'\n"
                + "echo '- Installing with root (pm install)' >> \"$P\"\n"
                + "if ! { cp '" + apk.getAbsolutePath() + "' " + tmp + " && chmod 644 " + tmp + "; }; then\n"
                + "  echo '! Could not copy the APK to /data/local/tmp' >> \"$P\"\n"
                + "  echo 'RESULT=failed' >> \"$P\"\n"
                + "  exit 1\n"
                + "fi\n"
                + "out=$(pm install -r -d " + tmp + " 2>&1)\n"
                + "r=$?\n"
                + "rm -f " + tmp + "\n"
                + "printf '%s\\n' \"$out\" | sed 's/^/  /' >> \"$P\"\n"
                + "if [ $r -ne 0 ]; then\n"
                + "  echo \"! pm install failed (exit code $r)\" >> \"$P\"\n"
                + "  echo 'RESULT=failed' >> \"$P\"\n"
                + "  exit $r\n"
                + "fi\n"
                + "echo '- Installed' >> \"$P\"\n"
                + "echo 'RESULT=ok' >> \"$P\"\n"
                + "sleep 1\n"
                + "am start -n " + c.getPackageName() + "/.app.SettingsActivity --ez updated true >/dev/null 2>&1\n";
        try (OutputStream out = new FileOutputStream(sh)) {
            out.write(script.getBytes("UTF-8"));
        }
        // setsid + background: the script survives this app being replaced mid-way.
        Process p = Runtime.getRuntime().exec(new String[]{"su", "-c",
                "setsid sh '" + sh.getAbsolutePath() + "' >/dev/null 2>&1 &"});
        return p.waitFor();
    }

    private static String get(Context c, String url) throws Exception {
        HttpURLConnection con = open(c, url, true);
        try {
            int code = con.getResponseCode();
            if (code == 401 || code == 403) throw new Exception("GitHub refused the token (HTTP " + code + ")");
            if (code == 404) throw new Exception("repo not found: the token needs access to " + REPO);
            if (code != 200) throw new Exception("GitHub: HTTP " + code);
            try (InputStream in = con.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                return bo.toString("UTF-8");
            }
        } finally {
            con.disconnect();
        }
    }

    private static HttpURLConnection open(Context c, String url, boolean auth) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(15000);
        con.setReadTimeout(30000);
        con.setRequestProperty("Accept", "application/vnd.github+json");
        con.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        String t = token(c);
        if (auth && !t.isEmpty()) con.setRequestProperty("Authorization", "Bearer " + t);
        return con;
    }

    private Updater() {
    }
}
