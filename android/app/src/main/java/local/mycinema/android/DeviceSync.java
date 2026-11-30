package local.mycinema.android;

import android.content.Context;
import android.content.ComponentName;
import android.content.SharedPreferences;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

final class DeviceSync {
    private static final int PROGRESS_JOB = 4817;
    record Peer(CinemaConnection pc, String libraryId, CinemaConnection.Event event) { }
    record Checkpoint(long position, long duration, boolean completed, long playedAt) {
        String encode() throws JSONException {
            return new JSONObject().put("position", position).put("duration", duration)
                    .put("completed", completed).put("playedAt", playedAt).toString();
        }

        static Checkpoint decode(String value) throws JSONException {
            JSONObject json = new JSONObject(value);
            return new Checkpoint(json.getLong("position"), json.getLong("duration"),
                    json.getBoolean("completed"), json.getLong("playedAt"));
        }
    }

    private static DeviceSync instance;
    private final SharedPreferences connection;
    private final SharedPreferences pending;
    private final JobScheduler jobs;
    private final ComponentName jobService;
    private final List<Runnable> listeners = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService monitor = Executors.newCachedThreadPool();
    private final String device;
    private final Runnable stopWatching = this::stopWatching;
    private volatile Peer peer;
    private Future<?> watching;
    private int generation;

    static DeviceSync get(Context context) {
        if (instance == null) instance = new DeviceSync(context.getApplicationContext());
        return instance;
    }

    private DeviceSync(Context context) {
        connection = context.getSharedPreferences("connection", Context.MODE_PRIVATE);
        pending = context.getSharedPreferences("unsynced-checkpoints", Context.MODE_PRIVATE);
        jobs = context.getSystemService(JobScheduler.class);
        jobService = new ComponentName(context, ProgressSyncJob.class);
        device = connection.getString("device", UUID.randomUUID().toString());
        connection.edit().putString("device", device).apply();
    }

    Peer peer() { return peer; }
    String libraryId() { return connection.getString("library", ""); }
    boolean isPaired() { return !libraryId().isEmpty(); }
    boolean isOtherPlaying() {
        Peer current = peer;
        return current != null && current.event() != null && current.event().owner() != null
                && !device.equals(current.event().owner());
    }

    void observe(Runnable listener) {
        main.removeCallbacks(stopWatching);
        listeners.add(listener);
        startWatching();
    }

    void unobserve(Runnable listener) {
        listeners.remove(listener);
        if (listeners.isEmpty()) main.postDelayed(stopWatching, 1200);
    }

    void pair(CinemaConnection target, String libraryId) {
        if (target.address().equals(connection.getString("address", "")) &&
                target.code().equals(connection.getString("code", "")) && libraryId.equals(libraryId())) return;
        stopWatching();
        connection.edit().putString("address", target.address()).putString("code", target.code())
                .putString("library", libraryId).apply();
        if (!libraryId.isEmpty()) peer = new Peer(target, libraryId, null);
        if (hasPending(libraryId)) schedule();
        startWatching();
    }

    private void startWatching() {
        if (listeners.isEmpty() || !isPaired() || watching != null) return;
        int version = generation;
        String library = libraryId();
        String code = connection.getString("code", "");
        String address = connection.getString("address", "");
        watching = monitor.submit(() -> watch(version, library, code, address));
    }

    private void stopWatching() {
        generation++;
        if (watching != null) watching.cancel(true);
        watching = null;
        peer = null;
    }

