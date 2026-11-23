package ru.home.lanmonitor;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;

/** Фоновая служба: опрашивает роутер и наполняет историю, пока приложение закрыто. */
public class MonitorService extends Service {

    public static final String CHANNEL_ID = "monitor";
    public static final int NOTIFICATION_ID = 1;

    private HandlerThread thread;
    private Handler handler;
    private Monitor monitor;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            try {
                if (!monitor.isPaused()) monitor.poll();
                updateNotification();
            } catch (Throwable ignored) {
                // служба не должна падать из-за ошибки опроса
            }
            schedule();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        monitor = Monitor.get(this);
        createChannel();
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
        } catch (Throwable ignored) {
        }
        thread = new HandlerThread("monitor-poll");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(tick);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (handler != null) handler.removeCallbacks(tick);
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void schedule() {
        if (handler == null) return;
        long interval = Math.max(5000L, monitor.pollInterval() * 1000L);
        handler.postDelayed(tick, interval);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Мониторинг сети",
                        NotificationManager.IMPORTANCE_MIN);
                ch.setDescription("Опрос роутера в фоне");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("Монитор домашней сети")
                .setContentText(monitor.statusLine())
                .setSmallIcon(R.drawable.ic_stat_monitor)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification());
        } catch (Throwable ignored) {
        }
    }
}
