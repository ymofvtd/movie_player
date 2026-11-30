package local.mycinema.android;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.MediaMetadataRetriever;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

// The library and transfer state are accessed on the main thread.
final class OfflineDownloads {
    enum State { READY, QUEUED, DOWNLOADING, FAILED }

    record Source(long id, String title, String details, long initialProgress, LibraryVideo.Group show, int season, int episode) {
        static Source from(LibraryVideo video) {
            return new Source(video.id(), video.title(), video.details(), video.isCompleted() ? -1 : video.resumePositionMs(),
                    video.show(), video.season(), video.episode());
        }
    }

    record Entry(String key, String title, String details, long initialProgress, String libraryId, long videoId,
                 String origin, LibraryVideo.Group show, int season, int episode) {
        Source source() { return new Source(videoId, title, details, initialProgress, show, season, episode); }

        Entry withVideoMetadata(CinemaConnection pc, String library, LibraryVideo video) {
            return new Entry(key, title, details, initialProgress, library, video.id(),
                    library.isEmpty() ? pc.address() : library, video.show(), video.season(), video.episode());
        }
    }

    static final class Transfer {
        final Entry entry;
        final CinemaConnection connection;
        final long videoId;
        volatile boolean cancelled;
        int percent = -1;

        Transfer(Entry entry, CinemaConnection connection, long videoId) {
            this.entry = entry;
            this.connection = connection;
            this.videoId = videoId;
        }
    }

    private static OfflineDownloads instance;
    private final SharedPreferences metadata;
    private final SharedPreferences history;
    private final SharedPreferences checkpoints;
    private final DeviceSync sync;
    private final long legacyHistoryModified;
    private final File directory;
    private final Map<String, Entry> entries = new HashMap<>();
    private final Map<String, Transfer> transfers = new HashMap<>();
    private final Map<String, String> errors = new HashMap<>();
    private final List<Runnable> listeners = new ArrayList<>();

    static OfflineDownloads get(Context context) {
        if (instance == null) instance = new OfflineDownloads(context.getApplicationContext());
        return instance;
    }

    private OfflineDownloads(Context context) {
        metadata = context.getSharedPreferences("offline-downloads", Context.MODE_PRIVATE);
        history = context.getSharedPreferences("offline-progress", Context.MODE_PRIVATE);
        checkpoints = context.getSharedPreferences("offline-checkpoints", Context.MODE_PRIVATE);
        sync = DeviceSync.get(context);
        legacyHistoryModified = new File(context.getDataDir(), "shared_prefs/offline-progress.xml").lastModified();
        directory = new File(context.getFilesDir(), "offline-videos");
        File[] partials = directory.listFiles((dir, name) -> name.endsWith(".part"));
        if (partials != null) {
            for (File partial : partials) partial.delete();
        }
        metadata.getAll().forEach((key, value) -> {
            try {
                if (!(value instanceof String json) || !key.matches("[0-9a-f-]{36}")) return;
                JSONObject item = new JSONObject(json);
                entries.put(key, new Entry(key, item.getString("title"), item.getString("details"),
                        item.getLong("initialProgress"), item.optString("library"), item.optLong("videoId"),
                        item.optString("origin"), LibraryVideo.Group.fromJson(item.optJSONObject("show")),
                        item.optInt("season"), item.optInt("episode")));
            } catch (JSONException ignored) { }
        });
    }

    void addListener(Runnable listener) { listeners.add(listener); }
    void removeListener(Runnable listener) { listeners.remove(listener); }
    private void changed() { listeners.forEach(Runnable::run); }

