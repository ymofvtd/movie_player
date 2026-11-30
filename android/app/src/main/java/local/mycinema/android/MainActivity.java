package local.mycinema.android;

import static local.mycinema.android.CinemaUi.*;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.Formatter;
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
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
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
import local.mycinema.android.OfflineDownloads.Entry;
import local.mycinema.android.OfflineDownloads.State;

public final class MainActivity extends Activity {
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private record BrowseState(Page page, String search, int index, int offset) { }
    private record TabState(BrowseState current, ArrayDeque<BrowseState> backStack) { }
    private record DownloadRow(Entry entry) implements Row { }
    private record PcAction(String title, Runnable run) implements Row { }

    private final ExecutorService posterWorkers = Executors.newFixedThreadPool(3);
    private final LruCache<Long, Bitmap> posters = new LruCache<>(8 * 1024 * 1024) {
        @Override protected int sizeOf(Long key, Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
    };
    private final Set<Long> pendingPosters = new HashSet<>();
    private final Set<Long> unavailablePosters = new HashSet<>();
    private SharedPreferences preferences;
    private OfflineDownloads downloads;
    private DeviceSync sync;
    private CinemaConnection connection;
    private boolean progressSync;
    private String libraryId = "";
    private CinemaConnection.Event libraryEvent;
    private boolean changingPc;
    private boolean loadingLibrary;
    private Future<?> libraryRequest;
    private int requestNumber;
    private int posterGeneration;
    private List<LibraryVideo> library = Collections.emptyList();
    private EditText addressField;
    private EditText codeField;
    private EditText searchField;
    private LinearLayout searchRow;
    private Button connectButton;
    private Button refreshButton;
    private Button backButton;
    private TextView connectionStatus;
    private TextView libraryStatus;
    private TextView libraryTitle;
    private TextView libraryAddress;
    private TextView deviceStatus;
    private ListView libraryList;
    private BrowseAdapter adapter;
    private LinearLayout pairingRoot;
    private LinearLayout libraryRoot;
    private LinearLayout libraryNavigation;
    private Category activeTab = Category.HOME;
    private final EnumMap<Category, TabState> tabs = new EnumMap<>(Category.class);
    private final ArrayDeque<BrowseState> backStack = new ArrayDeque<>();
    private final TextWatcher searchWatcher = new TextWatcher() {
        @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
        @Override public void onTextChanged(CharSequence text, int start, int before, int count) { updateRows(0, 0); }
        @Override public void afterTextChanged(Editable text) { }
    };
    private Page browsePage;
    private OnBackInvokedCallback backCallback;
    private final Runnable downloadsChanged = () -> {
        if (browsePage == null) return;
        if (showingDownloads()) updateRows(libraryList.getFirstVisiblePosition(), scrollOffset());
        else adapter.notifyDataSetChanged();
    };
    private final Runnable syncChanged = this::syncChanged;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences("connection", MODE_PRIVATE);
        downloads = OfflineDownloads.get(this);
        sync = DeviceSync.get(this);
        showConnection(preferences.getString("address", ""), preferences.getString("code", ""));
    }

    @Override protected void onStart() {
        super.onStart();
        downloads.addListener(downloadsChanged);
        sync.observe(syncChanged);
        syncChanged();
    }

    @Override protected void onResume() {
        super.onResume();
        downloadsChanged.run();
        if (connection != null && progressSync && libraryId.isEmpty() && !showingDownloads())
            loadLibrary(connection, false, false);
    }

