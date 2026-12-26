package me.hapke.inkside;

import android.content.ClipData;
import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Workspace file tree as a full-height sidebar panel (same role as the chat sidebar).
 * Remembers expanded paths and scroll position across opens.
 */
final class FolderExplorerView extends FrameLayout {
    interface Listener {
        void onOpenFile(String path);

        /** Open a PDF as the main page document (not a canvas card). */
        void onOpenPdfDocument(String path);

        /** Open a .viz pointer as a rendered visualization (never as source). */
        void onOpenViz(String path);

        void onAddImageToCanvas(String path);

        /** Create a new blank PDF in the workspace. */
        void onCreatePdfDocument();

        void onDismiss();

        /** A file or folder moved/renamed ({@code to} set) or was deleted ({@code to} null). */
        default void onPathChanged(String from, String to) {}

        /** A file operation succeeded: other file views (All Projects) should reload. */
        default void onFilesMutated() {}

        default void onExplorerMessage(String message) {}

        /** Deleted: say so and offer to undo it. {@code trashed}: where the trash has it. */
        default void onDeletedNotice(String path, String trashed) {}

        /** Pick files on the tablet and upload them into this workspace folder. */
        default void onUploadInto(String dir) {}

        /** Upload, then give the files to the chat as a "reference" or a learning "goal". */
        default void onUploadAs(String dir, String role) {}

        /** Take a photo and save it into this workspace folder. */
        default void onCameraInto(String dir) {}

        /** Pick photos from the gallery and save them into this workspace folder. */
        default void onGalleryInto(String dir) {}

        /** Print this PDF for the Neo smartpen (NeoPen); null-op where it is not there. */
        default void onPrintForNeoPen(String path) {}

        /** Whether "Print for NeoPen" is offered (the NeoPen extension is installed). */
        default boolean neoPenAvailable() {
            return false;
        }

        /** Save this workspace file to the tablet's Downloads. */
        default void onDownloadFile(String path) {}

        /** Save a file or a whole folder to the tablet's Downloads. */
        default void onDownload(String path, boolean isDir) {
            if (!isDir) onDownloadFile(path);
        }

        /** Hand this workspace file to the chat as a "reference" or a learning "goal". */
        default void onUseInChat(String path, String role) {}

        /** The list was pulled down past its top: sync, then {@code done} (main thread, once). */
        default void onPullToSync(Runnable done) {
            done.run();
        }

        /** Mention this file or folder in the next chat message (long-press, or a drop on the chat). */
        default void onAddToChat(String path, boolean isDir) {}

        /** A quick note from the Inbox section, to go on the open page as a text box. */
        default void onPlaceQuickNote(String text) {}

        /** Put this .viz on the open page as a live element (moves and resizes like an image). */
        default void onPlaceViz(String path) {}

        /** The file on screen (editor file, else the page's document), highlighted in the list. */
        default String currentPath() {
            return null;
        }
    }

    // One spacing scale for every row: file rows, section labels, search results and the Inbox
    // (QuickNotesInbox uses the same numbers). The list sits LIST_INSET in from the panel edges,
    // so a row's pressed / current highlight is a rounded shape that does not touch them; the
    // header and the search field line up with the rows' icons (EDGE = LIST_INSET + ROW_PAD).
    static final int LIST_INSET = MainActivity.SPACE_SM;
    static final int ROW_PAD = MainActivity.SPACE_LG;
    static final int EDGE = LIST_INSET + ROW_PAD;
    static final int ROW_ICON = 18;
    static final int ROW_GAP = MainActivity.SPACE_LG;
    static final int ROW_MIN_H = 36;
    /**
     * A row's highlight follows the panel it sits in: concentric with the panel's rounded
     * corner (corner minus the list inset, at most half a row, so a pill), phone and tablet alike.
     */
    static int rowCornerPx(Context ctx) {
        float d = ctx.getResources().getDisplayMetrics().density;
        int r = Math.min(MainActivity.CHAT_BG_CORNER - LIST_INSET, ROW_MIN_H / 2);
        return Math.round(r * d);
    }
    static final int ROW_TEXT_SP = 13;
    static final int ROW_SUB_SP = 11;
    static final int INDENT = 14;
    /** Recent files shown above the tree. */
    private static final int RECENT_SHOWN = 5;
    /** Search results shown at most, and files indexed at most (a runaway folder stops there). */
    private static final int SEARCH_SHOWN = 60;
    private static final int INDEX_MAX = 6000;

    /** Explorer clipboard: one item, cut or copied, pasted into a folder. */
    private static String clipPath;
    private static boolean clipCut;

    /** Persists across popup open/close and app sessions. */
    private static final Set<String> EXPANDED = new HashSet<>();
    private static int savedScrollY;
    private static boolean prefsLoaded;
    /** Sections folded shut (inbox, recent, shared, project, viz); kept like EXPANDED. */
    private static final Set<String> COLLAPSED_SECTIONS = new HashSet<>();

    static {
        EXPANDED.add(".");
    }

    static void ensurePrefsLoaded(Context ctx) {
        if (prefsLoaded || ctx == null) return;
        prefsLoaded = true;
        try {
            android.content.SharedPreferences sp =
                    ctx.getApplicationContext().getSharedPreferences("folder_ui", Context.MODE_PRIVATE);
            savedScrollY = Math.max(0, sp.getInt("scrollY", 0));
            COLLAPSED_SECTIONS.clear();
            String folded = sp.getString("collapsedSections", "");
            if (folded != null) {
                for (String k : folded.split("\n")) if (!k.isEmpty()) COLLAPSED_SECTIONS.add(k);
            }
            String joined = sp.getString("expanded", ".");
            EXPANDED.clear();
            EXPANDED.add(".");
            if (joined != null) {
                for (String p : joined.split("\n")) {
                    String key = normalizeKey(p);
                    if (!key.isEmpty()) EXPANDED.add(key);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void persistPrefs() {
        try {
            android.content.SharedPreferences sp =
                    getContext().getApplicationContext().getSharedPreferences("folder_ui", Context.MODE_PRIVATE);
            StringBuilder sb = new StringBuilder();
            for (String p : EXPANDED) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(p);
            }
            sp.edit().putString("expanded", sb.toString()).putInt("scrollY", savedScrollY)
                    .putString("collapsedSections", String.join("\n", COLLAPSED_SECTIONS)).apply();
        } catch (Exception ignored) {
        }
    }

    static org.json.JSONObject exportUiState() {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (String p : EXPANDED) arr.put(p);
            o.put("expanded", arr);
            o.put("scrollY", savedScrollY);
        } catch (Exception ignored) {
        }
        return o;
    }

    static void importUiState(org.json.JSONObject o) {
        if (o == null) return;
        EXPANDED.clear();
        EXPANDED.add(".");
        org.json.JSONArray arr = o.optJSONArray("expanded");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String p = arr.optString(i, null);
                if (p != null && !p.isEmpty()) EXPANDED.add(normalizeKey(p));
            }
        }
        savedScrollY = Math.max(0, o.optInt("scrollY", 0));
        prefsLoaded = true;
    }

    private final Workspace workspace;
    private final Listener listener;
    private final LinearLayout treeList;
    private final ScrollView scroll;
    private final TextView statusLabel;
    private final TextView titleView;
    private final ImageView rootIcon;
    /** "+ New" in the header: opens the PDF / folder / upload menu, as in All Projects. */
    private final LinearLayout newButton;
    private final ImageView newIcon;
    private final TextView newLabel;
    /** The open menu: a click-catcher over the panel and the option pills under the button. */
    private View newScrim;
    private LinearLayout newMenu;
    private final List<View> newOptions = new ArrayList<>();
    private boolean newMenuOpen;
    private final View headerDivider;
    private final LinearLayout header;
    private final Map<String, Node> nodesByPath = new HashMap<>();
    /** Quick notes (Shared/Quick notes.md) above everything else, while there are any. */
    private final QuickNotesInbox inbox;
    private Node root;
    private int pendingLoads;

    /** Active project root (workspace-relative). Null = whole workspace (legacy). */
    private String projectPath = ".";
    private String projectName = "Workspace";
    private final List<BridgeClient.LibraryEntry> sharedFiles = new ArrayList<>();
    /** The workspace's visualizations/*.viz pointers, shown under the project. */
    private final List<BridgeClient.LibraryEntry> vizFiles = new ArrayList<>();

    /** "Search files": filters every file of the project (and Shared), not just the open folders. */
    private final LinearLayout searchBox;
    private final android.widget.EditText searchInput;
    private final ImageView searchIcon;
    private final ImageView searchClear;
    private String searchQuery = "";
    /** Every file under the project and Shared: {path, name}. Built on the first search. */
    private final List<String[]> searchIndex = new ArrayList<>();
    private boolean indexReady;
    private int indexGen;
    private int indexPending;

    // The current theme until applyTheme says otherwise (same roles as ExplorerPanel passes).
    private int colorOnSurface = ThemeConfig.current().onSurface;
    private int colorOnVariant = ThemeConfig.current().onSurfaceVariant;
    private int colorPrimary = ThemeConfig.current().primary;
    private int colorPrimaryContainer = ThemeConfig.current().primaryContainer;
    private int colorOnPrimaryContainer = ThemeConfig.current().onPrimaryContainer;
    private int colorHeaderBg = ThemeConfig.current().surfaceContainer;
    private int colorOutline = ThemeConfig.current().outlineVariant;
    private int colorDivider = (ThemeConfig.current().outlineVariant & 0x00FFFFFF) | 0x55000000;
    private int colorRowPress = (ThemeConfig.current().onSurface & 0x00FFFFFF) | 0x14000000;
    /** The open file's row rests in this. */
    private int colorCurrent = ThemeConfig.current().surfaceContainerHighest;

