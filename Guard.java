package com.app.shipshare;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Who may use the proxy, and how much. Devices are told apart by their hotspot IP address. */
final class Guard {
    static final class Dev {
        final AtomicLong used = new AtomicLong();
        volatile boolean admitted;
        private long next;
    }

    static final Map<String, Dev> devices = new ConcurrentHashMap<>();
    static volatile boolean approve;
    static volatile int maxDev, devMB, totalMB, kbps;
    private static Set<String> blocked = new HashSet<>();
    private static Set<String> allowed = new HashSet<>();

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("ws_guard", Context.MODE_PRIVATE);
    }

    static synchronized void load(Context c) {
        SharedPreferences p = prefs(c);
        approve = p.getBoolean("approve", false);
        maxDev = p.getInt("maxDev", 0);
        devMB = p.getInt("devMB", 0);
        totalMB = p.getInt("totalMB", 0);
        kbps = p.getInt("kbps", 0);
        blocked = new HashSet<>(p.getStringSet("blocked", new HashSet<>()));
        allowed = new HashSet<>(p.getStringSet("allowed", new HashSet<>()));
    }

    private static synchronized void save(Context c) {
        prefs(c).edit().putBoolean("approve", approve).putInt("maxDev", maxDev).putInt("devMB", devMB)
                .putInt("totalMB", totalMB).putInt("kbps", kbps)
                .putStringSet("blocked", new HashSet<>(blocked))
                .putStringSet("allowed", new HashSet<>(allowed)).apply();
    }

    static synchronized void rules(Context c, boolean a, int max, int dev, int total, int speed) {
        approve = a;
        maxDev = Math.max(0, max);
        devMB = Math.max(0, dev);
        totalMB = Math.max(0, total);
        kbps = Math.max(0, speed);
        save(c);
    }

    static synchronized void action(Context c, String ip, String what) {
        blocked.remove(ip);
        allowed.remove(ip);
        Dev d = devices.get(ip);
        if ("block".equals(what)) {
            blocked.add(ip);
            if (d != null) d.admitted = false;
        } else if ("allow".equals(what)) {
            allowed.add(ip);
            if (d != null) d.admitted = true;
        }
        save(c);
    }

    static void newSession() { devices.clear(); }

    /** How many devices have actually moved data. */
    static int working() {
        int n = 0;
        for (Dev d : devices.values()) if (d.used.get() > 0) n++;
        return n;
    }

    private static boolean over(Dev d) {
        return (devMB > 0 && d.used.get() >= devMB * 1048576L)
                || (totalMB > 0 && ShareService.bytes.get() >= totalMB * 1048576L);
    }

    /** Called for every new connection. */
    static synchronized boolean admit(String ip) {
        Dev d = devices.get(ip);
        if (d == null) {
            d = new Dev();
            devices.put(ip, d);
        }
        if (blocked.contains(ip) || over(d)) return false;
        if (approve && !allowed.contains(ip)) return false;
        if (!d.admitted && maxDev > 0 && !allowed.contains(ip)) {
            int n = 0;
            for (Dev x : devices.values()) if (x.admitted) n++;
            if (n >= maxDev) return false;
        }
        d.admitted = true;
        return true;
    }

    /** Called for every block of data. Returns false when the device must be cut off. */
    static boolean pass(String ip, int bytes) {
        Dev d = devices.get(ip);
        if (d == null) return false;
        synchronized (Guard.class) {
            if (blocked.contains(ip) || (approve && !allowed.contains(ip))) return false;
        }
        if (over(d)) return false;
        d.used.addAndGet(bytes);
        int k = kbps;
        if (k > 0) {
            long wait;
            synchronized (d) {
                long now = System.currentTimeMillis();
                d.next = Math.max(d.next, now) + bytes * 1000L / (k * 1024L);
                wait = d.next - now;
            }
            if (wait > 50) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return true;
    }

    static synchronized JSONObject snapshot() throws JSONException {
        JSONArray list = new JSONArray();
        Set<String> ips = new HashSet<>(devices.keySet());
        ips.addAll(blocked);
        for (String ip : ips) {
            Dev d = devices.get(ip);
            String s = blocked.contains(ip) ? "blocked"
                    : (approve && !allowed.contains(ip)) ? "waiting"
                    : d != null && over(d) ? "limit"
                    : d != null && d.admitted ? "allowed" : "full";
            list.put(new JSONObject().put("ip", ip).put("state", s).put("bytes", d == null ? 0 : d.used.get()));
        }
        return new JSONObject().put("list", list).put("approve", approve).put("maxDev", maxDev)
                .put("devMB", devMB).put("totalMB", totalMB).put("kbps", kbps);
    }
}
