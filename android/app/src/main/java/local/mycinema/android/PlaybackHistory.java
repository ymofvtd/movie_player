package local.mycinema.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONException;

import java.io.IOException;
import java.util.function.LongConsumer;

final class PlaybackHistory {
    private record Checkpoint(long position, long duration, boolean completed) { }

    private final Context context;
    private final CinemaConnection connection;
    private final long videoId;
    private final boolean sync;
    private final SharedPreferences legacy;
    private final String legacyKey;
    private final OfflineDownloads downloads;
    private final OfflineDownloads.Entry download;
    private final DeviceSync devices;
    private final String library;
    private final Handler main = new Handler(Looper.getMainLooper());
    // Fields below are used only on CinemaConnection.REQUESTS.
    private CinemaConnection.Progress current;
    private Checkpoint lastSaved;
    private boolean conflict;
    private boolean reportedFailure;

    PlaybackHistory(Context context, CinemaConnection connection, long id, String title, boolean sync, String library) {
        this.context = context.getApplicationContext();
        this.connection = connection;
        this.videoId = id;
        this.sync = sync;
        this.legacy = context.getSharedPreferences("playback", Context.MODE_PRIVATE);
        this.legacyKey = connection.address() + "/" + id + "/" + title;
        this.downloads = null;
        this.download = null;
        this.devices = DeviceSync.get(context);
        this.library = library;
    }

    PlaybackHistory(Context context, OfflineDownloads downloads, OfflineDownloads.Entry download) {
        this.context = context.getApplicationContext();
        this.connection = null;
        this.videoId = download.videoId();
        this.sync = false;
        this.legacy = null;
        this.legacyKey = null;
        this.downloads = downloads;
        this.download = download;
        this.devices = DeviceSync.get(context);
        this.library = download.libraryId();
    }

    void load(LongConsumer loaded, Runnable failed) {
        load(false, loaded, failed);
    }

    void checkForNewProgress(LongConsumer loaded, Runnable failed) {
        load(true, loaded, failed);
    }

    private void load(boolean continuing, LongConsumer loaded, Runnable failed) {
        if (download != null) {
            loadDownload(continuing, loaded);
            return;
        }
        if (!sync) {
            loaded.accept(continuing ? -1 : legacy.getLong(legacyKey, 0));
            return;
        }
        CinemaConnection.REQUESTS.submit(() -> {
            try {
                CinemaConnection pc = activeConnection();
                if (!library.isEmpty()) devices.flush(pc, library);
                CinemaConnection.Progress latest = pc.loadProgress(videoId);
                if (continuing && !conflict && latest.equals(current)) {
                    main.post(() -> loaded.accept(-1));
                    return;
                }
                current = latest;
                conflict = false;
                reportedFailure = false;
                lastSaved = null;
                long resume = current.resumePositionMs();
                if (current.hasProgress() || current.revision() > 0) clearLegacy();
                else resume = legacy.getLong(legacyKey, 0);
                long position = resume;
                main.post(() -> loaded.accept(position));
            } catch (IOException | JSONException error) {
                main.post(failed);
            }
        });
    }

    private void loadDownload(boolean continuing, LongConsumer loaded) {
        long local = continuing ? -1 : Math.max(0, downloads.savedProgress(download));
        DeviceSync.Peer peer = devices.peer();
        if (library.isEmpty() || peer == null || !library.equals(peer.libraryId())) {
            loaded.accept(local);
            return;
        }
        CinemaConnection.REQUESTS.submit(() -> {
            long result = local;
            try {
                devices.flush(peer.pc(), library);
                CinemaConnection.Progress latest = peer.pc().loadProgress(videoId);
                if (!continuing || current == null || !current.equals(latest)) {
                    if (latest.hasProgress() || latest.revision() > 0) result = latest.resumePositionMs();
                }
                current = latest;
            } catch (IOException | JSONException ignored) { }
            long position = result;
            main.post(() -> loaded.accept(position));
        });
    }

    private CinemaConnection activeConnection() {
        DeviceSync.Peer peer = devices.peer();
        return peer != null && peer.libraryId().equals(library) ? peer.pc() : connection;
    }

    void save(long position, long duration, boolean completed) {
        if (download != null) {
            downloads.saveProgress(download, position, duration, completed);
            return;
        }
        if (!library.isEmpty()) {
            devices.queue(library, videoId, new DeviceSync.Checkpoint(position, duration, completed, System.currentTimeMillis()));
            return;
        }
        if (!sync) {
            if (!completed && position >= 3000 && position < duration - 3000)
                legacy.edit().putLong(legacyKey, position).apply();
            else clearLegacy();
            return;
        }
        Checkpoint checkpoint = new Checkpoint(position, duration, completed);
        CinemaConnection.REQUESTS.submit(() -> saveShared(checkpoint));
    }

    private void saveShared(Checkpoint checkpoint) {
        if (current == null || conflict || checkpoint.equals(lastSaved)) return;
        try {
            CinemaConnection.ProgressUpdate update;
            try {
                update = send(checkpoint);
            } catch (IOException error) {
                if (error instanceof CinemaConnection.ConnectionError) throw error;
                update = send(checkpoint);
            }
            CinemaConnection.Progress saved = update.progress();
            boolean alreadySaved = saved.hasProgress() && saved.positionMs() == checkpoint.position()
                    && saved.durationMs() == checkpoint.duration() && (!checkpoint.completed() || saved.isCompleted());
            if (!update.accepted() && !alreadySaved) {
                conflict = true;
                notify("Progress changed on another device. Reopen this video to sync again.");
                return;
            }
            current = saved;
            lastSaved = checkpoint;
            reportedFailure = false;
            clearLegacy();
        } catch (IOException | JSONException error) {
            if (!reportedFailure) notify("Could not save progress to your PC. Check that MyCinema is still streaming.");
            reportedFailure = true;
        }
    }

    private CinemaConnection.ProgressUpdate send(Checkpoint checkpoint) throws IOException, JSONException {
        return connection.saveProgress(videoId, current.revision(), checkpoint.position(), checkpoint.duration(), checkpoint.completed());
    }

    private void clearLegacy() {
        if (legacy.contains(legacyKey)) legacy.edit().remove(legacyKey).apply();
    }

    private void notify(String message) {
        main.post(() -> Toast.makeText(context, message, Toast.LENGTH_LONG).show());
    }
}