    @Override protected void onStop() {
        downloads.removeListener(downloadsChanged);
        sync.unobserve(syncChanged);
        super.onStop();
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
        if (refreshButton != null) refreshButton.setEnabled(true);
        connection = null;
        libraryId = "";
        libraryEvent = null;
        library = Collections.emptyList();
        tabs.clear();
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
        add(content, text(this, "Use the pairing code from Settings → Android devices on your PC. MyCinema remembers your PC after pairing.", 16, MUTED, false), 8);

        addressField = field(content, "PC address (optional)", "Find the PC on your network", address,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 24);
        addressField.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        codeField = field(content, "Pairing code", "16 characters from your PC", code,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 16);
        codeField.setImeOptions(EditorInfo.IME_ACTION_GO);
        codeField.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_GO || !connectButton.isEnabled()) return false;
            connectFromFields();
            return true;
        });
        connectButton = button(this, "Pair", true);
        connectButton.setOnClickListener(view -> connectFromFields());
        add(content, connectButton, 20);
        connectionStatus = text(this, sync.isPaired() && !changingPc ? "Looking for your PC…" : "", 15, MUTED, false);
        connectionStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(content, connectionStatus, 12);
        pairingRoot = column();
        pairingRoot.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));
        LinearLayout navigation = bottomNavigation();
        selectNavigation(navigation, Category.HOME);
        pairingRoot.addView(navigation, new LinearLayout.LayoutParams(MATCH, WRAP));
        showPairingPage();
        outer.requestFocus();
    }

    private void showPairingPage() {
        activeTab = Category.HOME;
        browsePage = null;
        backStack.clear();
        setPage(pairingRoot);
        updateBackCallback();
    }

    private void syncChanged() {
        DeviceSync.Peer peer = sync.peer();
        if (deviceStatus != null) deviceStatus.setVisibility(sync.isOtherPlaying() ? View.VISIBLE : View.GONE);
        if (libraryAddress != null && connection != null && !libraryId.isEmpty()) {
            libraryAddress.setText(peer == null ? "Waiting for your PC…"
                    : "Connected to " + peer.pc().address().substring(7));
        }
        if (peer == null || peer.event() == null || changingPc || loadingLibrary) return;
        boolean connecting = connection == null;
        if (!connecting && libraryEvent != null && libraryEvent.epoch().equals(peer.event().epoch()) &&
                libraryEvent.libraryRevision() == peer.event().libraryRevision() && connection.equals(peer.pc())) return;
        libraryEvent = peer.event();
        loadLibrary(peer.pc(), connecting, false);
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
        String address = addressField.getText().toString().trim();
        String code;
        try {
            code = CinemaConnection.pairingCode(codeField.getText().toString());
            if (!address.isEmpty()) CinemaConnection.fromInput(address, code);
        } catch (IllegalArgumentException error) {
            connectionStatus.setTextColor(ERROR);
            connectionStatus.setText(error.getMessage());
            return;
        }
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(codeField.getWindowToken(), 0);
        loadLibrary(address.isEmpty() ? null : CinemaConnection.fromInput(address, code), true, false, code);
    }

    private void loadLibrary(CinemaConnection target, boolean connecting, boolean refreshArtwork) {
        loadLibrary(target, connecting, refreshArtwork, null);
    }

    private void loadLibrary(CinemaConnection target, boolean connecting, boolean refreshArtwork, String discoveryCode) {
        cancelLibraryRequest();
        loadingLibrary = true;
        int request = requestNumber;
        Button trigger = connecting ? connectButton : refreshButton;
        TextView status = connecting ? connectionStatus : libraryStatus;
        trigger.setEnabled(false);
        status.setVisibility(View.VISIBLE);
        status.setTextColor(MUTED);
        status.setText(connecting ? "Connecting…" : "Refreshing library…");
        libraryRequest = CinemaConnection.REQUESTS.submit(() -> {
            try {
                CinemaConnection pc = target == null ? CinemaConnection.discover(discoveryCode) : target;
                String previousAddress = preferences.getString("address", "");
                CinemaConnection.LibraryResponse response = pc.loadLibrary();
                runOnUiThread(() -> {
                    if (request != requestNumber || isDestroyed()) return;
                    loadingLibrary = false;
                    library = response.videos();
                    progressSync = response.progressSync();
                    connection = pc;
                    libraryId = response.deviceSync() ? response.libraryId() : "";
                    if (connecting) {
                        changingPc = false;
                        sync.pair(pc, libraryId);
                    }
                    downloads.applyLibrary(pc, libraryId, previousAddress, library);
                    trigger.setEnabled(true);
                    if (browsePage == null) {
                        showTab(Category.HOME);
                    } else {
                        if (refreshArtwork) clearPosters();
                        updateBrowseHeader();
                        updateRows(libraryList.getFirstVisiblePosition(), scrollOffset());
                    }
                    syncChanged();
                });
            } catch (Exception error) {
                String message = error instanceof CinemaConnection.ConnectionError ? error.getMessage()
                        : "Could not reach MyCinema. Check the PC address, Windows Firewall, and your Wi-Fi connection.";
                runOnUiThread(() -> {
                    if (request != requestNumber || isDestroyed()) return;
                    loadingLibrary = false;
                    trigger.setEnabled(true);
                    if (!connecting && (showingDownloads() || browsePage == null)) return;
                    status.setTextColor(ERROR);
                    status.setText(message);
                });
            }
        });
    }

    private void cancelLibraryRequest() {
        requestNumber++;
        loadingLibrary = false;
        if (libraryRequest != null) libraryRequest.cancel(true);
    }

    private void showTab(Category category) {
        if (category == activeTab && browsePage != null) return;
        if (browsePage != null) {
            tabs.put(activeTab, new TabState(currentBrowseState(), new ArrayDeque<>(backStack)));
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(searchField.getWindowToken(), 0);
        }
        if (category == Category.HOME && connection == null) {
            if (browsePage != null) showPairingPage();
            return;
        }

        activeTab = category;
        boolean attachLibrary = browsePage == null;
        if (libraryRoot == null) buildLibraryPage();
        if (attachLibrary) {
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(pairingRoot.getWindowToken(), 0);
            setPage(libraryRoot);
            libraryRoot.requestFocus();
        }
        selectNavigation(libraryNavigation, category);
        TabState saved = tabs.get(category);
        backStack.clear();
        if (saved != null) backStack.addAll(saved.backStack());
        showBrowsePage(saved == null ? new BrowseState(new Page(category), "", 0, 0) : saved.current());
    }

    private BrowseState currentBrowseState() {
        return new BrowseState(browsePage, searchField.getText().toString(), libraryList.getFirstVisiblePosition(), scrollOffset());
    }

    private void buildLibraryPage() {
        LinearLayout root = column();
        libraryRoot = root;
        root.setFocusableInTouchMode(true);
        LinearLayout top = column();
        top.setPadding(dp(16), dp(8), dp(16), dp(4));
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
        libraryTitle = text(this, "", 26, TEXT, true);
        libraryTitle.setMaxLines(2);
        libraryTitle.setEllipsize(TextUtils.TruncateAt.END);
        if (Build.VERSION.SDK_INT >= 28) libraryTitle.setAccessibilityHeading(true);
        header.addView(libraryTitle, new LinearLayout.LayoutParams(0, WRAP, 1));
        top.addView(header);
        libraryAddress = text(this, connection == null ? "" : "Connected to " + connection.address().substring(7), 13, ACCENT, false);
        add(top, libraryAddress, 5);
        deviceStatus = text(this, "Playing on one of your devices", 14, ACCENT, true);
        deviceStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        deviceStatus.setVisibility(sync.isOtherPlaying() ? View.VISIBLE : View.GONE);
        add(top, deviceStatus, 6);

        searchRow = new LinearLayout(this);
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
        LinearLayout.LayoutParams refreshParams = new LinearLayout.LayoutParams(dp(48), dp(48));
        refreshParams.setMarginStart(dp(8));
        searchRow.addView(refreshButton, refreshParams);
        add(top, searchRow, 8);

        libraryStatus = text(this, "", 14, MUTED, false);
        libraryStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(top, libraryStatus, 6);

        libraryList = new ListView(this);
        libraryList.setDivider(null);
        libraryList.setPadding(dp(16), dp(4), dp(16), dp(8));
        libraryList.setClipToPadding(false);
        libraryList.setSelector(android.R.color.transparent);
        adapter = new BrowseAdapter();
        libraryList.setAdapter(adapter);
        libraryList.setOnItemClickListener((parent, view, position, id) -> {
            Row row = adapter.getItem(position);
            if (row instanceof Link link) {
                BrowseState current = currentBrowseState();
                backStack.push(current);
                showBrowsePage(new BrowseState(link.page(), link.page().group() == null ? "" : current.search(), 0, 0));
            } else if (row instanceof Video playable) {
                getSystemService(InputMethodManager.class).hideSoftInputFromWindow(searchField.getWindowToken(), 0);
                LibraryVideo video = playable.video();
                startActivity(PlayerActivity.intent(this, connection, video, LibraryBrowser.episodes(library, video.show()),
                        progressSync, libraryId));
            } else if (row instanceof DownloadRow downloaded && downloads.state(downloaded.entry()) == State.READY) {
                playDownload(downloaded.entry());
            } else if (row instanceof PcAction action) {
                action.run().run();
            }
        });
        root.addView(libraryList, new LinearLayout.LayoutParams(MATCH, 0, 1));
        libraryNavigation = bottomNavigation();
        root.addView(libraryNavigation, new LinearLayout.LayoutParams(MATCH, WRAP));
        searchField.addTextChangedListener(searchWatcher);
    }

    // Android 13 and newer use the callback registered by updateBackCallback.
    @SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() {
        if (Build.VERSION.SDK_INT < 33 && hasBackDestination()) goBack();
        else super.onBackPressed();
    }

    private void goBack() {
        if (!backStack.isEmpty()) showBrowsePage(backStack.pop());
        else if (activeTab != Category.HOME) showTab(Category.HOME);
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
        updateBackCallback();
    }

    private boolean showingDownloads() {
        return browsePage != null && browsePage.category() == Category.DOWNLOADS;
    }

    private boolean hasBackDestination() { return !backStack.isEmpty() || activeTab != Category.HOME; }

    private void updateBackCallback() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (!hasBackDestination() && backCallback != null) {
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
                backCallback = null;
            } else if (hasBackDestination() && backCallback == null) {
                backCallback = this::goBack;
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
            }
        }
    }

    private void updateBrowseHeader() {
        Category category = browsePage.category();
        boolean home = category == Category.HOME;
        boolean pc = category == Category.PC;
        libraryTitle.setText(browsePage.title());
        backButton.setVisibility(backStack.isEmpty() ? View.GONE : View.VISIBLE);
        libraryAddress.setVisibility(pc || home && connection != null ? View.VISIBLE : View.GONE);
        libraryAddress.setText(connection == null ? "Pair MyCinema with your PC to stream its library."
                : "Connected to " + connection.address().substring(7));
        searchRow.setVisibility(showingDownloads() || connection != null && !pc && category != Category.MORE
                ? View.VISIBLE : View.GONE);
        refreshButton.setVisibility(connection != null && !showingDownloads() ? View.VISIBLE : View.GONE);
        searchField.setHint(showingDownloads() ? "Search downloads" : home ? "Search your library" : "Search this category");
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
        // ListView may skip disabled headings when selecting a row during a page change.
        if (adapter.getItem(index) instanceof Heading) {
            libraryList.smoothScrollToPositionFromTop(index, offset, 0);
        } else {
            libraryList.setSelectionFromTop(index, offset);
        }
    }

    private void updateRows(int index, int offset) {
        if (browsePage == null) return;
        Category category = browsePage.category();
        String search = searchField.getText().toString();
        if (showingDownloads()) {
            String query = search.trim().toLowerCase(Locale.ROOT);
            List<Row> saved = new ArrayList<>();
            for (Entry entry : downloads.entries()) {
                if ((entry.title() + " " + entry.details()).toLowerCase(Locale.ROOT).contains(query)) {
                    saved.add(new DownloadRow(entry));
                }
            }
            adapter.rows = saved;
        } else if (category == Category.PC) {
            List<Row> actions = new ArrayList<>();
            if (connection == null) {
                actions.add(new PcAction("Connect to your PC", () -> showTab(Category.HOME)));
            } else {
                actions.add(new PcAction("Refresh library", () -> {
                    if (!loadingLibrary) loadLibrary(connection, false, true);
                }));
                actions.add(new PcAction("Change PC", () -> {
                    changingPc = true;
                    showConnection(connection.address(), "");
                }));
            }
            adapter.rows = actions;
        } else {
            adapter.rows = LibraryBrowser.rows(library, browsePage, search);
        }
        adapter.notifyDataSetChanged();
        restoreScroll(index, offset);
        int count = adapter.getCount();
        String message;
        if (showingDownloads()) {
            message = count > 0 ? "" : search.trim().isEmpty()
                    ? "Download a video from your PC library to watch it offline." : "No matching downloads.";
        } else {
            message = count > 0 ? "" : connection == null ? "Connect to your PC from Home to see your library."
                    : library.isEmpty() ? "Your PC library is empty. Scan your movie folders in MyCinema on Windows."
                    : !search.trim().isEmpty() ? "No matches. Try another search."
                    : browsePage.category() == Category.CONTINUE ? "No in-progress videos." : "No videos in this category.";
        }
        libraryStatus.setTextColor(MUTED);
        libraryStatus.setText(message);
        libraryStatus.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void playDownload(Entry entry) {
        if (downloads.state(entry) != State.READY) return;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(searchField.getWindowToken(), 0);
        CinemaConnection pc = connection != null && libraryId.equals(entry.libraryId()) &&
                (!libraryId.isEmpty() || connection.address().equals(entry.origin())) ? connection : null;
        startActivity(PlayerActivity.downloadIntent(this, entry, pc));
    }

    private void enqueueDownload(LibraryVideo video) {
        try {
            downloads.enqueue(this, connection, OfflineDownloads.Source.from(video), libraryId);
        } catch (IOException error) {
            Toast.makeText(this, error.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void removeDownload(Entry entry) {
        if (downloads.state(entry) == State.READY) {
            new AlertDialog.Builder(this).setTitle("Remove download?")
                    .setMessage(entry.title() + " will be removed from this phone.")
                    .setNegativeButton("Keep", null)
                    .setPositiveButton("Remove", (dialog, which) -> deleteDownload(entry)).show();
        } else {
            deleteDownload(entry);
        }
    }

    private void deleteDownload(Entry entry) {
        if (!downloads.remove(entry)) {
            Toast.makeText(this, "Could not remove the download.", Toast.LENGTH_LONG).show();
        }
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

    private LinearLayout bottomNavigation() {
        LinearLayout bar = new LinearLayout(this);
        bar.setBackgroundColor(SURFACE);
        bar.setPadding(dp(4), dp(3), dp(4), dp(4));
        bar.addView(new NavItem(Category.HOME, "Home", R.drawable.ic_nav_home), new LinearLayout.LayoutParams(0, WRAP, 1));
        bar.addView(new NavItem(Category.SHOWS, "Shows", R.drawable.ic_nav_shows), new LinearLayout.LayoutParams(0, WRAP, 1));
        bar.addView(new NavItem(Category.MOVIES, "Movies", R.drawable.ic_nav_movies), new LinearLayout.LayoutParams(0, WRAP, 1));
        bar.addView(new NavItem(Category.DOWNLOADS, "Downloads", R.drawable.ic_nav_downloads), new LinearLayout.LayoutParams(0, WRAP, 1.2f));
        bar.addView(new NavItem(Category.MORE, "More", R.drawable.ic_nav_more), new LinearLayout.LayoutParams(0, WRAP, 1));
        return bar;
    }

    private void selectNavigation(LinearLayout bar, Category category) {
        for (int i = 0; i < bar.getChildCount(); i++) {
            NavItem item = (NavItem) bar.getChildAt(i);
            item.select(item.category == category);
        }
    }

    private final class NavItem extends LinearLayout {
        final Category category;
        final ImageView icon;
        final TextView label;

        NavItem(Category category, String title, int image) {
            super(MainActivity.this);
            this.category = category;
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER);
            setMinimumHeight(dp(54));
            setPadding(dp(2), dp(3), dp(2), dp(3));
            setFocusable(true);
            setContentDescription(title);
            setOnClickListener(view -> showTab(category));
            actionBackground(this, SURFACE, 12);
            icon = new ImageView(MainActivity.this);
            icon.setImageResource(image);
            icon.setScaleType(ImageView.ScaleType.CENTER);
            icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(icon, new LayoutParams(dp(46), dp(27)));
            label = text(MainActivity.this, title, 11, MUTED, true);
            label.setGravity(Gravity.CENTER);
            label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(label, new LayoutParams(MATCH, WRAP));
        }

        void select(boolean selected) {
            setSelected(selected);
            icon.setColorFilter(selected ? ACCENT : MUTED);
            icon.setBackground(selected ? shape(MainActivity.this, 0xff354233, 14) : null);
            label.setTextColor(selected ? ACCENT : MUTED);
        }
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
            return row instanceof Link || row instanceof PcAction ? 1 : 2;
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
            if (item instanceof Link || item instanceof PcAction) {
                LinkRow row = recycled instanceof LinkRow ? (LinkRow) recycled : new LinkRow();
                row.label.setText(item instanceof Link link ? link.title() : ((PcAction) item).title());
                return row;
            }
            VideoRow row = recycled instanceof VideoRow ? (VideoRow) recycled : new VideoRow();
            if (item instanceof DownloadRow downloaded) {
                Entry entry = downloaded.entry();
                State state = downloads.state(entry);
                boolean ready = state == State.READY;
                long progress = downloads.savedProgress(entry);
                row.bind(entry.title(), entry.details(), progress, progress < 0);
                row.art.setImageDrawable(null);
                row.posterId = 0;
                String status = downloads.status(entry);
                if (ready) status += " · " + Formatter.formatShortFileSize(MainActivity.this, downloads.videoFile(entry).length());
                row.setDownloadAction(status, ready || state == State.FAILED ? "Remove" : "Cancel",
                        () -> removeDownload(entry));
                return row;
            }
            LibraryVideo video = ((Video) item).video();
            row.bind(video.title(), video.details(), video.resumePositionMs(), video.isCompleted());
            row.posterId = video.posterId();
            Bitmap image = posters.get(video.posterId());
            row.art.setImageBitmap(image);
            if (image == null) loadPoster(video.posterId());
            Entry entry = downloads.find(connection, OfflineDownloads.Source.from(video), libraryId);
            if (entry == null) {
                row.setDownloadAction("", "Download", () -> enqueueDownload(video));
            } else {
                String status = downloads.status(entry);
                switch (downloads.state(entry)) {
                    case READY -> row.setDownloadAction(status, "Play offline", () -> playDownload(entry));
                    case FAILED -> row.setDownloadAction(status, "Retry", () -> enqueueDownload(video));
                    default -> row.setDownloadAction(status, "Cancel", () -> removeDownload(entry));
                }
            }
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
        final TextView status;
        final Button downloadAction;
        String history;
        long posterId;

        VideoRow() {
            super(MainActivity.this);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(0, dp(3), 0, dp(3));
            LinearLayout card = new LinearLayout(MainActivity.this);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(7), dp(5), dp(7), dp(5));
            actionBackground(card, SURFACE, 11);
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
            card.addView(cover, new LayoutParams(dp(38), dp(51)));

            LinearLayout labels = column();
            labels.setPadding(dp(9), 0, dp(5), 0);
            title = text(MainActivity.this, "", 15, TEXT, true);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(title);
            details = text(MainActivity.this, "", 13, MUTED, false);
            details.setMaxLines(1);
            details.setEllipsize(TextUtils.TruncateAt.END);
            add(labels, details, 1);
            status = text(MainActivity.this, "", 12, ACCENT, false);
            status.setMaxLines(2);
            status.setEllipsize(TextUtils.TruncateAt.END);
            add(labels, status, 1);
            card.addView(labels, new LayoutParams(0, WRAP, 1));
            downloadAction = button(MainActivity.this, "", false);
            downloadAction.setFocusable(false);
            downloadAction.setTextSize(12);
            downloadAction.setMaxWidth(dp(92));
            downloadAction.setPadding(dp(8), 0, dp(8), 0);
            downloadAction.setTextColor(ACCENT);
            actionBackground(downloadAction, BACKGROUND, 10);
            card.addView(downloadAction, new LayoutParams(WRAP, WRAP));
        }

        void bind(String name, String detail, long progress, boolean watched) {
            title.setText(name);
            details.setText(detail);
            details.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
            history = watched ? "Watched" : progress > 0 ? "Resume at " + PlayerActivity.formatTime(progress) : "";
        }

        void setDownloadAction(String downloadStatus, String action, Runnable run) {
            String summary = history.isEmpty() ? downloadStatus : downloadStatus.isEmpty() ? history : history + " · " + downloadStatus;
            status.setText(summary);
            status.setVisibility(summary.isEmpty() ? View.GONE : View.VISIBLE);
            downloadAction.setText(action);
            downloadAction.setContentDescription(action + " " + title.getText());
            downloadAction.setOnClickListener(view -> run.run());
        }
    }
}
