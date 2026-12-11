package com.satlink.sharepro;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** يثبّت تطبيق مستلم: ملف .apk واحد، أو ملف .apks يجمع كل أجزاء التطبيق المقسّم. */
public final class AppInstaller {
    private AppInstaller() {}

    public static boolean isInstallable(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.US);
        return n.endsWith(".apk") || n.endsWith(".apks");
    }

    static InputStream open(Context context, Uri uri) throws IOException {
        if ("file".equals(uri.getScheme())) return new FileInputStream(new File(uri.getPath()));
        InputStream in = context.getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("cannot open " + uri);
        return in;
    }

    public static void install(Context context, Uri uri, String name) throws IOException {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        int id = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(id);
        boolean committed = false;
        try {
            byte[] buf = new byte[1024 * 1024];
            int written = 0;
            if (name.toLowerCase(java.util.Locale.US).endsWith(".apks")) {
                try (ZipInputStream zip = new ZipInputStream(new java.io.BufferedInputStream(open(context, uri), 1024 * 1024))) {
                    ZipEntry e;
                    while ((e = zip.getNextEntry()) != null) {
                        if (e.isDirectory() || !e.getName().toLowerCase(java.util.Locale.US).endsWith(".apk")) continue;
                        String part = new File(e.getName()).getName();
                        try (OutputStream out = session.openWrite((written++) + "_" + part, 0, -1)) {
                            int n;
                            while ((n = zip.read(buf)) != -1) out.write(buf, 0, n);
                            session.fsync(out);
                        }
                    }
                }
                if (written == 0) throw new IOException(L.t("الملف ما بيه أجزاء تطبيق", "No app parts found in the file"));
            } else {
                try (InputStream in = open(context, uri); OutputStream out = session.openWrite("app.apk", 0, -1)) {
                    int n;
                    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                    session.fsync(out);
                }
            }
            Intent status = new Intent(context, UpdateReceiver.class).setAction(Updater.ACTION_INSTALL_STATUS).putExtra("app_install", true);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? 0x02000000 /* FLAG_MUTABLE */ : 0);
            session.commit(PendingIntent.getBroadcast(context, id, status, flags).getIntentSender());
            committed = true;
        } finally {
            session.close();
            if (!committed) try { installer.abandonSession(id); } catch (Exception ignored) {}
        }
    }
}