    private static final class Node {
        final String path;
        final String name;
        final String type; // dir | file
        final int depth;
        boolean expanded;
        boolean loading;
        boolean loaded;
        final List<Node> children = new ArrayList<>();

        Node(String path, String name, String type, int depth) {
            this.path = path;
            this.name = name;
            this.type = type;
            this.depth = depth;
        }

        boolean isDir() {
            return "dir".equals(type);
        }
    }

    FolderExplorerView(Context ctx, Workspace workspace, Listener listener) {
        super(ctx);
        ensurePrefsLoaded(ctx);
        this.workspace = workspace;
        this.listener = listener;
        inbox = new QuickNotesInbox(ctx, new QuickNotesInbox.Host() {
            @Override
            public void placeOnPage(String text) {
                if (FolderExplorerView.this.listener != null) FolderExplorerView.this.listener.onPlaceQuickNote(text);
            }

            @Override
            public void openFile(String path) {
                if (FolderExplorerView.this.listener != null) FolderExplorerView.this.listener.onOpenFile(path);
            }

            @Override
            public void message(String text) {
                if (FolderExplorerView.this.listener != null) FolderExplorerView.this.listener.onExplorerMessage(text);
            }

            @Override
            public void refresh() {
                rebuildTree();
            }
        });
        setClickable(true);
        setBackgroundColor(0x00000000);

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);

