package com.satlink.sharepro;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/** التطبيقات والألعاب المثبتة، لإرسالها كملفات APK (مع أجزائها إن وُجدت). */
public final class AppsCatalog {
    public static final class App {
        public String label, packageName, base;
        public String[] splits;
        public Drawable icon;
        public long size;
        public boolean game;
    }

    private AppsCatalog() {}

    @SuppressWarnings("deprecation")
    public static List<App> load(Context context) {
        PackageManager pm = context.getPackageManager();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> infos = pm.queryIntentActivities(launcher, 0);
        HashSet<String> seen = new HashSet<>();
        ArrayList<App> apps = new ArrayList<>();
        for (ResolveInfo ri : infos) {
            try {
                String pkg = ri.activityInfo.packageName;
                if (pkg.equals(context.getPackageName()) || !seen.add(pkg)) continue;
                ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                if (ai.sourceDir == null || !new File(ai.sourceDir).canRead()) continue;
                App a = new App();
                a.packageName = pkg;
                a.label = String.valueOf(ai.loadLabel(pm));
                a.base = ai.sourceDir;
                a.splits = ai.splitSourceDirs;
                a.size = new File(ai.sourceDir).length();
                if (a.splits != null) for (String s : a.splits) a.size += new File(s).length();
                a.game = (ai.flags & ApplicationInfo.FLAG_IS_GAME) != 0
                        || (Build.VERSION.SDK_INT >= 26 && ai.category == ApplicationInfo.CATEGORY_GAME);
                a.icon = ai.loadIcon(pm);
                apps.add(a);
            } catch (Exception ignored) {}
        }
        Collections.sort(apps, (x, y) -> x.label.compareToIgnoreCase(y.label));
        return apps;
    }

    /**
     * تطبيق بدون أجزاء = ملف APK واحد.
     * تطبيق مقسّم (أغلب الألعاب وتطبيقات المتجر) = ملف واحد .apks يجمع كل الأجزاء،
     * و SatLink بالجهاز المستلم يثبّته مباشرة. لازم يشتغل بخيط خلفي لأنه ينسخ الأجزاء.
     */
    public static List<FileItem> toFiles(Context context, App a) {
        ArrayList<FileItem> out = new ArrayList<>();
        String name = FileStoreUtils.sanitizeFileName(a.label);
        if (a.splits == null || a.splits.length == 0) {
            File f = new File(a.base);
            out.add(new FileItem(Uri.fromFile(f), name + ".apk", f.length()));
            return out;
        }
        try {
            File bundle = buildApks(context, a, name);
            out.add(new FileItem(Uri.fromFile(bundle), name + ".apks", bundle.length()));
            return out;
        } catch (Exception e) {
            // ما أكو مساحة كافية: نرجع للطريقة القديمة (مجلد بيه الأجزاء)
        }
        File base = new File(a.base);
        out.add(new FileItem(Uri.fromFile(base), name + "/" + name + ".apk", base.length()));
        for (String s : a.splits) {
            File f = new File(s);
            out.add(new FileItem(Uri.fromFile(f), name + "/" + FileStoreUtils.sanitizeFileName(f.getName()), f.length()));
        }
        return out;
    }

    private static File buildApks(Context context, App a, String name) throws java.io.IOException {
        File dir = new File(context.getCacheDir(), "apks");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException("no cache dir");
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) if (System.currentTimeMillis() - f.lastModified() > 6 * 60 * 60 * 1000L) f.delete();
        if (dir.getUsableSpace() < a.size + 64L * 1024 * 1024) throw new java.io.IOException("no space");
        File target = new File(dir, name + ".apks");
        File partial = new File(dir, name + ".apks.part");
        ArrayList<File> parts = new ArrayList<>();
        parts.add(new File(a.base));
        for (String s : a.splits) parts.add(new File(s));
        long newest = 0;
        for (File f : parts) newest = Math.max(newest, f.lastModified());
        if (target.isFile() && target.lastModified() >= newest && target.length() >= a.size) return target; // جاهز من قبل
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                new java.io.BufferedOutputStream(new java.io.FileOutputStream(partial), 1024 * 1024))) {
            zip.setLevel(0); // بدون ضغط: ملفات APK مضغوطة أصلاً، وهيچ أسرع بكثير
            byte[] buf = new byte[1024 * 1024];
            for (int i = 0; i < parts.size(); i++) {
                File f = parts.get(i);
                zip.putNextEntry(new java.util.zip.ZipEntry(i == 0 ? "base.apk" : f.getName()));
                try (java.io.InputStream in = new java.io.FileInputStream(f)) {
                    int n;
                    while ((n = in.read(buf)) != -1) zip.write(buf, 0, n);
                }
                zip.closeEntry();
            }
        } catch (java.io.IOException e) {
            partial.delete();
            throw e;
        }
        target.delete();
        if (!partial.renameTo(target)) { partial.delete(); throw new java.io.IOException("rename failed"); }
        return target;
    }
}
