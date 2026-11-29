package local.mycinema.android;

import static local.mycinema.android.CinemaUi.*;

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
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.util.VLCVideoLayout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public final class PlayerActivity extends Activity {
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int SEEK_STEPS = 10_000;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LibVLC engine;
    private MediaPlayer player;
    private AudioManager audio;
    private AudioFocusRequest focusRequest;
    private boolean hasFocus;
    private String videoUrl;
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
    private VLCVideoLayout videoLayout;
    private LinearLayout header;
    private LinearLayout controls;
    private TextView message;
    private TextView elapsed;
    private TextView total;
    private SeekBar seek;
    private Button playPause;
    private Button backTen;
    private Button aheadTen;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            updateTimeline();
            ui.postDelayed(this, 350);
        }
    };

    static Intent intent(Context context, CinemaConnection connection, LibraryVideo video, boolean progressSync) {
        return new Intent(context, PlayerActivity.class)
                .putExtra("address", connection.address()).putExtra("code", connection.code())
                .putExtra("id", video.id()).putExtra("title", video.title()).putExtra("progressSync", progressSync);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        CinemaConnection connection = CinemaConnection.fromInput(getIntent().getStringExtra("address"),
                getIntent().getStringExtra("code"));
        long id = getIntent().getLongExtra("id", 0);
        String title = getIntent().getStringExtra("title");
        videoUrl = connection.videoUrl(id);
        history = new PlaybackHistory(this, connection, id, title, getIntent().getBooleanExtra("progressSync", false));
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
    }

    private void showPlayer(String title) {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        videoLayout = new VLCVideoLayout(this);
        root.addView(videoLayout, new FrameLayout.LayoutParams(MATCH, MATCH));
        View touch = new View(this);
        touch.setContentDescription("Show or hide playback controls");
        touch.setOnClickListener(view -> showControls(controls.getVisibility() != View.VISIBLE));
        root.addView(touch, new FrameLayout.LayoutParams(MATCH, MATCH));

        header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[] {0xe8000000, 0x00000000}));
        Button back = button(this, "‹", false);
        back.setTextSize(26);
        back.setContentDescription("Back to library");
        back.setOnClickListener(view -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView heading = text(this, title, 20, TEXT, true);
        heading.setMaxLines(2);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(0, WRAP, 1);
        headingParams.setMarginStart(dp(12));
        header.addView(heading, headingParams);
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
        smallControl(transport, "Tracks", "Audio and subtitles", this::chooseTrackType);
        smallControl(transport, "⤢", "Rotate player", this::rotate);
        LinearLayout.LayoutParams transportParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        transportParams.topMargin = dp(10);
        controls.addView(transport, transportParams);
        root.addView(controls, new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM));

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
            return insets;
        });
        setContentView(root);
        root.requestApplyInsets();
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
        preparing = true;
        message.setText("Loading saved progress…");
        message.setVisibility(View.VISIBLE);
        setPlayLabel("Play");
        playPause.setEnabled(false);
        history.load(position -> {
            if (isFinishing() || isDestroyed()) return;
            preparing = false;
            playPause.setEnabled(true);
            resumeAt = position;
            waitingToPlay = true;
            if (active) startVideo();
        }, () -> {
            if (isFinishing() || isDestroyed()) return;
            preparing = false;
            failed = true;
            playPause.setEnabled(true);
            message.setText("Could not load saved progress. Check that MyCinema is streaming, then tap Retry.");
            setPlayLabel("Retry");
        });
    }

    private void startVideo() {
        waitingToPlay = false;
        ended = false;
        failed = false;
        knownDuration = 0;
        message.setText("Opening video…");
        message.setVisibility(View.VISIBLE);
        try {
            if (engine == null) engine = new LibVLC(this, new ArrayList<>(Arrays.asList("--network-caching=1000", "--quiet")));
            if (player == null) {
                player = new MediaPlayer(engine);
                player.attachViews(videoLayout, null, true, false);
                player.setEventListener(this::onPlayerEvent);
            }
            Media media = new Media(engine, Uri.parse(videoUrl));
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
        message.setText("Could not play this video. Check that MyCinema is streaming and the file is available on your PC.");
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
        preparing = true;
        playPause.setEnabled(false);
        history.checkForNewProgress(position -> {
            if (isFinishing() || isDestroyed()) return;
            preparing = false;
            playPause.setEnabled(true);
            if (position >= 0) seekTo(position);
            if (active) playWithFocus();
        }, () -> {
            if (isFinishing() || isDestroyed()) return;
            preparing = false;
            playPause.setEnabled(true);
            message.setText("Could not check progress on your PC. Tap Play to try again.");
            message.setVisibility(View.VISIBLE);
        });
    }

    private void playWithFocus() {
        if (!hasFocus) hasFocus = audio.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (!hasFocus) {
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
        elapsed.setText(formatTime(position));
        total.setText(formatTime(duration));
    }

    private void skip(long delta) {
        if (player != null) seekTo(player.getTime() + delta);
    }

    private void seekTo(long time) {
        if (player == null || !player.isSeekable()) return;
        player.setTime(Math.max(0, Math.min(time, player.getLength())), false);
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
        setRequestedOrientation(landscape ? ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        if (!landscape) showControls(false);
    }

    private void showControls(boolean show) {
        header.setVisibility(show ? View.VISIBLE : View.GONE);
        controls.setVisibility(show ? View.VISIBLE : View.GONE);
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
        active = true;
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
        else saveProgress();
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
        releaseAudioFocus();
        if (player != null) {
            player.setEventListener(null);
            player.stop();
            player.detachViews();
            player.release();
        }
        if (engine != null) engine.release();
        super.onDestroy();
    }

    private int dp(float value) { return CinemaUi.dp(this, value); }

    static String formatTime(long milliseconds) {
        long seconds = Math.max(0, milliseconds / 1000);
        return seconds >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
                : String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }
}
