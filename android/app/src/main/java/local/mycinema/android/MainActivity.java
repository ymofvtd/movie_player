package local.mycinema.android;

import static local.mycinema.android.CinemaUi.*;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Build;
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
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import local.mycinema.android.LibraryBrowser.Category;
import local.mycinema.android.LibraryBrowser.Heading;
import local.mycinema.android.LibraryBrowser.Link;
import local.mycinema.android.LibraryBrowser.Page;
import local.mycinema.android.LibraryBrowser.Row;
import local.mycinema.android.LibraryBrowser.Video;

public final class MainActivity extends Activity {
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private record BrowseState(Page page, String search, int index, int offset) { }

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
    private Button backButton;
    private Button changePcButton;
    private TextView connectionStatus;
    private TextView libraryStatus;
    private TextView libraryTitle;
    private TextView libraryAddress;
    private ListView libraryList;
    private BrowseAdapter adapter;
    private final ArrayDeque<BrowseState> backStack = new ArrayDeque<>();
    private final TextWatcher searchWatcher = new TextWatcher() {
        @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
        @Override public void onTextChanged(CharSequence text, int start, int before, int count) { updateRows(0, 0); }
        @Override public void afterTextChanged(Editable text) { }
    };
    private Page browsePage;
    private OnBackInvokedCallback backCallback;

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
        status.setVisibility(View.VISIBLE);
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
                        updateRows(libraryList.getFirstVisiblePosition(), scrollOffset());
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
        backStack.clear();
        browsePage = new Page(Category.HOME);
        LinearLayout root = column();
        root.setFocusableInTouchMode(true);
        LinearLayout top = column();
        top.setPadding(dp(18), dp(12), dp(18), dp(4));
        root.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        backButton = button(this, "‹", false);
        backButton.setTextSize(26);
        backButton.setContentDescription("Back");
        backButton.setOnClickListener(view -> goBack());
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(dp(48), dp(48));
        backParams.setMarginEnd(dp(12));
        header.addView(backButton, backParams);
        libraryTitle = text(this, "", 28, TEXT, true);
        if (Build.VERSION.SDK_INT >= 28) libraryTitle.setAccessibilityHeading(true);
        header.addView(libraryTitle, new LinearLayout.LayoutParams(0, WRAP, 1));
        changePcButton = button(this, "Change PC", false);
        changePcButton.setOnClickListener(view -> showConnection(connection.address(), connection.code()));
        header.addView(changePcButton);
        top.addView(header);
        libraryAddress = text(this, "Connected to " + connection.address().substring(7), 13, ACCENT, false);
        add(top, libraryAddress, 5);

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

        libraryStatus = text(this, "", 14, MUTED, false);
        libraryStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(top, libraryStatus, 10);

