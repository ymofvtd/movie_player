package local.mycinema.android;

import static local.mycinema.android.CinemaUi.*;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONException;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.util.VLCVideoLayout;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Future;

import local.mycinema.android.OfflineDownloads.Entry;
import local.mycinema.android.OfflineDownloads.Source;
import local.mycinema.android.OfflineDownloads.State;

public final class PlayerActivity extends Activity {
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int SEEK_STEPS = 10_000;
    private record Episode(Source source, String downloadKey) {
        String caption() {
            if (source.episode() <= 0) return source.title();
            String number = source.season() == 0 ? String.format(Locale.ROOT, "Special %02d", source.episode())
                    : String.format(Locale.ROOT, "S%02d E%02d", source.season(), source.episode());
            return number + " · " + source.title();
        }
    }
    private record ProfileCatalog(CinemaConnection pc, List<LibraryVideo> videos, boolean progressSync) { }
    private record EpisodeRow(String heading, Episode episode) { }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private LibVLC engine;
    private MediaPlayer player;
    private AudioManager audio;
    private AudioFocusRequest focusRequest;
    private boolean hasFocus;
    private Uri videoUri;
    private boolean offline;
    private CinemaConnection connection;
    private List<Episode> episodes = Collections.emptyList();
    private int episodeIndex = -1;
    private LibraryVideo.Group show;
    private OfflineDownloads downloads;
    private ProfileCatalog downloadedCatalog;
    private Future<?> catalogRequest;
    private boolean catalogLoading;
    private CinemaConnection attemptedCatalog;
    private AlertDialog profile;
    private EpisodeAdapter episodeAdapter;
    private Button downloadNext;
    private LinearLayout nextDownloadRow;
    private TextView nextDownloadTitle;
    private TextView profileNotice;
    private final Runnable downloadsChanged = this::downloadsChanged;
    private String downloadKey;
    private DeviceSync devices;
    private String library = "";
    private long videoId;
    private String offeredEpoch;
    private final Runnable deviceChanged = this::deviceChanged;
    private PlaybackHistory history;
    private long resumeAt;
    private long knownDuration;
    private long lastCheckpointAt;
    private boolean active;
    private boolean preparing;
    private boolean waitingToPlay;
    private boolean ended;
    private boolean failed;
    private boolean dragging;
    private boolean playRequested;
    private boolean firstResume = true;
    private boolean locked;
    private VLCVideoLayout videoLayout;
    private LinearLayout header;
    private LinearLayout controls;
    private TextView message;
    private TextView heading;
    private TextView elapsed;
    private TextView total;
    private SeekBar seek;
    private Button playPause;
    private Button backTen;
    private Button aheadTen;
    private Button showButton;
    private Button nextEpisode;
    private Button unlock;
    private OnBackInvokedCallback lockedBack;
    private final Runnable hideUnlock = () -> unlock.setVisibility(View.GONE);
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            updateTimeline();
            ui.postDelayed(this, 350);
        }
    };

    static Intent intent(Context context, CinemaConnection connection, LibraryVideo video, List<LibraryVideo> showEpisodes,
                         boolean progressSync, String library) {
        Intent intent = new Intent(context, PlayerActivity.class)
                .putExtra("address", connection.address()).putExtra("code", connection.code())
                .putExtra("id", video.id()).putExtra("title", video.title()).putExtra("progressSync", progressSync)
                .putExtra("library", library);
        if (video.show() != null) {
            ArrayList<Bundle> items = new ArrayList<>(showEpisodes.size());
            for (LibraryVideo item : showEpisodes) {
                Bundle episode = new Bundle();
                episode.putLong("id", item.id());
                episode.putString("title", item.title());
                episode.putString("details", item.details());
                episode.putLong("progress", item.isCompleted() ? -1 : item.resumePositionMs());
                episode.putInt("season", item.season());
                episode.putInt("number", item.episode());
                items.add(episode);
            }
            intent.putExtra("show", video.show().title()).putExtra("showId", video.show().id())
                    .putParcelableArrayListExtra("episodes", items);
        }
        return intent;
    }

    static Intent downloadIntent(Context context, Entry download, CinemaConnection pc) {
        Intent intent = new Intent(context, PlayerActivity.class).putExtra("download", download.key());
        if (pc != null) intent.putExtra("address", pc.address()).putExtra("code", pc.code());
        return intent;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        devices = DeviceSync.get(this);
        downloads = OfflineDownloads.get(this);
        String address = getIntent().getStringExtra("address");
        if (address != null) connection = CinemaConnection.fromInput(address, getIntent().getStringExtra("code"));
        String key = state == null ? getIntent().getStringExtra("download") : state.getString("download");
        String title;
        offline = key != null;
        if (offline) {
            Entry entry = readyDownload(key);
            if (entry == null) {
                finish();
                return;
            }
            title = entry.title();
            openDownload(entry);
            refreshOfflineEpisodes();
        } else {
            library = getIntent().getStringExtra("library");
            if (library == null) library = "";
            long id = state == null ? getIntent().getLongExtra("id", 0) : state.getLong("id");
            title = loadStreamingEpisodes(id);
            openStream(id, title);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        showPlayer(title);
        audio = getSystemService(AudioManager.class);
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(change -> {
                    if (change < 0) pausePlayback();
                }, ui).build();
        if (state != null) {
            setRequestedOrientation(state.getInt("orientation", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE));
            if (state.getBoolean("locked")) setLocked(true);
        }
    }

    @SuppressWarnings("deprecation")
    private String loadStreamingEpisodes(long id) {
        String title = getIntent().getStringExtra("show");
        if (title != null) show = new LibraryVideo.Group(getIntent().getLongExtra("showId", 0), title);
        ArrayList<Bundle> items = getIntent().getParcelableArrayListExtra("episodes");
        if (items != null) {
            List<Episode> list = new ArrayList<>(items.size());
            for (Bundle item : items) {
                long episodeId = item.getLong("id");
                if (id == episodeId) episodeIndex = list.size();
                Source source = new Source(episodeId, item.getString("title"), item.getString("details", ""), item.getLong("progress"),
                        show, item.getInt("season"), item.getInt("number"));
                list.add(new Episode(source, null));
            }
            episodes = list;
        }
        return episodeIndex < 0 ? getIntent().getStringExtra("title") : episodes.get(episodeIndex).source().title();
    }

    private void refreshOfflineEpisodes() {
        Entry selected = downloads.find(downloadKey);
        if (selected == null || selected.show() == null) return;
        show = selected.show();
        List<Episode> items = new ArrayList<>();
        episodeIndex = -1;
        for (Entry item : downloads.episodes(selected)) {
            if (downloadKey.equals(item.key())) episodeIndex = items.size();
            items.add(new Episode(item.source(), item.key()));
        }
        episodes = items;
    }

    private void openStream(long id, String title) {
        videoId = id;
        videoUri = Uri.parse(connection.videoUrl(id));
        history = new PlaybackHistory(this, connection, id, title, getIntent().getBooleanExtra("progressSync", false), library);
    }

    private Entry readyDownload(String key) {
        Entry entry = downloads.find(key);
        return entry != null && downloads.state(entry) == State.READY ? entry : null;
    }

    private void openDownload(Entry entry) {
        downloadKey = entry.key();
        library = entry.libraryId();
        videoId = entry.videoId();
        videoUri = Uri.fromFile(downloads.videoFile(entry));
        history = new PlaybackHistory(this, downloads, entry);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putLong("id", videoId);
        state.putString("download", downloadKey);
        state.putInt("orientation", getRequestedOrientation());
        state.putBoolean("locked", locked);
    }

    private void showPlayer(String title) {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        videoLayout = new VLCVideoLayout(this);
        root.addView(videoLayout, new FrameLayout.LayoutParams(MATCH, MATCH));
        View touch = new View(this);
        touch.setContentDescription("Show or hide playback controls");
        touch.setOnClickListener(view -> {
            if (locked) revealUnlock();
            else showControls(controls.getVisibility() != View.VISIBLE);
        });
        root.addView(touch, new FrameLayout.LayoutParams(MATCH, MATCH));

        header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[] {0xe8000000, 0x00000000}));
        Button back = button(this, "‹", false);
        back.setTextSize(26);
        back.setContentDescription("Back to library");
        back.setOnClickListener(view -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        heading = text(this, title, 20, TEXT, true);
        heading.setMaxLines(2);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(0, WRAP, 1);
        headingParams.setMarginStart(dp(12));
        header.addView(heading, headingParams);
        showButton = headerAction("Show", "Open show profile", this::openShowProfile);
        headerAction("Lock", "Lock playback controls", () -> setLocked(true));
        root.addView(header, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP));

        message = text(this, "Opening video…", 16, TEXT, true);
        message.setGravity(Gravity.CENTER);
        message.setPadding(dp(16), dp(12), dp(16), dp(12));
        message.setBackground(shape(this, 0xe81f2920, 12));
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        FrameLayout.LayoutParams messageParams = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER);
        messageParams.setMargins(dp(24), 0, dp(24), 0);
        root.addView(message, messageParams);

        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[] {0x00000000, 0xf2000000}));
        seek = new SeekBar(this);
        seek.setMax(SEEK_STEPS);
        seek.setEnabled(false);
        seek.setContentDescription("Playback position");
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (!fromUser || player == null) return;
                long target = player.getLength() * value / SEEK_STEPS;
                elapsed.setText(formatTime(target));
                if (!dragging) seekTo(target);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                if (player != null) seekTo(player.getLength() * bar.getProgress() / SEEK_STEPS);
                dragging = false;
            }
        });
        controls.addView(seek, new LinearLayout.LayoutParams(MATCH, dp(40)));
        LinearLayout times = new LinearLayout(this);
        elapsed = text(this, "0:00", 13, TEXT, false);
        total = text(this, "0:00", 13, TEXT, false);
        times.addView(elapsed, new LinearLayout.LayoutParams(0, WRAP, 1));
        times.addView(total);
        controls.addView(times, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout transport = new LinearLayout(this);
        transport.setGravity(Gravity.CENTER_VERTICAL);
        backTen = smallControl(transport, "−10", "Back 10 seconds", () -> skip(-10_000));
        playPause = smallControl(transport, "Pause", "Pause", this::togglePlayback);
        aheadTen = smallControl(transport, "+10", "Forward 10 seconds", () -> skip(10_000));
        nextEpisode = smallControl(transport, "Next", "Next episode", () -> switchEpisode(nextEpisodeIndex(episodes, episodeIndex)));
        nextEpisode.setTextColor(ACCENT);
        smallControl(transport, "Tracks", "Audio and subtitles", this::chooseTrackType);
        smallControl(transport, "⤢", "Rotate player", this::rotate);
        LinearLayout.LayoutParams transportParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        transportParams.topMargin = dp(10);
        controls.addView(transport, transportParams);
        root.addView(controls, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM));

        unlock = button(this, "Unlock", true);
        unlock.setContentDescription("Unlock playback controls");
        unlock.setOnClickListener(view -> setLocked(false));
        unlock.setVisibility(View.GONE);
        FrameLayout.LayoutParams unlockParams = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.END);
        root.addView(unlock, unlockParams);
        updateEpisodeControls();

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int left = insets.getSystemWindowInsetLeft();
            int right = insets.getSystemWindowInsetRight();
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets edges = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = edges.left;
                right = edges.right;
                top = edges.top;
                bottom = edges.bottom;
            }
            header.setPadding(dp(16) + left, dp(6) + top, dp(16) + right, dp(22));
            controls.setPadding(dp(14) + left, dp(14), dp(14) + right, dp(8) + bottom);
            unlockParams.topMargin = dp(8) + top;
            unlockParams.setMarginEnd(dp(16) + right);
            unlock.setLayoutParams(unlockParams);
            return insets;
        });
        setContentView(root);
        root.requestApplyInsets();
    }

    private Button headerAction(String label, String description, Runnable action) {
        Button button = button(this, label, false);
        button.setTextSize(13);
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setContentDescription(description);
        button.setOnClickListener(view -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, dp(48));
        params.setMarginStart(dp(6));
        header.addView(button, params);
        return button;
    }

    private Button smallControl(LinearLayout parent, String label, String description, Runnable action) {
        Button button = button(this, label, false);
        button.setTextSize(13);
        button.setPadding(dp(2), 0, dp(2), 0);
        button.setContentDescription(description);
        button.setOnClickListener(view -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, WRAP, 1);
        if (parent.getChildCount() > 0) params.setMarginStart(dp(5));
        parent.addView(button, params);
        return button;
    }

    private void prepareVideo() {
        setPreparing(true);
        message.setText("Loading saved progress…");
        message.setVisibility(View.VISIBLE);
        setPlayLabel("Play");
        takePlayback(() -> history.load(position -> {
            if (isFinishing() || isDestroyed()) return;
            setPreparing(false);
            resumeAt = position;
            waitingToPlay = true;
            if (active) startVideo();
        }, () -> {
            if (isFinishing() || isDestroyed()) return;
            setPreparing(false);
            failed = true;
            message.setText("Could not load saved progress. Check that MyCinema is streaming, then tap Retry.");
            setPlayLabel("Retry");
            devices.release(library);
        }));
    }

    private void startVideo() {
        waitingToPlay = false;
        ended = false;
        failed = false;
        knownDuration = 0;
        message.setText("Opening video…");
        message.setVisibility(View.VISIBLE);
        try {
            DeviceSync.Peer current = devices.peer();
            if (!offline && current != null && current.libraryId().equals(library))
                videoUri = Uri.parse(current.pc().videoUrl(videoId));
            if (engine == null) engine = new LibVLC(this, new ArrayList<>(Arrays.asList(
                    "--network-caching=1000", "--sub-language=eng,none", "--quiet")));
            if (player == null) {
                player = new MediaPlayer(engine);
                player.attachViews(videoLayout, null, true, false);
                player.setEventListener(this::onPlayerEvent);
            }
            Media media = new Media(engine, videoUri);
            try { player.setMedia(media); } finally { media.release(); }
            playWithFocus();
        } catch (RuntimeException | LinkageError error) {
            playbackError();
        }
    }

    private void onPlayerEvent(MediaPlayer.Event event) {
        switch (event.type) {
            case MediaPlayer.Event.Playing:
                if (!playRequested) { player.pause(); return; }
                lastCheckpointAt = SystemClock.elapsedRealtime();
                message.setVisibility(View.GONE);
                setPlayLabel("Pause");
                break;
            case MediaPlayer.Event.Paused:
                setPlayLabel("Play");
                break;
            case MediaPlayer.Event.EndReached:
                ended = true;
                playRequested = false;
                releaseAudioFocus();
                long duration = Math.max(knownDuration, player.getLength());
                if (duration > 0) history.save(duration, duration, true);
                devices.release(library);
                setPlayLabel("Replay");
                showControls(true);
                break;
            case MediaPlayer.Event.EncounteredError:
                playbackError();
                break;
        }
    }

    private void playbackError() {
        failed = true;
        playRequested = false;
        if (player != null && player.isPlaying()) player.pause();
        releaseAudioFocus();
        devices.release(library);
        message.setText(offline ? "Could not play the downloaded video. Try downloading it again."
                : "Could not play this video. Check that MyCinema is streaming and the file is available on your PC.");
        message.setVisibility(View.VISIBLE);
        setPlayLabel("Retry");
        showControls(true);
    }

    private void togglePlayback() {
        if (preparing) return;
        if (waitingToPlay) {
            startVideo();
        } else if (ended || failed || player == null) {
            prepareVideo();
        } else if (playRequested) {
            pausePlayback();
        } else {
            continuePlayback();
        }
    }

    private void continuePlayback() {
        setPreparing(true);
        takePlayback(() -> history.checkForNewProgress(position -> {
            if (isFinishing() || isDestroyed()) return;
            setPreparing(false);
            if (position >= 0) seekTo(position);
            if (active) playWithFocus();
        }, () -> {
            if (isFinishing() || isDestroyed()) return;
            setPreparing(false);
            message.setText("Could not check progress on your PC. Tap Play to try again.");
            message.setVisibility(View.VISIBLE);
            devices.release(library);
        }));
    }

    private void takePlayback(Runnable taken) {
        if (library.isEmpty()) { taken.run(); return; }
        devices.acquire(library, false, acquired -> {
            if (isFinishing() || isDestroyed() || !active) {
                if (acquired) devices.release(library);
                if (!isDestroyed()) setPreparing(false);
                return;
            }
            if (!acquired && (!offline || devices.isOtherPlaying())) {
                setPreparing(false);
                message.setText(devices.isOtherPlaying() ? "Playing on one of your devices" : "Waiting for your PC. Tap Play to retry.");
                message.setVisibility(View.VISIBLE);
                setPlayLabel("Play");
                return;
            }
            taken.run();
        });
    }

    private void deviceChanged() {
        DeviceSync.Peer peer = devices.peer();
        if (profile != null && offline && downloadedCatalog == null) loadDownloadedShow();
        if (peer == null || peer.event() == null || !peer.libraryId().equals(library)) {
            offeredEpoch = null;
            return;
        }
        if (!playRequested) {
            if (message.getText().toString().equals("Playing on one of your devices") && !devices.isOtherPlaying())
                message.setVisibility(View.GONE);
            return;
        }
        if (devices.isOtherPlaying()) {
            pausePlayback();
            message.setText("Playing on one of your devices");
            message.setVisibility(View.VISIBLE);
        } else if (peer.event().owner() == null && !peer.event().epoch().equals(offeredEpoch)) {
            offeredEpoch = peer.event().epoch();
            devices.acquire(library, true, acquired -> { if (acquired && !playRequested) devices.release(library); });
        }
    }

    private void playWithFocus() {
        if (!hasFocus) hasFocus = audio.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (!hasFocus) {
            devices.release(library);
            message.setText("Audio is in use. Tap Play to try again.");
            message.setVisibility(View.VISIBLE);
            setPlayLabel("Play");
            return;
        }
        playRequested = true;
        setPlayLabel("Pause");
        player.play();
    }

    private void pausePlayback() {
        if (!playRequested) return;
        playRequested = false;
        saveProgress();
        if (player != null) player.pause();
        devices.release(library);
        releaseAudioFocus();
        setPlayLabel("Play");
        showControls(true);
    }

    private void releaseAudioFocus() {
        if (!hasFocus) return;
        hasFocus = false;
        audio.abandonAudioFocusRequest(focusRequest);
    }

    private void setPlayLabel(String label) {
        playPause.setText(label);
        playPause.setContentDescription(label);
    }

    private void updateTimeline() {
        if (player == null || dragging) return;
        long duration = player.getLength();
        if (duration > 0) knownDuration = duration;
        long position = Math.max(0, player.getTime());
        boolean seekable = !failed && !ended && duration > 0 && player.isSeekable();
        if (seekable && resumeAt > 0) {
            if (resumeAt < duration - 3000) seekTo(resumeAt);
            resumeAt = 0;
        } else if (playRequested && position > 0 && SystemClock.elapsedRealtime() - lastCheckpointAt >= 10_000) {
            saveProgress();
            lastCheckpointAt = SystemClock.elapsedRealtime();
        }
        seek.setEnabled(seekable);
        backTen.setEnabled(seekable);
        aheadTen.setEnabled(seekable);
        if (ended && duration > 0) position = duration;
        seek.setProgress(duration > 0 ? (int) Math.min(SEEK_STEPS, position * SEEK_STEPS / duration) : 0);
        updateTimeText(elapsed, position);
        updateTimeText(total, duration);
    }

    private void updateTimeText(TextView view, long time) {
        String formatted = formatTime(time);
        if (!TextUtils.equals(view.getText(), formatted)) view.setText(formatted);
    }

    private void skip(long delta) {
        if (player != null) seekTo(player.getTime() + delta);
    }

    private void seekTo(long time) {
        if (player == null || !player.isSeekable()) return;
        player.setTime(Math.max(0, Math.min(time, player.getLength())), false);
    }

    private void setPreparing(boolean value) {
        preparing = value;
        playPause.setEnabled(!value);
        updateEpisodeControls();
    }

    private void updateEpisodeControls() {
        boolean inShow = show != null;
        boolean hasNext = nextEpisodeIndex(episodes, episodeIndex) >= 0;
        showButton.setVisibility(inShow ? View.VISIBLE : View.GONE);
        showButton.setEnabled(!preparing);
        nextEpisode.setVisibility(hasNext ? View.VISIBLE : View.GONE);
        nextEpisode.setEnabled(!preparing);
    }

    private static int nextEpisodeIndex(List<Episode> items, int current) {
        if (current < 0 || current + 1 >= items.size()) return -1;
        int next = current + 1;
        if (items.get(current).source().season() != 0 && items.get(next).source().season() == 0) return -1;
        return next;
    }

    private void openShowProfile() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), 0, dp(16), 0);

        nextDownloadRow = new LinearLayout(this);
        nextDownloadRow.setGravity(Gravity.CENTER_VERTICAL);
        nextDownloadRow.setPadding(dp(10), dp(3), dp(6), dp(3));
        nextDownloadRow.setBackground(shape(this, BACKGROUND, 10));
        nextDownloadTitle = text(this, "", 13, TEXT, true);
        nextDownloadTitle.setMaxLines(2);
        nextDownloadTitle.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, WRAP, 1);
        titleParams.setMarginEnd(dp(8));
        nextDownloadRow.addView(nextDownloadTitle, titleParams);
        downloadNext = button(this, "Download next episode", true);
        downloadNext.setTextSize(12);
        downloadNext.setPadding(dp(9), 0, dp(9), 0);
        nextDownloadRow.addView(downloadNext);
        content.addView(nextDownloadRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        profileNotice = text(this, "", 13, MUTED, false);
        profileNotice.setPadding(0, dp(5), 0, dp(4));
        profileNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(profileNotice, new LinearLayout.LayoutParams(MATCH, WRAP));

        ListView list = new ListView(this);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        episodeAdapter = new EpisodeAdapter();
        list.setAdapter(episodeAdapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            Episode selected = episodeAdapter.getItem(position).episode();
            if (selected == null || preparing) return;
            profile.dismiss();
            playProfileEpisode(selected);
        });
        int windowHeight = getWindow().getDecorView().getHeight();
        int listHeight = Math.max(dp(104), Math.min(dp(520), windowHeight - dp(202)));
        content.addView(list, new LinearLayout.LayoutParams(MATCH, listHeight));
        profile = new AlertDialog.Builder(this).setTitle(show.title()).setView(content).setNegativeButton("Close", null).create();
        profile.setOnDismissListener(dialog -> profile = null);
        if (!catalogLoading) attemptedCatalog = null;
        if (offline && downloadedCatalog == null) loadDownloadedShow();
        refreshProfile();
        profile.show();
    }

    private void loadDownloadedShow() {
        DeviceSync.Peer peer = devices.peer();
        CinemaConnection pc = peer != null && peer.libraryId().equals(library) ? peer.pc() : connection;
        if (pc == null || catalogLoading || pc.equals(attemptedCatalog)) return;
        attemptedCatalog = pc;
        catalogLoading = true;
        LibraryVideo.Group requestedShow = show;
        catalogRequest = CinemaConnection.REQUESTS.submit(() -> {
            ProfileCatalog result = null;
            try {
                CinemaConnection.LibraryResponse response = pc.loadLibrary();
                if (library.equals(response.deviceSync() ? response.libraryId() : "")) {
                    List<LibraryVideo> items = LibraryBrowser.episodes(response.videos(), requestedShow);
                    if (!items.isEmpty()) result = new ProfileCatalog(pc, items, response.progressSync());
                }
            } catch (IOException | JSONException ignored) { }
            ProfileCatalog loaded = result;
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                catalogLoading = false;
                downloadedCatalog = loaded;
                refreshProfile();
            });
        });
        refreshProfile();
    }

    private boolean isCurrent(Episode episode) {
        return episode.downloadKey() == null ? episode.source().id() == videoId : episode.downloadKey().equals(downloadKey);
    }

    private CinemaConnection profileConnection() {
        DeviceSync.Peer peer = devices.peer();
        if (peer != null && peer.libraryId().equals(library)) return peer.pc();
        if (!offline) return connection;
        return downloadedCatalog == null ? null : downloadedCatalog.pc();
    }

    private void refreshProfile() {
        if (profile == null) return;
        List<Episode> items = episodes;
        if (offline && downloadedCatalog != null) {
            items = new ArrayList<>(downloadedCatalog.videos().size());
            for (LibraryVideo item : downloadedCatalog.videos()) items.add(new Episode(Source.from(item), null));
        }
        int current = -1;
        for (int i = 0; i < items.size(); i++) {
            if (isCurrent(items.get(i))) { current = i; break; }
        }
        int next = nextEpisodeIndex(items, current);
        boolean canDownload = !offline || downloadedCatalog != null;
        nextDownloadRow.setVisibility(canDownload && next >= 0 ? View.VISIBLE : View.GONE);
        if (canDownload && next >= 0) {
            Episode upcoming = items.get(next);
            nextDownloadTitle.setText(upcoming.caption());
            bindDownloadButton(downloadNext, upcoming, true);
        }
        profileNotice.setVisibility(canDownload ? View.GONE : View.VISIBLE);
        profileNotice.setText(catalogLoading ? "Loading the full show from your PC…"
                : "Downloaded episodes. Connect to your PC to download more.");
        episodeAdapter.setEpisodes(items);
    }

    private void bindDownloadButton(Button button, Episode episode, boolean next) {
        Source source = episode.source();
        CinemaConnection pc = profileConnection();
        Entry entry = pc == null ? null : downloads.find(pc, source, library);
        State state = entry == null ? null : downloads.state(entry);
        boolean ready = state == State.READY;
        String label = next ? "Download next episode" : "Download";
        if (state == State.FAILED) label = next ? "Retry next download" : "Retry";
        else if (ready) label = next ? "Next episode downloaded" : "Downloaded";
        else if (state != null) label = downloads.status(entry);
        button.setText(label);
        button.setContentDescription(label + " · " + episode.caption());
        boolean enabled = pc != null && (state == null || state == State.FAILED);
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : 0.68f);
        button.setOnClickListener(view -> {
            CinemaConnection target = profileConnection();
            if (target == null) return;
            try {
                downloads.enqueue(this, target, source, library);
            } catch (IOException error) {
                Toast.makeText(this, error.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    private void playProfileEpisode(Episode selected) {
        if (isCurrent(selected)) return;
        for (int i = 0; i < episodes.size(); i++) {
            Episode item = episodes.get(i);
            if (selected.equals(item) || selected.downloadKey() == null && selected.source().id() == item.source().id()) {
                switchEpisode(i);
                return;
            }
        }
        ProfileCatalog catalog = downloadedCatalog;
        if (catalog == null) return;
        for (LibraryVideo video : catalog.videos()) {
            if (video.id() != selected.source().id()) continue;
            startActivity(intent(this, profileConnection(), video, catalog.videos(), catalog.progressSync(), library));
            finish();
            return;
        }
    }

    private void downloadsChanged() {
        if (offline) {
            refreshOfflineEpisodes();
            updateEpisodeControls();
        }
        refreshProfile();
    }

    private final class EpisodeAdapter extends BaseAdapter {
        private List<Episode> items = Collections.emptyList();
        private final List<EpisodeRow> rows = new ArrayList<>();

        void setEpisodes(List<Episode> episodes) {
            if (!items.equals(episodes)) {
                items = episodes;
                rows.clear();
                int season = -1;
                for (Episode episode : episodes) {
                    if (episode.source().season() != season) {
                        season = episode.source().season();
                        rows.add(new EpisodeRow(LibraryBrowser.seasonTitle(season), null));
                    }
                    rows.add(new EpisodeRow(null, episode));
                }
            }
            notifyDataSetChanged();
        }

        @Override public int getCount() { return rows.size(); }
        @Override public EpisodeRow getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return rows.get(position).episode() != null; }
        @Override public int getItemViewType(int position) { return isEnabled(position) ? 1 : 0; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            EpisodeRow row = getItem(position);
            if (row.episode() == null) {
                TextView title = recycled instanceof TextView view ? view : text(PlayerActivity.this, "", 14, ACCENT, true);
                title.setPadding(dp(3), dp(9), 0, dp(4));
                if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
                title.setText(row.heading());
                return title;
            }
            ProfileEpisodeView view = recycled instanceof ProfileEpisodeView item ? item : new ProfileEpisodeView();
            view.bind(row.episode());
            return view;
        }
    }

    private final class ProfileEpisodeView extends LinearLayout {
        private final TextView title;
        private final Button download;

        ProfileEpisodeView() {
            super(PlayerActivity.this);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(dp(48));
            setPadding(dp(7), dp(2), dp(4), dp(2));
            title = text(PlayerActivity.this, "", 14, TEXT, true);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            LayoutParams titleParams = new LayoutParams(0, WRAP, 1);
            titleParams.setMarginEnd(dp(8));
            addView(title, titleParams);
            download = button(PlayerActivity.this, "Download", false);
            download.setFocusable(false);
            download.setTextSize(12);
            download.setPadding(dp(8), 0, dp(8), 0);
            download.setMaxWidth(dp(110));
            addView(download, new LayoutParams(WRAP, WRAP));
        }

        void bind(Episode episode) {
            boolean playing = isCurrent(episode);
            title.setText(episode.caption() + (playing ? " · Current episode" : ""));
            title.setTextColor(playing ? ACCENT : TEXT);
            actionBackground(this, playing ? SURFACE : Color.TRANSPARENT, 8);
            boolean canDownload = !offline || downloadedCatalog != null;
            download.setVisibility(canDownload ? View.VISIBLE : View.GONE);
            if (canDownload) bindDownloadButton(download, episode, false);
        }
    }

    private void switchEpisode(int index) {
        if (locked || preparing || index == episodeIndex || index < 0 || index >= episodes.size()) return;
        Episode episode = episodes.get(index);
        Entry download = offline ? readyDownload(episode.downloadKey()) : null;
        if (offline && download == null) {
            Toast.makeText(this, "This episode is no longer downloaded.", Toast.LENGTH_SHORT).show();
            return;
        }

        saveProgress();
        playRequested = false;
        waitingToPlay = false;
        ended = false;
        failed = false;
        resumeAt = 0;
        knownDuration = 0;
        dragging = false;
        releasePlayer();
        releaseAudioFocus();
        if (offline) openDownload(download);
        else openStream(episode.source().id(), episode.source().title());
        episodeIndex = index;
        heading.setText(episode.source().title());
        seek.setEnabled(false);
        backTen.setEnabled(false);
        aheadTen.setEnabled(false);
        seek.setProgress(0);
        elapsed.setText("0:00");
        total.setText("0:00");
        prepareVideo();
    }

    private void chooseTrackType() {
        if (player == null || failed || ended) return;
        new AlertDialog.Builder(this).setTitle("Tracks").setItems(new String[] {"Audio", "Subtitles"},
                (dialog, index) -> chooseTrack(index == 1)).show();
    }

    private void chooseTrack(boolean subtitles) {
        if (player == null) return;
        MediaPlayer.TrackDescription[] tracks = subtitles ? player.getSpuTracks() : player.getAudioTracks();
        int active = subtitles ? player.getSpuTrack() : player.getAudioTrack();
        List<Integer> ids = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        if (subtitles) {
            ids.add(-1);
            labels.add("Off");
        }
        if (tracks != null) {
            for (MediaPlayer.TrackDescription track : tracks) {
                if (track.id < 0) continue;
                ids.add(track.id);
                labels.add(track.name == null ? "Track " + labels.size() : track.name);
            }
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle(subtitles ? "Subtitles" : "Audio");
        if (ids.isEmpty()) dialog.setMessage("No audio tracks are available yet.").setPositiveButton("Close", null);
        else dialog.setSingleChoiceItems(labels.toArray(new String[0]), ids.indexOf(active), (choice, index) -> {
            if (subtitles) player.setSpuTrack(ids.get(index));
            else player.setAudioTrack(ids.get(index));
            choice.dismiss();
        });
        dialog.show();
    }

    private void rotate() {
        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        setRequestedOrientation(landscape ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
    }

    private void showControls(boolean show) {
        int visibility = show && !locked ? View.VISIBLE : View.GONE;
        header.setVisibility(visibility);
        controls.setVisibility(visibility);
    }

    private void setLocked(boolean value) {
        locked = value;
        showControls(!value);
        ui.removeCallbacks(hideUnlock);
        if (value) revealUnlock();
        else unlock.setVisibility(View.GONE);
        if (Build.VERSION.SDK_INT >= 33) {
            if (value && lockedBack == null) {
                lockedBack = this::revealUnlock;
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, lockedBack);
            } else if (!value && lockedBack != null) {
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(lockedBack);
                lockedBack = null;
            }
        }
    }

    private void revealUnlock() {
        unlock.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideUnlock);
        if (!getSystemService(android.view.accessibility.AccessibilityManager.class).isTouchExplorationEnabled())
            ui.postDelayed(hideUnlock, 4_000);
    }

    // Android 13 and newer use the callback registered while the controls are locked.
    @SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() {
        if (Build.VERSION.SDK_INT < 33 && locked) revealUnlock();
        else super.onBackPressed();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) return;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                controller.hide(WindowInsets.Type.systemBars());
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (isFinishing()) return;
        active = true;
        downloads.addListener(downloadsChanged);
        downloadsChanged();
        devices.observe(deviceChanged);
        if (firstResume) {
            firstResume = false;
            prepareVideo();
        } else if (waitingToPlay) {
            startVideo();
        }
        ui.post(tick);
    }

    @Override protected void onPause() {
        active = false;
        ui.removeCallbacks(tick);
        if (playRequested) pausePlayback();
        else {
            saveProgress();
            if (preparing || waitingToPlay) devices.release(library);
        }
        devices.unobserve(deviceChanged);
        downloads.removeListener(downloadsChanged);
        super.onPause();
    }

    private void saveProgress() {
        if (player == null || ended || failed || preparing || resumeAt > 0) return;
        long duration = player.getLength();
        long position = player.getTime();
        if (duration <= 0 || position <= 0) return;
        history.save(Math.min(position, duration), duration, false);
    }

    @Override protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        if (catalogRequest != null) catalogRequest.cancel(true);
        if (profile != null) profile.dismiss();
        releaseAudioFocus();
        if (Build.VERSION.SDK_INT >= 33 && lockedBack != null)
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(lockedBack);
        releasePlayer();
        if (engine != null) engine.release();
        super.onDestroy();
    }

    private void releasePlayer() {
        if (player != null) {
            player.setEventListener(null);
            player.stop();
            player.detachViews();
            player.release();
            player = null;
        }
    }

    private int dp(float value) { return CinemaUi.dp(this, value); }

    static String formatTime(long milliseconds) {
        long seconds = Math.max(0, milliseconds / 1000);
        return seconds >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
                : String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }
}
