package local.mycinema.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.storage.StorageManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import local.mycinema.android.OfflineDownloads.Transfer;

public final class DownloadService extends Service {
    private static final String CHANNEL = "video-downloads";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Set<Transfer> pending = new HashSet<>();
    private OfflineDownloads downloads;
    private int latestStartId;

    @Override public void onCreate() {
        super.onCreate();
        downloads = OfflineDownloads.get(this);
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Video downloads", NotificationManager.IMPORTANCE_LOW));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        latestStartId = startId;
        Transfer transfer = intent == null ? null : downloads.transfer(intent.getStringExtra("key"));
        try {
            startForeground(1, notification());
        } catch (IllegalStateException | SecurityException error) {
            if (transfer != null) downloads.finish(transfer, null, "Could not start the download. Tap Retry to try again.");
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        if (transfer != null && pending.add(transfer)) worker.execute(() -> download(transfer));
        if (pending.isEmpty()) stopSelfResult(startId);
        return START_NOT_STICKY;
    }

    private Notification notification() {
        PendingIntent openApp = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Downloading videos for MyCinema").setContentIntent(openApp).setOngoing(true).build();
    }

    private void download(Transfer transfer) {
        File partial = null;
        String failure = null;
        try {
            if (!transfer.cancelled) {
                partial = downloads.createPartial();
                copyVideo(transfer, partial);
            }
        } catch (IOException error) {
            failure = error instanceof CinemaConnection.ConnectionError ? error.getMessage()
                    : "Download interrupted. Check the PC connection and phone storage.";
        }
        File saved = partial;
        String message = failure;
        main.post(() -> {
            downloads.finish(transfer, saved, message);
            pending.remove(transfer);
            if (pending.isEmpty()) stopSelfResult(latestStartId);
        });
    }

    private void copyVideo(Transfer transfer, File destination) throws IOException {
        HttpURLConnection request = transfer.connection.openVideoDownload(transfer.videoId);
        try {
            int status = request.getResponseCode();
            if (status == 401) throw new CinemaConnection.ConnectionError("The access code changed. Reconnect to the PC.");
            if (status == 404) throw new CinemaConnection.ConnectionError("This video is unavailable on the PC.");
            if (status != 200) throw new IOException("Video request failed");

            long total = request.getContentLengthLong();
            if (total <= 0) throw new CinemaConnection.ConnectionError("The PC did not send a complete video.");
            StorageManager storage = getSystemService(StorageManager.class);
            if (total > storage.getAllocatableBytes(storage.getUuidForPath(destination))) {
                throw new CinemaConnection.ConnectionError("Free up space on your phone and try again.");
            }
            main.post(() -> downloads.progress(transfer, 0));
            try (InputStream input = request.getInputStream(); FileOutputStream output = new FileOutputStream(destination)) {
                byte[] buffer = new byte[128 * 1024];
                long copied = 0;
                long nextUpdate = SystemClock.elapsedRealtime() + 500;
                while (!transfer.cancelled && copied < total) {
                    int count = input.read(buffer, 0, (int) Math.min(buffer.length, total - copied));
                    if (count < 0) break;
                    output.write(buffer, 0, count);
                    copied += count;
                    long now = SystemClock.elapsedRealtime();
                    if (now >= nextUpdate) {
                        int percent = Math.min(99, (int) (copied * 100.0 / total));
                        main.post(() -> downloads.progress(transfer, percent));
                        nextUpdate = now + 500;
                    }
                }
                if (transfer.cancelled || copied != total) throw new IOException("Download ended early");
                output.getFD().sync();
            }
        } finally {
            request.disconnect();
        }
    }

    @Override public void onTimeout(int startId, int foregroundServiceType) { stopSelf(); }

    @Override public void onDestroy() {
        for (Transfer transfer : pending) {
            transfer.cancelled = true;
            downloads.finish(transfer, null, "Download interrupted. Connect to the PC to retry.");
        }
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
