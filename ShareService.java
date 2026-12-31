package com.app.shipshare;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/** Wi-Fi Direct group + HTTP and SOCKS5 proxy, kept alive as a foreground service. */
@SuppressLint("MissingPermission")
public class ShareService extends Service {
    static final String HOST = "192.168.49.1";
    static final String SUBNET = "192.168.49.";
    static final int HTTP_PORT = 8282;
    static final int SOCKS_PORT = 1080;
    static final String STOP = "stop";

    static volatile String state = "off";
    static volatile String ssid = "";
    static volatile String pass = "";
    static volatile String error = "";
    static volatile int clients = 0;
    static final AtomicLong bytes = new AtomicLong();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private WifiP2pManager p2p;
    private WifiP2pManager.Channel channel;
    private ExecutorService pool;
    private ServerSocket http, socks;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifiLock;
    private int misses = 0;
    private boolean alive = false;

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (alive) return START_NOT_STICKY;
        alive = true;
        state = "starting";
        error = "";
        ssid = "";
        pass = "";
        clients = 0;
        bytes.set(0);
        Guard.load(this);
        Guard.newSession();
        try {
            foreground();
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shipshare:proxy");
            wake.acquire();
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "shipshare:wifi");
            wifiLock.acquire();

            pool = Executors.newCachedThreadPool();
            http = new ServerSocket(HTTP_PORT);
            socks = new ServerSocket(SOCKS_PORT);
            listen(http, false);
            listen(socks, true);