        header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(EDGE), dp(MainActivity.SPACE_XL), dp(EDGE), dp(MainActivity.SPACE_LG));
        header.setBackgroundColor(0x00000000);

        rootIcon = new ImageView(ctx);
        rootIcon.setImageResource(R.drawable.ic_folder_open);
        tint(rootIcon, mix(colorPrimary, colorOnVariant, ICON_MUTE));
        header.addView(rootIcon, new LinearLayout.LayoutParams(dp(20), dp(20)));

        titleView = new TextView(ctx);
        titleView.setText("Workspace");
        titleView.setTextColor(colorOnSurface);
        titleView.setTextSize(16);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setMaxLines(1);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleView.setPadding(dp(ROW_GAP), 0, dp(ROW_GAP), 0);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(titleView, titleLp);

        newButton = new LinearLayout(ctx);
        newButton.setOrientation(LinearLayout.HORIZONTAL);
        newButton.setGravity(Gravity.CENTER_VERTICAL);
        // MainActivity#m3Button's filled pill: 40dp tall, 8dp before the icon, 12dp after the label.
        newButton.setPadding(dp(MainActivity.SPACE_LG), 0, dp(MainActivity.SPACE_XL), 0);
        newIcon = new ImageView(ctx);
        newIcon.setImageResource(R.drawable.ic_add);
        newButton.addView(newIcon, new LinearLayout.LayoutParams(dp(18), dp(18)));
        newLabel = new TextView(ctx);
        newLabel.setText("New");
        newLabel.setTextSize(14);
        newLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.leftMargin = dp(MainActivity.SPACE_SM);
        newButton.addView(newLabel, nlp);
        newButton.setClickable(true);
        newButton.setFocusable(true);
        newButton.setContentDescription("New PDF, folder or upload");
        newButton.setOnClickListener(v -> setNewMenuOpen(!newMenuOpen));
        styleNewButton();
        // At least 40dp tall, and taller when an Inkside theme adds its border and shadow.
        newButton.setMinimumHeight(dp(40));
        LinearLayout.LayoutParams newLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        header.addView(newButton, newLp);
        col.addView(header, matchWrap());

        // Search: a pill like All Projects' search, lined up with the header.
        searchBox = new LinearLayout(ctx);
        searchBox.setOrientation(LinearLayout.HORIZONTAL);
        searchBox.setGravity(Gravity.CENTER_VERTICAL);
        searchBox.setPadding(dp(MainActivity.SPACE_XL), 0, dp(MainActivity.SPACE_SM), 0);
        searchBox.setMinimumHeight(dp(40));
        searchIcon = new ImageView(ctx);
        searchIcon.setImageResource(R.drawable.ic_search);
        searchBox.addView(searchIcon, new LinearLayout.LayoutParams(dp(ROW_ICON), dp(ROW_ICON)));
        searchInput = new android.widget.EditText(ctx);
        searchInput.setHint("Search files");
        searchInput.setSingleLine(true);
        searchInput.setTextSize(14);
        searchInput.setBackground(null);
        searchInput.setPadding(dp(ROW_GAP), dp(MainActivity.SPACE_LG), dp(MainActivity.SPACE_SM), dp(MainActivity.SPACE_LG));
        searchInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_GO
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        searchInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        searchBox.addView(searchInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        searchClear = new ImageView(ctx);
        searchClear.setImageResource(R.drawable.ic_close);
        searchClear.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        searchClear.setPadding(dp(MainActivity.SPACE_LG), dp(MainActivity.SPACE_LG),
                dp(MainActivity.SPACE_LG), dp(MainActivity.SPACE_LG));
        searchClear.setContentDescription("Clear search");
        searchClear.setVisibility(GONE);
        searchClear.setOnClickListener(v -> clearSearch());
        searchBox.addView(searchClear, new LinearLayout.LayoutParams(dp(36), dp(36)));
        ThemeGuard.bind(searchBox, t -> {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(999));
            bg.setColor(t.surfaceContainerHigh);
            bg.setStroke(dp(1), t.outlineVariant);
            SketchStyle.border(bg, getResources().getDisplayMetrics().density);
            searchBox.setBackground(bg);
            searchInput.setTextColor(t.onSurface);
            searchInput.setHintTextColor(t.onSurfaceVariant);
            tint(searchIcon, t.onSurfaceVariant);
            tint(searchClear, t.onSurfaceVariant);
        });
        searchInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override
            public void afterTextChanged(android.text.Editable e) {
                String q = e == null ? "" : e.toString().trim();
                if (q.equals(searchQuery)) return;
                boolean starting = searchQuery.isEmpty() && !q.isEmpty();
                searchQuery = q;
                searchClear.setVisibility(q.isEmpty() ? GONE : VISIBLE);
                if (!q.isEmpty() && !indexReady && (starting || indexPending == 0)) buildSearchIndex();
                rebuildTree();
                if (q.isEmpty()) restoreScrollSoon();
                else scroll.scrollTo(0, 0);
            }
        });
        searchInput.setOnEditorActionListener((v, actionId, ev) -> {
            String first = firstSearchHit();
            if (first != null) {
                hideKeyboard();
                openFile(first);
            }
            return true;
        });
        LinearLayout.LayoutParams searchLp = matchWrap();
        searchLp.leftMargin = dp(EDGE);
        searchLp.rightMargin = dp(EDGE);
        searchLp.bottomMargin = dp(MainActivity.SPACE_LG);
        col.addView(searchBox, searchLp);

        headerDivider = new View(ctx);
        headerDivider.setBackgroundColor(colorDivider);
        col.addView(headerDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        scroll = new ScrollView(ctx) {
            @Override
            public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
                boolean wasPulling = pulling;
                if (!pullTouch(ev)) return super.dispatchTouchEvent(ev);
                if (!wasPulling && pulling) {
                    // The pull took over: the rows and the scroll itself let go of this touch.
                    android.view.MotionEvent cancel = android.view.MotionEvent.obtain(ev);
                    cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                }
                return true;
            }
        };
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setFillViewport(true);
        scroll.setOnScrollChangeListener((v, scrollX, scrollY, oldX, oldY) -> {
            // While folders are still loading the list can be briefly shorter than before;
            // the scroll view clamps to the end. Don't take that clamp as the place to return to.
            if (pendingLoads > 0 && scrollY < savedScrollY && scrollY >= maxScroll()) return;
            savedScrollY = scrollY;
        });
        treeList = new LinearLayout(ctx);
        treeList.setOrientation(LinearLayout.VERTICAL);
        treeList.setPadding(dp(LIST_INSET), dp(MainActivity.SPACE_SM), dp(LIST_INSET), dp(MainActivity.SPACE_XL));
        scroll.addView(treeList, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // The list in a frame, with the pull-to-sync ring over its top edge.
        FrameLayout listFrame = new FrameLayout(ctx);
        listFrame.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        pullRing = new PullToSyncRing(ctx);
        pullRing.setTranslationY(-dp(PULL_RING_BOX));
        listFrame.addView(pullRing, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(PULL_RING_BOX), Gravity.TOP));
        col.addView(listFrame, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Quiet status line for load errors only (hidden while idle).
        statusLabel = new TextView(ctx);
        statusLabel.setTextColor(colorOnVariant);
        statusLabel.setTextSize(10);
        statusLabel.setPadding(dp(EDGE), dp(MainActivity.SPACE_XS), dp(EDGE), dp(MainActivity.SPACE_SM));
        statusLabel.setVisibility(View.GONE);
        col.addView(statusLabel, matchWrap());

        addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        buildNewMenu();

        root = new Node(".", "Workspace", "dir", 0);
        root.expanded = true;
        nodesByPath.put(".", root);
        loadChildren(root);
        RecentFiles.onChanged = this::rebuildTree;
    }

    /**
     * Bind explorer to a project: Shared files on top, project files beneath.
     * {@code projectPath} is workspace-relative (e.g. {@code Notes}).
     */
    void setProjectContext(String projectPath, String projectName) {
        this.projectPath = projectPath != null && !projectPath.isEmpty() ? projectPath : ".";
        this.projectName = projectName != null && !projectName.isEmpty()
                ? projectName
                : displayName(this.projectPath);
        titleView.setText(this.projectName);
        nodesByPath.clear();
        root = new Node(this.projectPath, this.projectName, "dir", 0);
        root.expanded = true;
        nodesByPath.put(normalizeKey(this.projectPath), root);
        EXPANDED.add(normalizeKey(this.projectPath));
        loadChildren(root);
        reloadShared();
        invalidateSearchIndex();
    }

    void reloadShared() {
        workspace.listFiles("visualizations", new BridgeClient.Callback<BridgeClient.DirListing>() {
            @Override
            public void onSuccess(BridgeClient.DirListing value) {
                final List<BridgeClient.LibraryEntry> all = new ArrayList<>();
                if (value != null) {
                    for (BridgeClient.FileEntry e : value.items) {
                        if ("file".equals(e.type) && e.name.toLowerCase(Locale.US).endsWith(".viz")) {
                            all.add(new BridgeClient.LibraryEntry(e.name, e.path, "file"));
                        }
                    }
                }
                // Only the visualizations made in this project (the host keeps the record).
                workspace.readFile("visualizations/.projects.json", new BridgeClient.Callback<BridgeClient.FileContent>() {
                    @Override
                    public void onSuccess(BridgeClient.FileContent f) {
                        org.json.JSONObject map = null;
                        try {
                            map = new org.json.JSONObject(f.text);
                        } catch (Exception ignored) {
                        }
                        showViz(all, map);
                    }

                    @Override
                    public void onError(String message) {
                        showViz(all, null);
                    }
                });
            }

            @Override
            public void onError(String message) {
                /* no visualizations folder yet */
            }
        });
        workspace.listSharedPdfs(new BridgeClient.Callback<List<BridgeClient.LibraryEntry>>() {
            @Override
            public void onSuccess(List<BridgeClient.LibraryEntry> value) {
                sharedFiles.clear();
                if (value != null) {
                    // Only the Shared project's files: nothing lies outside a project any more.
                    for (BridgeClient.LibraryEntry e : value) {
                        if (e.path != null && e.path.startsWith(Projects.SHARED + "/")) sharedFiles.add(e);
                    }
                }
                rebuildTree();
                restoreScrollSoon();
            }

            @Override
            public void onError(String message) {
                /* keep previous shared list */
            }
        });
    }

    private void showViz(List<BridgeClient.LibraryEntry> all, org.json.JSONObject owners) {
        vizFiles.clear();
        for (BridgeClient.LibraryEntry e : all) {
            String stem = e.name.substring(0, e.name.length() - 4);
            String owner = owners == null ? "" : owners.optString(stem, "");
            if (!owner.isEmpty() && normalizeKey(owner).equals(normalizeKey(projectPath))) vizFiles.add(e);
        }
        rebuildTree();
    }

    private static String displayName(String path) {
        if (path == null || path.isEmpty() || ".".equals(path)) return "Workspace";
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /** Match chat / app chrome colors. */
    void applyTheme(int surface, int onSurface, int onVariant, int primary,
                    int primaryContainer, int onPrimaryContainer, int outline) {
        colorHeaderBg = surface;
        colorOnSurface = onSurface;
        colorOnVariant = onVariant;
        colorPrimary = primary;
        colorPrimaryContainer = primaryContainer;
        colorOnPrimaryContainer = onPrimaryContainer;
        colorDivider = (outline & 0x00FFFFFF) | 0x55000000;
        colorOutline = outline;
        // Muted like the chat switcher: neutral tones, the open file one step lighter.
        colorRowPress = (onSurface & 0x00FFFFFF) | 0x14000000;
        colorCurrent = ThemeConfig.current().surfaceContainerHighest;

        header.setBackgroundColor(0x00000000);
        titleView.setTextColor(colorOnSurface);
        statusLabel.setTextColor(colorOnVariant);
        headerDivider.setBackgroundColor(colorDivider);
        tint(rootIcon, mix(colorPrimary, colorOnVariant, ICON_MUTE));
        styleNewButton();
        buildNewMenu();
        rebuildTree();
    }

    /**
     * Flat filled circle like the tool bar's selected icons (the old raised FAB with an
     * off-centre glyph looked out of place), with a hover/press ripple.
     */
    private void styleNewButton() {
        if (newButton == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ThemeConfig.current().surfaceContainerHighest);
        bg.setCornerRadius(dp(999));
        newButton.setBackground(ripple(bg, colorOnSurface));
        SketchStyle.outline(newButton, 2);
        tint(newIcon, colorOnSurface);
        newLabel.setTextColor(colorOnSurface);
    }

    /** The options, closest to the button first; hidden until the button opens them. */
    private void buildNewMenu() {
        if (newMenu != null) removeView(newMenu);
        if (newScrim != null) removeView(newScrim);
        newOptions.clear();
        newMenuOpen = false;
        if (newIcon != null) newIcon.setRotation(0f);

        newScrim = new View(getContext());
        newScrim.setClickable(true);
        newScrim.setOnClickListener(v -> setNewMenuOpen(false));
        newScrim.setVisibility(GONE);
        addView(newScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        newMenu = new LinearLayout(getContext());
        newMenu.setOrientation(LinearLayout.VERTICAL);
        newMenu.setGravity(Gravity.END);
        newMenu.setClipChildren(false);
        newMenu.setClipToPadding(false);
        newMenu.setPadding(0, 0, dp(8), dp(8));
        View pdf = addNewOption(R.drawable.ic_pdf_add, "PDF", () -> {
            if (listener != null) listener.onCreatePdfDocument();
        });
        pdf.setOnLongClickListener(v -> {
            showToolFavoriteMenu(v, FavoritesStore.ACTION_NEW_PDF);
            return true;
        });
        addNewOption(R.drawable.ic_folder_add, "Folder", () -> promptNewFolder(projectDir()));
        addNewOption(R.drawable.ic_upload, "Upload", () -> {
            if (listener != null) listener.onUploadInto(projectDir());
        });
        addNewOption(R.drawable.ic_photo_camera, "Camera", () -> {
            if (listener != null) listener.onCameraInto(projectDir());
        });
        addNewOption(R.drawable.ic_image, "Gallery", () -> {
            if (listener != null) listener.onGalleryInto(projectDir());
        });
        addNewOption(R.drawable.ic_description, "Upload as reference", () -> {
            if (listener != null) listener.onUploadAs(projectDir(), "reference");
        });
        addNewOption(R.drawable.ic_check_circle, "Upload as learning goal", () -> {
            if (listener != null) listener.onUploadAs(projectDir(), "goal");
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.END;
        newMenu.setVisibility(GONE);
        addView(newMenu, lp);
    }

    private View addNewOption(int icon, String label, Runnable action) {
        LinearLayout opt = new LinearLayout(getContext());
        opt.setOrientation(LinearLayout.HORIZONTAL);
        opt.setGravity(Gravity.CENTER_VERTICAL);
        opt.setPadding(dp(12), dp(8), dp(16), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(colorHeaderBg | 0xFF000000);
        bg.setStroke(dp(1), colorOutline);
        bg.setCornerRadius(dp(999));
        opt.setBackground(ripple(bg, colorOnSurface));
        SketchStyle.elevate(opt, 4);
        ImageView iv = new ImageView(getContext());
        iv.setImageResource(icon);
        tint(iv, colorOnVariant);
        opt.addView(iv, new LinearLayout.LayoutParams(dp(18), dp(18)));
        TextView t = new TextView(getContext());
        t.setText(label);
        t.setTextSize(13);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setTextColor(colorOnSurface);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(8);
        opt.addView(t, tlp);
        opt.setClickable(true);
        opt.setOnClickListener(v -> {
            setNewMenuOpen(false);
            action.run();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        newMenu.addView(opt, lp);
        newOptions.add(opt);
        return opt;
    }

    /** Fan the options out beneath the button (its + turns into ×), or fold them away. */
    private void setNewMenuOpen(boolean open) {
        if (newMenu == null) return;
        newMenuOpen = open;
        if (newIcon != null) {
            newIcon.animate().rotation(open ? 45f : 0f).setDuration(Motion.CHANGE_MS)
                    .setInterpolator(Motion.LAND).start();
        }
        if (open) {
            // Just under the header, right-aligned with the button.
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) newMenu.getLayoutParams();
            lp.topMargin = header.getBottom() - dp(2);
            newMenu.setLayoutParams(lp);
            newScrim.setVisibility(VISIBLE);
            newMenu.setVisibility(VISIBLE);
            newMenu.bringToFront();
        } else {
            newScrim.setVisibility(GONE);
        }
        for (int i = 0; i < newOptions.size(); i++) {
            View o = newOptions.get(i);
            o.animate().cancel();
            if (open) {
                o.setAlpha(0f);
                o.setTranslationY(-dp(10));
                o.setScaleX(0.86f);
                o.setScaleY(0.86f);
                // Nearest the button moves first.
                o.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                        .setStartDelay(i * 30L).setDuration(Motion.ENTER_MS)
                        .setInterpolator(Motion.LAND).start();
            } else {
                final boolean last = i == newOptions.size() - 1;
                o.animate().alpha(0f).translationY(-dp(8)).setStartDelay(0)
                        .setDuration(Motion.EXIT_MS - 40).setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                        .withEndAction(() -> {
                            if (last && !newMenuOpen) newMenu.setVisibility(GONE);
                        }).start();
            }
        }
    }

    private android.graphics.drawable.RippleDrawable ripple(Drawable content, int onColor) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(0xFFFFFFFF);
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((onColor & 0x00FFFFFF) | 0x29000000),
                content, mask);
    }

    // ---- File operations: new folder, rename, cut / copy / paste, delete, drag-move ----

    private String projectDir() {
        return projectPath == null || projectPath.isEmpty() ? "." : projectPath;
    }

    private static String parentOf(String path) {
        String p = normalizeKey(path);
        int slash = p.lastIndexOf('/');
        return slash > 0 ? p.substring(0, slash) : ".";
    }

    private static String leafOf(String path) {
        String p = normalizeKey(path);
        int slash = p.lastIndexOf('/');
        return slash >= 0 ? p.substring(slash + 1) : p;
    }

    private void promptName(String title, String initial, String okLabel,
                            java.util.function.Consumer<String> onOk) {
        final android.widget.EditText field = new android.widget.EditText(getContext());
        field.setSingleLine(true);
        field.setText(initial == null ? "" : initial);
        if (initial != null) {
            // Select the name without its extension, like a desktop file manager.
            int dot = initial.lastIndexOf('.');
            field.setSelection(0, dot > 0 ? dot : initial.length());
        }
        android.widget.FrameLayout wrap = new android.widget.FrameLayout(getContext());
        wrap.addView(field);
        new M3Dialog.Builder(getContext())
                .setTitle(title)
                .setView(wrap)
                .setPositiveButton(okLabel, (d, w) -> {
                    String name = field.getText().toString().trim();
                    if (!name.isEmpty()) onOk.accept(name);
                })
                .setNegativeButton("Cancel", null)
                .requireText(field)
                .show();
    }

    private void promptNewFolder(String parentDir) {
        promptName("New folder", "", "Create", name -> {
            try {
                org.json.JSONObject body = new org.json.JSONObject();
                body.put("parent", parentDir);
                body.put("name", name);
                runFsOp("/fs/mkdir", body, "New folder", path -> {
                    // Open the parent so the new folder is visible.
                    Node parent = nodesByPath.get(normalizeKey(parentDir));
                    if (parent != null && !parent.expanded && parent != root) toggleExpand(parent);
                });
            } catch (Exception ignored) {
            }
        });
    }

    private void promptRename(String path) {
        final String leaf = leafOf(path);
        promptName("Rename", leaf, "Rename", name -> {
            if (name.equals(leaf)) return;
            try {
                org.json.JSONObject body = new org.json.JSONObject();
                body.put("path", path);
                body.put("name", name);
                runFsOp("/fs/rename", body, "Rename", to -> {
                    if (listener != null) listener.onPathChanged(path, to);
                    renameFavorite(path, to);
                });
            } catch (Exception ignored) {
            }
        });
    }

    private void confirmDelete(String path, boolean isDir) {
        new M3Dialog.Builder(getContext())
                .setTitle("Delete “" + leafOf(path) + "”?")
                .setMessage(isDir ? "Everything in it goes to Recently deleted, handwriting included."
                        : "It goes to Recently deleted, where you can put it back.")
                .setPositiveButton("Delete", (d, w) -> {
                    try {
                        org.json.JSONObject body = new org.json.JSONObject();
                        body.put("path", path);
                        runFsOp("/fs/delete", body, "Delete", to -> {
                            if (listener != null) {
                                listener.onPathChanged(path, null);
                                listener.onDeletedNotice(path, to);
                            }
                            FavoritesStore.get(getContext()).setFavorite(FavoritesStore.fileId(path), false);
                            if (normalizeKey(path).equals(normalizeKey(clipPath))) clipPath = null;
                        });
                    } catch (Exception ignored) {
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void pasteInto(String dir) {
        final String from = clipPath;
        if (from == null) return;
        final boolean cut = clipCut;
        try {
            org.json.JSONObject body = new org.json.JSONObject();
            body.put("from", from);
            body.put("toDir", dir);
            runFsOp(cut ? "/fs/move" : "/fs/copy", body, "Paste", to -> {
                if (cut) {
                    clipPath = null;
                    if (listener != null) listener.onPathChanged(from, to);
                    renameFavorite(from, to);
                }
                Node target = nodesByPath.get(normalizeKey(dir));
                if (target != null && !target.expanded && target != root) toggleExpand(target);
            });
        } catch (Exception ignored) {
        }
    }

    private void moveInto(String from, String dir) {
        if (from == null || dir == null) return;
        String f = normalizeKey(from);
        String d = normalizeKey(dir);
        if (d.equals(parentOf(f)) || d.equals(f) || d.startsWith(f + "/")) return;
        try {
            org.json.JSONObject body = new org.json.JSONObject();
            body.put("from", from);
            body.put("toDir", dir);
            runFsOp("/fs/move", body, "Move", to -> {
                if (listener != null) listener.onPathChanged(from, to);
                renameFavorite(from, to);
            });
        } catch (Exception ignored) {
        }
    }

    private void renameFavorite(String from, String to) {
        if (to == null) return;
        FavoritesStore fav = FavoritesStore.get(getContext());
        String oldId = FavoritesStore.fileId(from);
        if (fav.isFavorite(oldId)) fav.replaceId(oldId, FavoritesStore.fileId(to));
    }

    private void runFsOp(String route, org.json.JSONObject body, String what,
                         java.util.function.Consumer<String> onOk) {
        if (workspace == null) return;
        workspace.fsOp(route, body, new BridgeClient.Callback<String>() {
            @Override
            public void onSuccess(String value) {
                if (onOk != null) onOk.accept(value);
                reloadOpenFolders();
                // The shared PDFs and visualizations are lists of their own, and All Projects another view.
                reloadShared();
                if (listener != null) listener.onFilesMutated();
            }

            @Override
            public void onError(String message) {
                if (listener != null) listener.onExplorerMessage(what + " failed: " + message);
                else statusLabel.setText(what + " failed: " + message);
            }
        });
    }

    /** Folder rows (and the project header) take dropped rows: the item moves there. */
    private void makeDropTarget(View target, String dir, GradientDrawable bg) {
        target.setOnDragListener((v, e) -> {
            Object local = e.getLocalState();
            if (!(local instanceof ExplorerDrag)) return false;
            String from = ((ExplorerDrag) local).path;
            switch (e.getAction()) {
                case android.view.DragEvent.ACTION_DRAG_STARTED:
                    return true;
                case android.view.DragEvent.ACTION_DRAG_ENTERED:
                    if (bg != null) {
                        bg.setColor(colorRowPress);
                        v.setBackground(bg);
                    }
                    return true;
                case android.view.DragEvent.ACTION_DRAG_EXITED:
                case android.view.DragEvent.ACTION_DRAG_ENDED:
                    if (bg != null) {
                        bg.setColor(0x00000000);
                        v.setBackground(bg);
                    }
                    return true;
                case android.view.DragEvent.ACTION_DROP:
                    if (bg != null) {
                        bg.setColor(0x00000000);
                        v.setBackground(bg);
                    }
                    moveInto(from, dir);
                    return true;
                default:
                    return true;
            }
        });
    }

    /** Local drag state for an explorer row (canvas drops still read the ClipData path). */
    static final class ExplorerDrag {
        final String path;
        final boolean isDir;

        ExplorerDrag(String path, boolean isDir) {
            this.path = path;
            this.isDir = isDir;
        }

        @Override
        public String toString() {
            return path;
        }
    }

    private void startRowDrag(View row, String path) {
        startRowDrag(row, path, false);
    }

    private void startRowDrag(View row, String path, boolean isDir) {
        ClipData data = ClipData.newPlainText("workspace", path);
        View.DragShadowBuilder shadow = new View.DragShadowBuilder(row);
        row.startDragAndDrop(data, shadow, new ExplorerDrag(path, isDir), 0);
    }

    void setTopInset(int px) {
        header.setPadding(dp(EDGE), px + dp(MainActivity.SPACE_LG), dp(EDGE), dp(MainActivity.SPACE_LG));
    }

    void persistScroll() {
        if (scroll != null) {
            savedScrollY = scroll.getScrollY();
            persistPrefs();
        }
    }

    /** Rebuild tree (e.g. after favorite toggle). */
    void refreshFavorites() {
        rebuildTree();
        restoreScrollSoon();
    }

    @Override
    protected void onDetachedFromWindow() {
        persistScroll();
        super.onDetachedFromWindow();
    }

    private void loadChildren(Node dir) {
        if (dir.loading) return;
        dir.loading = true;
        pendingLoads++;
        rebuildTree();
        workspace.listFiles(dir.path, new BridgeClient.Callback<BridgeClient.DirListing>() {
            @Override
            public void onSuccess(BridgeClient.DirListing value) {
                dir.loading = false;
                dir.loaded = true;
                pendingLoads = Math.max(0, pendingLoads - 1);
                // Reuse the nodes we already have: a refresh (the agent touched a file) must not
                // collapse open subfolders for a moment — that shrank the list, the scroll view
                // clamped, and the explorer jumped.
                java.util.Map<String, Node> old = new HashMap<>();
                for (Node c : dir.children) old.put(normalizeKey(c.path), c);
                dir.children.clear();
                List<BridgeClient.FileEntry> dirs = new ArrayList<>();
                List<BridgeClient.FileEntry> files = new ArrayList<>();
                for (BridgeClient.FileEntry e : value.items) {
                    if ("dir".equals(e.type) && shouldHideDir(e.name)) continue;
                    if ("dir".equals(e.type)) dirs.add(e);
                    else files.add(e);
                }
                for (BridgeClient.FileEntry e : dirs) {
                    String key = normalizeKey(e.path);
                    Node child = old.get(key);
                    if (child == null || !child.isDir()) {
                        child = new Node(e.path, e.name, "dir", dir.depth + 1);
                        child.expanded = EXPANDED.contains(key);
                    }
                    nodesByPath.put(key, child);
                    dir.children.add(child);
                }
                for (BridgeClient.FileEntry e : files) {
                    String key = normalizeKey(e.path);
                    Node child = old.get(key);
                    if (child == null || child.isDir()) child = new Node(e.path, e.name, "file", dir.depth + 1);
                    nodesByPath.put(key, child);
                    dir.children.add(child);
                }
                for (Node c : old.values()) {
                    if (!dir.children.contains(c)) forget(c);
                }
                for (Node child : new ArrayList<>(dir.children)) {
                    if (child.isDir() && child.expanded && !child.loaded) {
                        loadChildren(child);
                    }
                }
                if (dir == root) statusLabel.setVisibility(View.GONE);
                rebuildTree();
                restoreScrollSoon();
            }

            @Override
            public void onError(String message) {
                dir.loading = false;
                dir.loaded = true;
                pendingLoads = Math.max(0, pendingLoads - 1);
                if (dir != root && isGone(message)) {
                    // The folder was deleted or moved while it was open (a refresh raced the
                    // change): drop it quietly instead of showing "not a directory".
                    Node parent = parentOf(dir);
                    if (parent != null) parent.children.remove(dir);
                    forget(dir);
                    persistPrefs();
                } else {
                    statusLabel.setVisibility(View.VISIBLE);
                    statusLabel.setText(dir == root && isGone(message)
                            ? "This project\u2019s folder is missing"
                            : "Error: " + message);
                }
                rebuildTree();
                restoreScrollSoon();
            }
        });
    }

    /** A listing failed because the folder isn't there (any more), not because the link broke. */
    private static boolean isGone(String message) {
        String m = message == null ? "" : message.toLowerCase(Locale.US);
        return m.contains("not a directory") || m.contains("no such") || m.contains("enoent")
                || m.contains("enotdir") || m.contains("not found");
    }

    private Node parentOf(Node n) {
        String p = normalizeKey(n.path);
        int slash = p.lastIndexOf('/');
        return nodesByPath.get(slash < 0 ? "." : p.substring(0, slash));
    }

    /** Forget a node that left the tree (and its subtree), including its open state. */
    private void forget(Node n) {
        String key = normalizeKey(n.path);
        if (nodesByPath.get(key) == n) nodesByPath.remove(key);
        if (n.isDir()) EXPANDED.remove(key);
        for (Node c : n.children) forget(c);
    }

    private static boolean shouldHideDir(String name) {
        if (name == null) return true;
        String n = name.toLowerCase(Locale.US);
        return n.equals("node_modules") || n.equals(".venv") || n.equals("venv") || n.equals(".trash")
                || n.equals("__pycache__") || n.equals(".git");
    }

    private static String normalizeKey(String path) {
        if (path == null || path.isEmpty() || ".".equals(path)) return ".";
        String p = path.replace('\\', '/').trim();
        while (p.startsWith("./")) p = p.substring(2);
        while (p.endsWith("/") && p.length() > 1) p = p.substring(0, p.length() - 1);
        return p.isEmpty() ? "." : p;
    }

    private void toggleExpand(Node dir) {
        if (!dir.isDir()) return;
        dir.expanded = !dir.expanded;
        String key = normalizeKey(dir.path);
        if (dir.expanded) EXPANDED.add(key);
        else EXPANDED.remove(key);
        persistScroll();
        persistPrefs();
        if (dir.expanded && !dir.loaded) {
            loadChildren(dir);
        } else {
            rebuildTree();
            restoreScrollSoon();
        }
    }

    /** A rebuild was skipped while the panel was out of sight; done when it shows. */
    private boolean treeStale;

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        if (isVisible && treeStale) rebuildTree();
    }

    private void rebuildTree() {
        // Out of sight (the panel slid away is INVISIBLE): rebuilding every row on the UI
        // thread after each sync pass or document switch was a visible hitch for nothing.
        if (!isShown()) {
            treeStale = true;
            return;
        }
        treeStale = false;
        treeList.removeAllViews();
        currentPath = shownCurrentPath();
        if (!searchQuery.isEmpty()) {
            addSearchResults();
            return;
        }
        inbox.addTo(treeList, label -> addSection("inbox", label), colorOnSurface, colorOnVariant, colorOnVariant, colorRowPress);
        addRecentSection();
        // The Shared project's files in every other project; inside Shared they are the
        // project itself, so no second Shared section.
        if (!Projects.SHARED.equals(normalizeKey(projectPath)) && addSection("shared", Projects.SHARED)) {
            if (sharedFiles.isEmpty()) {
                addQuietLine("No shared files");
            } else {
                for (BridgeClient.LibraryEntry e : sharedFiles) {
                    addSharedRow(e);
                }
            }
        }
        boolean projectOpen = addSection("project", projectName != null ? projectName : "Project");
        TextView projectHeader = lastSectionHeader;
        makeDropTarget(projectHeader, projectDir(), (GradientDrawable) projectHeader.getBackground());
        if (root != null && projectOpen) appendVisible(root, true);
        if (!vizFiles.isEmpty() && addSection("viz", "Visualizations")) {
            for (BridgeClient.LibraryEntry e : vizFiles) addSharedRow(e);
        }
    }

    /** The file on screen when the list was last built (normalized), highlighted. */
    private String currentPath = "";
    /**
     * The file just tapped, highlighted at once while it opens (a PDF or a synced file takes a
     * moment); the real open file takes over when it reports in, or after a few seconds.
     */
    private String tappedPath = "";
    private long tappedUntil;

    private String shownCurrentPath() {
        String now = listener != null ? normalizeKey(listener.currentPath()) : "";
        if (!tappedPath.isEmpty()) {
            if (now.equals(tappedPath) || android.os.SystemClock.uptimeMillis() > tappedUntil) tappedPath = "";
            else return tappedPath;
        }
        return now;
    }

    /** The open file changed: the highlight moves now, not on the next rebuild. */
    void syncCurrent() {
        if (!shownCurrentPath().equals(currentPath)) rebuildTree();
    }

    private TextView addSectionHeader(String label) {
        TextView h = new TextView(getContext());
        h.setText(label);
        // Section label, muted like the chat switcher: medium, sentence case.
        h.setTextColor(colorOnVariant);
        h.setTextSize(13);
        h.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        h.setMaxLines(1);
        h.setEllipsize(android.text.TextUtils.TruncateAt.END);
        // The first section sits close under the search field; the others get air above.
        int top = treeList.getChildCount() == 0 ? MainActivity.SPACE_SM : MainActivity.SPACE_XL + MainActivity.SPACE_SM;
        h.setPadding(dp(ROW_PAD), dp(top), dp(ROW_PAD), dp(MainActivity.SPACE_SM));
        treeList.addView(h, matchWrap());
        return h;
    }

    /** The header {@link #addSection} made last (the project header takes drops). */
    private TextView lastSectionHeader;

    /**
     * A section header that folds its section open and shut: tap the label (or its chevron).
     * Returns whether the section is open, i.e. whether its rows go in.
     */
    private boolean addSection(String key, String label) {
        TextView h = addSectionHeader(label);
        lastSectionHeader = h;
        boolean open = !COLLAPSED_SECTIONS.contains(key);
        Context ctx = getContext();
        android.graphics.drawable.Drawable chevron = ctx.getDrawable(
                open ? R.drawable.ic_expand_more : R.drawable.ic_chevron_right);
        if (chevron != null) {
            chevron = chevron.mutate();
            chevron.setTintList(null);
            chevron.setColorFilter(colorOnVariant, android.graphics.PorterDuff.Mode.SRC_IN);
            chevron.setBounds(0, 0, dp(18), dp(18));
            h.setCompoundDrawablesRelative(null, null, chevron, null);
            h.setCompoundDrawablePadding(dp(MainActivity.SPACE_SM));
        }
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(rowCornerPx(ctx));
        bg.setColor(0x00000000);
        h.setBackground(bg);
        h.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == android.view.MotionEvent.ACTION_DOWN) bg.setColor(colorRowPress);
            else if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) {
                bg.setColor(0x00000000);
            }
            return false;
        });
        h.setOnClickListener(v -> {
            if (COLLAPSED_SECTIONS.contains(key)) COLLAPSED_SECTIONS.remove(key);
            else COLLAPSED_SECTIONS.add(key);
            persistScroll();
            persistPrefs();
            rebuildTree();
            restoreScrollSoon();
        });
        h.setContentDescription(label + (open ? ", expanded" : ", collapsed"));
        return open;
    }

    private void addQuietLine(String text) {
        TextView t = new TextView(getContext());
        t.setText(text);
        t.setTextColor(colorOnVariant);
        t.setTextSize(12);
        t.setPadding(dp(ROW_PAD), dp(MainActivity.SPACE_SM), dp(ROW_PAD), dp(MainActivity.SPACE_LG));
        treeList.addView(t, matchWrap());
    }

    /** A row's parts: the row, its background and the colour it rests at. */
    private static final class Row {
        LinearLayout view;
        GradientDrawable bg;
        int rest;
    }

    /**
     * One list row: icon, name (and an optional second line), in the shared metrics. The file
     * on screen rests highlighted, in the primary colour.
     */
    private Row buildRow(int indentPx, int iconRes, int iconColor, CharSequence label,
                         CharSequence sub, String path) {
        Context ctx = getContext();
        Row r = new Row();
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(ROW_PAD) + indentPx, dp(MainActivity.SPACE_SM), dp(ROW_PAD), dp(MainActivity.SPACE_SM));
        row.setMinimumHeight(dp(sub != null ? ROW_MIN_H + 8 : ROW_MIN_H));
        boolean current = path != null && !currentPath.isEmpty() && normalizeKey(path).equals(currentPath);
        r.rest = current ? colorCurrent : 0x00000000;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(rowCornerPx(ctx));
        bg.setColor(r.rest);
        row.setBackground(bg);

        ImageView icon = new ImageView(ctx);
        icon.setImageResource(iconRes);
        tint(icon, iconColor);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(ROW_ICON), dp(ROW_ICON));
        iconLp.rightMargin = dp(ROW_GAP);
        row.addView(icon, iconLp);

        TextView name = new TextView(ctx);
        name.setText(label);
        name.setTextColor(current ? colorOnSurface : colorOnVariant);
        name.setTextSize(ROW_TEXT_SP);
        if (current) name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        if (sub == null) {
            row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        } else {
            LinearLayout texts = new LinearLayout(ctx);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(name, matchWrap());
            TextView detail = new TextView(ctx);
            detail.setText(sub);
            detail.setTextColor(colorOnVariant);
            detail.setTextSize(ROW_SUB_SP);
            detail.setMaxLines(1);
            detail.setEllipsize(android.text.TextUtils.TruncateAt.START);
            texts.addView(detail, matchWrap());
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        if (current) row.setContentDescription(label + ", open");
        r.view = row;
        r.bg = bg;
        return r;
    }

    /** Press feedback for a row that needs no drag (the tree rows handle touch themselves). */
    private static void pressFeedback(Row r, int pressColor) {
        r.view.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == android.view.MotionEvent.ACTION_DOWN) r.bg.setColor(pressColor);
            else if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) {
                r.bg.setColor(r.rest);
            }
            return false;
        });
    }

    /** What a file is called in the list: no .pdf, and a .viz by its title. */
    private static String labelFor(String fileName) {
        String label = fileName == null ? "" : fileName;
        String lower = label.toLowerCase(Locale.US);
        if (lower.endsWith(".viz") && label.length() > 4) {
            label = label.substring(0, label.length() - 4).replace('_', ' ');
        } else if (lower.endsWith(".pdf") && label.length() > 4) {
            label = label.substring(0, label.length() - 4);
        }
        return label;
    }

    private int iconFor(String path) {
        return iconFor(new Node(path, leafOf(path), "file", 0));
    }

    private int colorFor(String path) {
        return colorFor(new Node(path, leafOf(path), "file", 0));
    }

    private static boolean pdfName(String name) {
        return name != null && name.toLowerCase(Locale.US).endsWith(".pdf");
    }

    /** A file row outside the tree (Shared, Visualizations, Recent, search): tap opens it. */
    private void addFileRow(String path, CharSequence label, CharSequence sub, boolean inRecent) {
        Row r = buildRow(0, iconFor(path), colorFor(path), label, sub, path);
        r.view.setOnClickListener(v -> openFile(path));
        r.view.setOnLongClickListener(v -> {
            showItemMenu(v, path, leafOf(path), false, inRecent);
            return true;
        });
        pressFeedback(r, colorRowPress);
        treeList.addView(r.view, matchWrap());
    }

    private void addSharedRow(BridgeClient.LibraryEntry e) {
        String name = e.name != null ? e.name : leafOf(e.path);
        addFileRow(e.path, labelFor(name), null, false);
    }

    /** Where a path is, for a second line: its folder, relative to the project. */
    private String whereOf(String path) {
        String p = normalizeKey(path);
        String root = normalizeKey(projectDir());
        if (!".".equals(root) && !root.isEmpty() && p.startsWith(root + "/")) p = p.substring(root.length() + 1);
        int slash = p.lastIndexOf('/');
        if (slash < 0) return projectName != null ? projectName : "";
        String dir = p.substring(0, slash);
        if (dir.startsWith("visualizations")) return "Visualizations";
        return dir.replace("/", " › ");
    }

    /** Files opened lately in this project (and Shared), the newest first. */
    private void addRecentSection() {
        String root = normalizeKey(projectDir());
        boolean all = ".".equals(root) || root.isEmpty();
        Set<String> viz = new HashSet<>();
        for (BridgeClient.LibraryEntry e : vizFiles) viz.add(normalizeKey(e.path));
        List<String> shown = new ArrayList<>();
        for (String p : RecentFiles.snapshot(getContext())) {
            if (shown.size() >= RECENT_SHOWN) break;
            if (all || p.startsWith(root + "/") || p.startsWith("Shared/") || viz.contains(p)) shown.add(p);
        }
        if (shown.isEmpty()) return;
        if (!addSection("recent", "Recent")) return;
        for (String p : shown) addFileRow(p, labelFor(leafOf(p)), whereOf(p), true);
    }

    // ---- Search ----

    /** Back: clears a search typed in the explorer. */
    boolean backFromSearch() {
        if (searchInput == null || searchInput.getText().length() == 0) return false;
        clearSearch();
        return true;
    }

    void clearSearch() {
        if (searchInput == null) return;
        if (searchInput.getText().length() > 0) searchInput.setText("");
        searchInput.clearFocus();
        hideKeyboard();
    }

    private void hideKeyboard() {
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getContext()
                        .getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(searchInput.getWindowToken(), 0);
    }

    /** Files changed: the next search reads the folders again. */
    private void invalidateSearchIndex() {
        indexReady = false;
        indexGen++;
        indexPending = 0;
        if (!searchQuery.isEmpty()) buildSearchIndex();
    }

    /**
     * Walk the project (and Shared) for every file. On the tablet the workspace is local, so
     * this is a few milliseconds of directory listings, done off the UI thread one folder at a time.
     */
    private void buildSearchIndex() {
        if (workspace == null) return;
        final int gen = ++indexGen;
        // Filled off to the side and swapped in when complete, so a re-index after a sync
        // pass keeps showing the old results meanwhile.
        final List<String[]> into = new ArrayList<>();
        indexReady = false;
        indexPending = 0;
        String root = projectDir();
        indexWalk(root, gen, into);
        String r = normalizeKey(root);
        if (!".".equals(r) && !"Shared".equals(r)) indexWalk("Shared", gen, into);
    }

    private void indexWalk(String dir, int gen, List<String[]> into) {
        indexPending++;
        workspace.listFiles(dir, new BridgeClient.Callback<BridgeClient.DirListing>() {
            @Override
            public void onSuccess(BridgeClient.DirListing value) {
                if (gen != indexGen) return;
                if (value != null) {
                    for (BridgeClient.FileEntry e : value.items) {
                        if (into.size() >= INDEX_MAX) break;
                        if ("dir".equals(e.type)) {
                            if (!shouldHideDir(e.name)) indexWalk(e.path, gen, into);
                        } else {
                            into.add(new String[] {normalizeKey(e.path), e.name});
                        }
                    }
                }
                done();
            }

            @Override
            public void onError(String message) {
                if (gen != indexGen) return;
                done();
            }

            private void done() {
                indexPending--;
                if (indexPending <= 0) {
                    indexPending = 0;
                    indexReady = true;
                    searchIndex.clear();
                    searchIndex.addAll(into);
                }
                // Shown once the walk is complete ("Searching…" until then; a local walk is quick).
                if (!searchQuery.isEmpty() && indexReady) rebuildTree();
            }
        });
    }

    /** A hit and how good it is (lower is better). */
    private static final class Hit {
        final String path;
        final String name;
        final int score;

        Hit(String path, String name, int score) {
            this.path = path;
            this.name = name;
            this.score = score;
        }
    }

    /**
     * Every word of the query must be in the file's path; the name starting with the query beats
     * the name containing it, which beats only the folders matching. Shorter names first.
     */
    private List<Hit> searchHits() {
        String q = searchQuery.toLowerCase(Locale.US);
        String[] words = q.split("\\s+");
        List<Hit> hits = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<String[]> candidates = new ArrayList<>(searchIndex);
        for (BridgeClient.LibraryEntry e : vizFiles) {
            // A visualization is found by its title, as the list shows it.
            candidates.add(new String[] {normalizeKey(e.path), labelFor(e.name) + ".viz"});
        }
        for (String[] f : candidates) {
            if (!seen.add(f[0])) continue;
            String name = f[1].toLowerCase(Locale.US);
            String path = f[0].toLowerCase(Locale.US);
            boolean all = true;
            for (String w : words) {
                if (!w.isEmpty() && !name.contains(w) && !path.contains(w)) {
                    all = false;
                    break;
                }
            }
            if (!all) continue;
            int score = name.startsWith(q) ? 0 : name.contains(q) ? 1000 : 2000;
            hits.add(new Hit(f[0], f[1], score + Math.min(999, name.length())));
        }
        java.util.Collections.sort(hits, (a, b) -> a.score != b.score
                ? Integer.compare(a.score, b.score) : a.name.compareToIgnoreCase(b.name));
        return hits;
    }

    private String firstSearchHit() {
        if (searchQuery.isEmpty()) return null;
        List<Hit> hits = searchHits();
        return hits.isEmpty() ? null : hits.get(0).path;
    }

    private void addSearchResults() {
        List<Hit> hits = searchHits();
        if (hits.isEmpty()) {
            addSectionHeader(indexReady ? "No matches" : "Searching…");
            if (indexReady) addQuietLine("Nothing in " + (projectName != null ? projectName : "this project")
                    + " or Shared is called “" + searchQuery + "”");
            return;
        }
        int n = Math.min(SEARCH_SHOWN, hits.size());
        addSectionHeader(hits.size() == 1 ? "1 file" : (hits.size() > n ? n + "+ files" : hits.size() + " files"));
        for (int i = 0; i < n; i++) {
            Hit h = hits.get(i);
            addFileRow(h.path, highlight(labelFor(h.name)), whereOf(h.path), false);
        }
    }

    /** The name with the query's words in the primary colour. */
    private CharSequence highlight(String label) {
        android.text.SpannableString s = new android.text.SpannableString(label);
        String lower = label.toLowerCase(Locale.US);
        for (String w : searchQuery.toLowerCase(Locale.US).split("\\s+")) {
            if (w.isEmpty()) continue;
            int at = lower.indexOf(w);
            if (at < 0) continue;
            s.setSpan(new android.text.style.ForegroundColorSpan(colorPrimary), at, at + w.length(), 0);
            s.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), at, at + w.length(), 0);
        }
        return s;
    }

    private void appendVisible(Node node, boolean isRoot) {
        if (!isRoot) addRow(node);
        if (node.isDir() && node.expanded) {
            if (node.loading && node.children.isEmpty()) {
                addLoadingRow(node.depth + (isRoot ? 0 : 1));
            }
            for (Node child : node.children) {
                appendVisible(child, false);
            }
        }
    }

    private void addLoadingRow(int depth) {
        TextView t = new TextView(getContext());
        t.setText("Loading…");
        t.setTextColor(colorOnVariant);
        t.setTextSize(ROW_SUB_SP);
        t.setPadding(dp(ROW_PAD + ROW_ICON + ROW_GAP) + Math.max(0, depth - 1) * dp(INDENT),
                dp(MainActivity.SPACE_SM), dp(ROW_PAD), dp(MainActivity.SPACE_SM));
        treeList.addView(t, matchWrap());
    }

    private void addRow(Node node) {
        Context ctx = getContext();
        // Depth indent only — no extra left gutter / expand chevrons.
        Row r = buildRow(Math.max(0, node.depth - 1) * dp(INDENT), iconFor(node),
                colorFor(node), node.name, null,
                node.isDir() ? null : node.path);
        LinearLayout row = r.view;
        GradientDrawable rowBg = r.bg;

        row.setOnClickListener(v -> {
            if (node.isDir()) {
                toggleExpand(node);
            } else {
                openFile(node.path);
            }
        });

        // Long-press opens the menu; keep the finger down and move to drag the item
        // onto a folder (moves it) or onto the canvas (places it).
        final float[] down = new float[2];
        final boolean[] armed = new boolean[1];
        final M3Menu[] menu = new M3Menu[1];
        row.setOnLongClickListener(v -> {
            armed[0] = true;
            menu[0] = showItemMenu(v, node.path, node.name, node.isDir(), false);
            return true;
        });

        final int slop = android.view.ViewConfiguration.get(ctx).getScaledTouchSlop();
        row.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    down[0] = ev.getRawX();
                    down[1] = ev.getRawY();
                    armed[0] = false;
                    rowBg.setColor(colorRowPress);
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (armed[0] && Math.hypot(ev.getRawX() - down[0], ev.getRawY() - down[1]) > slop * 2) {
                        armed[0] = false;
                        if (menu[0] != null) menu[0].dismiss();
                        rowBg.setColor(r.rest);
                        startRowDrag(row, node.path, node.isDir());
                        return true;
                    }
                    break;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    armed[0] = false;
                    rowBg.setColor(r.rest);
                    break;
                default:
                    break;
            }
            return false;
        });
        if (node.isDir()) makeDropTarget(row, node.path, rowBg);

        treeList.addView(row, matchWrap());
    }

    private void showToolFavoriteMenu(View anchor, String favId) {
        anchor.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        FavoritesStore fav = FavoritesStore.get(getContext());
        boolean on = fav.isFavorite(favId);
        new M3Menu(getContext())
                .add(R.drawable.ic_star, on ? "Remove from favorites" : "Add to favorites", () -> fav.toggle(favId))
                .showUnder(anchor);
    }

    private M3Menu showItemMenu(View anchor, String path, String label, boolean isDir, boolean inRecent) {
        anchor.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        FavoritesStore fav = FavoritesStore.get(getContext());
        String id = FavoritesStore.fileId(path);
        boolean on = fav.isFavorite(id);
        final String pasteDir = isDir ? path : parentOf(path);
        M3Menu m = new M3Menu(getContext());
        if (!isDir && path.toLowerCase(Locale.US).endsWith(".viz")) {
            m.add(R.drawable.ic_image, "Place on page", () -> {
                if (listener != null) listener.onPlaceViz(path);
            });
            m.divider();
        }
        if (isDir) {
            m.add(R.drawable.ic_folder_add, "New folder here", () -> promptNewFolder(path));
            m.add(R.drawable.ic_upload, "Upload file here\u2026", () -> {
                if (listener != null) listener.onUploadInto(path);
            });
            m.add(R.drawable.ic_description, "Upload as reference\u2026", () -> {
                if (listener != null) listener.onUploadAs(path, "reference");
            });
            m.add(R.drawable.ic_check_circle, "Upload as learning goal\u2026", () -> {
                if (listener != null) listener.onUploadAs(path, "goal");
            });
        }
        if (clipPath != null) {
            m.add(R.drawable.ic_paste, (clipCut ? "Move \u201c" : "Paste \u201c") + leafOf(clipPath) + "\u201d here",
                    () -> pasteInto(pasteDir));
        }
        m.divider();
        m.add(R.drawable.ic_chat, "Add to chat", () -> {
            if (listener != null) listener.onAddToChat(path, isDir);
        });
        m.add(R.drawable.ic_edit, "Rename", () -> promptRename(path));
        m.add(R.drawable.ic_cut, "Cut", () -> clipFor(path, true));
        m.add(R.drawable.ic_copy, "Copy", () -> clipFor(path, false));
        if (!isDir && isChatDocument(path)) {
            m.divider();
            m.add(R.drawable.ic_description, "Use as reference", () -> {
                if (listener != null) listener.onUseInChat(path, "reference");
            });
            m.add(R.drawable.ic_check_circle, "Use as learning goal", () -> {
                if (listener != null) listener.onUseInChat(path, "goal");
            });
            m.divider();
        }
        m.add(R.drawable.ic_download, "Save to Downloads", () -> {
            if (listener != null) listener.onDownload(path, isDir);
        });
        if (!isDir) {
            m.add(R.drawable.ic_open_in_new, "Drag to canvas", () -> startRowDrag(anchor, path));
        }
        if (!isDir && path.toLowerCase(Locale.US).endsWith(".pdf") && listener != null && listener.neoPenAvailable()) {
            m.add(R.drawable.ic_ink, "Print for NeoPen", () -> listener.onPrintForNeoPen(path));
        }
        m.add(R.drawable.ic_star, on ? "Remove from favorites" : "Add to favorites", () -> {
            fav.toggle(id);
            rebuildTree();
        });
        if (inRecent) {
            m.add(R.drawable.ic_close, "Remove from recent", () -> RecentFiles.remove(getContext(), path));
        }
        m.divider();
        m.addDestructive(R.drawable.ic_delete, "Delete", () -> confirmDelete(path, isDir));
        m.showUnder(anchor);
        return m;
    }

    /** A file the agent can read as source material: PDFs, text and Office documents. */
    private static boolean isChatDocument(String path) {
        String n = path == null ? "" : path.toLowerCase(Locale.US);
        return n.matches(".*\\.(pdf|txt|md|markdown|rtf|tex|csv|doc|docx|ppt|pptx|odt|html?)$");
    }

    /** Cut or Copy: remember the item; a long-press on a folder pastes it there. */
    private void clipFor(String path, boolean cut) {
        clipPath = path;
        clipCut = cut;
        if (listener != null) {
            listener.onExplorerMessage((cut ? "Cut " : "Copied ") + "\u201c" + leafOf(path)
                    + "\u201d \u2014 long-press a folder to paste");
        }
    }

    private void openFile(String path) {
        if (path == null || listener == null) return;
        persistScroll();
        String lower = path.toLowerCase(Locale.US);
        boolean image = lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".webp") || lower.endsWith(".gif");
        if (!image && !normalizeKey(path).equals(currentPath)) {
            tappedPath = normalizeKey(path);
            tappedUntil = android.os.SystemClock.uptimeMillis() + 4000;
            rebuildTree();
        }
        if (lower.endsWith(".pdf")) listener.onOpenPdfDocument(path);
        else if (lower.endsWith(".viz")) listener.onOpenViz(path);
        else if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".webp") || lower.endsWith(".gif")) listener.onAddImageToCanvas(path);
        else listener.onOpenFile(path);
    }

    private int iconFor(Node node) {
        if (node.isDir()) {
            return node.expanded ? R.drawable.ic_folder_open : R.drawable.ic_folder;
        }
        String n = node.name.toLowerCase(Locale.US);
        if (n.endsWith(".viz")) return R.drawable.ic_viz;
        if (n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")
                || n.endsWith(".webp") || n.endsWith(".gif")) {
            return R.drawable.ic_image;
        }
        if (n.endsWith(".pdf")) return R.drawable.ic_pdf;
        if (n.endsWith(".sh")) return R.drawable.ic_script;
        if (n.endsWith(".apk")) return R.drawable.ic_download;
        if (n.endsWith(".inkext") || n.endsWith(".inkmod")) return R.drawable.ic_extension;
        if (n.endsWith(".py") || n.endsWith(".js") || n.endsWith(".mjs")
                || n.endsWith(".java") || n.endsWith(".kt") || n.endsWith(".c") || n.endsWith(".cpp")
                || n.endsWith(".h") || n.endsWith(".ts") || n.endsWith(".tsx")
                || n.endsWith(".json") || n.endsWith(".xml") || n.endsWith(".md")
                || n.endsWith(".txt") || n.endsWith(".css") || n.endsWith(".html")) {
            return R.drawable.ic_code;
        }
        return R.drawable.ic_file;
    }

    /**
     * A colour per kind of file, from the theme (its accent and code colours), softened toward
     * the muted text tone so the list stays calm, as the chat switcher is, without going grey.
     */
    private int colorFor(Node node) {
        ThemeConfig.AppTheme t = ThemeConfig.current();
        int c;
        if (node.isDir()) {
            c = t.primary;
        } else {
            String n = node.name.toLowerCase(Locale.US);
            if (n.endsWith(".pdf")) c = t.code.keyword;
            else if (n.endsWith(".viz") || n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")
                    || n.endsWith(".webp") || n.endsWith(".gif")) c = t.code.string;
            else if (n.endsWith(".md") || n.endsWith(".txt") || n.endsWith(".rst")) c = colorOnVariant;
            else c = t.code.number;
        }
        return mix(c, colorOnVariant, ICON_MUTE);
    }

    /** How far a file icon's colour leans toward the muted text tone (0 = full colour). */
    private static final float ICON_MUTE = 0.4f;

    private static int mix(int a, int b, float f) {
        int r = Math.round(((a >> 16) & 0xFF) * (1 - f) + ((b >> 16) & 0xFF) * f);
        int g = Math.round(((a >> 8) & 0xFF) * (1 - f) + ((b >> 8) & 0xFF) * f);
        int bl = Math.round((a & 0xFF) * (1 - f) + (b & 0xFF) * f);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    private boolean anyLoading(Node n) {
        if (n == null) return false;
        if (n.loading) return true;
        if (n.isDir() && n.expanded) {
            for (Node c : n.children) {
                if (anyLoading(c)) return true;
            }
        }
        return false;
    }

    void onShown() {
        // The open file may have changed while the panel was away: its highlight follows.
        if (inbox.stale() || !shownCurrentPath().equals(currentPath)) rebuildTree();
        restoreScrollSoon();
    }

    /**
     * Re-read every folder that is currently open.
     *
     * <p>The tree was loaded once and never revisited, so a file created or deleted
     * outside the app — by the agent, a script, or on the Mac — simply never showed
     * up. Expansion state and scroll position are kept: loadChildren rebuilds a
     * folder's children in place and re-expands from EXPANDED.
     */
    void reloadOpenFolders() {
        if (workspace == null || root == null) return;
        persistScroll();
        reloadExpanded(root);
        invalidateSearchIndex();
        restoreScrollSoon();
    }

    private void reloadExpanded(Node dir) {
        if (dir == null || !dir.isDir()) return;
        if (!dir.expanded && dir != root) return;
        // Snapshot first: loadChildren replaces the list it walks.
        List<Node> subdirs = new ArrayList<>();
        for (Node c : dir.children) {
            if (c.isDir() && c.expanded && c.loaded) subdirs.add(c);
        }
        if (dir.loaded || dir == root) loadChildren(dir);
        for (Node c : subdirs) reloadExpanded(c);
    }

    private void restoreScrollSoon() {
        if (pendingLoads > 0 || anyLoading(root)) return;
        // Read the position when the post runs, not now: a scroll or fling in between
        // must not be yanked back to where the list was when the refresh started.
        scroll.post(() -> {
            final int y = savedScrollY;
            scroll.scrollTo(0, y);
            scroll.post(() -> scroll.scrollTo(0, Math.min(y, maxScroll())));
        });
    }

    private int maxScroll() {
        View child = scroll.getChildAt(0);
        if (child == null) return 0;
        return Math.max(0, child.getHeight() - scroll.getHeight());
    }

    private void tint(ImageView iv, int color) {
        if (iv == null) return;
        // Clear XML android:tint, then apply a strong SRC_IN so type colors actually show.
        Drawable d = iv.getDrawable();
        if (d != null) {
            d = d.mutate();
            d.setTintList(null);
            d.setColorFilter(color, PorterDuff.Mode.SRC_IN);
            iv.setImageDrawable(d);
        }
        iv.setColorFilter(color, PorterDuff.Mode.SRC_IN);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---- pull to sync -----------------------------------------------------------------

    /** Height of the ring's box; the list moves down at most this far while syncing. */
    private static final int PULL_RING_BOX = 56;
    /** How far the finger travels (dp) until letting go syncs. */
    private static final int PULL_TO_SYNC = 140;
    /** How far the list follows the finger at most (dp). */
    private static final int PULL_MAX_OFFSET = 96;
    /** A sync that never reports back still lets the ring go after this long. */
    private static final long PULL_SYNC_GIVE_UP_MS = 90_000L;

    private PullToSyncRing pullRing;
    /** The finger went down with the list at its top: a pull down may start. */
    private boolean pullArmed;
    private boolean pulling;
    /** A pull was called off mid-touch: the rest of that touch is ignored. */
    private boolean pullSwallow;
    private boolean pullSyncing;
    private boolean pullReadyFelt;
    private float pullStartY;
    private long pullDownTime;
    private float pullOffset;
    private android.animation.ValueAnimator pullAnim;

    /**
     * Pulling the list down past its top syncs with the computer. Works whether or not the list
     * is long enough to scroll. Takes the gesture (and cancels the rows' press) only once the
     * finger has clearly moved down from the top, and only before a row's long press fired, so
     * dragging a file out of the list is untouched. True = consumed.
     */
    private boolean pullTouch(android.view.MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case android.view.MotionEvent.ACTION_DOWN:
                pullSwallow = false;
                pullArmed = !pullSyncing && scroll.getScrollY() == 0;
                pulling = false;
                pullStartY = ev.getY();
                pullDownTime = ev.getEventTime();
                return false;
            case android.view.MotionEvent.ACTION_POINTER_DOWN:
                // A second finger is something else (a pinch): the pull springs back, and the
                // rest of this touch goes nowhere (the list already had its cancel).
                pullArmed = false;
                if (pulling) {
                    pulling = false;
                    pullSwallow = true;
                    releasePull(false);
                }
                return pullSwallow;
            case android.view.MotionEvent.ACTION_MOVE: {
                if (pullSwallow) return true;
                if (pulling) {
                    float drag = Math.max(0f, ev.getY() - pullStartY);
                    setPullOffset(Math.min(dp(PULL_MAX_OFFSET), drag * 0.5f));
                    pullRing.setCharge(drag / dp(PULL_TO_SYNC));
                    boolean ready = pullRing.ready();
                    if (ready && !pullReadyFelt) {
                        performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
                    }
                    pullReadyFelt = ready;
                    return true;
                }
                if (!pullArmed) return false;
                float dy = ev.getY() - pullStartY;
                int slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
                if (dy < -slop || scroll.getScrollY() != 0
                        || ev.getEventTime() - pullDownTime > android.view.ViewConfiguration.getLongPressTimeout()) {
                    pullArmed = false;
                    return false;
                }
                if (dy <= slop) return false;
                pulling = true;
                pullArmed = false;
                pullReadyFelt = false;
                pullStartY = ev.getY();
                if (pullAnim != null) pullAnim.cancel();
                pullRing.setRingScale(1f);
                return true;
            }
            case android.view.MotionEvent.ACTION_UP:
            case android.view.MotionEvent.ACTION_CANCEL:
                pullArmed = false;
                if (pullSwallow) {
                    pullSwallow = false;
                    return true;
                }
                if (!pulling) return false;
                pulling = false;
                releasePull(ev.getActionMasked() == android.view.MotionEvent.ACTION_UP && pullRing.ready());
                return true;
            default:
                return pulling || pullSwallow;
        }
    }

    private void setPullOffset(float offset) {
        pullOffset = offset;
        treeList.setTranslationY(offset);
        // The ring sits in the middle of the gap the list leaves.
        pullRing.setTranslationY(offset / 2f - dp(PULL_RING_BOX) / 2f);
    }

    /** Let go: sync (the ring stays, spinning) or spring back. */
    private void releasePull(boolean sync) {
        if (!sync) {
            animatePull(0f, null, () -> pullRing.setCharge(0f));
            return;
        }
        pullSyncing = true;
        pullRing.setSpinning(true);
        animatePull(dp(PULL_RING_BOX), null, null);
        final boolean[] finished = new boolean[1];
        final Runnable done = () -> {
            if (finished[0]) return;
            finished[0] = true;
            finishPullSync();
        };
        postDelayed(done, PULL_SYNC_GIVE_UP_MS);
        if (listener != null) listener.onPullToSync(() -> post(done));
        else post(done);
    }

    private void finishPullSync() {
        pullRing.setSpinning(false);
        float from = pullOffset;
        animatePull(0f, f -> pullRing.setRingScale(from <= 0f ? 0f : pullOffset / from), () -> {
            pullRing.setCharge(0f);
            pullRing.setRingScale(1f);
            pullSyncing = false;
        });
    }

    private void animatePull(float to, java.util.function.Consumer<Float> frame, Runnable end) {
        if (pullAnim != null) pullAnim.cancel();
        android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(pullOffset, to);
        a.setDuration(220);
        a.setInterpolator(new android.view.animation.DecelerateInterpolator());
        a.addUpdateListener(v -> {
            setPullOffset((float) v.getAnimatedValue());
            if (frame != null) frame.accept(pullOffset);
        });
        final boolean[] cancelled = new boolean[1];
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationCancel(android.animation.Animator anim) {
                cancelled[0] = true;
            }

            @Override
            public void onAnimationEnd(android.animation.Animator anim) {
                if (!cancelled[0] && end != null) end.run();
            }
        });
        pullAnim = a;
        a.start();
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
