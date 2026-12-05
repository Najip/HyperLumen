package io.github.najip.hyperlumen.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * In-app updater: the newest build of a channel (a GitHub release with the APK attached),
 * installed with root (pm install), then System UI and the launcher restarted so LSPosed loads it.
 *
 * The repo is private, so GitHub's API needs a token: a fine-grained personal access token with
 * read-only "Contents" (and "Metadata") on this repo only. It's kept in this app's own private
 * storage, never in the settings shared with System UI.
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
        String name, version, tag;      // APK file name, version (v0.2.1-canary-abc1234), release tag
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
     * Download the release's APK to the app's cache. GitHub answers with a redirect to storage
     * that must be fetched without our token.
     */
    static File download(Context c, Build b) throws Exception {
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
        if (code != 200) throw new Exception("download failed: HTTP " + code);
        File raw = new File(c.getCacheDir(), "update.bin");
        try (InputStream in = con.getInputStream(); OutputStream out = new FileOutputStream(raw)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } finally {
            con.disconnect();
        }
        File apk = new File(c.getCacheDir(), "update.apk");
        try (ZipFile z = new ZipFile(raw)) {
            if (z.getEntry("AndroidManifest.xml") != null) {
                if (!raw.renameTo(apk)) throw new Exception("could not save the APK");
                return apk;
            }
            for (java.util.Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".apk")) continue;
                try (InputStream in = z.getInputStream(e); OutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                return apk;
            }
        } finally {
            //noinspection ResultOfMethodCallIgnored
            raw.delete();
        }
        throw new Exception("no APK in the download");
    }

    /**
     * Install with root. Runs detached, because installing replaces this app and ends its
     * process: copy to /data/local/tmp (pm can read it there), install, clean up, then restart
     * System UI and the launcher so LSPosed hooks the new version.
     */
    static int install(File apk) throws Exception {
        String tmp = "/data/local/tmp/hyperlumen-update.apk";
        File sh = new File(apk.getParentFile(), "update.sh");
        String script = "cp '" + apk.getAbsolutePath() + "' " + tmp + " && chmod 644 " + tmp + " || exit 1\n"
                + "pm install -r -d " + tmp + "\n"
                + "r=$?\n"
                + "rm -f " + tmp + "\n"
                + "[ $r -eq 0 ] || exit $r\n"
                + "sleep 1\n"
                + "killall com.android.systemui || pkill -f com.android.systemui\n"
                + "am force-stop com.miui.home\n";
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
