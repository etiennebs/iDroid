// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;

/** Delivery statistics for one foreground session. All times are monotonic nanoseconds. */
final class PerformanceStats {
    // Both producers write the timestamp at index (total frames before this one) % HISTORY.
    static final int HISTORY = 501;  // 500 intervals, also kFrameTimes in display.c
    final long[] displayTimes = new long[HISTORY];
    final long[] linkTimes = new long[HISTORY];

    enum Path { NONE, DISPLAY, LINK, MIXED }
    Path path = Path.NONE;
    double fps = Double.NaN, average = Double.NaN, low = Double.NaN;
    double displayFps, linkFps;
    long[] intervals = new long[0];

    private boolean connected;
    private long connection, sampledAt, displayFrames, linkFrames;
    private long sessionFrames, sessionNanos, pathStart;

    static double cpuPercent(long beforeMs, long afterMs, long elapsedNanos) {
        if (beforeMs < 0 || afterMs < beforeMs || elapsedNanos <= 0) return Double.NaN;
        return (afterMs - beforeMs) * 100.0 * 1_000_000 / elapsedNanos;
    }

    void sample(long now, boolean online, long connectedAt, long displays, long links) {
        long elapsed = now - sampledAt;
        long hardware = displays - displayFrames, software = links - linkFrames;
        if (!online || !connected || connection != connectedAt || elapsed <= 0
                || hardware < 0 || software < 0 || displays < 0 || links < 0) {
            sessionFrames = sessionNanos = 0;
            fps = average = Double.NaN;
            clearHistory(Path.NONE);
        } else if (hardware > 0 && software > 0) {
            // A handover can deliver the same picture on both paths. Show both rates,
            // excluding this entire window (including its duration) from the average.
            displayFps = hardware * 1e9 / elapsed;
            linkFps = software * 1e9 / elapsed;
            fps = Double.NaN;
            clearHistory(Path.MIXED);
        } else {
            long frames = hardware > 0 ? hardware : software;
            fps = frames * 1e9 / elapsed;
            sessionFrames += frames;
            sessionNanos += elapsed;
            average = sessionFrames * 1e9 / sessionNanos;
            if (frames > 0) {
                Path next = hardware > 0 ? Path.DISPLAY : Path.LINK;
                if (path != next) {
                    path = next;
                    pathStart = hardware > 0 ? displayFrames : linkFrames;
                }
                readHistory(hardware > 0 ? displayTimes : linkTimes, hardware > 0 ? displays : links);
            } else if (path == Path.MIXED) {
                path = Path.NONE;
            }
        }
        sampledAt = now;
        connected = online && displays >= 0 && links >= 0;
        connection = connectedAt;
        displayFrames = displays;
        linkFrames = links;
    }

    private void clearHistory(Path next) {
        path = next;
        intervals = new long[0];
        low = Double.NaN;
    }

    private void readHistory(long[] ring, long end) {
        // Keep only consecutive, measured intervals on this path and in this session.
        long start = Math.max(pathStart, end - HISTORY);
        long[] times = new long[(int) (end - start - 1)];
        int count = 0;
        long previous = ring[(int) (start % HISTORY)];
        for (long i = start + 1; i < end; i++) {
            long current = ring[(int) (i % HISTORY)];
            if (previous == 0 || current <= previous) count = 0;
            else times[count++] = current - previous;
            previous = current;
        }
        intervals = count == times.length ? times : Arrays.copyOf(times, count);
        low = onePercentLow(intervals);
    }

    /** Reciprocal of the mean of the slowest 1% of intervals, rounded to whole frames. */
    static double onePercentLow(long[] intervals) {
        if (intervals.length < 100) return Double.NaN;
        long[] sorted = intervals.clone();
        Arrays.sort(sorted);
        int count = (sorted.length + 50) / 100;
        double nanos = 0;
        for (int i = 0; i < count; i++) nanos += sorted[sorted.length - 1 - i];
        return count * 1e9 / nanos;
    }
}