    private static String key(String origin, Source video) {
        String source = origin + "/" + video.id() + "\n" + video.title() + "\n" + video.details();
        if (!origin.startsWith("http://")) source = origin + "/" + video.id();
        return UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).toString();
    }

    Entry find(CinemaConnection connection, Source video, String library) {
        if (library.isEmpty()) return entries.get(key(connection.address(), video));
        Entry entry = entries.get(key(library, video));
        if (entry != null) return entry;
        for (Entry candidate : entries.values())
            if (candidate.videoId() == video.id() && candidate.libraryId().equals(library)) return candidate;
        return null;
    }
    Entry find(String key) { return entries.get(key); }
    Transfer transfer(String key) { return transfers.get(key); }

    List<Entry> entries() {
        List<Entry> sorted = new ArrayList<>(entries.values());
        sorted.sort(Comparator.comparing(Entry::details, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Entry::title, String.CASE_INSENSITIVE_ORDER));
        return sorted;
    }

    List<Entry> episodes(Entry selected) {
        List<Entry> items = new ArrayList<>();
        for (Entry entry : entries.values()) {
            if (selected.origin().equals(entry.origin()) && LibraryBrowser.sameGroup(selected.show(), entry.show())
                    && state(entry) == State.READY) items.add(entry);
        }
        items.sort(Comparator.comparingInt((Entry entry) -> LibraryBrowser.seasonOrder(entry.season())).thenComparingInt(Entry::episode)
                .thenComparing(Entry::title, String.CASE_INSENSITIVE_ORDER).thenComparingLong(Entry::videoId));
        return items;
    }

    File videoFile(Entry entry) { return new File(directory, entry.key() + ".video"); }

    File createPartial() throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Could not create downloads folder");
        return File.createTempFile("transfer-", ".part", directory);
    }

    State state(Entry entry) {
        Transfer transfer = transfers.get(entry.key());
        if (transfer != null) return transfer.percent < 0 ? State.QUEUED : State.DOWNLOADING;
        return videoFile(entry).isFile() ? State.READY : State.FAILED;
    }

    String status(Entry entry) {
        return switch (state(entry)) {
            case READY -> "Available offline";
            case QUEUED -> "Queued";
            case DOWNLOADING -> "Downloading " + transfers.get(entry.key()).percent + "%";
            case FAILED -> errors.getOrDefault(entry.key(), "Download interrupted. Connect to the PC to retry.");
        };
    }

    void enqueue(Context context, CinemaConnection connection, Source video, String library) throws IOException {
        Entry entry = find(connection, video, library);
        if (entry == null) {
            String origin = library.isEmpty() ? connection.address() : library;
            entry = new Entry(key(origin, video), video.title(), video.details(), video.initialProgress(),
                    library, video.id(), origin, video.show(), video.season(), video.episode());
            saveEntry(entry);
        } else if (state(entry) != State.FAILED) {
            return;
        }

        Transfer transfer = new Transfer(entry, connection, video.id());
        transfers.put(entry.key(), transfer);
        errors.remove(entry.key());
        try {
            context.startForegroundService(new Intent(context, DownloadService.class).putExtra("key", entry.key()));
        } catch (IllegalStateException | SecurityException error) {
            finish(transfer, null, "Could not start the download. Tap Retry to try again.");
            return;
        }
        changed();
    }

    private void saveEntry(Entry entry) throws IOException {
        try {
            JSONObject json = new JSONObject().put("title", entry.title()).put("details", entry.details())
                    .put("initialProgress", entry.initialProgress()).put("library", entry.libraryId())
                    .put("videoId", entry.videoId()).put("origin", entry.origin())
                    .put("season", entry.season()).put("episode", entry.episode());
            if (entry.show() != null) json.put("show", new JSONObject().put("id", entry.show().id()).put("title", entry.show().title()));
            if (!metadata.edit().putString(entry.key(), json.toString()).commit()) throw new IOException("Could not save download details.");
            entries.put(entry.key(), entry);
        } catch (JSONException error) {
            throw new IOException("Could not save download details.", error);
        }
    }

    void applyLibrary(CinemaConnection pc, String library, String previousAddress, List<LibraryVideo> videos) {
        if (entries.isEmpty()) return;
        SharedPreferences.Editor edits = history.edit();
        boolean updated = false;
        for (LibraryVideo video : videos) {
            Source source = Source.from(video);
            Entry entry = find(pc, source, library);
            boolean migrate = entry == null && !library.isEmpty();
            if (migrate) {
                Entry legacy = entries.get(key(pc.address(), source));
                if (legacy == null && !previousAddress.isEmpty()) legacy = entries.get(key(previousAddress, source));
                if (legacy == null || !legacy.libraryId().isEmpty()) continue;
                entry = legacy;
            }
            if (entry == null) continue;
            Entry updatedEntry = entry.withVideoMetadata(pc, library, video);
            if (!updatedEntry.equals(entry)) {
                try {
                    saveEntry(updatedEntry);
                    entry = updatedEntry;
                    updated = true;
                } catch (IOException error) { if (migrate) continue; }
            }
            if (library.isEmpty()) continue;
            if (migrate) importLegacy(entry, video);
            DeviceSync.Checkpoint local = localCheckpoint(entry);
            DeviceSync.Checkpoint pending = sync.unsynced(library, video.id());
            if (pending != null && pending.playedAt() > video.updatedAtMs() ||
                    local != null && local.playedAt() > video.updatedAtMs() ||
                    video.updatedAtMs() == Long.MIN_VALUE && history.contains(entry.key())) continue;
            long progress = video.isCompleted() ? -1 : video.resumePositionMs();
            if (savedProgress(entry) != progress) {
                edits.putLong(entry.key(), progress);
                updated = true;
            }
        }
        edits.apply();
        if (updated) changed();
    }

    private void importLegacy(Entry entry, LibraryVideo video) {
        DeviceSync.Checkpoint local = localCheckpoint(entry);
        if (local != null) {
            sync.queue(entry.libraryId(), entry.videoId(), local);
            return;
        }
        if (!history.contains(entry.key()) || legacyHistoryModified <= video.updatedAtMs()) return;
        long position = savedProgress(entry);
        File file = videoFile(entry);
        if (!file.isFile()) return;
        CinemaConnection.REQUESTS.submit(() -> {
            long duration = video.durationMs();
            if (duration <= 0) {
                MediaMetadataRetriever reader = new MediaMetadataRetriever();
                try {
                    reader.setDataSource(file.getAbsolutePath());
                    duration = Long.parseLong(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
                } catch (RuntimeException unavailable) { return; }
                finally {
                    try { reader.release(); } catch (IOException ignored) { }
                }
            }
            if (duration > 0 && position <= duration) {
                sync.queue(entry.libraryId(), entry.videoId(),
                        new DeviceSync.Checkpoint(position < 0 ? duration : position, duration, position < 0, legacyHistoryModified));
            }
        });
    }

    void progress(Transfer transfer, int percent) {
        if (transfers.get(transfer.entry.key()) != transfer || transfer.percent == percent) return;
        transfer.percent = percent;
        changed();
    }

    void finish(Transfer transfer, File partial, String error) {
        Entry entry = transfer.entry;
        boolean current = transfers.get(entry.key()) == transfer;
        if (current && error == null && (partial == null || !partial.renameTo(videoFile(entry)))) {
            error = "Could not save the video. Check the available space on your phone.";
        }
        if (partial != null && partial.exists()) partial.delete();
        if (!current) return;
        transfers.remove(entry.key());
        if (error != null) errors.put(entry.key(), error);
        changed();
    }

    boolean remove(Entry entry) {
        File file = videoFile(entry);
        if (file.exists() && !file.delete()) return false;
        if (!metadata.edit().remove(entry.key()).commit()) return false;
        Transfer transfer = transfers.remove(entry.key());
        if (transfer != null) transfer.cancelled = true;
        entries.remove(entry.key());
        errors.remove(entry.key());
        history.edit().remove(entry.key()).apply();
        checkpoints.edit().remove(entry.key()).apply();
        changed();
        return true;
    }

    long savedProgress(Entry entry) {
        return history.getLong(entry.key(), entry.initialProgress());
    }

    void saveProgress(Entry entry, long position, long duration, boolean completed) {
        long progress = completed ? -1 : position >= Math.min(duration * 0.05, 30_000) && position < duration ? position : 0;
        if (progress != savedProgress(entry)) history.edit().putLong(entry.key(), progress).apply();
        var checkpoint = new DeviceSync.Checkpoint(position, duration, completed, System.currentTimeMillis());
        try { checkpoints.edit().putString(entry.key(), checkpoint.encode()).apply(); }
        catch (JSONException ignored) { }
        Entry source = entries.getOrDefault(entry.key(), entry);
        sync.queue(source.libraryId(), source.videoId(), checkpoint);
    }

    private DeviceSync.Checkpoint localCheckpoint(Entry entry) {
        try { return DeviceSync.Checkpoint.decode(checkpoints.getString(entry.key(), "")); }
        catch (JSONException invalid) { return null; }
    }
}