        libraryList = new ListView(this);
        libraryList.setDivider(null);
        libraryList.setPadding(dp(18), dp(6), dp(18), dp(12));
        libraryList.setClipToPadding(false);
        libraryList.setSelector(android.R.color.transparent);
        adapter = new BrowseAdapter();
        libraryList.setAdapter(adapter);
        libraryList.setOnItemClickListener((parent, view, position, id) -> {
            Row row = adapter.getItem(position);
            if (row instanceof Link link) {
                String search = searchField.getText().toString();
                backStack.push(new BrowseState(browsePage, search, libraryList.getFirstVisiblePosition(), scrollOffset()));
                showBrowsePage(new BrowseState(link.page(), link.page().group() == null ? "" : search, 0, 0));
            } else if (row instanceof Video playable) {
                getSystemService(InputMethodManager.class).hideSoftInputFromWindow(searchField.getWindowToken(), 0);
                startActivity(PlayerActivity.intent(this, connection, playable.video(), progressSync));
            }
        });
        root.addView(libraryList, new LinearLayout.LayoutParams(MATCH, 0, 1));
        searchField.addTextChangedListener(searchWatcher);
        setPage(root);
        root.requestFocus();
        updateBrowseHeader();
        updateRows(0, 0);
    }

    // Android 13 and newer use the callback registered in showBrowsePage.
    @SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() {
        if (Build.VERSION.SDK_INT < 33 && !backStack.isEmpty()) goBack();
        else super.onBackPressed();
    }

    private void goBack() {
        if (!backStack.isEmpty()) showBrowsePage(backStack.pop());
    }

    private void showBrowsePage(BrowseState state) {
        browsePage = state.page();
        updateBrowseHeader();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(searchField.getWindowToken(), 0);
        searchField.clearFocus();
        searchField.removeTextChangedListener(searchWatcher);
        searchField.setText(state.search());
        searchField.addTextChangedListener(searchWatcher);
        updateRows(state.index(), state.offset());

        if (Build.VERSION.SDK_INT >= 33) {
            if (backStack.isEmpty() && backCallback != null) {
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
                backCallback = null;
            } else if (!backStack.isEmpty() && backCallback == null) {
                backCallback = this::goBack;
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
            }
        }
    }

    private void updateBrowseHeader() {
        boolean home = browsePage.category() == Category.HOME;
        libraryTitle.setText(browsePage.title());
        backButton.setVisibility(home ? View.GONE : View.VISIBLE);
        changePcButton.setVisibility(home ? View.VISIBLE : View.GONE);
        libraryAddress.setVisibility(home ? View.VISIBLE : View.GONE);
        searchField.setHint(home ? "Search your library" : "Search this category");
    }

    private int scrollOffset() {
        View first = libraryList.getChildAt(0);
        return first == null ? 0 : first.getTop() - libraryList.getPaddingTop();
    }

    private void restoreScroll(int index, int offset) {
        if (adapter.getCount() == 0) return;
        if (index >= adapter.getCount()) {
            index = 0;
            offset = 0;
        }
        // Home mixes non-interactive headings and links. Restore its position after layout
        // so it does not depend on which row ListView can select during a page change.
        if (browsePage.category() == Category.HOME && searchField.getText().toString().trim().isEmpty()) {
            libraryList.smoothScrollToPositionFromTop(index, offset, 0);
        } else {
            libraryList.setSelectionFromTop(index, offset);
        }
    }

    private void updateRows(int index, int offset) {
        String search = searchField.getText().toString();
        adapter.rows = LibraryBrowser.rows(library, browsePage, search);
        adapter.notifyDataSetChanged();
        restoreScroll(index, offset);
        int count = adapter.getCount();
        String message = library.isEmpty() ? "Your PC library is empty. Scan your movie folders in MyCinema on Windows."
                : count > 0 ? "" : !search.trim().isEmpty() ? "No matches. Try another search."
                : browsePage.category() == Category.CONTINUE ? "No in-progress videos." : "No videos in this category.";
        libraryStatus.setTextColor(MUTED);
        libraryStatus.setText(message);
        libraryStatus.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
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
                        if (libraryList.getChildAt(index) instanceof VideoRow row && row.posterId == id) {
                            row.art.setImageBitmap(loaded);
                        }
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

    private final class BrowseAdapter extends BaseAdapter {
        List<Row> rows = Collections.emptyList();
        @Override public int getCount() { return rows.size(); }
        @Override public Row getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return !(getItem(position) instanceof Heading); }
        @Override public int getViewTypeCount() { return 3; }
        @Override public int getItemViewType(int position) {
            Row row = getItem(position);
            if (row instanceof Heading) return 0;
            return row instanceof Link ? 1 : 2;
        }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            Row item = getItem(position);
            if (item instanceof Heading heading) {
                TextView label = recycled instanceof TextView ? (TextView) recycled : text(MainActivity.this, "", 22, TEXT, true);
                label.setText(heading.title());
                label.setPadding(0, dp(position == 0 ? 12 : 20), 0, dp(5));
                if (Build.VERSION.SDK_INT >= 28) label.setAccessibilityHeading(true);
                return label;
            }
            if (item instanceof Link link) {
                LinkRow row = recycled instanceof LinkRow ? (LinkRow) recycled : new LinkRow();
                row.label.setText(link.title());
                return row;
            }
            VideoRow row = recycled instanceof VideoRow ? (VideoRow) recycled : new VideoRow();
            LibraryVideo video = ((Video) item).video();
            row.title.setText(video.title());
            row.details.setText(video.details());
            row.details.setVisibility(video.details().isEmpty() ? View.GONE : View.VISIBLE);
            String history = video.isCompleted() ? "Watched"
                    : video.canResume() ? "Resume at " + PlayerActivity.formatTime(video.resumePositionMs()) : "";
            row.history.setText(history);
            row.history.setVisibility(history.isEmpty() ? View.GONE : View.VISIBLE);
            row.posterId = video.posterId();
            Bitmap image = posters.get(video.posterId());
            row.art.setImageBitmap(image);
            if (image == null) loadPoster(video.posterId());
            return row;
        }
    }

    private final class LinkRow extends LinearLayout {
        final TextView label;

        LinkRow() {
            super(MainActivity.this);
            setPadding(0, dp(4), 0, dp(4));
            LinearLayout card = new LinearLayout(MainActivity.this);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(14), dp(8), dp(14), dp(8));
            card.setMinimumHeight(dp(48));
            card.setDuplicateParentStateEnabled(true);
            actionBackground(card, SURFACE, 12);
            addView(card, new LayoutParams(MATCH, WRAP));
            label = text(MainActivity.this, "", 16, TEXT, true);
            card.addView(label, new LayoutParams(0, WRAP, 1));
            TextView arrow = text(MainActivity.this, "›", 22, ACCENT, false);
            arrow.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            card.addView(arrow);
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