            p2p = (WifiP2pManager) getSystemService(Context.WIFI_P2P_SERVICE);
            if (p2p == null) throw new IOException("This phone has no Wi-Fi Direct.");
            channel = p2p.initialize(this, getMainLooper(), null);
            final String name = intent.getStringExtra("name");
            final String key = intent.getStringExtra("pass");
            final boolean only24 = intent.getBooleanExtra("only24", true);
            // Clear any old group first, then create ours.
            p2p.removeGroup(channel, new WifiP2pManager.ActionListener() {
                public void onSuccess() { handler.postDelayed(() -> create(name, key, only24), 800); }
                public void onFailure(int r) { create(name, key, only24); }
            });
        } catch (Exception e) {
            fail("Could not start: " + e.getMessage());
        }
        return START_NOT_STICKY;
    }

    private void create(String name, String key, boolean only24) {
        if (!alive) return;
        WifiP2pManager.ActionListener done = new WifiP2pManager.ActionListener() {
            public void onSuccess() { handler.postDelayed(ShareService.this::poll, 1000); }
            public void onFailure(int reason) {
                if (only24 && Build.VERSION.SDK_INT >= 29) create(name, key, false);
                else fail("Hotspot refused (code " + reason + "). Turn Wi-Fi on, turn Mobile hotspot off, then try again.");
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                WifiP2pConfig cfg = new WifiP2pConfig.Builder()
                        .setNetworkName("DIRECT-SS-" + name)
                        .setPassphrase(key)
                        .setGroupOperatingBand(only24 ? WifiP2pConfig.GROUP_OWNER_BAND_2GHZ : WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                        .build();
                p2p.createGroup(channel, cfg, done);
            } else {
                p2p.createGroup(channel, done);
            }
        } catch (Exception e) {
            fail("Hotspot error: " + e.getMessage());
        }
    }

    private void poll() {
        if (!alive) return;
        try {
            p2p.requestGroupInfo(channel, (WifiP2pGroup g) -> {
                if (!alive) return;
                if (g != null && g.isGroupOwner()) {
                    misses = 0;
                    ssid = g.getNetworkName();
                    pass = g.getPassphrase();
                    clients = g.getClientList().size();
                    state = "on";
                    help(clients > Guard.working());
                } else if (++misses > 5) {
                    fail("Hotspot was closed by the phone. Start again.");
                }
            });
        } catch (Exception e) {
            fail("Permission lost: " + e.getMessage());
        }
        handler.postDelayed(this::poll, 3000);
    }

    private int stuck = 0;

    /** Notification 2: a phone joined but is not using the proxy. */
    private void help(boolean noNet) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (!noNet) {
            stuck = 0;
            nm.cancel(2);
            return;
        }
        if (++stuck != 3) return;
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(new NotificationChannel("help", "Connection help", NotificationManager.IMPORTANCE_DEFAULT));
        int f = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), f);
        String text = "On that phone, open the Wi-Fi settings. Set Proxy to Manual, IP address " + HOST
                + ", port " + HTTP_PORT + ", then Save.";
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, "help") : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Connected but no internet?")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true);
        nm.notify(2, b.build());
    }

    private void fail(String msg) {
        error = msg;
        stopSelf();
    }

    private void listen(ServerSocket server, boolean isSocks) {
        pool.execute(() -> {
            while (!server.isClosed()) {
                try {
                    Socket c = server.accept();
                    // Only devices on our own hotspot. Never serve the ship network.
                    String ip = c.getInetAddress().getHostAddress();
                    if (!ip.startsWith(SUBNET) || !Guard.admit(ip)) {
                        close(c);
                        continue;
                    }
                    pool.execute(() -> serve(c, isSocks));
                } catch (Exception ignored) { }
            }
        });
    }

    private void serve(Socket c, boolean isSocks) {
        Socket s = null;
        try {
            c.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(c.getInputStream());
            OutputStream out = c.getOutputStream();
            if (isSocks) {
                if (read(in) != 5) return;
                skip(in, read(in));
                out.write(new byte[]{5, 0});
                if (read(in) != 5) return;
                int cmd = read(in);
                read(in);
                int type = read(in);
                String host;
                if (type == 1) host = InetAddress.getByAddress(readN(in, 4)).getHostAddress();
                else if (type == 3) host = new String(readN(in, read(in)), "US-ASCII");
                else if (type == 4) host = InetAddress.getByAddress(readN(in, 16)).getHostAddress();
                else return;
                int port = (read(in) << 8) | read(in);
                if (cmd != 1) {
                    out.write(new byte[]{5, 7, 0, 1, 0, 0, 0, 0, 0, 0});
                    return;
                }
                s = connect(host, port);
                out.write(new byte[]{5, 0, 0, 1, 0, 0, 0, 0, 0, 0});
            } else {
                String head = readHead(in);
                String[] lines = head.split("\r\n");
                String[] first = lines[0].split(" ");
                if (first.length < 3) return;
                if (first[0].equalsIgnoreCase("CONNECT")) {
                    int i = first[1].lastIndexOf(':');
                    s = connect(strip(first[1].substring(0, i)), Integer.parseInt(first[1].substring(i + 1)));
                    out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes("US-ASCII"));
                } else {
                    java.net.URL u = new java.net.URL(first[1]);
                    s = connect(strip(u.getHost()), u.getPort() < 0 ? 80 : u.getPort());
                    String path = u.getFile().isEmpty() ? "/" : u.getFile();
                    StringBuilder b = new StringBuilder(first[0] + " " + path + " " + first[2] + "\r\n");
                    for (int i = 1; i < lines.length; i++) {
                        String low = lines[i].toLowerCase(java.util.Locale.ROOT);
                        if (lines[i].isEmpty() || low.startsWith("proxy-") || low.startsWith("connection:")) continue;
                        b.append(lines[i]).append("\r\n");
                    }
                    b.append("Connection: close\r\n\r\n");
                    s.getOutputStream().write(b.toString().getBytes("ISO-8859-1"));
                }
            }
            c.setSoTimeout(0);
            relay(c, in, s);
        } catch (Exception ignored) {
        } finally {
            close(c);
            close(s);
        }
    }

    private Network wifiNetwork() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && !nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return n;
        }
        return null;
    }

    /** Uses the ship Wi-Fi when connected, so mobile data is not spent by mistake. */
    private Socket connect(String host, int port) throws IOException {
        Network n = wifiNetwork();
        InetAddress[] all = n != null ? n.getAllByName(host) : InetAddress.getAllByName(host);
        IOException last = new IOException("Cannot reach " + host);
        for (InetAddress a : all) {
            if (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.getHostAddress().startsWith(SUBNET)) continue;
            Socket s = n != null ? n.getSocketFactory().createSocket() : new Socket();
            try {
                s.connect(new InetSocketAddress(a, port), 15000);
                s.setKeepAlive(true);
                return s;
            } catch (IOException e) {
                last = e;
                close(s);
            }
        }
        throw last;
    }

    private void relay(Socket c, InputStream cin, Socket s) throws Exception {
        c.setKeepAlive(true);
        final String ip = c.getInetAddress().getHostAddress();
        Thread up = new Thread(() -> {
            try {
                copy(cin, s.getOutputStream(), ip);
                s.shutdownOutput();
            } catch (Exception e) {
                close(s);
                close(c);
            }
        });
        up.start();
        try {
            copy(s.getInputStream(), c.getOutputStream(), ip);
        } finally {
            close(c);
            close(s);
            up.join(2000);
        }
    }

    private static void copy(InputStream in, OutputStream out, String ip) throws IOException {
        byte[] buf = new byte[32768];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (!Guard.pass(ip, n)) throw new IOException("cut off");
            out.write(buf, 0, n);
            out.flush();
            bytes.addAndGet(n);
        }
    }

    private static int read(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("closed");
        return b;
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) read(in);
        return b;
    }

    private static void skip(InputStream in, int n) throws IOException { readN(in, n); }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int m = 0;
        while (m != 0x0d0a0d0a) {
            int b = read(in);
            o.write(b);
            m = (m << 8) | b;
            if (o.size() > 65536) throw new IOException("header too long");
        }
        return o.toString("ISO-8859-1");
    }

    private static String strip(String h) { return h.replace("[", "").replace("]", ""); }

    private static void close(java.io.Closeable c) {
        if (c != null) try { c.close(); } catch (Exception ignored) { }
    }

    String source() { return wifiNetwork() != null ? "Wi-Fi" : "No Wi-Fi"; }

    private void foreground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(new NotificationChannel("share", "Sharing", NotificationManager.IMPORTANCE_LOW));
        int f = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), f);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, ShareService.class).setAction(STOP), f);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, "share") : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("WiFi share is on")
                .setContentText("Sharing your Wi-Fi")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build());
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(1, b.build());
    }

    @Override
    public void onDestroy() {
        alive = false;
        state = "off";
        clients = 0;
        handler.removeCallbacksAndMessages(null);
        ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).cancel(2);
        close(http);
        close(socks);
        if (pool != null) pool.shutdownNow();
        if (p2p != null && channel != null) p2p.removeGroup(channel, null);
        if (wake != null && wake.isHeld()) wake.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        super.onDestroy();
    }
}
