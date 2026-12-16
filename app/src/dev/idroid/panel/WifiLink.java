// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.TransportInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The client end of ikernel's Wi-Fi link (kernel/hostlink.h): mirrors Android's live
 * Wi-Fi state, link properties, security type, and signal metrics into iOS's en0 bridge
 * (kernel/wifi.h). Without location permission Android redacts SSID and BSSID, in which
 * case the guest receives the synthetic "Android Wi-Fi" identity.
 *
 * <p>The same link carries the networks Android's last scan saw ('IDWS' records), which
 * iOS's Settings lists under "Networks". Android's scan results need the location permission
 * (asked at the first start) and Location turned on; without them the list holds only the
 * network the phone is on. Joining another network still happens in Android's settings.
 */
final class WifiLink {
    private static final int MAGIC = 0x46574449;  // 'IDWF'
    private static final int SCAN_MAGIC = 0x53574449;  // 'IDWS'
    private static final int JOIN_MAGIC = 0x4a574449;  // 'IDWJ'
    private static final int RESCAN_MAGIC = 0x52574449;  // 'IDWR'
    private static final int MAX_SCAN = 48;           // wifi::kMaxScanEntries
    private static final int SCAN_ENTRY = 52;         // sizeof(wifi::ScanEntry)
    // Android scans when iOS does (its Settings' Wi-Fi page scans every few seconds), at most
    // this often: Android lets a foreground app start four scans in two minutes. Only while
    // the iOS screen is in front, so a phone in a pocket or another app in front costs nothing.
    private static final long SCAN_MIN_GAP_MS = 30_000;
    private static final byte[] FALLBACK_SSID = "Android Wi-Fi".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FALLBACK_BSSID = {0x02, (byte) 0xd2, 0x7a, 0x00, 0x00, 0x02};

    private static final byte SEC_UNKNOWN = 0;
    private static final byte SEC_OPEN = 1;
    private static final byte SEC_WEP = 2;
    private static final byte SEC_WPA2_PSK = 3;
    private static final byte SEC_WPA3_SAE = 4;
    private static final byte SEC_EAP = 5;

    private static final class NetEntry {
        NetworkCapabilities caps;
        LinkProperties props;
    }

    private static WifiLink instance;
    /** The iOS screen while it is in front (MainActivity), which opens the picker. */
    private static volatile android.app.Activity front;

    /** MainActivity in front (onResume) or not (onPause, with null). */
    static void setFront(android.app.Activity a) {
        front = a;
        WifiLink cur;
        synchronized (WifiLink.class) {
            cur = instance;
        }
        if (a != null && cur != null) cur.requestScan();  // back in front: a fresh list (rate-limited)
    }

    private final Context app;
    private final Object lock = new Object();
    private final LinkedHashMap<Network, NetEntry> wifiNetworks = new LinkedHashMap<>();
    private byte[] last;
    private boolean fresh;
    private byte[] lastScan;
    private boolean freshScan;
    private long lastScanAt = -SCAN_MIN_GAP_MS;  // lock
    private long lastPickerAt = -15_000;         // lock
    private final HashMap<String, Long> pickerAsked = new HashMap<>();  // lock: SSID -> when
    private long connectedAt;                    // lock: when the current connection was made
    private int quickLosses;                     // lock: connections that ended within a second
    private boolean warnedScanAccess;
    private String lastSeen;                     // lock: the last state logged
    private LocalSocket socket;
    private boolean started;
    private int sessionGen;
    private Thread worker;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver receiver;

    private WifiLink(Context c) {
        app = c;
    }

    static File socketPath(Context c) {
        return new File(Kernel.home(c), "wifi.sock");
    }

    static synchronized void start(Context c) {
        if (instance == null) instance = new WifiLink(c.getApplicationContext());
        instance.begin();
    }

    static synchronized void stop() {
        if (instance != null) instance.shutdown();
    }

    /** Nudges the link to re-send when Android's default IPv4 route changes (e.g. VPN or cellular). */
    static void refresh() {
        WifiLink cur;
        synchronized (WifiLink.class) {
            cur = instance;
        }
        if (cur != null) cur.publishIfStarted();
    }

