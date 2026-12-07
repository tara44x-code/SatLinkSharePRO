package com.satlink.sharepro;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;

/**
 * التحديث أونلاين من GitHub Releases.
 * الأمان: ملف update.json موقّع بالمفتاح الخاص المحفوظ في GitHub Secrets، والتطبيق يتحقق منه
 * بالمفتاح العام المدمج هنا، ثم يتحقق من بصمة SHA-256 للـ APK قبل التثبيت.
 * وأندرويد نفسه يرفض أي APK غير موقّع بنفس مفتاح التطبيق.
 */
public final class Updater {
    static String BASE = "https://github.com/tara44x-code/SatLinkSharePRO/releases/latest/download/";
    static String PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEhFOjOVJMF4XI1xe358sQcYrWv9hJ9Kkekn/CnGYAOecBb/t8ZdnbwSNUVTWZYe/dBT/Gj94yaTMCXXB8t1dImA==";
    public static final String ACTION_INSTALL_STATUS = "com.satlink.sharepro.INSTALL_STATUS";

    public static final class Info {
        public String version, file, sha256, tag;
        public int code;
        public long size;
    }

    public interface Progress { void onProgress(long done, long total); }

    private Updater() {}

    /** يرجع معلومات التحديث إذا أكو نسخة أحدث وموقّعة، أو null إذا التطبيق محدّث. */
    public static Info check(int currentCode) throws Exception {
        byte[] json = fetch(BASE + "update.json", 256 * 1024);
        byte[] sig;
        try { sig = fetch(BASE + "update.json.sig", 4096); }
        catch (IOException e) { throw new SecurityException(L.t("التحديث غير موقّع", "The update is not signed")); }
        if (!verify(json, sig)) throw new SecurityException(L.t("توقيع التحديث غير صحيح", "Invalid update signature"));
        JSONObject root = new JSONObject(new String(json, "UTF-8"));
        JSONObject a = root.getJSONObject("android");
        Info info = new Info();
        info.tag = root.optString("tag");
        info.version = a.getString("version");
        info.code = a.getInt("code");
        info.file = a.getString("file");
        info.sha256 = a.getString("sha256");
        info.size = a.getLong("size");
        return info.code > currentCode ? info : null;
    }

    static boolean verify(byte[] data, byte[] signature) {
        try {
            PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(decodeBase64(PUBLIC_KEY)));
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initVerify(key);
            s.update(data);
            return s.verify(signature);
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] decodeBase64(String b64) {
        try { return Base64.decode(b64, Base64.DEFAULT); }
        catch (Throwable notAndroid) { return java.util.Base64.getDecoder().decode(b64); } // اختبارات على الحاسبة
    }

    /** ينزّل الـ APK ويتحقق من حجمه وبصمته. */
    public static File download(Context context, Info info, Progress progress) throws Exception {
        File out = new File(context.getCacheDir(), "update.apk");
        HttpURLConnection c = open(BASE + info.file);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long done = 0;
        try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(out)) {
            byte[] buf = new byte[256 * 1024];
            int n;
            long last = 0;
            while ((n = in.read(buf)) != -1) {
                o.write(buf, 0, n);
                md.update(buf, 0, n);
                done += n;
                if (done > info.size) throw new IOException("size mismatch");
                long now = System.currentTimeMillis();
                if (progress != null && now - last > 250) { progress.onProgress(done, info.size); last = now; }
            }
        } finally {
            c.disconnect();
        }
        if (done != info.size || !TrustStore.hex(md.digest()).equalsIgnoreCase(info.sha256)) {
            out.delete();
            throw new SecurityException(L.t("الملف المنزّل لا يطابق بصمة التحديث", "The download does not match the update fingerprint"));
        }
        if (progress != null) progress.onProgress(done, info.size);
        return out;
    }

    /** تثبيت بواجهة أندرويد الرسمية (يطلب موافقة المستخدم). */
    public static void install(Context context, File apk) throws IOException {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        int id = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = session.openWrite("satlink.apk", 0, apk.length())) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                session.fsync(out);
            }
            Intent status = new Intent(context, UpdateReceiver.class).setAction(ACTION_INSTALL_STATUS);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? 0x02000000 /* FLAG_MUTABLE */ : 0);
            PendingIntent pi = PendingIntent.getBroadcast(context, id, status, flags);
            session.commit(pi.getIntentSender());
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "SatLink-Share-PRO");
        int code = c.getResponseCode();
        // GitHub يحوّل لرابط تنزيل على نطاق آخر؛ نتبعه يدوياً إذا ما تبعه النظام
        for (int i = 0; i < 5 && (code == 301 || code == 302 || code == 303 || code == 307 || code == 308); i++) {
            String next = c.getHeaderField("Location");
            c.disconnect();
            c = (HttpURLConnection) new URL(new URL(url), next).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "SatLink-Share-PRO");
            code = c.getResponseCode();
        }
        if (code != 200) { c.disconnect(); throw new IOException("HTTP " + code); }
        return c;
    }

    private static byte[] fetch(String url, int limit) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > limit) throw new IOException("too large");
            }
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }
}
