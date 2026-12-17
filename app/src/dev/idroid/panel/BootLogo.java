// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The logo an iPhone shows while it starts, for the panel's boot screen (PanelView): white on
 * black, as iOS's own boot screen has it. Nothing of Apple's is in this app (TRADEMARKS.md):
 * the logo is the character U+F8FF as the system font of the user's own prepared firmware
 * draws it, read from that firmware's root (files/root/System/Library/Fonts). Where there is no
 * such root yet, or none of its fonts has the character, there is no logo and the boot screen
 * stays black.
 *
 * Finding it reads the fonts' character maps (cheap: a table of a few kilobytes each), not
 * whole fonts, once a process; the font found is remembered with its size and time, so later
 * starts go straight to it. It is done off the main thread; the outline is kept for the life
 * of the process.
 */
final class BootLogo {
    private static final String TAG = "iDroidBootLogo";
    private static final int APPLE = 0xF8FF;
    private static final String PREFS = "boot_logo";
    /** The font directories of an iOS root, nearest first. The system font lives in Core. */
    private static final String[] DIRS = {"Core", "CoreUI", "CoreAddition", ""};

    private static final Object lock = new Object();
    private static Path outline;        // guarded by lock: 1 wide, its middle at (0, 0); null if none
    private static float aspect;        // guarded by lock: its height over its width
    private static String doneFor;      // guarded by lock: the root it was looked for in
    private static boolean looking;     // guarded by lock
    private static final List<Runnable> waiting = new ArrayList<>();  // guarded by lock

    private BootLogo() { }

    /** The logo's outline, 1 unit wide and centred on the origin, or null (none, or not looked for yet). */
    static Path outline() {
        synchronized (lock) { return outline; }
    }

    /** The logo's height for a width of 1. */
    static float aspect() {
        synchronized (lock) { return aspect; }
    }

    /**
     * Looks for the logo in the current device's root, once, on a thread of its own, and
     * runs {@code then} there when an outline has been found (not when none is, nor when one
     * was there already).
     */
    static void load(Context context, Runnable then) {
        Context app = context.getApplicationContext();
        synchronized (lock) {
            if (outline != null) return;  // the caller finds it at its next drawing
            if (then != null) waiting.add(then);
            if (looking) return;
            looking = true;
        }
        new Thread(() -> {
            Path found = null;
            float ratio = 0;
            String root = null;
            try {
                root = new File(Kernel.home(app), "root").getPath();
                synchronized (lock) {
                    if (root.equals(doneFor)) root = null;  // looked for in this root already: none
                }
                if (root != null) {
                    float[] r = new float[1];
                    found = find(app, new File(root), r);
                    ratio = r[0];
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "no boot logo", e);
            }
            List<Runnable> told;
            synchronized (lock) {
                looking = false;
                // No logo while the firmware is not there yet: look again next time, once it is.
                if (root != null && (found != null || new File(root, "System/Library/Fonts").isDirectory()))
                    doneFor = root;
                if (found != null) {
                    outline = found;
                    aspect = ratio;
                }
                told = new ArrayList<>(waiting);
                waiting.clear();
            }
            if (found != null) for (Runnable r : told) r.run();
        }, "boot logo").start();
    }

    // ---- finding the font ----

    private static Path find(Context c, File root, float[] ratio) {
        File fonts = new File(root, "System/Library/Fonts");
        if (!fonts.isDirectory()) return null;
        SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String remembered = prefs.getString("font", null);
        if (remembered != null) {
            File f = new File(remembered);
            if (f.getPath().startsWith(fonts.getPath()) && stamp(f).equals(prefs.getString("stamp", ""))) {
                Path p = outline(f, prefs.getInt("face", 0), ratio);
                if (p != null) return p;
            }
        }
        for (File f : candidates(fonts)) {
            int face = face(f);
            if (face < 0) continue;
            Path p = outline(f, face, ratio);
            if (p == null) continue;
            prefs.edit().putString("font", f.getPath()).putInt("face", face).putString("stamp", stamp(f)).apply();
            Log.i(TAG, "boot logo from " + f + (face > 0 ? " face " + face : ""));
            return p;
        }
        Log.i(TAG, "no font in " + fonts + " has the logo");
        return null;
    }

    private static String stamp(File f) {
        return f.length() + ":" + f.lastModified();
    }

    /** The fonts to try, the system font's first (SFUI, SF Pro), then the rest of each directory. */
    private static List<File> candidates(File fonts) {
        List<File> first = new ArrayList<>(), rest = new ArrayList<>();
        for (String dir : DIRS) {
            File[] files = (dir.isEmpty() ? fonts : new File(fonts, dir)).listFiles();
            if (files == null) continue;
            List<File> here = new ArrayList<>();
            for (File f : files) {
                String name = f.getName().toLowerCase(java.util.Locale.ROOT);
                if (!f.isFile() || !(name.endsWith(".ttf") || name.endsWith(".otf") || name.endsWith(".ttc"))) continue;
                // A last-resort font draws a placeholder for every character; emoji are pictures.
                if (name.contains("lastresort") || name.contains("emoji")) continue;
                here.add(f);
            }
            Collections.sort(here);
            for (File f : here) {
                String name = f.getName().toLowerCase(java.util.Locale.ROOT);
                boolean system = name.startsWith("sfui") || name.startsWith("sf-pro") || name.startsWith("sfpro")
                        || name.startsWith("sfns");
                (system ? first : rest).add(f);
            }
        }
        first.addAll(rest);
        return first;
    }

