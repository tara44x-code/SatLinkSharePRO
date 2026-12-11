package com.satlink.sharepro;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.widget.Toast;

/** نتيجة تثبيت التحديث: يفتح نافذة موافقة أندرويد، أو يبلّغ بالنجاح/الفشل. */
public class UpdateReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        L.init(context);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { context.startActivity(confirm); } catch (Exception ignored) {}
            }
            return;
        }
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        boolean app = intent.getBooleanExtra("app_install", false);
        if (status == PackageInstaller.STATUS_SUCCESS) {
            Toast.makeText(context, app ? L.t("تم تثبيت التطبيق ✓", "App installed ✓") : L.t("تم التحديث ✓", "Updated ✓"), Toast.LENGTH_LONG).show();
        } else if (status == PackageInstaller.STATUS_FAILURE_CONFLICT || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE) {
            Toast.makeText(context, L.t("تعذر التثبيت: النسخة المثبتة موقّعة بمفتاح مختلف. احذفها مرة وحدة ونصّب النسخة الجديدة.",
                    "Install failed: the installed app has a different signature. Uninstall it once and install again."), Toast.LENGTH_LONG).show();
        } else if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
            Toast.makeText(context, L.t("تعذر التثبيت: ", "Install failed: ") + (msg == null ? status : msg), Toast.LENGTH_LONG).show();
        }
    }
}
