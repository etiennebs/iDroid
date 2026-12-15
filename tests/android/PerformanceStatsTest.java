// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.util.Arrays;

public final class PerformanceStatsTest {
    private static final long MS = 1_000_000L, SECOND = 1000 * MS;

    private static void check(double expected, double actual) {
        if (!(Math.abs(expected - actual) < 1e-6))
            throw new AssertionError("expected " + expected + ", got " + actual);
    }

    private static void unavailable(double value) {
        if (!Double.isNaN(value)) throw new AssertionError("unexpected reading " + value);
    }

    public static void main(String[] args) {
        unavailable(PerformanceStats.cpuPercent(-1, 200, SECOND));
        unavailable(PerformanceStats.cpuPercent(200, 100, SECOND));
        unavailable(PerformanceStats.cpuPercent(100, 200, 0));
        check(150, PerformanceStats.cpuPercent(10, 3010, 2 * SECOND));

        unavailable(PerformanceStats.onePercentLow(new long[99]));
        long[] intervals = new long[200];
        Arrays.fill(intervals, 10 * MS);
        intervals[0] = 40 * MS;
        intervals[50] = 20 * MS;
        // Mean of the two longest times is 30 ms. The graph must retain delivery order.
        check(1000.0 / 30, PerformanceStats.onePercentLow(intervals));
        if (intervals[0] != 40 * MS) throw new AssertionError("reordered graph");

        PerformanceStats s = new PerformanceStats();
        int base = PerformanceStats.HISTORY - 2;
        s.sample(0, true, 1, base, 0);
        unavailable(s.fps);
        unavailable(s.average);
        for (int i = 0; i < 101; i++)
            s.displayTimes[(base + i) % PerformanceStats.HISTORY] = (1 + 9 * i) * MS;
        s.sample(SECOND, true, 1, base + 101, 0);
        check(101, s.fps);
        check(1000.0 / 9, s.low);
        if (s.intervals.length != 100) throw new AssertionError("wrap");
        s.sample(3 * SECOND, true, 1, base + 101, 0);
        check(0, s.fps);
        check(101.0 / 3, s.average);  // include connected idle time, weight by actual duration

        s.sample(4 * SECOND, true, 1, base + 103, 1);
        if (s.path != PerformanceStats.Path.MIXED || s.intervals.length != 0)
            throw new AssertionError("handover");
        unavailable(s.fps);
        unavailable(s.low);
        check(2, s.displayFps);
        check(1, s.linkFps);
        s.linkTimes[1] = 4100 * MS;
        s.linkTimes[2] = 4110 * MS;
        s.sample(5 * SECOND, true, 1, base + 103, 3);
        check(2, s.fps);
        check(103.0 / 4, s.average);  // mixed window excluded
        if (!Arrays.equals(s.intervals, new long[]{10 * MS})) throw new AssertionError("path change");

        s.sample(6 * SECOND, true, 2, base + 103, 4);  // reconnect between samples
        unavailable(s.average);
        unavailable(s.fps);
        if (s.intervals.length != 0) throw new AssertionError("reconnected");
        s.sample(7 * SECOND, true, 2, 0, 0);
        unavailable(s.fps);
        s.sample(8 * SECOND, true, 2, 0, 0);
        check(0, s.fps);
        s.sample(9 * SECOND, false, 2, 0, 0);
        unavailable(s.fps);
        unavailable(s.average);

        s.sample(10 * SECOND, true, 3, 0, 0);
        for (int i = 0; i < 600; i++)
            s.linkTimes[i % PerformanceStats.HISTORY] = 10 * SECOND + (i + 1) * 10 * MS;
        s.sample(16 * SECOND, true, 3, 0, 600);
        check(100, s.fps);
        check(100, s.low);
        if (s.intervals.length != 500) throw new AssertionError("bounded history");
        s.linkTimes[600 % PerformanceStats.HISTORY] = 0;  // timing unavailable
        s.linkTimes[601 % PerformanceStats.HISTORY] = 16 * SECOND + 20 * MS;
        s.sample(17 * SECOND, true, 3, 0, 602);
        unavailable(s.low);
        if (s.intervals.length != 0) throw new AssertionError("missing timestamp");
    }
}
