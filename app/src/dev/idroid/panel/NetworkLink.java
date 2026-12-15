// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.os.Build;
import android.util.Log;

import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;

/** The default network's IPv4 prefixes and next hop, which an app cannot read from Linux's
 * routing tables. Keep one subscription across panel reconnections and activity recreation. */
final class NetworkLink extends ConnectivityManager.NetworkCallback {
    private static NetworkLink current;
    private final File file;
    private Network active;

    private NetworkLink(File home) {
        file = new File(home, "network-v4");
    }

    static synchronized void start(Context context, File home) {
        ConnectivityManager cm = context.getApplicationContext().getSystemService(ConnectivityManager.class);
        if (cm == null || (current != null && current.file.getParentFile().equals(home))) return;
        try {
            if (current != null) cm.unregisterNetworkCallback(current);
            current = new NetworkLink(home);
            current.active = cm.getActiveNetwork();
            current.write(current.active == null ? null : cm.getLinkProperties(current.active));
            cm.registerDefaultNetworkCallback(current);
        } catch (RuntimeException e) {
            current = null;
            Log.w("iDroid", "Default network unavailable", e);
        }
    }

    /** Publishes the default network again now, as a change would (Network diagnostics). */
    static synchronized boolean republish(Context context) {
        ConnectivityManager cm = context.getApplicationContext().getSystemService(ConnectivityManager.class);
        if (cm == null || current == null) return false;
        try {
            current.active = cm.getActiveNetwork();
            return current.write(current.active == null ? null : cm.getLinkProperties(current.active));
        } catch (RuntimeException e) {
            Log.w("iDroid", "Cannot publish the default network again", e);
            return false;
        }
    }

    @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            active = network;
            write(properties);
        }
    }

    @Override public void onLost(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this || !network.equals(active)) return;
            active = null;
            write(null);
        }
    }

    // One 16-byte record per IPv4 address. A direct default has no gateway.
    // Whether both files were published.
    private boolean write(LinkProperties properties) {
        File tmp = new File(file.getParentFile(), "network-v4.tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                if (properties != null) {
                    byte[] gateway = new byte[4];
                    boolean hasDefault = false;
                    for (RouteInfo r : properties.getRoutes()) {
                        if (r.isDefaultRoute() && r.getDestination().getAddress() instanceof Inet4Address) {
                            hasDefault = true;
                            if (r.getGateway() instanceof Inet4Address) gateway = r.getGateway().getAddress();
                            break;
                        }
                    }
                    boolean any = false;
                    for (LinkAddress a : properties.getLinkAddresses()) {
                        if (!(a.getAddress() instanceof Inet4Address)) continue;
                        record(out, a.getAddress().getAddress(), a.getPrefixLength(), gateway, hasDefault);
                        any = true;
                    }
                    // An IPv6-only network (most 5G and many LTE carriers) reaches IPv4 through
                    // Android's 464XLAT CLAT: its IPv4 address and default route are on a
                    // stacked link, v4-<interface>, which LinkProperties' public view omits.
                    // Publish that address as a direct default route, which it is, so the
                    // kernel does not have to fall back to netlink (which an app may be
                    // refused) to find out whether IPv4 has a way out.
                    if (!any && hasIpv6Default(properties)) clat(out, properties.getInterfaceName());
                }
            }
            if (!tmp.renameTo(file)) throw new IOException("Cannot publish IPv4 routes");
            boolean dns = writeDns(properties);
            WifiLink.refresh();
            return dns;
        } catch (IOException e) {
            tmp.delete();
            file.delete();
            // No routes were published, so no DNS servers of this network either:
            // clear the previous network's list rather than leave it stale.
            writeDns(null);
            Log.w("iDroid", "Cannot update network-v4", e);
            return false;
        }
    }

    private static void record(DataOutputStream out, byte[] address, int prefix, byte[] gateway,
            boolean hasDefault) throws IOException {
        out.write(address);
        out.writeInt(prefix <= 0 ? 0 : -1 << (32 - Math.min(prefix, 32)));
        out.write(gateway);
        out.writeInt(hasDefault ? 1 : 0);
    }

    private static boolean hasIpv6Default(LinkProperties properties) {
        for (RouteInfo r : properties.getRoutes())
            if (r.isDefaultRoute() && r.getDestination().getAddress() instanceof Inet6Address) return true;
        return false;
    }

    /** The CLAT's IPv4 address on v4-IFACE, if Android has started one, as a direct route. */
    static boolean clat(DataOutputStream out, String iface) throws IOException {
        if (iface == null) return false;
        try {
            NetworkInterface stacked = NetworkInterface.getByName("v4-" + iface);
            if (stacked == null) return false;
            boolean any = false;
            for (InterfaceAddress a : stacked.getInterfaceAddresses()) {
                if (!(a.getAddress() instanceof Inet4Address)) continue;
                if (out != null) record(out, a.getAddress().getAddress(), a.getNetworkPrefixLength(), new byte[4], true);
                any = true;
            }
            return any;
        } catch (SocketException | SecurityException e) {
            return false;
        }
    }

    // The default network's DNS servers, one per line, for the kernel's UDP resolver
    // fallback on devices where Android's dnsproxyd socket is not connectable from an
    // app UID (and there is no /etc/resolv.conf to fall back on).
    //
    // Publish an empty list on a network with strict or active opportunistic
    // Private DNS so the guest cannot use a plaintext fallback there.
    private boolean writeDns(LinkProperties properties) {
        File dns = new File(file.getParentFile(), "network-dns");
        File tmp = new File(file.getParentFile(), "network-dns.tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                if (properties != null && !privateDnsActive(properties))
                    for (InetAddress a : properties.getDnsServers()) {
                        String host = a.getHostAddress();
                        if (host != null) out.write((host + "\n").getBytes(StandardCharsets.UTF_8));
                    }
            }
            if (!tmp.renameTo(dns)) throw new IOException("Cannot publish DNS servers");
            return true;
        } catch (IOException e) {
            tmp.delete();
            dns.delete();
            Log.w("iDroid", "Cannot update network-dns", e);
            return false;
        }
    }

    private static boolean privateDnsActive(LinkProperties properties) {
        return Build.VERSION.SDK_INT >= 28
                && (properties.getPrivateDnsServerName() != null || properties.isPrivateDnsActive());
    }
}
