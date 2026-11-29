package local.mycinema.android;

import static local.mycinema.android.CinemaUi.*;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class MainActivity extends Activity {
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private final ExecutorService posterWorkers = Executors.newFixedThreadPool(3);
    private final LruCache<Long, Bitmap> posters = new LruCache<>(8 * 1024 * 1024) {
        @Override protected int sizeOf(Long key, Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
    };
    private final Set<Long> pendingPosters = new HashSet<>();
    private final Set<Long> unavailablePosters = new HashSet<>();
    private SharedPreferences preferences;
    private CinemaConnection connection;
    private boolean progressSync;
    private Future<?> libraryRequest;
    private int requestNumber;
    private int posterGeneration;
    private List<LibraryVideo> library = Collections.emptyList();
    private EditText addressField;
    private EditText codeField;
    private EditText searchField;
    private Button connectButton;
    private Button refreshButton;
    private TextView connectionStatus;
    private TextView libraryStatus;
    private ListView libraryList;
    private VideoAdapter adapter;
    private String filter = "All";

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences("connection", MODE_PRIVATE);
        showConnection(preferences.getString("address", ""), preferences.getString("code", ""));
    }

    @Override protected void onResume() {
        super.onResume();
        if (connection != null && progressSync) loadLibrary(connection, false, false);
    }

    private void setPage(View page) {
        page.setBackgroundColor(BACKGROUND);
        page.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(page);
        page.requestApplyInsets();
    }

    private void showConnection(String address, String code) {
        cancelLibraryRequest();
        connection = null;
        library = Collections.emptyList();
        adapter = null;
        clearPosters();

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout outer = column();
        outer.setGravity(Gravity.CENTER_HORIZONTAL);
        outer.setFocusableInTouchMode(true);
        scroll.addView(outer, new ScrollView.LayoutParams(MATCH, WRAP));
        LinearLayout content = column();
        content.setPadding(dp(24), dp(36), dp(24), dp(24));
        outer.addView(content, new LinearLayout.LayoutParams(MATCH, WRAP));

        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_mycinema);
        mark.setBackground(shape(this, SURFACE, 18));
        mark.setClipToOutline(true);
        content.addView(mark, new LinearLayout.LayoutParams(dp(64), dp(64)));
        add(content, text(this, "MyCinema", 36, TEXT, true), 14);
        add(content, text(this, "Connect to your PC", 22, TEXT, true), 26);
        add(content, text(this, "On your PC, open MyCinema Settings and start Stream to Android. Connect both devices to the same home network.", 16, MUTED, false), 8);

        addressField = field(content, "PC address", "http://192.168.1.10:8765", address,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 24);
        addressField.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        codeField = field(content, "Access code", "16 characters from your PC", code,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 16);
        codeField.setImeOptions(EditorInfo.IME_ACTION_GO);
        codeField.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_GO || !connectButton.isEnabled()) return false;
            connectFromFields();
            return true;
        });
        connectButton = button(this, "Connect", true);
        connectButton.setOnClickListener(view -> connectFromFields());
        add(content, connectButton, 20);
        connectionStatus = text(this, "", 15, ERROR, false);
        connectionStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(content, connectionStatus, 12);
        setPage(scroll);
        outer.requestFocus();
    }

    private EditText field(LinearLayout parent, String label, String hint, String initial, int inputType, int gap) {
        TextView caption = text(this, label, 14, TEXT, true);
        add(parent, caption, gap);
        EditText field = edit(hint);
        field.setId(View.generateViewId());
        caption.setLabelFor(field.getId());
        field.setInputType(inputType);
        field.setText(initial);
        add(parent, field, 7);
        return field;
    }

    private EditText edit(String hint) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setTextSize(16);
        field.setTextColor(TEXT);
        field.setHintTextColor(MUTED);
        field.setMinHeight(dp(52));
        field.setPadding(dp(14), dp(8), dp(14), dp(8));
        field.setBackground(shape(this, SURFACE, 12));
        field.setHint(hint);
        return field;
    }

    private void connectFromFields() {
        CinemaConnection target;
        try {
            target = CinemaConnection.fromInput(addressField.getText().toString(), codeField.getText().toString());
        } catch (IllegalArgumentException error) {
            connectionStatus.setTextColor(ERROR);
            connectionStatus.setText(error.getMessage());
            return;
        }
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(codeField.getWindowToken(), 0);
        loadLibrary(target, true, false);
    }

    private void loadLibrary(CinemaConnection target, boolean connecting, boolean refreshArtwork) {
        cancelLibraryRequest();
        int request = requestNumber;
        Button trigger = connecting ? connectButton : refreshButton;
        TextView status = connecting ? connectionStatus : libraryStatus;
        trigger.setEnabled(false);
        status.setTextColor(MUTED);
        status.setText(connecting ? "Connecting…" : "Refreshing library…");
        libraryRequest = CinemaConnection.REQUESTS.submit(() -> {
            try {
                CinemaConnection.LibraryResponse response = target.loadLibrary();
                runOnUiThread(() -> {
                    if (request != requestNumber || isDestroyed()) return;
                    library = response.videos();
                    progressSync = response.progressSync();
                    trigger.setEnabled(true);
                    if (connecting) {
                        connection = target;
                        preferences.edit().putString("address", target.address()).putString("code", target.code()).apply();
                        showLibrary();
                    } else {
                        if (refreshArtwork) clearPosters();
                        filterLibrary(true);
                    }
                });
            } catch (Exception error) {
                String message = error instanceof CinemaConnection.ConnectionError ? error.getMessage()
                        : "Could not reach MyCinema. Check the PC address, Windows Firewall, and your Wi-Fi connection.";
                runOnUiThread(() -> {
                    if (request != requestNumber || isDestroyed()) return;
                    trigger.setEnabled(true);
                    status.setTextColor(ERROR);
                    status.setText(message);
                });
            }
        });
    }

    private void cancelLibraryRequest() {
        requestNumber++;
        if (libraryRequest != null) libraryRequest.cancel(true);
    }

    private void showLibrary() {
        filter = "All";
        LinearLayout root = column();
        root.setFocusableInTouchMode(true);
        LinearLayout top = column();
        top.setPadding(dp(18), dp(12), dp(18), dp(4));
        root.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(this, "MyCinema", 28, TEXT, true);
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
        Button pcButton = button(this, "Change PC", false);
        pcButton.setOnClickListener(view -> showConnection(connection.address(), connection.code()));
        header.addView(pcButton);
        top.addView(header);
        add(top, text(this, "Connected to " + connection.address().substring(7), 13, ACCENT, false), 5);

        LinearLayout searchRow = new LinearLayout(this);
        searchField = edit("Search your library");
        searchField.setInputType(InputType.TYPE_CLASS_TEXT);
        searchField.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchField.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(view.getWindowToken(), 0);
            return true;
        });
        searchRow.addView(searchField, new LinearLayout.LayoutParams(0, WRAP, 1));
        refreshButton = button(this, "↻", false);
        refreshButton.setTextSize(22);
        refreshButton.setContentDescription("Refresh library");
        refreshButton.setOnClickListener(view -> loadLibrary(connection, false, true));
        LinearLayout.LayoutParams refreshParams = new LinearLayout.LayoutParams(dp(52), dp(52));
        refreshParams.setMarginStart(dp(8));
        searchRow.addView(refreshButton, refreshParams);
        add(top, searchRow, 18);

        LinearLayout filters = new LinearLayout(this);
        for (String label : new String[] {"All", "Movies", "Episodes"}) {
            Button choice = button(this, label, label.equals(filter));
            choice.setSelected(label.equals(filter));
            choice.setOnClickListener(view -> {
                filter = label;
                for (int i = 0; i < filters.getChildCount(); i++) {
                    Button other = (Button) filters.getChildAt(i);
                    boolean selected = other == choice;
                    other.setSelected(selected);
                    other.setTextColor(selected ? BACKGROUND : TEXT);
                    actionBackground(other, selected ? ACCENT : SURFACE, 12);
                }
                filterLibrary();
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, WRAP);
            params.setMarginEnd(dp(8));
            filters.addView(choice, params);
        }
        add(top, filters, 10);
        libraryStatus = text(this, "", 14, MUTED, false);
        libraryStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(top, libraryStatus, 10);

        libraryList = new ListView(this);
        libraryList.setDivider(null);
        libraryList.setPadding(dp(18), dp(6), dp(18), dp(12));
        libraryList.setClipToPadding(false);
        libraryList.setSelector(android.R.color.transparent);
        adapter = new VideoAdapter();
        libraryList.setAdapter(adapter);
        libraryList.setOnItemClickListener((parent, view, position, id) -> {
            LibraryVideo video = adapter.getItem(position);
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(searchField.getWindowToken(), 0);
            startActivity(PlayerActivity.intent(this, connection, video, progressSync));
        });
        root.addView(libraryList, new LinearLayout.LayoutParams(MATCH, 0, 1));
        searchField.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { filterLibrary(); }
            @Override public void afterTextChanged(Editable text) { }
        });
        setPage(root);
        root.requestFocus();
        filterLibrary();
    }

    private void filterLibrary() {
        filterLibrary(false);
    }

    private void filterLibrary(boolean preserveScroll) {
        int index = libraryList.getFirstVisiblePosition();
        View first = libraryList.getChildAt(0);
        int offset = first == null ? 0 : first.getTop() - libraryList.getPaddingTop();
        String query = searchField.getText().toString().trim().toLowerCase(Locale.ROOT);
        String type = filter.equals("Movies") ? "Movie" : filter.equals("Episodes") ? "Episode" : "";
        adapter.videos = library.stream().filter(video -> (type.isEmpty() || type.equals(video.type()))
                && video.searchText().contains(query)).collect(java.util.stream.Collectors.toList());
        adapter.notifyDataSetChanged();
        int count = adapter.getCount();
        if (preserveScroll && index < count) libraryList.setSelectionFromTop(index, offset);
        else libraryList.setSelection(0);
        libraryStatus.setTextColor(MUTED);
        libraryStatus.setText(library.isEmpty() ? "Your PC library is empty. Scan your movie folders in MyCinema on Windows."
                : count == 0 ? "No matches. Try another search." : count + (count == 1 ? " video" : " videos"));
    }

    private void clearPosters() {
        posterGeneration++;
        posters.evictAll();
        pendingPosters.clear();
        unavailablePosters.clear();
    }

    private void loadPoster(long id) {
        if (id == 0 || unavailablePosters.contains(id) || !pendingPosters.add(id)) return;
        CinemaConnection target = connection;
        int generation = posterGeneration;
        posterWorkers.submit(() -> {
            Bitmap bitmap = null;
            try { bitmap = target.loadPoster(id); } catch (IOException ignored) { }
            Bitmap loaded = bitmap;
            runOnUiThread(() -> {
                if (connection != target || generation != posterGeneration || isDestroyed()) return;
                pendingPosters.remove(id);
                if (loaded == null) unavailablePosters.add(id);
                else {
                    posters.put(id, loaded);
                    for (int index = 0; index < libraryList.getChildCount(); index++) {
                        VideoRow row = (VideoRow) libraryList.getChildAt(index);
                        if (row.posterId == id) row.art.setImageBitmap(loaded);
                    }
                }
            });
        });
    }

    @Override protected void onDestroy() {
        cancelLibraryRequest();
        posterWorkers.shutdownNow();
        super.onDestroy();
    }

    private int dp(float value) { return CinemaUi.dp(this, value); }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private void add(LinearLayout parent, View child, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.topMargin = dp(gap);
        parent.addView(child, params);
    }

    private final class VideoAdapter extends BaseAdapter {
        List<LibraryVideo> videos = Collections.emptyList();
        @Override public int getCount() { return videos.size(); }
        @Override public LibraryVideo getItem(int position) { return videos.get(position); }
        @Override public long getItemId(int position) { return getItem(position).id(); }
        @Override public boolean hasStableIds() { return true; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            VideoRow row = recycled instanceof VideoRow ? (VideoRow) recycled : new VideoRow();
            LibraryVideo video = getItem(position);
            row.title.setText(video.title());
            row.details.setText(video.details());
            row.details.setVisibility(video.details().isEmpty() ? View.GONE : View.VISIBLE);
            String history = video.isCompleted() ? "Watched"
                    : video.resumePositionMs() > 0 ? "Resume at " + PlayerActivity.formatTime(video.resumePositionMs()) : "";
            row.history.setText(history);
            row.history.setVisibility(history.isEmpty() ? View.GONE : View.VISIBLE);
            row.posterId = video.posterId();
            Bitmap image = posters.get(video.posterId());
            row.art.setImageBitmap(image);
            if (image == null) loadPoster(video.posterId());
            return row;
        }
    }

    private final class VideoRow extends LinearLayout {
        final ImageView art;
        final TextView title;
        final TextView details;
        final TextView history;
        long posterId;

        VideoRow() {
            super(MainActivity.this);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(0, dp(5), 0, dp(5));
            LinearLayout card = new LinearLayout(MainActivity.this);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(10), dp(9), dp(14), dp(9));
            actionBackground(card, SURFACE, 14);
            addView(card, new LayoutParams(MATCH, WRAP));

            FrameLayout cover = new FrameLayout(MainActivity.this);
            cover.setBackground(shape(MainActivity.this, 0xff354233, 7));
            cover.setClipToOutline(true);
            cover.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            TextView blank = text(MainActivity.this, "▷", 23, ACCENT, false);
            blank.setGravity(Gravity.CENTER);
            cover.addView(blank, new FrameLayout.LayoutParams(MATCH, MATCH));
            art = new ImageView(MainActivity.this);
            art.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cover.addView(art, new FrameLayout.LayoutParams(MATCH, MATCH));
            card.addView(cover, new LayoutParams(dp(51), dp(70)));

            LinearLayout labels = column();
            labels.setPadding(dp(12), 0, dp(8), 0);
            title = text(MainActivity.this, "", 16, TEXT, true);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(title);
            details = text(MainActivity.this, "", 13, MUTED, false);
            details.setMaxLines(2);
            details.setEllipsize(TextUtils.TruncateAt.END);
            add(labels, details, 4);
            history = text(MainActivity.this, "", 13, ACCENT, false);
            add(labels, history, 4);
            card.addView(labels, new LayoutParams(0, WRAP, 1));
            TextView play = text(MainActivity.this, "▶", 16, ACCENT, false);
            play.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            card.addView(play);
        }
    }
}
