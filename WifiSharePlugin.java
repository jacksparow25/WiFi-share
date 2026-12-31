package com.app.shipshare;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.Settings;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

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
        else call.reject("Permission needed. Phone Settings > Apps > ShipShare > Permissions.");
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
                .putExtra("name", call.getString("name", "ShipShare"))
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
        o.put("host", ShareService.HOST);
        o.put("port", ShareService.HTTP_PORT);
        o.put("socks", ShareService.SOCKS_PORT);
        call.resolve(o);
    }

    @PluginMethod
    public void battery(PluginCall call) {
        try {
            getActivity().startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            call.resolve();
        } catch (Exception e) {
            call.reject("Open Settings > Apps > ShipShare > Battery > Unrestricted.");
        }
    }
}
