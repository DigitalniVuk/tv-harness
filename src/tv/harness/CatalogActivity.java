package tv.harness;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.util.LruCache;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/** Native, remote-first catalog. HTML/JSON is parsed as data; only playback opens WebView. */
public final class CatalogActivity extends Activity {
    private static final int BG = Color.rgb(10, 12, 18);
    private static final int PANEL = Color.rgb(20, 25, 36);
    private static final int CARD = Color.rgb(26, 31, 43);
    private static final int ACCENT = Color.rgb(126, 91, 242);
    private static final int FOCUS = Color.rgb(83, 184, 255);
    private static final int WHITE = Color.rgb(244, 246, 250);
    private static final int MUTED = Color.rgb(169, 180, 198);
    private static final int MAX_CARDS = 40;

    private final ExecutorService network = Executors.newFixedThreadPool(4);
    private final ExecutorService imageWorkers = Executors.newFixedThreadPool(4);
    private final LruCache<String, Bitmap> images = new LruCache<String, Bitmap>(16 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount() / 1024);
        }
    };
    private final Map<String, List<WeakReference<ImageView>>> pendingImageTargets = new HashMap<>();
    private final java.util.Map<String, List<CatalogItem>> tabItems = new java.util.LinkedHashMap<>();
    private final List<CatalogItem> categoryItems = new ArrayList<>();
    private final List<CatalogItem> searchResults = new ArrayList<>();
    private final List<CatalogCategory> genres = new ArrayList<>();
    private LinearLayout content;
    private TextView status;
    private View firstContentFocus;
    private final List<TextView> navTabs = new ArrayList<>();
    private String mode = "home";
    private String activeCategory;
    private String lastQuery = "";
    private int generation;
    private int lastHistoryVersion = -1;

    @Override
    public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        lastHistoryVersion = WatchHistoryStore.version();
        createScreen();
        loadCatalog();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!SiteConfig.ENABLE_WATCH_HISTORY) return;
        int ver = WatchHistoryStore.version();
        if (ver != lastHistoryVersion) {
            lastHistoryVersion = ver;
            if ("home".equals(mode) || "recent".equals(mode)) {
                render();
            }
        }
    }

    private void createScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(28), dp(8), dp(28), dp(8));
        top.setBackgroundColor(PANEL);

        TextView brand = new TextView(this);
        brand.setText(SiteConfig.DISPLAY_NAME);
        brand.setTextColor(WHITE);
        brand.setTextSize(24);
        brand.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        brand.setSingleLine(true);
        LinearLayout.LayoutParams brandParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brandParams.rightMargin = dp(20);
        top.addView(brand, brandParams);

        HorizontalScrollView tabScroll = new HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        tabScroll.setFillViewport(true);

        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        boolean insertedRecent = false;
        for (SiteConfig.Tab t : SiteConfig.TABS) {
            tabRow.addView(tab(t.label, t.id, () -> { mode = t.id; render(); }), tabParams());
            if (!insertedRecent && "home".equals(t.id) && SiteConfig.ENABLE_WATCH_HISTORY) {
                tabRow.addView(tab("RECENT", "recent", () -> { mode = "recent"; render(); }), tabParams());
                insertedRecent = true;
            }
        }
        if (!insertedRecent && SiteConfig.ENABLE_WATCH_HISTORY) {
            tabRow.addView(tab("RECENT", "recent", () -> { mode = "recent"; render(); }), tabParams());
        }
        if (SiteConfig.SEARCH_API_PATH_TEMPLATE != null
                && !SiteConfig.SEARCH_API_PATH_TEMPLATE.isEmpty()) {
            tabRow.addView(tab("SEARCH", "search", () -> { mode = "search"; render(); }), tabParams());
        }
        TextView refreshBtn = tab("REFRESH", null, this::loadCatalog);
        refreshBtn.setContentDescription("Refresh catalogue listings");
        tabRow.addView(refreshBtn, tabParams());

        tabScroll.addView(tabRow, new HorizontalScrollView.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        top.addView(tabScroll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
        root.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(72)));

        status = text("Loading…", 15, MUTED, false);
        status.setPadding(dp(30), dp(10), dp(30), dp(6));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(status, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(4), 0, dp(28));
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        TextView hint = text("ARROWS BROWSE   •   OK SELECT   •   BACK RETURNS", 12, MUTED, false);
        hint.setGravity(Gravity.CENTER_VERTICAL);
        hint.setPadding(dp(30), 0, dp(30), 0);
        root.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(32)));
        setContentView(root);
    }

    private LinearLayout.LayoutParams tabParams() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        p.leftMargin = dp(8);
        return p;
    }

    private TextView tab(String label, String tabMode, Runnable click) {
        TextView v = text(label, 12, WHITE, true);
        v.setGravity(Gravity.CENTER);
        v.setSingleLine(true);
        v.setMinWidth(dp(68));
        v.setPadding(dp(12), 0, dp(12), 0);
        v.setFocusable(true);
        v.setOnClickListener(view -> click.run());
        if (tabMode != null) {
            v.setTag(tabMode);
            navTabs.add(v);
        }
        v.setBackground(buttonBackground(Color.rgb(41, 45, 58), ACCENT));
        return v;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(color);
        v.setTextSize(size);
        if (bold) v.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return v;
    }

    private StateListDrawable buttonBackground(int normalColor, int selectedColor) {
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(normalColor);
        normal.setCornerRadius(dp(12));
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(selectedColor);
        focused.setCornerRadius(dp(12));
        focused.setStroke(dp(3), FOCUS);
        GradientDrawable selected = new GradientDrawable();
        selected.setColor(Color.rgb(55, 45, 85));
        selected.setCornerRadius(dp(12));
        selected.setStroke(dp(2), ACCENT);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{android.R.attr.state_pressed}, focused);
        states.addState(new int[]{android.R.attr.state_selected}, selected);
        states.addState(new int[]{}, normal);
        return states;
    }

    private void loadCatalog() {
        final int request = ++generation;
        mode = "home";
        activeCategory = null;
        images.evictAll();
        CatalogScraper.resetCacheNotice();
        showLoading("Loading listings…");

        final ConcurrentHashMap<String, List<CatalogItem>> tabResults = new ConcurrentHashMap<>();
        final List<CatalogCategory> genreList = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<String> firstError = new AtomicReference<>();
        List<CompletableFuture<Void>> futures = new ArrayList<>();

        for (SiteConfig.Tab t : SiteConfig.TABS) {
            if (t.path == null) continue;
            final String tabId = t.id;
            final String tabPath = t.path;
            final String tabMediaType = t.mediaType;
            futures.add(CompletableFuture.runAsync(() -> {
                try {
                    tabResults.put(tabId, CatalogScraper.fetchItems(tabPath, tabMediaType));
                } catch (Exception e) {
                    firstError.compareAndSet(null, message(e));
                }
            }, network));
        }

        futures.add(CompletableFuture.runAsync(() -> {
            try {
                genreList.addAll(CatalogScraper.fetchCategories());
            } catch (Exception e) {
                firstError.compareAndSet(null, message(e));
            }
        }, network));

        CompletableFuture<?>[] futuresArray = futures.toArray(new CompletableFuture<?>[0]);
        CompletableFuture.allOf(futuresArray)
                .thenRun(() -> {
                    final java.util.Map<String, List<CatalogItem>> fetched = new java.util.LinkedHashMap<>();
                    for (SiteConfig.Tab t : SiteConfig.TABS) {
                        if (t.path == null) continue;
                        List<CatalogItem> items = tabResults.get(t.id);
                        if (items != null) fetched.put(t.id, items);
                    }

                    final java.util.Map<String, List<CatalogItem>> r = fetched;
                    final List<CatalogCategory> g = new ArrayList<>(genreList);
                    final String problem = firstError.get();

                    runOnUiThread(() -> {
                        if (isFinishing() || request != generation) return;
                        tabItems.clear(); tabItems.putAll(r);
                        genres.clear(); genres.addAll(g);
                        render();
                        boolean everythingEmpty = genres.isEmpty();
                        if (everythingEmpty) {
                            for (List<CatalogItem> list : tabItems.values()) {
                                if (!list.isEmpty()) { everythingEmpty = false; break; }
                            }
                        }
                        if (everythingEmpty && problem != null) {
                            status.setText("Could not load the catalog. Check the connection and tap REFRESH.");
                        } else if (CatalogScraper.wasServedFromCache()) {
                            int total = 0;
                            for (List<CatalogItem> list : tabItems.values()) total += list.size();
                            status.setText("Showing cached listings (" + total + " titles)  ·  Tap REFRESH to reconnect");
                        } else if (problem != null) {
                            status.setText("Some lists could not refresh. Tap REFRESH to try again.");
                        } else {
                            int total = 0;
                            for (List<CatalogItem> list : tabItems.values()) total += list.size();
                            status.setText("Updated just now  ·  " + total + " titles  ·  " + genres.size() + " categories");
                        }
                    });
                });
    }

    private String message(Exception e) {
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m;
    }

    private SiteConfig.Tab findTab(String id) {
        for (SiteConfig.Tab t : SiteConfig.TABS) {
            if (t.id.equals(id)) return t;
        }
        return null;
    }

    private void updateNavTabs() {
        for (TextView tab : navTabs) {
            String tabMode = (String) tab.getTag();
            boolean isSelected = mode.equals(tabMode) || ("category".equals(mode) && "genres".equals(tabMode));
            tab.setSelected(isSelected);
            tab.setContentDescription(tab.getText() + (isSelected ? ", current tab" : ", tab"));
        }
    }

    private void render() {
        updateNavTabs();
        content.removeAllViews();
        firstContentFocus = null;
        if ("recent".equals(mode)) {
            addRecentUi();
        } else if ("search".equals(mode)) {
            status.setText(lastQuery.isEmpty() ? "Search movies and TV shows" : ("Results for \"" + lastQuery + "\""));
            addSearchUi();
        } else if ("genres".equals(mode)) {
            status.setText("Choose a category");
            addGenreGrid();
        } else if ("category".equals(mode)) {
            status.setText(activeCategory == null ? "Titles by category" : activeCategory);
            addSection(activeCategory == null ? "TITLES" : activeCategory.toUpperCase(), categoryItems);
        } else if (!"home".equals(mode)) {
            SiteConfig.Tab tab = findTab(mode);
            status.setText(tab == null ? "Titles" : tab.label);
            List<CatalogItem> items = tabItems.get(mode);
            addSection(tab == null ? mode : tab.label.toUpperCase(),
                    items == null ? Collections.<CatalogItem>emptyList() : items);
        } else {
            boolean anyItems = false;
            if (SiteConfig.ENABLE_WATCH_HISTORY) {
                List<WatchHistoryStore.Entry> cw = WatchHistoryStore.getContinueWatching();
                if (!cw.isEmpty()) {
                    anyItems = true;
                    addHistorySection("CONTINUE WATCHING", cw, true);
                }
            }
            for (SiteConfig.Tab t : SiteConfig.TABS) {
                List<CatalogItem> items = tabItems.get(t.id);
                if (items != null && !items.isEmpty()) anyItems = true;
            }
            status.setText(anyItems ? "Choose a title to watch" : "Loading…");
            for (SiteConfig.Tab t : SiteConfig.TABS) {
                List<CatalogItem> items = tabItems.get(t.id);
                if (items != null) addSection(t.label.toUpperCase(), items);
            }
            addGenreStrip();
        }
        if (content.getChildCount() == 0 && "genres".equals(mode)) {
            status.setText("Category list is unavailable. Tap REFRESH to try again.");
        } else if (content.getChildCount() == 0 && !"genres".equals(mode)
                && !"search".equals(mode) && !"recent".equals(mode)) {
            addEmptyState();
        }
        View focus = firstContentFocus;
        if (focus != null) focus.post(() -> {
            if (focus.getParent() != null) focus.requestFocus();
        });
    }

    private void addRecentUi() {
        List<WatchHistoryStore.Entry> cw = WatchHistoryStore.getContinueWatching();
        List<WatchHistoryStore.Entry> recent = WatchHistoryStore.getRecentlyWatched();
        if (recent.isEmpty()) {
            status.setText("No watch history yet");
            LinearLayout empty = new LinearLayout(this);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(32), dp(64), dp(32), dp(64));
            TextView msg = text("Play a movie or TV show to see Continue Watching and Recently Watched here.", 16, MUTED, false);
            msg.setGravity(Gravity.CENTER);
            empty.addView(msg);
            content.addView(empty, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return;
        }

        status.setText("Continue Watching (" + cw.size() + ")  ·  Recently Watched (" + recent.size() + ")");
        if (!cw.isEmpty()) {
            addHistorySection("CONTINUE WATCHING", cw, true);
        }
        addHistorySection("RECENTLY WATCHED", recent, false);

        LinearLayout footerRow = new LinearLayout(this);
        footerRow.setOrientation(LinearLayout.HORIZONTAL);
        footerRow.setPadding(dp(30), dp(12), dp(30), dp(12));
        TextView clearBtn = text("CLEAR WATCH HISTORY", 13, WHITE, true);
        clearBtn.setGravity(Gravity.CENTER);
        clearBtn.setPadding(dp(18), 0, dp(18), 0);
        clearBtn.setFocusable(true);
        clearBtn.setBackground(buttonBackground(Color.rgb(65, 34, 44), Color.rgb(175, 48, 68)));
        clearBtn.setOnClickListener(v -> {
            WatchHistoryStore.clearAll();
            lastHistoryVersion = WatchHistoryStore.version();
            Toast.makeText(this, "Watch history cleared", Toast.LENGTH_SHORT).show();
            render();
        });
        footerRow.addView(clearBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)));
        content.addView(footerRow);
    }

    private void addHistorySection(String heading, List<WatchHistoryStore.Entry> entries, boolean continueMode) {
        if (entries.isEmpty()) return;
        TextView title = text(heading, 17, WHITE, true);
        title.setPadding(dp(30), dp(10), dp(30), dp(8));
        content.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        HorizontalScrollView row = new HorizontalScrollView(this);
        row.setHorizontalScrollBarEnabled(false);
        row.setOverScrollMode(View.OVER_SCROLL_NEVER);
        row.setClipChildren(false);
        row.setClipToPadding(false);
        row.setPadding(dp(26), dp(6), dp(26), dp(12));
        LinearLayout cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.HORIZONTAL);
        cards.setClipChildren(false);
        cards.setClipToPadding(false);
        int count = Math.min(MAX_CARDS, entries.size());
        for (int i = 0; i < count; i++) {
            View tile = historyCard(entries.get(i), continueMode, i < 8);
            if (firstContentFocus == null) firstContentFocus = tile;
            cards.addView(tile, cardParams(false));
        }
        row.addView(cards, new HorizontalScrollView.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(348)));
    }

    private View historyCard(WatchHistoryStore.Entry entry, boolean continueMode, boolean preload) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(true);
        card.setClipToOutline(true);
        card.setBackground(buttonBackground(CARD, Color.rgb(45, 39, 75)));

        FrameLayout posterWrap = new FrameLayout(this);
        ImageView poster = new ImageView(this);
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        poster.setBackgroundColor(Color.rgb(38, 44, 58));
        poster.setTag(entry.posterUrl);
        posterWrap.addView(poster, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Overlaid watch progress bar at bottom of poster
        float frac = entry.progressFraction();
        if (frac > 0f) {
            LinearLayout track = new LinearLayout(this);
            track.setOrientation(LinearLayout.HORIZONTAL);
            track.setBackgroundColor(Color.argb(170, 10, 12, 18));
            float clamped = Math.max(0.04f, Math.min(1.0f, frac));
            View fill = new View(this);
            fill.setBackgroundColor(entry.completed ? Color.rgb(66, 214, 140) : FOCUS);
            track.addView(fill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, clamped));
            if (clamped < 1.0f) {
                track.addView(new View(this), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f - clamped));
            }
            posterWrap.addView(track, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(5), Gravity.BOTTOM));
        }

        card.addView(posterWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(246)));

        card.setOnFocusChangeListener((v, focused) -> {
            v.animate().scaleX(focused ? 1.04f : 1f).scaleY(focused ? 1.04f : 1f)
                    .setDuration(110).start();
            if (focused) loadPoster(entry.posterUrl, poster);
        });
        card.setOnClickListener(v -> open(entry.toCatalogItem()));

        TextView name = text(entry.title, 14, WHITE, true);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setPadding(dp(10), dp(8), dp(10), 0);
        card.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));

        String sub = entry.cardSubtitle(continueMode);
        TextView meta = text(sub, 11, continueMode ? FOCUS : MUTED, continueMode);
        meta.setMaxLines(1);
        meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
        meta.setPadding(dp(10), dp(2), dp(10), dp(6));
        card.addView(meta, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(26)));

        if (preload) loadPoster(entry.posterUrl, poster);
        card.setContentDescription(entry.title + ", " + sub);
        return card;
    }

    private void addSearchUi() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(30), dp(2), dp(30), dp(4));

        EditText input = new EditText(this);
        input.setText(lastQuery);
        input.setHint("Type movie or show title…");
        input.setHintTextColor(MUTED);
        input.setTextColor(WHITE);
        input.setTextSize(15);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(CARD);
        inputBg.setCornerRadius(dp(10));
        inputBg.setStroke(dp(2), ACCENT);
        input.setBackground(inputBg);
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_ACTION_GO
                    || (event != null && event.getAction() == KeyEvent.ACTION_DOWN
                    && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    || event.getKeyCode() == KeyEvent.KEYCODE_DPAD_CENTER))) {
                hideKeyboard(v);
                runSearch(input.getText().toString());
                return true;
            }
            return false;
        });

        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(dp(440), dp(44));
        inputLp.rightMargin = dp(12);
        bar.addView(input, inputLp);

        TextView go = text("SEARCH", 14, WHITE, true);
        go.setGravity(Gravity.CENTER);
        go.setFocusable(true);
        go.setBackground(buttonBackground(Color.rgb(55, 45, 95), ACCENT));
        go.setOnClickListener(v -> {
            hideKeyboard(input);
            runSearch(input.getText().toString());
        });
        bar.addView(go, new LinearLayout.LayoutParams(dp(120), dp(44)));

        content.addView(bar);

        if (!searchResults.isEmpty()) {
            addSection("SEARCH RESULTS", searchResults, true);
        }
        if (firstContentFocus == null) firstContentFocus = input;
    }

    private void hideKeyboard(View v) {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && v != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        } catch (Exception ignored) {
        }
    }

    private void runSearch(String query) {
        final String clean = query == null ? "" : query.trim();
        if (clean.isEmpty()) return;
        lastQuery = clean;
        final int request = ++generation;
        status.setText("Searching for \"" + clean + "\"…");
        network.execute(() -> {
            List<CatalogItem> items;
            String err = null;
            try {
                items = CatalogScraper.searchItems(clean);
            } catch (Exception e) {
                items = Collections.emptyList();
                err = message(e);
            }
            final List<CatalogItem> found = items;
            final String problem = err;
            runOnUiThread(() -> {
                if (isFinishing() || request != generation) return;
                searchResults.clear();
                searchResults.addAll(found);
                render();
                if (found.isEmpty()) {
                    status.setText(problem != null ? "Search failed. Try again." : "No results for \"" + clean + "\"");
                } else {
                    status.setText("Found " + found.size() + " titles for \"" + clean + "\"");
                }
            });
        });
    }

    private void addSection(String heading, List<CatalogItem> all) {
        addSection(heading, all, false);
    }

    private void addSection(String heading, List<CatalogItem> all, boolean compact) {
        if (all.isEmpty()) return;
        TextView title = text(heading, compact ? 15 : 17, WHITE, true);
        title.setPadding(dp(30), dp(compact ? 6 : 10), dp(30), dp(compact ? 4 : 8));
        content.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        HorizontalScrollView row = new HorizontalScrollView(this);
        row.setHorizontalScrollBarEnabled(false);
        row.setOverScrollMode(View.OVER_SCROLL_NEVER);
        row.setClipChildren(false);
        row.setClipToPadding(false);
        row.setPadding(dp(26), dp(compact ? 4 : 6), dp(26), dp(compact ? 8 : 12));
        LinearLayout cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.HORIZONTAL);
        cards.setClipChildren(false);
        cards.setClipToPadding(false);
        int count = Math.min(MAX_CARDS, all.size());
        for (int i = 0; i < count; i++) {
            View tile = card(all.get(i), i < 8, compact);
            if (firstContentFocus == null) firstContentFocus = tile;
            cards.addView(tile, cardParams(compact));
        }
        row.addView(cards, new HorizontalScrollView.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(compact ? 290 : 348)));
    }

    private LinearLayout.LayoutParams cardParams(boolean compact) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                dp(compact ? 172 : 194), dp(compact ? 272 : 324));
        p.rightMargin = dp(14);
        return p;
    }

    private View card(CatalogItem item, boolean preload, boolean compact) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(true);
        card.setClipToOutline(true);
        card.setBackground(buttonBackground(CARD, Color.rgb(45, 39, 75)));
        ImageView poster = new ImageView(this);
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        poster.setBackgroundColor(Color.rgb(38, 44, 58));
        poster.setTag(item.posterUrl);
        card.addView(poster, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(compact ? 198 : 246)));
        card.setOnFocusChangeListener((v, focused) -> {
            v.animate().scaleX(focused ? 1.04f : 1f).scaleY(focused ? 1.04f : 1f)
                    .setDuration(110).start();
            if (focused) loadPoster(item.posterUrl, poster);
        });
        card.setOnClickListener(v -> open(item));
        TextView name = text(item.title, compact ? 13 : 14, WHITE, true);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setPadding(dp(10), dp(compact ? 6 : 8), dp(10), 0);
        card.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(compact ? 42 : 46)));
        TextView meta = text(item.details, 11, MUTED, false);
        meta.setMaxLines(1);
        meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
        meta.setPadding(dp(10), dp(2), dp(10), dp(compact ? 4 : 6));
        card.addView(meta, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(compact ? 24 : 26)));
        if (preload) loadPoster(item.posterUrl, poster);
        card.setContentDescription(item.title + ", " + item.details);
        return card;
    }

    private void loadPoster(String url, ImageView target) {
        if (url == null || target == null) return;
        boolean allowed = false;
        for (String prefix : SiteConfig.ALLOWED_IMAGE_PREFIXES) {
            if (url.startsWith(prefix)) { allowed = true; break; }
        }
        if (!allowed) return;
        Bitmap cached = images.get(url);
        if (cached != null) {
            target.setImageBitmap(cached);
            return;
        }
        boolean startDownload = false;
        synchronized (pendingImageTargets) {
            // Re-check cache inside lock to avoid racing a just-finished worker
            Bitmap cachedNow = images.get(url);
            if (cachedNow != null) {
                target.setImageBitmap(cachedNow);
                return;
            }
            List<WeakReference<ImageView>> waiters = pendingImageTargets.get(url);
            if (waiters == null) {
                waiters = new ArrayList<>();
                pendingImageTargets.put(url, waiters);
                startDownload = true;
            }
            waiters.add(new WeakReference<>(target));
        }
        if (!startDownload) return;
        imageWorkers.execute(() -> {
            Bitmap decoded = downloadBitmapWithFallback(url, 1);
            List<WeakReference<ImageView>> waiters;
            synchronized (pendingImageTargets) {
                if (decoded != null) images.put(url, decoded);
                waiters = pendingImageTargets.remove(url);
            }
            if (decoded != null && waiters != null) {
                final Bitmap bmp = decoded;
                final List<WeakReference<ImageView>> targets = waiters;
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    for (WeakReference<ImageView> ref : targets) {
                        ImageView iv = ref.get();
                        if (iv != null && url.equals(iv.getTag())) {
                            iv.setImageBitmap(bmp);
                        }
                    }
                });
            }
        });
    }

    static Bitmap downloadBitmapWithFallback(String url, int sampleSize) {
        Bitmap bmp = downloadBitmapOnce(url, sampleSize);
        if (bmp != null) return bmp;
        String tmpl = SiteConfig.POSTER_FALLBACK_TEMPLATE;
        if (tmpl != null && !tmpl.isEmpty() && !url.startsWith(tmpl.substring(0, Math.min(tmpl.length(), 16)))) {
            try {
                String fallbackUrl = tmpl.replace("{encoded_url}", URLEncoder.encode(url, "UTF-8"));
                return downloadBitmapOnce(fallbackUrl, sampleSize);
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static Bitmap downloadBitmapOnce(String url, int sampleSize) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setUseCaches(false);
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(9000);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("User-Agent", SiteConfig.USER_AGENT);
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (InputStream in = connection.getInputStream()) {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = sampleSize;
                return BitmapFactory.decodeStream(in, null, options);
            }
        } catch (Exception ignored) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void addGenreStrip() {
        if (genres.isEmpty()) return;
        TextView heading = text("BROWSE BY CATEGORY", 17, WHITE, true);
        heading.setPadding(dp(30), dp(14), dp(30), dp(8));
        content.addView(heading);
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setPadding(dp(26), dp(4), dp(26), dp(12));
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < Math.min(12, genres.size()); i++) {
            row.addView(genreButton(genres.get(i)), genreParams());
        }
        scroll.addView(row);
        content.addView(scroll);
    }

    private void addGenreGrid() {
        if (genres.isEmpty()) return;
        LinearLayout line = null;
        int columns = 4;
        for (int i = 0; i < genres.size(); i++) {
            if (i % columns == 0) {
                line = new LinearLayout(this);
                line.setPadding(dp(26), dp(8), dp(26), dp(8));
                content.addView(line);
            }
            View button = genreButton(genres.get(i));
            if (firstContentFocus == null) firstContentFocus = button;
            line.addView(button, genreParams());
        }
    }

    private LinearLayout.LayoutParams genreParams() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(205), dp(58));
        p.rightMargin = dp(12);
        return p;
    }

    private TextView genreButton(CatalogCategory genre) {
        TextView button = text(genre.title, 15, WHITE, true);
        button.setGravity(Gravity.CENTER);
        button.setFocusable(true);
        button.setContentDescription("Category: " + genre.title + ", browse titles");
        button.setOnFocusChangeListener((v, focused) ->
                v.animate().scaleX(focused ? 1.05f : 1f).scaleY(focused ? 1.05f : 1f)
                        .setDuration(110).start());
        button.setOnClickListener(v -> loadGenre(genre));
        button.setBackground(buttonBackground(CARD, ACCENT));
        return button;
    }

    private void loadGenre(CatalogCategory genre) {
        final int request = ++generation;
        mode = "category";
        activeCategory = genre.title;
        showLoading("Loading " + genre.title + "…");
        network.execute(() -> {
            List<CatalogItem> items;
            String error = null;
            try { items = CatalogScraper.fetchItems(genre.path, "movie"); }
            catch (Exception e) { items = Collections.emptyList(); error = message(e); }
            final List<CatalogItem> found = items;
            final String problem = error;
            runOnUiThread(() -> {
                if (isFinishing() || request != generation) return;
                categoryItems.clear();
                categoryItems.addAll(found);
                render();
                if (found.isEmpty() && problem != null) {
                    status.setText("Could not load this category. Press GENRES to choose another.");
                }
            });
        });
    }

    private void open(CatalogItem item) {
        Class<?> target = SiteConfig.SHOW_DETAIL_SCREEN ? DetailActivity.class : WatchActivity.class;
        Intent intent = new Intent(this, target);
        intent.putExtra("url", item.watchUrl);
        intent.putExtra("title", item.title);
        intent.putExtra("mediaId", item.mediaId);
        intent.putExtra("mediaType", item.mediaType);
        intent.putExtra("posterUrl", item.posterUrl);
        intent.putExtra("backdropUrl", item.backdropUrl);
        intent.putExtra("overview", item.overview);
        intent.putExtra("details", item.details);
        intent.putExtra("year", item.year);
        intent.putExtra("rating", item.rating);
        startActivity(intent);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if ("category".equals(mode)) {
                mode = "genres";
                render();
                return true;
            }
            if (!"home".equals(mode)) {
                mode = "home";
                render();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        generation++;
        network.shutdownNow();
        imageWorkers.shutdownNow();
        super.onDestroy();
    }

    private void showLoading(String message) {
        status.setText(message);
        content.removeAllViews();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(32), dp(80), dp(32), dp(80));

        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminate(true);
        spinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        spinner.setContentDescription(message);
        box.addView(spinner, new LinearLayout.LayoutParams(dp(48), dp(48)));

        TextView label = text(message, 16, MUTED, false);
        label.setGravity(Gravity.CENTER);
        label.setPadding(0, dp(16), 0, 0);
        box.addView(label);

        content.addView(box, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void addEmptyState() {
        LinearLayout empty = new LinearLayout(this);
        empty.setOrientation(LinearLayout.VERTICAL);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(32), dp(48), dp(32), dp(48));

        TextView msg = text("No titles available right now", 18, MUTED, false);
        msg.setGravity(Gravity.CENTER);
        empty.addView(msg);

        TextView retry = text("RETRY", 14, WHITE, true);
        retry.setGravity(Gravity.CENTER);
        retry.setFocusable(true);
        retry.setContentDescription("Retry loading catalog");
        retry.setOnClickListener(v -> loadCatalog());
        retry.setBackground(buttonBackground(Color.rgb(41, 45, 58), ACCENT));
        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(dp(140), dp(48));
        btnParams.topMargin = dp(18);
        empty.addView(retry, btnParams);

        if (firstContentFocus == null) {
            firstContentFocus = retry;
        }
        content.addView(empty, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
