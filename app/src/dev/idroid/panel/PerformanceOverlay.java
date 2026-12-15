// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.text.NumberFormat;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Guest delivery, independent of how often Android presents or redraws the panel. */
final class PerformanceOverlay extends TextView {
    private static final String FILE = "perf-overlay";
    private static final int SAMPLE_MS = 1000, GRAPH_SIZE = 120;
    private final PanelView panel;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Paint bars = new Paint();
    private final NumberFormat decimal = NumberFormat.getNumberInstance();
    private final Runnable tick = this::sample;
    private ExecutorService worker;
    private PerformanceStats stats;
    private long[] graph;
    private long peak;
    // Every process of iDroid's user (iOS included). PSS is re-read every fifth sample: smaps
    // of processes mapping the shared cache take a while. Both only on the worker.
    private UidUsage usage;
    private long pss = -1;
    private int pssAge;
    private String driver;

    PerformanceOverlay(Context context, PanelView panel) {
        super(context);
        this.panel = panel;
        decimal.setMaximumFractionDigits(1);
        decimal.setGroupingUsed(false);
        setTextColor(0xF2FFFFFF);
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        setTypeface(Typeface.MONOSPACE);
        setGravity(Gravity.CENTER_HORIZONTAL);
        setClickable(false);
        setLongClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setPadding(dp(10), dp(6), dp(10), dp(36));
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xB3000000);
        background.setCornerRadius(dp(8));
        setBackground(background);
        setVisibility(GONE);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return false;  // leave the gesture to the panel
    }

    static boolean enabled(Context context) {
        return new File(context.getFilesDir(), FILE).exists();
    }

    static void setEnabled(Context context, boolean enabled) {
        File file = new File(context.getFilesDir(), FILE);
        try {
            if (enabled) file.createNewFile(); else file.delete();
        } catch (IOException e) {
            android.util.Log.w("iDroid", "cannot keep the performance overlay setting", e);
        }
    }

    void sync(boolean foreground) {
        if (!foreground || !enabled(getContext())) {
            stop();
            return;
        }
        if (worker != null) return;
        stats = new PerformanceStats();
        usage = new UidUsage();  // a fresh baseline: no CPU spread over the paused time
        pss = -1;
        driver = null;
        worker = Executors.newSingleThreadExecutor();
        sample();
    }

    void stop() {
        if (worker == null) return;
        setVisibility(GONE);
        main.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        worker = null;
        panel.stopPerformanceSampling();
        stats = null;
        graph = null;
    }

    private void sample() {
        PanelView.PerformanceSnapshot state = panel.performanceSnapshot(stats);
        long now = SystemClock.elapsedRealtimeNanos();
        stats.sample(now, state.connected, state.connectedAt, state.displayFrames, state.linkFrames);
        if (stats.path != PerformanceStats.Path.DISPLAY) driver = null;
        boolean needDriver = stats.path == PerformanceStats.Path.DISPLAY && driver == null;
        // Reading smaps can be slow. Keep it off the panel thread and never queue a backlog.
        ExecutorService session = worker;
        UidUsage u = usage;
        session.execute(() -> {
            // All of iDroid's processes, iOS included. One fully busy core is 100%.
            double cpu = u.cpuPercent(SystemClock.elapsedRealtimeNanos());
            if (pss < 0 || ++pssAge >= 5) {
                pss = u.pssKiB();
                pssAge = 0;
            }
            long memory = pss;
            String name = needDriver ? readDriver() : null;
            main.post(() -> {
                if (worker != session) return;  // paused or a new session
                if (needDriver) driver = name;
                render(state, cpu, memory);
                if (getVisibility() != VISIBLE) {
                    setVisibility(VISIBLE);
                    requestApplyInsets();
                }
                main.postDelayed(tick, SAMPLE_MS);
            });
        });
    }

    private String readDriver() {
        List<String> record = Kernel.lines(new File(Kernel.home(getContext()), Gpu.DRIVER));
        return record.isEmpty() ? null : record.get(0);
    }

    private int modeHz() {
        Display display = getDisplay();
        if (display == null) return 0;
        Display.Mode mode = display.getMode();
        return Math.round(mode != null ? mode.getRefreshRate() : display.getRefreshRate());
    }

    private String number(double value) {
        return Double.isNaN(value) ? getContext().getString(R.string.perf_na) : decimal.format(value);
    }

    private String rate(int hz) {
        return hz > 0 ? getContext().getString(R.string.perf_hz, hz) : getContext().getString(R.string.perf_na);
    }

    private void render(PanelView.PerformanceSnapshot state, double cpu, long pss) {
        Context c = getContext();
        String na = c.getString(R.string.perf_na);
        String path = na;
        switch (stats.path) {
            case DISPLAY:
                path = c.getString(R.string.perf_hardware, driver == null ? na : driver);
                break;
            case LINK:
                path = c.getString(R.string.perf_software);
                break;
            case MIXED:
                path = c.getString(R.string.perf_mixed, number(stats.displayFps), number(stats.linkFps));
                break;
            default:
                break;
        }
        Integer temperature = BatteryLink.temperature();
        graph = stats.intervals;
        peak = 0;
        for (int i = Math.max(0, graph.length - GRAPH_SIZE); i < graph.length; i++)
            peak = Math.max(peak, graph[i]);
        setText(c.getString(R.string.perf_rates, number(stats.fps), number(stats.average), number(stats.low))
                + "\n" + c.getString(R.string.perf_display, rate(modeHz()),
                        state.connected ? rate(state.requestedHz) : na, path)
                + "\n" + c.getString(R.string.perf_status,
                        c.getString(state.connected ? R.string.perf_up : R.string.perf_down),
                        state.connected && state.powerKnown
                                ? c.getString(state.panelOn ? R.string.perf_on : R.string.perf_off) : na)
                + "\n" + c.getString(R.string.perf_process,
                        Double.isNaN(cpu) ? na : c.getString(R.string.perf_cpu, Math.round(cpu)),
                        pss > 0 ? c.getString(R.string.perf_memory, Math.round(pss / 1024.0)) : na)
                + "\n" + c.getString(R.string.perf_graph,
                        temperature == null ? na : c.getString(R.string.perf_temperature, number(temperature / 10.0)),
                        peak == 0 ? na : c.getString(R.string.perf_duration, number(peak / 1e6))));
        invalidate();
    }

    /** The bottom padding holds the last 120 delivery intervals, newest at right.
     * The reported maximum is the top of the scale. Empty slots have no bar. */
    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (graph == null || peak == 0) return;
        int right = getWidth() - getPaddingRight(), bottom = getHeight() - dp(6);
        float width = (right - getPaddingLeft()) / (float) GRAPH_SIZE;
        int height = dp(26);
        bars.setColor(0x33FFFFFF);
        canvas.drawRect(getPaddingLeft(), bottom - height, right, bottom, bars);
        bars.setColor(0xFF72E5C2);
        for (int i = 0; i < Math.min(GRAPH_SIZE, graph.length); i++) {
            float value = graph[graph.length - 1 - i] / (float) peak;
            float x = right - i * width;
            canvas.drawRect(x - width, bottom - value * height, x, bottom, bars);
        }
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        int top;
        if (Build.VERSION.SDK_INT >= 30) {
            top = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()
                    | WindowInsets.Type.displayCutout()).top;
        } else {
            top = insets.getSystemWindowInsetTop();
            if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null)
                top = Math.max(top, insets.getDisplayCutout().getSafeInsetTop());
        }
        if (getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) getLayoutParams();
            top += dp(4);
            int side = dp(8);
            if (params.topMargin != top || params.leftMargin != side || params.rightMargin != side) {
                params.topMargin = top;
                params.leftMargin = side;
                params.rightMargin = side;
                setLayoutParams(params);
            }
        }
        return super.onApplyWindowInsets(insets);
    }

    @Override
    protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
