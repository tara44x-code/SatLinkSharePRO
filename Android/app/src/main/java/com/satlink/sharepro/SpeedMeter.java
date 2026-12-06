package com.satlink.sharepro;

/**
 * سرعة ثابتة: تُحسب على آخر 3 ثواني بدل آخر ثلث ثانية، حتى ما تقفز إلى 0
 * عندما تخرج البيانات على دفعات (أجهزة بطيئة أو شبكة مزدحمة).
 */
final class SpeedMeter {
    private static final long WINDOW_MS = 3000;
    private final long[] times = new long[128];
    private final long[] bytes = new long[128];
    private int start, count;

    synchronized long update(long totalBytes) {
        long now = System.currentTimeMillis();
        int idx = (start + count) % times.length;
        if (count == times.length) { start = (start + 1) % times.length; count--; }
        times[idx] = now; bytes[idx] = totalBytes; count++;
        // نحذف العينات الأقدم من النافذة لكن نبقي واحدة قبلها كنقطة بداية
        while (count > 2 && now - times[(start + 1) % times.length] > WINDOW_MS) { start = (start + 1) % times.length; count--; }
        long dt = now - times[start];
        if (dt < 250) return 0;
        return Math.max(0, (totalBytes - bytes[start]) * 1000 / dt);
    }
}