    private void watch(int version, String library, String code, String address) {
        CinemaConnection target = CinemaConnection.fromInput(address, code);
        while (!Thread.currentThread().isInterrupted()) {
            try {
                target = findPc(target, library, code);
                CinemaConnection.Event event = null;
                while (!Thread.currentThread().isInterrupted()) {
                    event = target.readEvent(device, event);
                    Peer active = new Peer(target, library, event);
                    main.post(() -> publish(version, active));
                }
            } catch (IOException | JSONException error) {
                main.post(() -> publish(version, null));
                try { Thread.sleep(2000); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private CinemaConnection findPc(CinemaConnection remembered, String library, String code)
            throws IOException, JSONException {
        try {
            if (matches(remembered, library)) return remembered;
        } catch (IOException ignored) { }
        CinemaConnection rediscovered = CinemaConnection.discover(code);
        if (!matches(rediscovered, library)) throw new IOException("The paired PC is unavailable");
        return rediscovered;
    }

    private boolean matches(CinemaConnection target, String library) throws IOException, JSONException {
        CinemaConnection.Online info = target.online();
        return info.deviceSync() && library.equals(info.libraryId());
    }

    private void publish(int version, Peer update) {
        if (version != generation) return;
        Peer previous = peer;
        if (previous != null && previous.event() != null && update != null &&
                previous.event().epoch().equals(update.event().epoch()) &&
                previous.event().sequence() >= update.event().sequence()) return;
        if (previous == null && update == null) return;
        peer = update;
        if (update != null && (previous == null || previous.event() == null ||
                !previous.event().epoch().equals(update.event().epoch()))) {
            connection.edit().putString("address", update.pc().address()).apply();
            CinemaConnection.REQUESTS.submit(() -> {
                try { flush(update.pc(), update.libraryId()); } catch (IOException ignored) { }
            });
        }
        for (Runnable listener : new ArrayList<>(listeners)) listener.run();
    }

    void acquire(String library, boolean rejoin, Consumer<Boolean> done) {
        Peer current = peer;
        if (current == null || !current.libraryId().equals(library)) { done.accept(false); return; }
        int version = generation;
        CinemaConnection.REQUESTS.submit(() -> {
            CinemaConnection.Event reply = null;
            try {
                flush(current.pc(), library);
                reply = current.pc().changeActivity(device, rejoin ? "rejoin" : "play");
            } catch (IOException | JSONException ignored) { }
            CinemaConnection.Event result = reply;
            main.post(() -> {
                if (result != null) publish(version, new Peer(current.pc(), library, result));
                Peer latest = peer;
                done.accept(result != null && device.equals(result.owner()) && version == generation
                        && latest != null && latest.event() != null && device.equals(latest.event().owner()));
            });
        });
    }

    void release(String library) {
        Peer current = peer;
        if (current == null || !current.libraryId().equals(library)) return;
        int version = generation;
        CinemaConnection.REQUESTS.submit(() -> {
            try { flush(current.pc(), library); } catch (IOException ignored) { }
            try {
                CinemaConnection.Event result = current.pc().changeActivity(device, "stop");
                main.post(() -> publish(version, new Peer(current.pc(), library, result)));
            } catch (IOException | JSONException ignored) { }
        });
    }

    synchronized Checkpoint unsynced(String library, long id) {
        String raw = pending.getString(library + "/" + id, "");
        try { return raw.isEmpty() ? null : Checkpoint.decode(raw); }
        catch (JSONException invalid) { return null; }
    }

    synchronized void queue(String library, long id, Checkpoint checkpoint) {
        if (library.isEmpty() || id <= 0) return;
        Checkpoint previous = unsynced(library, id);
        if (previous != null && previous.playedAt() > checkpoint.playedAt()) return;
        try {
            pending.edit().putString(library + "/" + id, checkpoint.encode()).apply();
        } catch (JSONException ignored) { return; }
        schedule();
        Peer current = peer;
        if (current == null || !current.libraryId().equals(library)) return;
        CinemaConnection.REQUESTS.submit(() -> {
            try { flush(current.pc(), library); } catch (IOException ignored) { }
        });
    }

    void flush(CinemaConnection pc, String library) throws IOException {
        String prefix = library + "/";
        for (Map.Entry<String, ?> item : pending.getAll().entrySet()) {
            if (!item.getKey().startsWith(prefix) || !(item.getValue() instanceof String raw)) continue;
            try {
                var checkpoint = Checkpoint.decode(raw);
                long id = Long.parseLong(item.getKey().substring(prefix.length()));
                pc.saveCheckpoint(id, checkpoint.position(), checkpoint.duration(), checkpoint.completed(), checkpoint.playedAt());
                forget(item.getKey(), raw);
            } catch (CinemaConnection.HttpError error) {
                if (error.status == 400) forget(item.getKey(), raw);
                else if (error.status != 404) throw error;
            } catch (JSONException | NumberFormatException invalid) {
                forget(item.getKey(), raw);
            }
        }
    }

    private boolean hasPending(String library) {
        if (library.isEmpty()) return false;
        String prefix = library + "/";
        return pending.getAll().keySet().stream().anyMatch(key -> key.startsWith(prefix));
    }

    private void schedule() {
        if (jobs.getPendingJob(PROGRESS_JOB) != null) return;
        jobs.schedule(new JobInfo.Builder(PROGRESS_JOB, jobService)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setMinimumLatency(10_000)
                .setBackoffCriteria(15_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setPersisted(true).build());
    }

    boolean syncPending() {
        String library = libraryId();
        if (!hasPending(library)) return true;
        String code = connection.getString("code", "");
        try {
            CinemaConnection target = findPc(CinemaConnection.fromInput(connection.getString("address", ""), code), library, code);
            flush(target, library);
            return !hasPending(library);
        } catch (IOException | JSONException | IllegalArgumentException unavailable) {
            return false;
        }
    }

    private synchronized void forget(String key, String sent) {
        if (sent.equals(pending.getString(key, null))) pending.edit().remove(key).apply();
    }
}
