package com.app.shipshare;

import android.Manifest;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.Settings;

import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import org.json.JSONException;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

@CapacitorPlugin(name = "WifiShare", permissions = {
        @Permission(alias = "nearby", strings = {"android.permission.NEARBY_WIFI_DEVICES"}),
        @Permission(alias = "notify", strings = {"android.permission.POST_NOTIFICATIONS"}),
        @Permission(alias = "location", strings = {Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION})
})
public class WifiSharePlugin extends Plugin {

    private String need() { return Build.VERSION.SDK_INT >= 33 ? "nearby" : "location"; }

    @PluginMethod
    public void start(PluginCall call) {
        if (getPermissionState(need()) != PermissionState.GRANTED) {
            String[] ask = Build.VERSION.SDK_INT >= 33 ? new String[]{"nearby", "notify"} : new String[]{"location"};
            requestPermissionForAliases(ask, call, "permDone");
            return;
        }
        begin(call);
    }

    @PermissionCallback
    private void permDone(PluginCall call) {
        if (getPermissionState(need()) == PermissionState.GRANTED) begin(call);
        else call.reject("Permission needed. Phone Settings > Apps > WiFi share > Permissions.");
    }

    private void begin(PluginCall call) {
        Context c = getContext();
        WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (!wm.isWifiEnabled()) {
            call.reject("Turn Wi-Fi on first.");
            return;
        }
        if (Build.VERSION.SDK_INT < 33) {
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER) && !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                call.reject("Turn Location on first (Android needs it for hotspot).");
                return;
            }
        }
        Intent i = new Intent(c, ShareService.class)
                .putExtra("name", call.getString("name", "WiFiShare"))
                .putExtra("pass", call.getString("pass", "12345678"))
                .putExtra("only24", call.getBoolean("only24", true));
        try {
            ShareService.state = "starting";
            ShareService.error = "";
            ContextCompat.startForegroundService(c, i);
            call.resolve();
        } catch (Exception e) {
            ShareService.state = "off";
            call.reject("Could not start: " + e.getMessage());
        }
    }

    @PluginMethod
    public void stop(PluginCall call) {
        getContext().stopService(new Intent(getContext(), ShareService.class));
        call.resolve();
    }

    @PluginMethod
    public void status(PluginCall call) {
        ConnectivityManager cm = (ConnectivityManager) getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        boolean wifi = false;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) wifi = true;
        }
        JSObject o = new JSObject();
        o.put("state", ShareService.state);
        o.put("ssid", ShareService.ssid);
        o.put("pass", ShareService.pass);
        o.put("error", ShareService.error);
        o.put("clients", ShareService.clients);
        o.put("bytes", ShareService.bytes.get());
        o.put("wifi", wifi);
        o.put("joined", joined());
        o.put("host", ShareService.HOST);
        o.put("port", ShareService.HTTP_PORT);
        o.put("socks", ShareService.SOCKS_PORT);
        try {
            Guard.load(getContext());
            o.put("guard", Guard.snapshot());
            o.put("apk", getContext().getPackageManager().getPackageInfo(getContext().getPackageName(), 0).versionName);
        } catch (JSONException | android.content.pm.PackageManager.NameNotFoundException ignored) { }
        call.resolve(o);
    }

    /** True when this phone has joined another phone's WiFi share. */
    private boolean joined() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    String ip = a.getHostAddress();
                    if (ip.startsWith(ShareService.SUBNET) && !ip.equals(ShareService.HOST)) return true;
                }
            }
        } catch (Exception ignored) { }
        return false;
    }

    @PluginMethod
    public void rules(PluginCall call) {
        Guard.load(getContext());
        Guard.rules(getContext(), call.getBoolean("approve", false), call.getInt("maxDev", 0),
                call.getInt("devMB", 0), call.getInt("totalMB", 0), call.getInt("kbps", 0));
        call.resolve();
    }

    @PluginMethod
    public void device(PluginCall call) {
        Guard.load(getContext());
        Guard.action(getContext(), call.getString("ip", ""), call.getString("do", ""));
        call.resolve();
    }

    @PluginMethod
    public void installApk(PluginCall call) {
        final String url = call.getString("url", "");
        if (!Installer.allowed(getContext())) {
            call.reject("Allow installs from WiFi share, then tap again.");
            return;
        }
        new Thread(() -> {
            try {
                Installer.run(getContext(), url, pc -> notifyListeners("apk", new JSObject().put("percent", pc)));
                call.resolve();
            } catch (Exception e) {
                call.reject("Download failed: " + e.getMessage());
            }
        }).start();
    }

    @PluginMethod
    public void qr(PluginCall call) {
        try {
            Map<EncodeHintType, Object> hints = new HashMap<>();
            hints.put(EncodeHintType.MARGIN, 3);
            BitMatrix m = new QRCodeWriter().encode(call.getString("text", ""), BarcodeFormat.QR_CODE, 0, 0, hints);
            StringBuilder bits = new StringBuilder();
            for (int y = 0; y < m.getHeight(); y++)
                for (int x = 0; x < m.getWidth(); x++) bits.append(m.get(x, y) ? '1' : '0');
            JSObject o = new JSObject();
            o.put("size", m.getWidth());
            o.put("bits", bits.toString());
            call.resolve(o);
        } catch (Exception e) {
            call.reject("QR failed: " + e.getMessage());
        }
    }

    @PluginMethod
    public void shareApk(PluginCall call) {
        new Thread(() -> {
            try {
                Context c = getContext();
                File f = new File(c.getCacheDir(), "WiFi-share.apk");
                try (InputStream in = new FileInputStream(c.getApplicationInfo().sourceDir);
                     OutputStream out = new FileOutputStream(f)) {
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                }
                Uri u = FileProvider.getUriForFile(c, c.getPackageName() + ".fileprovider", f);
                Intent send = new Intent(Intent.ACTION_SEND)
                        .setType("application/vnd.android.package-archive")
                        .putExtra(Intent.EXTRA_STREAM, u)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                send.setClipData(ClipData.newRawUri("WiFi share", u));
                getActivity().startActivity(Intent.createChooser(send, "Send app")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                call.resolve();
            } catch (Exception e) {
                call.reject("Could not send: " + e.getMessage());
            }
        }).start();
    }

    @PluginMethod
    public void wifiSettings(PluginCall call) {
        try {
            getActivity().startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
            call.resolve();
        } catch (Exception e) {
            call.reject("Open Settings > Wi-Fi.");
        }
    }

    @PluginMethod
    public void battery(PluginCall call) {
        try {
            getActivity().startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            call.resolve();
        } catch (Exception e) {
            call.reject("Open Settings > Apps > WiFi share > Battery > Unrestricted.");
        }
    }
}
