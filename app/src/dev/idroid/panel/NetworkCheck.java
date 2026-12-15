// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;

/** Android reports its own capabilities. Only idroid-installd can supply the guest checks. */
final class NetworkCheck {
    // 主线程管理同一次检查。重新打开对话框只订阅现有任务，不再发出网络请求。
    private static NetworkCheck current;
    private final Device device;
    private final ArrayList<WeakReference<AlertDialog>> dialogs = new ArrayList<>();
    private String unseen;

    private NetworkCheck(Device device) { this.device = device; }

    private static String androidNetwork(Context c) {
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            if (cm == null) return c.getString(R.string.net_unknown);
            NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
            if (caps == null) return c.getString(R.string.net_offline);
            return c.getString(transport(caps)) + " · " + c.getString(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    ? R.string.net_validated : R.string.net_unverified)
                    + (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? " · VPN" : "");
        } catch (RuntimeException e) {
            return c.getString(R.string.net_unknown);
        }
    }

    // The underlying transport. A VPN's capabilities carry its underlying network's transport
    // too, so look for the physical ones first. The cellular generation (LTE, 5G) needs
    // READ_PHONE_STATE, which iDroid does not ask for, so it is not shown.
    private static int transport(NetworkCapabilities caps) {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return R.string.net_type_wifi;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return R.string.net_type_cellular;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return R.string.net_type_ethernet;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return R.string.net_type_vpn;
        return R.string.net_type_other;
    }

    // What the guest is given: the IPv4 route iDroid published (none, direct, via gateway) and
    // whether a DNS server list was published (empty under Private DNS, by design).
    private static String published(Context c, Device device) {
        File home = device.home(c);
        String route = NetworkSummary.ipv4(new File(home, "network-v4"));
        File dns = new File(home, "network-dns");
        int servers = 0;
        try {
            if (dns.isFile())
                for (String line : new String(Files.readAllBytes(dns.toPath()), StandardCharsets.UTF_8).split("\n"))
                    if (!line.trim().isEmpty()) servers++;
        } catch (IOException | SecurityException e) {
            servers = -1;
        }
        return c.getString(R.string.net_published, route,
                servers < 0 ? c.getString(R.string.net_unknown) : String.valueOf(servers));
    }

    private static String host(Context c) {
        String text = c.getString(R.string.net_host, androidNetwork(c));
        Device device = Device.current(c);
        if (device != null && device.ios()) {
            try {
                text += "\n" + published(c, device);
            } catch (RuntimeException ignored) {
                // The summary is informational; the check below does not depend on it.
            }
        }
        return text + "\n\n";
    }

    static void show(Activity a, Device device) {
        if (current != null && current.unseen == null) {
            current.observe(a);
            return;
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(a).setTitle(R.string.net_check)
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.net_refresh, (d, w) -> refresh(a.getApplicationContext()));
        if (current != null && current.device == device) {
            dialog.setMessage(a.getString(R.string.net_previous, current.unseen)).show();
            current = null;
            return;
        }
        if (!device.installed(a)) {
            dialog.setMessage(host(a) + a.getString(R.string.net_not_running)).show();
            return;
        }
        dialog.setMessage(host(a) + a.getString(R.string.net_consent, device.system))
                .setPositiveButton(R.string.net_run, (d, w) -> run(a, device)).show();
    }

    // Off the main thread: it reads the network interfaces and writes two files.
    private static void refresh(Context app) {
        new Thread(() -> {
            boolean done = NetworkLink.republish(app);
            new Handler(Looper.getMainLooper()).post(() -> android.widget.Toast.makeText(app,
                    done ? R.string.net_refreshed : R.string.net_refresh_none, android.widget.Toast.LENGTH_SHORT).show());
        }, "network refresh").start();
    }

    private void observe(Activity a) {
        AlertDialog dialog = new AlertDialog.Builder(a).setTitle(R.string.net_check)
                .setMessage(host(a) + a.getString(R.string.net_in_progress, device.system))
                .setPositiveButton(android.R.string.ok, null).show();
        dialog.setOwnerActivity(a);
        dialogs.add(new WeakReference<>(dialog));
    }

    private static void run(Activity a, Device device) {
        if (current != null && current.unseen == null) {
            current.observe(a);
            return;
        }
        current = new NetworkCheck(device);
        current.observe(a);
        current.start(a.getApplicationContext());
    }

    private void start(Context app) {
        new Thread(() -> {
            String result;
            try {
                result = check(app, device);
            } catch (IOException | ErrnoException | RuntimeException e) {
                result = app.getString(R.string.net_unavailable);
            }
            String guest = result;
            new Handler(Looper.getMainLooper()).post(() -> finish(host(app) + guest));
        }, "guest network check").start();
    }

    private void finish(String message) {
        boolean shown = false;
        for (WeakReference<AlertDialog> ref : dialogs) {
            AlertDialog dialog = ref.get();
            if (dialog == null || !dialog.isShowing()) continue;
            Activity a = dialog.getOwnerActivity();
            if (a == null || a.isDestroyed() || a.isFinishing()) continue;
            dialog.setMessage(message);
            shown = true;
        }
        dialogs.clear();
        if (shown) current = null;
        else unseen = message;
    }

    private static String check(Context c, Device device) throws IOException, ErrnoException {
        if (Device.current(c) != device || !device.ios() || !device.installed(c))
            return c.getString(R.string.net_not_running);
        // 只读取本次独占创建的文件描述符，旧进程的迟到结果无法写入下一次检查。
        File file = new File(device.home(c), "network-check.report");
        Files.deleteIfExists(file.toPath());
        FileDescriptor fd = Os.open(file.getPath(), OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW
                | OsConstants.O_RDONLY | OsConstants.O_CLOEXEC, 0600);
        try {
            if (!Installer.checkNetwork(c, device)) return c.getString(R.string.net_not_running);
            long deadline = SystemClock.elapsedRealtime() + 22000;
            byte[] codes = new byte[3];
            int n = 0;
            while (SystemClock.elapsedRealtime() < deadline) {
                if (Device.current(c) != device) return c.getString(R.string.net_unavailable);
                int bytes = Os.read(fd, codes, n, codes.length - n);
                if (bytes > 0) n += bytes;
                if (NetworkReport.complete(codes, n)) break;
                SystemClock.sleep(150);
            }
            return report(c, device.system, new String(codes, 0, n, StandardCharsets.US_ASCII));
        } finally {
            try { Os.close(fd); } finally { Files.deleteIfExists(file.toPath()); }
        }
    }

    private static String report(Context c, String system, String codes) {
        if ("B".equals(codes)) return c.getString(R.string.net_busy, system);
        String stages = NetworkReport.stages(codes);
        if (stages == null) return c.getString(R.string.net_unavailable);
        return c.getString(R.string.net_report, system, status(c, stages.charAt(0)),
                status(c, stages.charAt(1)), status(c, stages.charAt(2)));
    }

    private static String status(Context c, char code) {
        switch (code) {
            case '+': return c.getString(R.string.net_ok);
            case '-': return c.getString(R.string.net_failed);
            case 'H': return c.getString(R.string.net_http);
            case 'S': return c.getString(R.string.net_tls);
            case 'T': return c.getString(R.string.net_timeout);
            default: return c.getString(R.string.net_skipped);
        }
    }
}