    /** The glyph's outline in this font, 1 wide and centred, or null if it draws nothing like it. */
    private static Path outline(File f, int face, float[] ratio) {
        Typeface type;
        try {
            Typeface.Builder b = new Typeface.Builder(f);
            if (face > 0) b.setTtcIndex(face);
            type = b.build();
        } catch (RuntimeException e) {
            return null;
        }
        if (type == null) return null;
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTypeface(type);
        paint.setTextSize(1000);
        String s = new String(Character.toChars(APPLE));
        Path p = new Path();
        paint.getTextPath(s, 0, s.length(), 0, 0, p);
        RectF bounds = new RectF();
        p.computeBounds(bounds, true);
        float w = bounds.width(), h = bounds.height();
        // The logo stands a little taller than it is wide; a box or a blank is something else.
        if (w < 100 || h < 100 || h / w < 1.0f || h / w > 1.5f) return null;
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.setTranslate(-bounds.centerX(), -bounds.centerY());
        m.postScale(1 / w, 1 / w);
        p.transform(m);
        ratio[0] = h / w;
        return p;
    }

    // ---- the character map (OpenType 'cmap') ----

    /** The first face of the font file whose character map has the logo, or -1. */
    static int face(File f) {
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            if (in.length() < 12) return -1;
            in.seek(0);
            int tag = in.readInt();
            if (tag == 0x74746366) {  // 'ttcf': a collection
                in.seek(8);
                int n = in.readInt();
                if (n <= 0 || n > 64) return -1;
                long[] offsets = new long[n];
                for (int i = 0; i < n; i++) offsets[i] = in.readInt() & 0xFFFFFFFFL;
                for (int i = 0; i < n; i++) if (maps(in, offsets[i])) return i;
                return -1;
            }
            return maps(in, 0) ? 0 : -1;
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    /** Whether the font whose table directory is at {@code at} maps the logo to a glyph. */
    private static boolean maps(RandomAccessFile in, long at) throws IOException {
        long size = in.length();
        if (at + 12 > size) return false;
        in.seek(at + 4);
        int tables = in.readUnsignedShort();
        if (tables > 512) return false;
        for (int i = 0; i < tables; i++) {
            long record = at + 12 + 16L * i;
            if (record + 16 > size) return false;
            in.seek(record);
            int tag = in.readInt();
            in.readInt();  // checksum
            long offset = in.readInt() & 0xFFFFFFFFL, length = in.readInt() & 0xFFFFFFFFL;
            if (tag != 0x636D6170) continue;  // 'cmap'
            if (length < 4 || length > (8 << 20) || offset + length > size) return false;
            byte[] cmap = new byte[(int) length];
            in.seek(offset);
            in.readFully(cmap);
            return glyph(cmap, APPLE) != 0;
        }
        return false;
    }

    /** The glyph a character map gives {@code ch}, 0 for none. Formats 12 and 4, Unicode or Windows. */
    static int glyph(byte[] cmap, int ch) {
        int n = u16(cmap, 2);
        int best4 = -1, best12 = -1;
        for (int i = 0; i < n; i++) {
            int r = 4 + 8 * i;
            if (r + 8 > cmap.length) break;
            int platform = u16(cmap, r), encoding = u16(cmap, r + 2);
            long offset = u32(cmap, r + 4);
            if (offset + 2 > cmap.length) continue;
            boolean unicode = platform == 0 || (platform == 3 && (encoding == 1 || encoding == 10));
            if (!unicode) continue;
            int format = u16(cmap, (int) offset);
            if (format == 12 && best12 < 0) best12 = (int) offset;
            else if (format == 4 && best4 < 0) best4 = (int) offset;
        }
        if (best12 >= 0) {
            int g = format12(cmap, best12, ch);
            if (g != 0) return g;
        }
        return best4 >= 0 ? format4(cmap, best4, ch) : 0;
    }

    private static int format12(byte[] t, int at, int ch) {
        if (at + 16 > t.length) return 0;
        long groups = u32(t, at + 12);
        for (long i = 0; i < groups; i++) {
            long g = at + 16 + 12 * i;
            if (g + 12 > t.length) return 0;
            long start = u32(t, (int) g), end = u32(t, (int) g + 4);
            if (ch >= start && ch <= end) return (int) (u32(t, (int) g + 8) + ch - start);
        }
        return 0;
    }

    private static int format4(byte[] t, int at, int ch) {
        if (ch > 0xFFFF || at + 14 > t.length) return 0;
        int segX2 = u16(t, at + 6), seg = segX2 / 2;
        int ends = at + 14, starts = ends + segX2 + 2, deltas = starts + segX2, ranges = deltas + segX2;
        if (ranges + segX2 > t.length) return 0;
        for (int i = 0; i < seg; i++) {
            int end = u16(t, ends + 2 * i);
            if (end < ch) continue;
            int start = u16(t, starts + 2 * i);
            if (start > ch) return 0;
            int delta = u16(t, deltas + 2 * i), range = u16(t, ranges + 2 * i);
            if (range == 0) return (ch + delta) & 0xFFFF;
            int g = ranges + 2 * i + range + 2 * (ch - start);
            if (g + 2 > t.length) return 0;
            int glyph = u16(t, g);
            return glyph == 0 ? 0 : (glyph + delta) & 0xFFFF;
        }
        return 0;
    }

    private static int u16(byte[] b, int at) {
        return at + 2 > b.length || at < 0 ? 0 : ((b[at] & 0xFF) << 8) | (b[at + 1] & 0xFF);
    }

    private static long u32(byte[] b, int at) {
        return at + 4 > b.length || at < 0 ? 0
                : ((long) (b[at] & 0xFF) << 24) | ((b[at + 1] & 0xFF) << 16) | ((b[at + 2] & 0xFF) << 8) | (b[at + 3] & 0xFF);
    }
}
