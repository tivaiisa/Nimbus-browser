package com.nimbus.browser;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * 3.9.0: foreground-сервис загрузок (тип dataSync).
 *
 * Пока идёт хотя бы одна загрузка, система не убивает процесс при сворачивании
 * браузера, а пользователь видит постоянное уведомление с прогрессом.
 * Android 15+ ограничивает dataSync 6 часами за 24 часа: по onTimeout все идущие
 * загрузки ставятся на паузу (докачиваются по «Продолжить», ничего не теряется).
 */
public class DownloadService extends Service {

    static final String CHANNEL = "nimbus_downloads";
    static final int NOTE_ID = 3901;

    private static final Object LOCK = new Object();
    private static int users = 0;                       // сколько загрузок держат сервис
    private static volatile DownloadService running;

    public static boolean isRunning() {
        return running != null;
    }

    /** Вызывается перед стартом загрузки. Сбой запуска не мешает самой загрузке. */
    public static void acquire(Context c) {
        boolean first;
        synchronized (LOCK) {
            first = users == 0;
            users++;
        }
        // запускаем на каждом переходе 0 -> 1, даже если старый экземпляр ещё гаснет
        if (!first) return;
        try {
            c.startForegroundService(new Intent(c, DownloadService.class));
        } catch (RuntimeException e) {                  // Android 12+: запрет старта из фона
            Log.w("NimbusDL", "foreground-сервис не запущен", e);
        }
    }

    /** Вызывается после каждой загрузки (готово, пауза, отмена, сбой). */
    public static void release(Context c) {
        boolean idle;
        synchronized (LOCK) {
            users = Math.max(0, users - 1);
            idle = users == 0;
        }
        DownloadService s = running;
        if (idle && s != null) s.stopSelf();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        running = this;
        ensureChannel(this);
        try {
            startFg(build(this, 0, -1));                // обязательно в течение 5 секунд
        } catch (RuntimeException e) {
            Log.w("NimbusDL", "startForeground", e);
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean idle;
        synchronized (LOCK) {
            idle = users == 0;                          // старт мог опоздать к последней загрузке
        }
        if (idle) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startFg(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTE_ID, n);
        }
    }

    /** Android 15+: лимит dataSync исчерпан. Ставим загрузки на паузу и останавливаем сервис. */
    @Override
    public void onTimeout(int startId, int fgsType) {
        Downloader.get(this).pauseAllActive();
        stopForeground(Service.STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (running == this) running = null;     // не трогаем новый экземпляр, если он уже запущен
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** Обновление текста уведомления. Вызывает Downloader не чаще раза в секунду. */
    static void update(Context c, int active, int pct) {
        if (running == null) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTE_ID, build(c, active, pct));
    }

    static Notification build(Context c, int active, int pct) {
        ensureChannel(c);
        Intent open = new Intent(c, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String text = active <= 0
                ? "Завершаем…"
                : "Файлов: " + active + (pct >= 0 ? " · " + pct + "%" : "");
        return new Notification.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Nimbus: загрузка")
                .setContentText(text)
                .setContentIntent(pi)
                .setProgress(100, Math.max(0, pct), pct < 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .build();
    }

    static void ensureChannel(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Загрузки",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Идущие загрузки файлов");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }
}
