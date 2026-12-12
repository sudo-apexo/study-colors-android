package io.github.sudoapexo.studycolors;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.webkit.WebView;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One-tap updates. Looks at the "latest" release of this app on GitHub, downloads the new
 * APK, and hands it to Android's installer. Android always shows its own Install button;
 * it only accepts the file because it is signed with the same key as the installed app.
 */
final class Updater {

    private static final String RELEASE_URL =
            "https://api.github.com/repos/sudo-apexo/study-colors-android/releases/tags/latest";
    private static final String APK_URL =
            "https://github.com/sudo-apexo/study-colors-android/releases/download/latest/StudyColors.apk";
    private static final String BUILD_TXT_URL =
            "https://github.com/sudo-apexo/study-colors-android/releases/download/latest/build.txt";
    private static final String RELEASE_PAGE_URL =
            "https://github.com/sudo-apexo/study-colors-android/releases/tag/latest";

    private static HttpURLConnection open(String u, int timeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        c.setUseCaches(false);
        c.setRequestProperty("User-Agent", "StudyColors-Android");
        return c;
    }

    private static final Pattern BUILD = Pattern.compile("build:\\s*(\\d+)");

    private final Activity activity;
    private final WebView web;
    private File ready;
    private String downloadUrl;
    private volatile boolean busy;
    private boolean pendingInstall;

    Updater(Activity activity, WebView web) {
        this.activity = activity;
        this.web = web;
    }

    int installedBuild() {
        try {
            return (int) activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    String installedName() {
        try {
            return activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    /** Sends {state, ...} to the page. */
    private void report(String state, String extra) {
        final String js = "window.__studyUpdate&&window.__studyUpdate({state:'" + state + "'"
                + (extra == null ? "" : "," + extra) + "})";
        activity.runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    void check() {
        if (busy) return;
        busy = true;
        if (ready != null) {
            ready.delete();
            ready = null;
        }
        report("checking", null);
        new Thread(() -> {
            try {
                // GitHub's API allows only 60 requests an hour per IP address, and phones on mobile data often
                // share one, so it can answer 403. Fall back to plain download links, which have no such limit.
                int remote = -1;
                String url = APK_URL;
                String why = "";
                try {
                    HttpURLConnection c = open(RELEASE_URL, 12000);
                    c.setRequestProperty("Accept", "application/vnd.github+json");
                    int code = c.getResponseCode();
                    if (code != 200) throw new Exception("http " + code);
                    JSONObject json = new JSONObject(read(c.getInputStream()));
                    Matcher m = BUILD.matcher(json.optString("body", ""));
                    remote = m.find() ? Integer.parseInt(m.group(1)) : 0;
                } catch (Exception e) {
                    why = String.valueOf(e.getMessage());
                }
                if (remote < 0) {
                    try {
                        HttpURLConnection c = open(BUILD_TXT_URL, 12000);
                        if (c.getResponseCode() == 200) remote = Integer.parseInt(read(c.getInputStream()).trim());
                    } catch (Exception ignored) { }
                }
                if (remote < 0) {
                    try {
                        HttpURLConnection c = open(RELEASE_PAGE_URL, 15000);
                        if (c.getResponseCode() == 200) {
                            Matcher m = BUILD.matcher(read(c.getInputStream()));
                            if (m.find()) remote = Integer.parseInt(m.group(1));
                        }
                    } catch (Exception ignored) { }
                }
                if (remote < 0) throw new Exception(why.isEmpty() ? "no data" : why);
                downloadUrl = url;
                report(remote > installedBuild() ? "available" : "current", "build:" + remote);
            } catch (Exception e) {
                String d = String.valueOf(e.getMessage()).replaceAll("[^A-Za-z0-9 .:_-]", "");
                report("error", "code:'check',detail:'" + d + "'");
            } finally {
                busy = false;
            }
        }).start();
    }

    void install() {
        if (ready != null && ready.exists()) {
            launchInstaller();
            return;
        }
        if (busy) return;
        if (downloadUrl == null) {
            // Nothing checked yet: check first, the page then asks again if an update exists.
            check();
            return;
        }
        busy = true;
        report("downloading", "percent:0");
        final String url = downloadUrl;
        new Thread(() -> {
            try {
                File dir = new File(activity.getCacheDir(), "updates");
                dir.mkdirs();
                File out = new File(dir, "StudyColors.apk");
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                if (c.getResponseCode() != 200) throw new Exception("http " + c.getResponseCode());
                long total = c.getContentLengthLong();
                long done = 0;
                int last = -1;
                try (InputStream in = c.getInputStream();
                     FileOutputStream fo = new FileOutputStream(out)) {
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        fo.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int p = (int) (done * 100 / total);
                            if (p != last) {
                                last = p;
                                report("downloading", "percent:" + p);
                            }
                        }
                    }
                }
                if (done < 100000) throw new Exception("too small");
                android.content.pm.PackageInfo info = activity.getPackageManager()
                        .getPackageArchiveInfo(out.getAbsolutePath(), 0);
                if (info == null || info.getLongVersionCode() <= installedBuild()) {
                    out.delete();
                    throw new Exception("not newer");
                }
                ready = out;
                report("ready", null);
                activity.runOnUiThread(this::launchInstaller);
            } catch (Exception e) {
                report("error", "code:'download'");
            } finally {
                busy = false;
            }
        }).start();
    }

    /** Called when the app comes back to the front, e.g. after the permission screen. */
    void resumed() {
        if (ready != null && ready.exists() && !busy && activity.getPackageManager().canRequestPackageInstalls()) {
            if (pendingInstall) {
                pendingInstall = false;
                launchInstaller();
            } else {
                report("ready", null);
            }
        }
    }

    private void launchInstaller() {
        if (ready == null || !ready.exists()) return;
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            pendingInstall = true;
            report("permission", null);
            Intent s = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(s);
            return;
        }
        Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".updates", ready);
        Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        report("installing", null);
        activity.startActivity(i);
    }

    private static String read(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return b.toString("UTF-8");
    }
}
