// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

/**
 * CPU and memory of every process of this app's user: the Android app, ikernel, the GPU host and
 * each iOS process (which are Linux processes of the same user). The app's own process alone
 * would leave out iOS, which is nearly all of the work.
 *
 * Only directories of /proc owned by this user are read (one stat each; reading the others
 * fails one by one and is slow). CPU is the sum of each process's user and system time since the
 * previous sample, counted only for processes seen in both, so a process that starts or ends does
 * not show as a spike; 100% is one fully busy core. Memory is the sum of each process's PSS
 * (smaps_rollup), which shares the iOS shared cache and the kernel arena among the processes
 * mapping them instead of counting them once per process as RSS would. Called on a worker thread.
 */
final class UidUsage {
    private final int uid = android.os.Process.myUid();
    private final long ticksPerSecond = Math.max(1, Os.sysconf(OsConstants._SC_CLK_TCK));
    private Map<Integer, Long> lastTicks = new HashMap<>();
    private long lastAt;

    /** CPU in percent of one core since the previous call, or NaN for the first call. */
    double cpuPercent(long nowNanos) {
        Map<Integer, Long> ticks = new HashMap<>();
        for (int pid : pids()) {
            long t = cpuTicks(pid);
            if (t >= 0) ticks.put(pid, t);
        }
        double percent = Double.NaN;
        if (lastAt > 0 && nowNanos > lastAt) {
            long used = 0;
            for (Map.Entry<Integer, Long> e : ticks.entrySet()) {
                Long before = lastTicks.get(e.getKey());
                if (before != null && e.getValue() >= before) used += e.getValue() - before;
            }
            percent = used * 100.0 / ticksPerSecond * 1e9 / (nowNanos - lastAt);
        }
        lastTicks = ticks;
        lastAt = nowNanos;
        return percent;
    }

    /** The sum of PSS in KiB, or -1 if no process could be read. */
    long pssKiB() {
        long total = 0;
        boolean any = false;
        for (int pid : pids()) {
            String rollup = read("/proc/" + pid + "/smaps_rollup");
            if (rollup == null) continue;
            for (String line : rollup.split("\n")) {
                if (!line.startsWith("Pss:")) continue;
                try {
                    total += Long.parseLong(line.substring(4).trim().split("\\s+")[0]);
                    any = true;
                } catch (NumberFormatException ignored) {
                    // A malformed line: that process is left out.
                }
                break;
            }
        }
        return any ? total : -1;
    }

    private int[] pids() {
        String[] names = new File("/proc").list();
        if (names == null) return new int[0];
        int[] out = new int[names.length];
        int n = 0;
        for (String name : names) {
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            try {
                if (Os.stat("/proc/" + name).st_uid != uid) continue;
                out[n++] = Integer.parseInt(name);
            } catch (ErrnoException | NumberFormatException ignored) {
                // Gone, or not a process.
            }
        }
        return java.util.Arrays.copyOf(out, n);
    }

    // utime + stime (fields 14 and 15), counted after the command name's closing parenthesis,
    // which may itself contain spaces.
    private static long cpuTicks(int pid) {
        String stat = read("/proc/" + pid + "/stat");
        if (stat == null) return -1;
        int close = stat.lastIndexOf(')');
        if (close < 0) return -1;
        String[] f = stat.substring(close + 2).split(" ");
        if (f.length < 13) return -1;
        try {
            return Long.parseLong(f[11]) + Long.parseLong(f[12]);  // fields 14 and 15
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String read(String path) {
        try {
            return new String(Files.readAllBytes(new File(path).toPath()), StandardCharsets.US_ASCII);
        } catch (IOException | SecurityException e) {
            return null;
        }
    }
}
