package com.devilmihir.vision;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

/**
 * Restarts Vision automatically after phone reboot or app update when setup is
 * complete and the user has not stopped Vision manually.
 *
 * On Android 14/15, starting a microphone foreground service directly from
 * BOOT_COMPLETED can be blocked by background-launch limits. In that case, a
 * quiet one-tap notification resumes Vision immediately on tap (no crash).
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String CHANNEL_ID = "vision_session";
    private static final int RESUME_NOTIF_ID = 1002;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        Prefs prefs = new Prefs(context);
        if (!prefs.isEnrolled() || prefs.isUserStopped()) return;
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            Intent svc = new Intent(context, VisionService.class)
                    .setAction(VisionService.ACTION_START);
            context.startForegroundService(svc);
        } catch (Throwable blocked) {
            showResumeNotification(context);
        }
    }

    private static void showResumeNotification(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                return;
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Vision assistant",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Keeps Vision listening in the background");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);

            Intent open = new Intent(ctx, MainActivity.class)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(ctx, 20, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification n = new Notification.Builder(ctx, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_vision)
                    .setContentTitle("Vision is ready after restart")
                    .setContentText("Tap once to resume background listening.")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .build();
            nm.notify(RESUME_NOTIF_ID, n);
        } catch (Throwable ignored) {}
    }
}
