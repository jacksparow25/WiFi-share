package com.app.shipshare;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Downloads the newest APK and hands it to Android's installer. */
final class Installer {
    interface Progress { void at(int percent); }

    static boolean allowed(Context c) {
        if (Build.VERSION.SDK_INT < 26 || c.getPackageManager().canRequestPackageInstalls()) return true;
        c.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + c.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        return false;
    }

    static void run(Context c, String url, Progress p) throws IOException {
        if (!url.startsWith("https://github.com/")) throw new IOException("Not a GitHub link.");
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(30000);
        h.setReadTimeout(60000);
        File f = new File(c.getCacheDir(), "update.apk");
        try {
            if (h.getResponseCode() != 200) throw new IOException("Server answered " + h.getResponseCode());
            long total = h.getContentLength(), got = 0;
            int last = -1;
            try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(f)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    got += n;
                    int pc = total > 0 ? (int) (got * 100 / total) : 0;
                    if (pc != last) p.at(last = pc);
                }
            }
            if (total > 0 && got < total) throw new IOException("Download stopped early.");
        } finally {
            h.disconnect();
        }
        Uri u = FileProvider.getUriForFile(c, c.getPackageName() + ".fileprovider", f);
        c.startActivity(new Intent(Intent.ACTION_VIEW)
                .setDataAndType(u, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK));
    }
}
