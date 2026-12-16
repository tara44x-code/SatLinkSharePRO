package com.satlink.sharepro;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;

/** خدمة الاستلام: تبقى شغالة بالخلفية، على الراوتر وعلى «شبكة SatLink» بدون راوتر بنفس الوقت. */
public class ReceiveService extends Service implements ReceiverServer.Listener {
    public static final String ACTION_STOP = "com.satlink.sharepro.STOP_RECEIVING";
    public static final String ACTION_VNET_ON = "com.satlink.sharepro.VNET_ON";
    public static final String ACTION_VNET_OFF = "com.satlink.sharepro.VNET_OFF";
    public static final String ACTION_VNET_RESTART = "com.satlink.sharepro.VNET_RESTART";
    public static final String ACTION_DECIDE = "com.satlink.sharepro.DECIDE";
    public static final String EXTRA_REQUEST = "request";
    public static final String EXTRA_DECISION = "decision";
    private static final String CHANNEL = "satlink_receiving";
    private static final String REQUEST_CHANNEL = "satlink_requests";
    private static final int REQUEST_TIMEOUT_MS = 60000;
    private static final int NOTIFICATION_ID = 8988;

    public interface UiListener {
        void onReceiveStatus(String status);
        /** طلب استلام من جهاز جديد: الواجهة تعرض نافذة قبول/رفض وتستدعي decide(). */
        void onIncomingRequest(ReceiverServer.Request request);
        void onVirtualNetwork(boolean on, String ssid, String passphrase, String ip, String message);
    }

    private static volatile ReceiveService instance;
    private static WeakReference<UiListener> uiListener = new WeakReference<>(null);

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ConcurrentHashMap<String, String> sessionPeers = new ConcurrentHashMap<>();
    private ReceiverServer receiver;
    private SatLinkNsdHelper nsd;
    private UdpDiscoveryHelper udp;
    private VirtualNetwork vnet;
    private TransferLocks locks;
    private NotificationManager notifications;
    private volatile String status = "جاري تجهيز الاستلام...";
    private volatile int percent = -1;
    private volatile boolean vnetOn;
    private volatile String vnetSsid = "", vnetPass = "", vnetIp = "", vnetMessage = "";
    private long lastNotification;

    public static boolean isActive() { return instance != null; }

    public static boolean virtualNetworkWanted(Context context) {
        return prefs(context).getBoolean("vnet_enabled", true);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences("satlink_share_pro", MODE_PRIVATE);
    }

    public static void start(Context context, String action) {
        Intent intent = new Intent(context, ReceiveService.class);
        if (action != null) intent.setAction(action);
        if (Build.VERSION.SDK_INT >= 26 && !ACTION_STOP.equals(action)) context.startForegroundService(intent);
        else context.startService(intent);
    }

    /** يعيد تشغيل شبكة SatLink بالاسم/كلمة المرور الجديدة، فقط إذا الاستلام شغال (ما يشغّل الاستلام لحاله). */
    public static void restartNetworkIfRunning(Context context) {
        if (instance != null) start(context, ACTION_VNET_RESTART);
    }

    public static void attach(UiListener listener) {
        uiListener = new WeakReference<>(listener);
        ReceiveService s = instance;
        if (s != null && listener != null) {
            s.main.post(() -> {
                listener.onReceiveStatus(s.status);
                listener.onVirtualNetwork(s.vnetOn, s.vnetSsid, s.vnetPass, s.vnetIp, s.vnetMessage);
            });
        }
    }

    public static void detach(UiListener listener) {
        if (uiListener.get() == listener) uiListener.clear();
    }

    /** يوقف شبكة SatLink مؤقتاً (بدون حفظ الإعداد) حتى يتصل هذا الهاتف كمرسل بشبكة جهاز آخر. */
    public static void pauseVirtualNetwork() {
        ReceiveService s = instance;
        if (s != null) s.main.post(s::stopVirtualNetwork);
    }