    private void begin() {
        final int gen;
        synchronized (lock) {
            if (started) return;
            started = true;
            gen = ++sessionGen;
            wifiNetworks.clear();
        }

        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm != null) {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            ConnectivityManager.NetworkCallback cb = createNetworkCallback(cm);
            try {
                cm.registerNetworkCallback(req, cb);
                synchronized (lock) {
                    if (sessionGen == gen) networkCallback = cb;
                    else cm.unregisterNetworkCallback(cb);
                }
            } catch (SecurityException ignored) {
            }

            // Seed initial snapshot from the current active network if it is non-VPN Wi-Fi.
            try {
                Network cur = cm.getActiveNetwork();
                if (cur != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(cur);
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                        LinkProperties props = cm.getLinkProperties(cur);
                        synchronized (lock) {
                            if (sessionGen == gen) {
                                NetEntry e = new NetEntry();
                                e.caps = caps;
                                e.props = props;
                                wifiNetworks.put(cur, e);
                            }
                        }
                    }
                }
            } catch (SecurityException ignored) {
            }
        }

        BroadcastReceiver r = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (WifiManager.SCAN_RESULTS_AVAILABLE_ACTION.equals(intent.getAction())) publishScan();
                else publishIfStarted();
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.RSSI_CHANGED_ACTION);
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33)
            app.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED);
        else
            app.registerReceiver(r, filter);

        Thread t;
        synchronized (lock) {
            if (sessionGen != gen) {
                try {
                    app.unregisterReceiver(r);
                } catch (IllegalArgumentException ignored) {
                }
                return;
            }
            receiver = r;
            t = new Thread(() -> run(gen), "wifi-link");
            worker = t;
        }

        publish();
        publishScan();
        t.start();
        requestScan();
    }

    private void shutdown() {
        ConnectivityManager.NetworkCallback cb;
        BroadcastReceiver r;
        LocalSocket s;
        Thread t;
        synchronized (lock) {
            if (!started) return;
            started = false;
            sessionGen++;
            fresh = false;
            freshScan = false;
            lastScan = null;
            wifiNetworks.clear();
            cb = networkCallback;
            networkCallback = null;
            r = receiver;
            receiver = null;
            s = socket;
            socket = null;
            t = worker;
            worker = null;
            lock.notifyAll();
        }
        if (cb != null) {
            ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
            if (cm != null) {
                try {
                    cm.unregisterNetworkCallback(cb);
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        if (r != null) {
            try {
                app.unregisterReceiver(r);
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (t != null) t.interrupt();
    }

    /**
     * Has Android scan afresh, when iOS scanned (an 'IDWR' from ikernel) or the link starts: at
     * most every SCAN_MIN_GAP_MS, and only with the iOS screen in front and the display on. The
     * results come by broadcast (publishScan).
     */
    @SuppressWarnings("deprecation")
    private void requestScan() {
        WifiManager wm = app.getSystemService(WifiManager.class);
        PowerManager pm = app.getSystemService(PowerManager.class);
        if (wm == null || front == null || (pm != null && !pm.isInteractive())) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (lock) {
            if (!started || now - lastScanAt < SCAN_MIN_GAP_MS) return;
            lastScanAt = now;
        }
        try {
            if (wm.isWifiEnabled()) wm.startScan();
        } catch (RuntimeException e) {
            android.util.Log.w("iDroid", "wifi: cannot start a scan: " + e);
        }
    }

    /** Whether Android will give this app its scan results, said once in the log where not. */
    private boolean canReadScans() {
        boolean fine = app.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
        boolean on = true;
        if (Build.VERSION.SDK_INT >= 28) {
            android.location.LocationManager lm = app.getSystemService(android.location.LocationManager.class);
            on = lm == null || lm.isLocationEnabled();
        }
        if ((!fine || !on) && !warnedScanAccess) {
            warnedScanAccess = true;
            // Without precise location, or with Location off, Android hands out no scan: iOS's
            // Settings lists only the network the phone is on.
            android.util.Log.w("iDroid", "wifi: nearby networks need " + (!fine
                    ? "the precise location permission" : "Location turned on"));
        }
        return fine && on;
    }

    private static byte mapScanSecurity(ScanResult sr) {
        if (Build.VERSION.SDK_INT >= 33) {
            int[] types = sr.getSecurityTypes();
            byte best = SEC_UNKNOWN;
            for (int t : types) {
                byte m;
                switch (t) {
                    case WifiInfo.SECURITY_TYPE_OPEN:
                    case WifiInfo.SECURITY_TYPE_OWE:
                        m = SEC_OPEN;
                        break;
                    case WifiInfo.SECURITY_TYPE_WEP:
                        m = SEC_WEP;
                        break;
                    case WifiInfo.SECURITY_TYPE_PSK:
                        m = SEC_WPA2_PSK;
                        break;
                    case WifiInfo.SECURITY_TYPE_SAE:
                        m = SEC_WPA3_SAE;
                        break;
                    case WifiInfo.SECURITY_TYPE_EAP:
                    case WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE:
                    case WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT:
                    case WifiInfo.SECURITY_TYPE_PASSPOINT_R1_R2:
                    case WifiInfo.SECURITY_TYPE_PASSPOINT_R3:
                        m = SEC_EAP;
                        break;
                    default:
                        m = SEC_UNKNOWN;
                }
                // A transition network (PSK and SAE) is listed as the one most devices join.
                if (m == SEC_WPA2_PSK || best == SEC_UNKNOWN) best = m;
            }
            if (best != SEC_UNKNOWN) return best;
        }
        String caps = sr.capabilities == null ? "" : sr.capabilities;
        if (caps.contains("EAP")) return SEC_EAP;
        if (caps.contains("PSK")) return SEC_WPA2_PSK;
        if (caps.contains("SAE")) return SEC_WPA3_SAE;
        if (caps.contains("WEP")) return SEC_WEP;
        return SEC_OPEN;
    }

    @SuppressWarnings("deprecation")
    private static byte[] scanSsid(ScanResult sr) {
        if (Build.VERSION.SDK_INT >= 33 && sr.getWifiSsid() != null) {
            byte[] raw = sr.getWifiSsid().getBytes();
            return raw;
        }
        String s = sr.SSID;
        if (s == null) return new byte[0];
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** Sends the networks of Android's last scan: the strongest access point of each name. */
    private void publishScan() {
        WifiManager wm = app.getSystemService(WifiManager.class);
        List<ScanResult> results = null;
        if (wm != null && canReadScans()) {
            try {
                results = wm.getScanResults();
            } catch (SecurityException ignored) {
            }
        }
        if (results == null) results = Collections.emptyList();
        // Results older than a few minutes are networks the phone may have walked away from.
        long nowUs = SystemClock.elapsedRealtime() * 1000L;
        HashMap<String, ScanResult> strongest = new HashMap<>();
        HashMap<String, byte[]> names = new HashMap<>();
        for (ScanResult sr : results) {
            if (sr == null) continue;
            if (sr.timestamp > 0 && nowUs - sr.timestamp > 5L * 60 * 1000 * 1000) continue;
            byte[] ssid = scanSsid(sr);
            if (ssid.length == 0 || ssid.length > 32) continue;
            if (parseMac(sr.BSSID) == null) continue;
            // The iPhone iOS runs as has no 6 GHz radio (kernel/wifi.cpp lists 2.4 and 5 GHz
            // channels), so a 6 GHz access point is not one it could show.
            if (sr.frequency < 2400 || sr.frequency > 5900) continue;
            String key = new String(ssid, StandardCharsets.ISO_8859_1) + "\u0000" + mapScanSecurity(sr);
            ScanResult cur = strongest.get(key);
            if (cur == null || sr.level > cur.level) {
                strongest.put(key, sr);
                names.put(key, ssid);
            }
        }
        List<Map.Entry<String, ScanResult>> sorted = new ArrayList<>(strongest.entrySet());
        Collections.sort(sorted, (a, b) -> Integer.compare(b.getValue().level, a.getValue().level));
        int n = Math.min(sorted.size(), MAX_SCAN);
        ByteBuffer b = ByteBuffer.allocate(8 + n * SCAN_ENTRY).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(SCAN_MAGIC);
        b.putInt(n);
        for (int i = 0; i < n; i++) {
            ScanResult sr = sorted.get(i).getValue();
            byte[] ssid = names.get(sorted.get(i).getKey());
            int start = b.position();
            b.putInt(Math.max(-100, Math.min(-20, sr.level)));
            b.putInt(sr.frequency);
            b.put((byte) ssid.length);
            byte[] field = new byte[32];
            System.arraycopy(ssid, 0, field, 0, ssid.length);
            b.put(field);
            b.put(parseMac(sr.BSSID));
            b.put(mapScanSecurity(sr));
            b.put(new byte[4]);
            if (b.position() - start != SCAN_ENTRY) throw new IllegalStateException("scan entry size");
        }
        synchronized (lock) {
            if (!started) return;
            lastScan = b.array();
            freshScan = true;
            lock.notifyAll();
        }
    }

    private ConnectivityManager.NetworkCallback createNetworkCallback(ConnectivityManager cm) {
        if (Build.VERSION.SDK_INT >= 31) {
            return new ConnectivityManager.NetworkCallback(
                    ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                @Override
                public void onAvailable(Network network) {
                    onWifiAvailable(cm, network);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    onWifiCapabilitiesChanged(cm, network, caps);
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties props) {
                    onWifiLinkPropertiesChanged(cm, network, props);
                }

                @Override
                public void onLost(Network network) {
                    onWifiLost(network);
                }
            };
        }
        return new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                onWifiAvailable(cm, network);
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                onWifiCapabilitiesChanged(cm, network, caps);
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties props) {
                onWifiLinkPropertiesChanged(cm, network, props);
            }

            @Override
            public void onLost(Network network) {
                onWifiLost(network);
            }
        };
    }

    private void onWifiAvailable(ConnectivityManager cm, Network network) {
        NetworkCapabilities caps = null;
        LinkProperties props = null;
        try {
            caps = cm.getNetworkCapabilities(network);
            props = cm.getLinkProperties(network);
        } catch (SecurityException ignored) {
        }
        synchronized (lock) {
            if (!started) return;
            NetEntry e = wifiNetworks.remove(network);
            if (e == null) e = new NetEntry();
            if (caps != null) e.caps = caps;
            if (props != null) e.props = props;
            wifiNetworks.put(network, e);
        }
        publish();
    }

    private void onWifiCapabilitiesChanged(ConnectivityManager cm, Network network, NetworkCapabilities caps) {
        boolean needProps;
        synchronized (lock) {
            if (!started) return;
            NetEntry cur = wifiNetworks.get(network);
            needProps = cur == null || cur.props == null;
        }
        LinkProperties fetchedProps = null;
        if (needProps) {
            try {
                fetchedProps = cm.getLinkProperties(network);
            } catch (SecurityException ignored) {
            }
        }
        synchronized (lock) {
            if (!started) return;
            NetEntry e = wifiNetworks.remove(network);
            if (e == null) e = new NetEntry();
            e.caps = caps;
            if (e.props == null && fetchedProps != null) e.props = fetchedProps;
            wifiNetworks.put(network, e);
        }
        publish();
    }

    private void onWifiLinkPropertiesChanged(ConnectivityManager cm, Network network, LinkProperties props) {
        boolean needCaps;
        synchronized (lock) {
            if (!started) return;
            NetEntry cur = wifiNetworks.get(network);
            needCaps = cur == null || cur.caps == null;
        }
        NetworkCapabilities fetchedCaps = null;
        if (needCaps) {
            try {
                fetchedCaps = cm.getNetworkCapabilities(network);
            } catch (SecurityException ignored) {
            }
        }
        synchronized (lock) {
            if (!started) return;
            NetEntry e = wifiNetworks.remove(network);
            if (e == null) e = new NetEntry();
            e.props = props;
            if (e.caps == null && fetchedCaps != null) e.caps = fetchedCaps;
            wifiNetworks.put(network, e);
        }
        publish();
    }

    private void onWifiLost(Network network) {
        synchronized (lock) {
            if (!started) return;
            if (wifiNetworks.remove(network) == null) return;
        }
        publish();
    }

    private NetEntry selectActiveWifiLocked(Network active) {
        if (wifiNetworks.isEmpty()) return null;
        if (active != null) {
            NetEntry e = wifiNetworks.get(active);
            if (e != null && e.caps != null && e.caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                return e;
        }
        List<Map.Entry<Network, NetEntry>> entries = new ArrayList<>(wifiNetworks.entrySet());
        NetEntry fallback = null;
        for (int i = entries.size() - 1; i >= 0; i--) {
            NetEntry e = entries.get(i).getValue();
            if (e == null || e.caps == null || !e.caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                continue;
            if (e.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                return e;
            if (fallback == null) fallback = e;
        }
        return fallback;
    }

    private void publishIfStarted() {
        synchronized (lock) {
            if (!started) return;
        }
        publish();
    }

    @SuppressWarnings("deprecation")
    private WifiInfo currentWifiInfo(NetworkCapabilities caps) {
        if (Build.VERSION.SDK_INT >= 29 && caps != null) {
            TransportInfo ti = caps.getTransportInfo();
            if (ti instanceof WifiInfo) return (WifiInfo) ti;
        }
        WifiManager wm = app.getSystemService(WifiManager.class);
        if (wm != null) {
            try {
                return wm.getConnectionInfo();
            } catch (SecurityException ignored) {
            }
        }
        return null;
    }

    private static byte mapSecurityType(WifiInfo info) {
        if (info == null || Build.VERSION.SDK_INT < 31) return SEC_UNKNOWN;
        switch (info.getCurrentSecurityType()) {
            case WifiInfo.SECURITY_TYPE_OPEN:
            case WifiInfo.SECURITY_TYPE_OWE:
                return SEC_OPEN;
            case WifiInfo.SECURITY_TYPE_WEP:
                return SEC_WEP;
            case WifiInfo.SECURITY_TYPE_PSK:
                return SEC_WPA2_PSK;
            case WifiInfo.SECURITY_TYPE_SAE:
                return SEC_WPA3_SAE;
            case WifiInfo.SECURITY_TYPE_EAP:
            case WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE:
            case WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT:
            case WifiInfo.SECURITY_TYPE_PASSPOINT_R1_R2:
            case WifiInfo.SECURITY_TYPE_PASSPOINT_R3:
                return SEC_EAP;
            default:
                return SEC_UNKNOWN;
        }
    }

    @SuppressWarnings("deprecation")  // getAllNetworks: the lookup where the callbacks told nothing
    private void publish() {
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        WifiManager wm = app.getSystemService(WifiManager.class);
        boolean powered = false;
        if (wm != null) {
            try {
                powered = wm.isWifiEnabled();
            } catch (SecurityException ignored) {
            }
        }
        Network active = null;
        if (cm != null) {
            try {
                active = cm.getActiveNetwork();
            } catch (SecurityException ignored) {
            }
        }
        NetworkCapabilities caps = null;
        LinkProperties props = null;
        synchronized (lock) {
            if (!started) return;
            NetEntry chosen = selectActiveWifiLocked(active);
            if (chosen != null) {
                caps = chosen.caps;
                props = chosen.props;
            }
        }
        String source = caps != null ? "callbacks" : null;
        if (caps == null && cm != null) {
            // The callbacks told of no Wi-Fi network (seen on a Galaxy S25, Android 17, while it
            // was on one): ask for the networks there are now, as a lookup.
            try {
                for (Network n : cm.getAllNetworks()) {
                    NetworkCapabilities c = cm.getNetworkCapabilities(n);
                    if (c == null || !c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
                        continue;
                    caps = c;
                    props = cm.getLinkProperties(n);
                    source = "a lookup";
                    if (n.equals(active)) break;
                }
            } catch (SecurityException ignored) {
            }
        }
        boolean associated = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        if (associated) powered = true;

        int rssi = -52;
        int freq = 5180;
        int speed = 866;
        byte security = SEC_UNKNOWN;
        byte[] ssidBytes = FALLBACK_SSID;
        byte[] bssidBytes = FALLBACK_BSSID;

        WifiInfo info = currentWifiInfo(caps);
        // What Android gave, when that changes (no names or addresses: logs are shared).
        String seen = "wifi: Android's Wi-Fi " + (powered ? "on" : "off") + ", "
                + (associated ? "on a network (from " + source + ")" : "on no network")
                + ", details " + (info == null ? "none" : info.getRssi() > -127 ? "given" : "withheld");
        synchronized (lock) {
            if (!seen.equals(lastSeen)) {
                lastSeen = seen;
                android.util.Log.i("iDroid", seen);
            }
        }
        if (info != null) {
            int r = info.getRssi();
            if (r > -120 && r < 0) rssi = r;
            int f = info.getFrequency();
            if (f >= 2400 && f <= 7200) freq = f;
            int s = Build.VERSION.SDK_INT >= 29 ? info.getTxLinkSpeedMbps() : info.getLinkSpeed();
            if (s <= 0) s = info.getLinkSpeed();
            if (s > 0) speed = s;
            security = mapSecurityType(info);
            String rawSsid = info.getSSID();
            if (rawSsid != null && !rawSsid.isEmpty() && !"<unknown ssid>".equals(rawSsid)) {
                if (rawSsid.length() >= 2 && rawSsid.startsWith("\"") && rawSsid.endsWith("\"")) {
                    rawSsid = rawSsid.substring(1, rawSsid.length() - 1);
                }
                if (!rawSsid.isEmpty()) {
                    byte[] utf8 = rawSsid.getBytes(StandardCharsets.UTF_8);
                    if (utf8.length <= 32) ssidBytes = utf8;
                }
            }
            byte[] parsedBssid = parseMac(info.getBSSID());
            if (parsedBssid != null) bssidBytes = parsedBssid;
        }

        byte[] ip4 = new byte[4];
        byte[] mask4 = new byte[4];
        byte[] gw4 = new byte[4];
        if (associated && props != null) {
            for (LinkAddress la : props.getLinkAddresses()) {
                InetAddress addr = la.getAddress();
                if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                    ip4 = addr.getAddress();
                    int prefix = Math.max(0, Math.min(32, la.getPrefixLength()));
                    int m = prefix == 0 ? 0 : (int) (0xffffffffL << (32 - prefix));
                    mask4[0] = (byte) ((m >>> 24) & 0xff);
                    mask4[1] = (byte) ((m >>> 16) & 0xff);
                    mask4[2] = (byte) ((m >>> 8) & 0xff);
                    mask4[3] = (byte) (m & 0xff);
                    break;
                }
            }
            for (RouteInfo ri : props.getRoutes()) {
                InetAddress gw = ri.getGateway();
                if (ri.isDefaultRoute() && gw instanceof Inet4Address) {
                    gw4 = gw.getAddress();
                    break;
                }
            }
        }

        // 88-byte little-endian record: u32 'IDWF' + wifi::Report (84 bytes).
        ByteBuffer b = ByteBuffer.allocate(88).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(MAGIC);
        b.putInt(powered ? 1 : 0);
        b.putInt(associated ? 1 : 0);
        b.putInt(rssi);
        b.putInt(freq);
        b.putInt(speed);
        b.put(ip4);    // network byte order
        b.put(mask4);  // network byte order
        b.put(gw4);    // network byte order
        int slen = associated ? Math.min(ssidBytes.length, 32) : 0;
        b.putInt(slen);
        byte[] ssidField = new byte[32];
        if (slen > 0) System.arraycopy(ssidBytes, 0, ssidField, 0, slen);
        b.put(ssidField);
        b.put(bssidBytes, 0, 6);
        b.put(associated ? security : SEC_UNKNOWN);
        b.put(new byte[9]);  // reserved

        synchronized (lock) {
            if (!started) return;
            last = b.array();
            fresh = true;
            lock.notifyAll();
        }
    }

    /**
     * iOS asked to join a network Android is not on. An app cannot join a network for the user
     * without asking, so Android's own picker opens, over iOS, for the user to choose it there;
     * iOS learns of the new network from the link's next report.
     */
    @SuppressWarnings("deprecation")
    private void openWifiPicker(String ssid) {
        // iOS retries a join it is waiting on: one picker for a burst of them, and the same
        // network asked for again within a while is that retry, not the person.
        long now = SystemClock.elapsedRealtime();
        synchronized (lock) {
            Long asked = pickerAsked.get(ssid);
            if (now - lastPickerAt < 15_000 || (asked != null && now - asked < 90_000)) return;
            lastPickerAt = now;
            pickerAsked.put(ssid, now);
        }
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            // Only over the iOS screen the person is using: from the background Android would
            // refuse the start anyway, and a toast over another app means nothing there.
            // Through MainActivity, which unpins first (GestureLock): a pinned task refuses
            // another task's start.
            android.app.Activity a = front;
            if (a == null || a.isFinishing() || !a.hasWindowFocus()) return;
            Intent i = new Intent(Build.VERSION.SDK_INT >= 29
                    ? android.provider.Settings.Panel.ACTION_WIFI
                    : android.provider.Settings.ACTION_WIFI_SETTINGS);
            try {
                a.startActivity(i);
                android.widget.Toast.makeText(app, app.getString(R.string.wifi_join_in_android, ssid),
                        android.widget.Toast.LENGTH_LONG).show();
            } catch (RuntimeException ignored) {
                // No settings activity on this device.
            }
        });
    }

    private static byte[] parseMac(String s) {
        if (s == null || "02:00:00:00:00:00".equals(s)) return null;
        String[] parts = s.split(":");
        if (parts.length != 6) return null;
        byte[] out = new byte[6];
        try {
            for (int i = 0; i < 6; i++) out[i] = (byte) Integer.parseInt(parts[i], 16);
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    private void run(int gen) {
        while (true) {
            byte[] report = null;
            byte[] scan = null;
            LocalSocket s;
            synchronized (lock) {
                while (started && sessionGen == gen && !fresh && !freshScan) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (!started || sessionGen != gen) return;
                if (fresh) report = last;
                if (freshScan) scan = lastScan;
                fresh = false;
                freshScan = false;
                s = socket;
            }
            try {
                if (s == null) {
                    // A link ikernel keeps closing at once (one older than this app, a record
                    // it refuses) is tried again after a pause that grows, not in a spin.
                    int quick;
                    synchronized (lock) {
                        quick = quickLosses;
                    }
                    if (quick > 0) Thread.sleep(Math.min(30_000L, 1000L << Math.min(quick - 1, 5)));
                    s = connect(gen);
                }
                if (s == null) return;
                OutputStream out = s.getOutputStream();
                if (report != null) out.write(report);
                if (scan != null) out.write(scan);
                out.flush();
            } catch (InterruptedException e) {
                return;
            } catch (IOException e) {
                lost(s, gen);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException x) {
                    return;
                }
            }
        }
    }

    private LocalSocket connect(int gen) throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(socketPath(app).getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            if (s.getPeerCredentials().getUid() != android.os.Process.myUid())
                throw new IOException("unexpected wifi socket peer");
        } catch (IOException e) {
            s.close();
            throw e;
        }
        synchronized (lock) {
            if (!started || sessionGen != gen) {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
                return null;
            }
            socket = s;
            connectedAt = SystemClock.elapsedRealtime();
        }
        new Thread(() -> {
            // ikernel's records, 40 bytes each: 'IDWJ', iOS asking to join a network of the scan;
            // 'IDWR', iOS scanned.
            byte[] rec = new byte[40];
            try {
                java.io.InputStream in = s.getInputStream();
                while (true) {
                    int have = 0;
                    while (have < rec.length) {
                        int r = in.read(rec, have, rec.length - have);
                        if (r < 0) throw new IOException("closed");
                        have += r;
                    }
                    ByteBuffer b = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN);
                    int magic = b.getInt();
                    if (magic == RESCAN_MAGIC) {
                        requestScan();
                        continue;
                    }
                    if (magic != JOIN_MAGIC) break;
                    int n = b.getInt();
                    if (n <= 0 || n > 32) continue;
                    openWifiPicker(new String(rec, 8, n, StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
            }
            lost(s, gen);
        }, "wifi-link-watch").start();
        return s;
    }

    private void lost(LocalSocket s, int gen) {
        synchronized (lock) {
            if (socket != s) return;
            socket = null;
            if (s != null) {
                if (SystemClock.elapsedRealtime() - connectedAt < 1000) quickLosses++;
                else quickLosses = 0;
            }
            if (started && sessionGen == gen) {
                // A new connection (ikernel restarted) gets both records again.
                fresh = last != null;
                freshScan = lastScan != null;
                lock.notifyAll();
            }
        }
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