    public static void cancelCurrent() {
        ReceiveService s = instance;
        if (s != null) s.receiver.cancelAll();
    }

    @Override public void onCreate() {
        super.onCreate();
        L.init(this);
        instance = this;
        receiver = new ReceiverServer(this, this);
        nsd = new SatLinkNsdHelper(this);
        udp = new UdpDiscoveryHelper(this);
        vnet = new VirtualNetwork(this);
        locks = new TransferLocks(this, "receive");
        notifications = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && notifications != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "استلام SatLink", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("استلام الملفات من الأجهزة القريبة");
            notifications.createNotificationChannel(channel);
            NotificationChannel req = new NotificationChannel(REQUEST_CHANNEL, L.t("طلبات الاستلام", "Incoming requests"), NotificationManager.IMPORTANCE_HIGH);
            req.setDescription(L.t("موافقة على الاستلام من جهاز جديد", "Approve files from a new device"));
            notifications.createNotificationChannel(req);
        }
    }

    // ---------------------------------------------------------------- طلبات الاستلام

    private static final class Pending {
        final ReceiverServer.Request request;
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        volatile int decision = ReceiverServer.DECISION_REJECT;
        Pending(ReceiverServer.Request r) { request = r; }
    }

    private static final ConcurrentHashMap<String, Pending> pending = new ConcurrentHashMap<>();

    public static boolean askBeforeReceiving(Context c) {
        return prefs(c).getBoolean("ask_unknown", true);
    }

    public static void setAskBeforeReceiving(Context c, boolean value) {
        prefs(c).edit().putBoolean("ask_unknown", value).apply();
    }

    /** قرار المستخدم من النافذة أو من أزرار الإشعار. */
    public static void decide(String requestId, int decision) {
        Pending p = pending.get(requestId);
        if (p == null) return;
        p.decision = decision;
        p.latch.countDown();
    }

    public static ReceiverServer.Request pendingRequest(String id) {
        Pending p = id == null ? null : pending.get(id);
        return p == null ? null : p.request;
    }

    @Override public int onIncoming(ReceiverServer.Request request) {
        if (!askBeforeReceiving(this)) return ReceiverServer.DECISION_ACCEPT;
        Pending p = new Pending(request);
        pending.put(request.id, p);
        int notificationId = 9000 + (request.id.hashCode() & 0x3ff);
        try {
            showRequestNotification(request, notificationId);
            UiListener l = uiListener.get();
            if (l != null) main.post(() -> l.onIncomingRequest(request));
            p.latch.await(REQUEST_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            return p.decision;
        } catch (InterruptedException e) {
            return ReceiverServer.DECISION_REJECT;
        } finally {
            pending.remove(request.id);
            if (notifications != null) notifications.cancel(notificationId);
        }
    }

    private PendingIntent decisionIntent(String id, int decision, int code) {
        Intent i = new Intent(this, ReceiveService.class).setAction(ACTION_DECIDE)
                .putExtra(EXTRA_REQUEST, id).putExtra(EXTRA_DECISION, decision);
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void showRequestNotification(ReceiverServer.Request r, int notificationId) {
        if (notifications == null) return;
        Intent open = new Intent(this, MainActivity.class).putExtra(MainActivity.EXTRA_SCREEN, "receive").putExtra(EXTRA_REQUEST, r.id);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openIntent = PendingIntent.getActivity(this, notificationId, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String text = r.count + " " + L.t("ملف", "files") + " · " + NetworkUtils.formatBytes(r.total)
                + (r.code != null ? " · " + L.t("الرمز ", "code ") + r.code : " · " + L.t("نسخة قديمة بدون تشفير", "old version, not encrypted"));
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, REQUEST_CHANNEL) : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(L.t("طلب استلام من ", "Files from ") + r.sender)
                .setContentText(text)
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .setPriority(Notification.PRIORITY_HIGH)
                .setCategory(Notification.CATEGORY_CALL)
                .addAction(android.R.drawable.ic_menu_send, L.t("قبول", "Accept"), decisionIntent(r.id, ReceiverServer.DECISION_ACCEPT, notificationId * 4 + 1))
                .addAction(android.R.drawable.star_on, L.t("قبول دائماً", "Always"), decisionIntent(r.id, ReceiverServer.DECISION_TRUST, notificationId * 4 + 2))
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, L.t("رفض", "Decline"), decisionIntent(r.id, ReceiverServer.DECISION_REJECT, notificationId * 4 + 3));
        try { notifications.notify(notificationId, b.build()); } catch (Exception ignored) {}
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_DECIDE.equals(action)) {
            decide(intent.getStringExtra(EXTRA_REQUEST), intent.getIntExtra(EXTRA_DECISION, ReceiverServer.DECISION_REJECT));
            if (receiver.isRunning()) return START_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(NOTIFICATION_ID, notification);

        if (!receiver.isRunning()) {
            receiver.start();
            nsd.registerService(NetworkUtils.PORT, NetworkUtils.getDeviceName(), null);
            udp.startAnnouncing(NetworkUtils.getDeviceName(), NetworkUtils.PORT, null);
            update(L.t("الاستلام شغال", "Receiving is on"), -1);
        }
        if (ACTION_VNET_ON.equals(action)) prefs(this).edit().putBoolean("vnet_enabled", true).apply();
        if (ACTION_VNET_OFF.equals(action)) prefs(this).edit().putBoolean("vnet_enabled", false).apply();
        if (ACTION_VNET_RESTART.equals(action) && (vnetOn || vnet.isHosting())) {
            stopVirtualNetwork();
            main.postDelayed(() -> { if (virtualNetworkWanted(this)) startVirtualNetwork(); }, 1500);
            return START_STICKY;
        }
        if (virtualNetworkWanted(this)) startVirtualNetwork(); else stopVirtualNetwork();
        return START_STICKY;
    }

    private void startVirtualNetwork() {
        if (vnetOn || vnet.isHosting()) return;
        vnetOn = true;
        vnetMessage = L.t("جاري تشغيل شبكة SatLink...", "Starting the SatLink network...");
        publishVnet();
        vnet.startHosting(NetworkUtils.getDeviceName(), new VirtualNetwork.Callback() {
            @Override public void onLog(String message) { }
            @Override public void onGroupReady(String ssid, String passphrase, String ownerIp) {
                vnetSsid = ssid; vnetPass = passphrase; vnetIp = ownerIp;
                vnetMessage = vnet.usingSystemCredentials() ? "system" : "شغالة";
                publishVnet();
            }
            @Override public void onGroupFailed(String reason) {
                vnetOn = false; vnetSsid = ""; vnetPass = ""; vnetIp = ""; vnetMessage = reason;
                publishVnet();
            }
        });
    }

    private void stopVirtualNetwork() {
        if (!vnetOn && !vnet.isHosting()) return;
        vnet.stopHosting();
        vnetOn = false; vnetSsid = ""; vnetPass = ""; vnetIp = ""; vnetMessage = "متوقفة";
        publishVnet();
    }

    private void publishVnet() {
        UiListener l = uiListener.get();
        if (l != null) main.post(() -> l.onVirtualNetwork(vnetOn, vnetSsid, vnetPass, vnetIp, vnetMessage));
    }

    @Override public void onDestroy() {
        try { vnet.shutdown(); } catch (Exception ignored) {}
        try { udp.shutdown(); } catch (Exception ignored) {}
        try { nsd.shutdown(); } catch (Exception ignored) {}
        try { receiver.stop(); } catch (Exception ignored) {}
        locks.release();
        instance = null;
        UiListener l = uiListener.get();
        if (l != null) main.post(() -> {
            l.onReceiveStatus("الاستلام متوقف");
            l.onVirtualNetwork(false, "", "", "", "متوقفة");
        });
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // ---------------------------------------------------------------- أحداث الاستلام

    @Override public void onLog(String message) { update(message, -1); }

    @Override public void onSessionError(String session, String reason) {
        TransferLog.error(this, TransferLog.RECEIVE, key(session), reason);
    }

    @Override public void onSessionStarted(String session, String sender, int count, long totalBytes) {
        sessionPeers.put(session, sender);
        locks.acquire();
        update(L.t("استلام ", "Receiving ") + count + L.t(" ملف من ", " files from ") + sender, 0);
    }

    /** نفس الملف من نفس المرسل يبقى بنفس السطر حتى بعد الانقطاع والإكمال. */
    private String key(String session) {
        String peer = sessionPeers.get(session);
        return peer == null ? session : peer;
    }

    @Override public void onFileStarted(String session, String sender, String name, long size, long resumeFrom) {
        TransferLog.start(this, TransferLog.RECEIVE, key(session), name, sender, size, TransferLog.STATE_RUNNING);
        TransferLog.progress(this, TransferLog.RECEIVE, key(session), name, resumeFrom, size, 0);
    }

    @Override public void onProgress(String session, String name, long done, long size, long speed) {
        TransferLog.progress(this, TransferLog.RECEIVE, key(session), name, done, size, speed);
        int p = size > 0 ? (int) Math.min(100, done * 100L / size) : 0;
        update(L.t("استلام: ", "Receiving: ") + name + " · " + p + "%" + (speed > 0 ? " · " + NetworkUtils.formatSpeed(speed) : ""), p);
    }

    @Override public void onParts(String session, String name, int[] percents) {
        TransferLog.parts(this, TransferLog.RECEIVE, key(session), name, percents);
    }

    @Override public void onFileSaved(String session, String name, long size, Uri uri) {
        TransferLog.finish(this, TransferLog.RECEIVE, key(session), name, TransferLog.STATE_DONE, uri == null ? null : uri.toString());
    }

    @Override public void onSessionEnded(String session, boolean completed, boolean cancelled) {
        String key = key(session);
        sessionPeers.remove(session);
        TransferLog.endSession(this, TransferLog.RECEIVE, key, cancelled ? TransferLog.STATE_CANCELLED : TransferLog.STATE_PAUSED);
        if (receiver.activeTransfers() == 0) locks.release();
        update(completed ? L.t("اكتمل الاستلام · الاستلام ما زال شغال", "Done · still receiving") : cancelled ? L.t("تم الإلغاء · الاستلام ما زال شغال", "Cancelled · still receiving") : L.t("انقطع الاتصال؛ يكمل من آخر نقطة عند إعادة الإرسال", "Connection lost; it resumes when sent again"), -1);
    }

    @Override public void onServerFailed(String message, Exception e) {
        update("تعذر تشغيل الاستلام. أغلق التطبيقات التي تستخدم المنفذ 8988 وحاول مجدداً", -1);
        main.post(this::stopSelf);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class).putExtra(MainActivity.EXTRA_SCREEN, "receive");
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openIntent = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, ReceiveService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 2, stop, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(L.t("SatLink · الاستلام شغال", "SatLink · receiving"))
                .setContentText(status)
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, L.t("إيقاف الاستلام", "Stop"), stopIntent);
        if (percent >= 0 && percent < 100) b.setProgress(100, percent, false);
        return b.build();
    }

    private void update(String message, int progress) {
        status = message;
        percent = progress;
        UiListener l = uiListener.get();
        if (l != null) main.post(() -> l.onReceiveStatus(message));
        long now = System.currentTimeMillis();
        if (notifications != null && (now - lastNotification > 1000 || progress <= 0 || progress >= 100)) {
            lastNotification = now;
            try { notifications.notify(NOTIFICATION_ID, buildNotification()); } catch (Exception ignored) {}
        }
    }
}
