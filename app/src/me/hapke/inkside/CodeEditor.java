package me.hapke.inkside;

import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The code / viz editor side panel: loading, saving, running scripts, find bar and panel motion.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class CodeEditor {
    private final MainActivity act;

    private LinearLayout editorShell;
    private View editorScrim;
    private FrameLayout editorTextWrap;
    private GradientDrawable editorTextWrapBg;
    private GradientDrawable editorOutputBg;
    private TextView editorTitle;
    /** The open file's tools, shown in the app's tool bar (built here, placed there). */
    private LinearLayout fileTools;

    /** The open file's tool row, for the app's tool bar; null until the editor is built. */
    LinearLayout fileTools() {
        return fileTools;
    }

    /** Source is shown (not a visualization, not rendered Markdown): it can be run or edited. */
    boolean sourceShown() {
        return act.editorVizArtifact == null && !(MarkdownViewer.isMarkdown(act.scriptEditorPath) && mdPreview)
                && act.scriptEditorPath != null;
    }

    /** View only on or off (the More menu's row on a phone). */
    void toggleViewOnly() {
        toggleEditorViewOnly();
    }

    /** Runs the open file (the More menu's row on a phone). */
    void runOpenFile() {
        runEditorFile();
    }

    /** The open file's name, for the right end of the app's tool bar. */
    TextView fileTitle() {
        return editorTitle;
    }
    private ImageView editorFindToggle;
    private ImageView editorViewOnlyToggle;
    private View editorFindBar;
    private ImageView editorUndoButton;
    private ImageView editorRedoButton;
    private ImageView editorRunButton;
    /** Visualizations only: put this one on the page as a live element. */
    /** This touch began on a visualization: its sliders get the drag, the panel does not slide. */
    private boolean editorTouchInViz;

    private ProgressBar editorRunSpinner;
    private LinearLayout editorOutputWrap;
    private TextView editorOutputStatus;
    private TextView editorOutputClear;
    private TextView editorOutput;
    private ScrollView editorOutputScroll;

    private WebView editorVizWeb;
    /** Rendered view of a Markdown file, over the source; see {@link #mdPreview}. */
    private MarkdownViewer editorMd;
    private ImageView editorMdToggle;
    /**
     * A Markdown file shows rendered until the pencil switches to its source; every newly
     * opened Markdown file starts rendered again.
     */
    private boolean mdPreview = true;

    /** Set while the buffer is replaced programmatically so the load is not seen as an edit. */
    private boolean editorLoading = false;
    private boolean editorRunning = false;

    private boolean editorPanelDragging = false;
    private float editorSlideStartRawX;
    private float editorSlideStartTx;
    private float editorDragStartRawX;
    private float editorDragStartRawY;
    private VelocityTracker editorVelocityTracker;

    private FrameLayout.LayoutParams editorResizeHandleLp;

    private int editorResizeStartWidth;
    private int editorResizePendingWidth;
    private float editorResizeStartRawX;
    private float editorResizeLastRawX;
    private final Runnable editorAutoSaveRunnable;

    private EditText findInput;
    private EditText replaceInput;
    private TextView findCount;
    private TextView findReplaceOne;
    private TextView findReplaceAll;

    private static final long EDITOR_AUTOSAVE_MS = 700L;
    /**
     * The open file as it was on disk when the editor last read or wrote it. A save checks the
     * file is still that: sync or the agent may have changed it meanwhile, and that version
     * must not simply be written over.
     */
    private String editorBaseText;
    private String editorBasePath;
    /** Open file too long for the editor: it shows the beginning, and never saves over the whole. */
    private String editorClampedPath;
    private String clampWarned;

    CodeEditor(MainActivity act) {
        this.act = act;
        editorAutoSaveRunnable = () -> {
            if (act.isDead()) return;
            if (act.editorDirty && act.scriptEditorPath != null) saveScriptEditorQuiet();
        };
    }

    private static JSONObject defaultArgsFromParams(JSONObject params) {
        JSONObject args = new JSONObject();
        if (params == null) return args;
        try {
            java.util.Iterator<String> keys = params.keys();
            while (keys.hasNext()) {
                String name = keys.next();
                JSONObject spec = params.optJSONObject(name);
                if (spec != null) args.put(name, spec.optString("default", ""));
            }
        } catch (Exception ignored) {
        }
        return args;
    }

    /** Opens {@code path} in the docked editor panel, autosaving prior dirty buffer first. */
    void openScriptEditor(String path) {
        if (path == null || path.isEmpty()) return;
        if (path.toLowerCase(java.util.Locale.US).endsWith(".viz")) {
            openVizFile(path);
            return;
        }
        // Apps, extensions and root modules are installed, not read as text.
        if (PackageOpener.handles(path)) {
            act.packageOpener.open(path);
            return;
        }
        RecentFiles.note(act, path);
        act.overflowMenu.noteRecentFile(path);
        ensureEditorPanel();
        if (path.equals(act.scriptEditorPath) && act.editorVizArtifact == null) {
            showEditorPanel();
            return;
        }
        if (act.editorDirty && act.scriptEditorPath != null && act.editorVizArtifact == null) {
            final String next = path;
            saveScriptEditorQuiet(() -> {
                enterCodeEditorMode();
                loadEditorFile(next);
                showEditorPanel();
            });
            return;
        }
        enterCodeEditorMode();
        loadEditorFile(path);
        showEditorPanel();
    }

    /** A tapped link in a rendered Markdown file to another workspace file. */
    private void openMarkdownLink(String path) {
        String lower = path.toLowerCase(java.util.Locale.US);
        if (lower.endsWith(".pdf")) act.documents.openPdfDocument(path);
        else if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".webp") || lower.endsWith(".gif")) {
            act.canvasDrops.addAssetToCanvasCenter(path, false);
        } else {
            openScriptEditor(path);
        }
    }

    /**
     * Open a {@code .viz} pointer from the explorer. Never shows source — only the
     * rendered HTML under {@code .artifacts/}.
     */
    void openVizFile(String vizPath) {
        if (vizPath == null || vizPath.isEmpty()) return;
        RecentFiles.note(act, vizPath);
        ensureEditorPanel();
        Runnable load = () -> {
            act.scriptEditorPath = vizPath;
            act.openFile = vizPath;
            setEditorDirty(false);
            // Resolve pointer: optional one-line artifact name, else same stem as .viz.
            act.workspace.readFile(vizPath, new BridgeClient.Callback<BridgeClient.FileContent>() {
                @Override
                public void onSuccess(BridgeClient.FileContent file) {
                    if (act.isDead()) return;
                    if (!vizPath.equals(act.scriptEditorPath)) return;
                    String artifact = artifactNameFromViz(vizPath, file != null ? file.text : null);
                    showVizInEditor(vizPath, artifact);
                }

                @Override
                public void onError(String message) {
                    if (act.isDead()) return;
                    if (!vizPath.equals(act.scriptEditorPath)) return;
                    // Missing/unreadable pointer still opens by stem convention.
                    showVizInEditor(vizPath, artifactNameFromViz(vizPath, null));
                }
            });
            showEditorPanel();
        };
        if (act.editorDirty && act.scriptEditorPath != null && act.editorVizArtifact == null) {
            saveScriptEditorQuiet(load);
        } else {
            load.run();
        }
    }

    /** The artifact HTML a .viz points at (read from the pointer, else by its stem). */
    void resolveVizArtifact(String vizPath, java.util.function.Consumer<String> then) {
        act.workspace.readFile(vizPath, new BridgeClient.Callback<BridgeClient.FileContent>() {
            @Override
            public void onSuccess(BridgeClient.FileContent file) {
                if (act.isDead()) return;
                then.accept(artifactNameFromViz(vizPath, file != null ? file.text : null));
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                then.accept(artifactNameFromViz(vizPath, null));
            }
        });
    }

    /** First non-empty non-comment line, or {@code {stem}.html} from the .viz path. */
    private static String artifactNameFromViz(String vizPath, String text) {
        if (text != null) {
            for (String raw : text.split("\n")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.startsWith(".artifacts/")) line = line.substring(".artifacts/".length());
                int slash = line.lastIndexOf('/');
                if (slash >= 0) line = line.substring(slash + 1);
                if (!line.isEmpty()) {
                    if (!line.toLowerCase(java.util.Locale.US).endsWith(".html")) line = line + ".html";
                    return line;
                }
            }
        }
        String base = baseName(vizPath);
        if (base.toLowerCase(java.util.Locale.US).endsWith(".viz")) {
            base = base.substring(0, base.length() - 4);
        }
        return base + ".html";
    }

    void showVizInEditor(String vizPath, String artifactHtml) {
        act.overflowMenu.noteRecentFile(vizPath);
        ensureEditorPanel();
        enterVizEditorMode();
        act.editorVizArtifact = artifactHtml;
        act.scriptEditorPath = vizPath;
        act.openFile = vizPath;
        if (act.scriptEditorInput != null) {
            setEditorText("");
            act.scriptEditorInput.setHint(null);
        }
        if (editorVizWeb != null) {
            String url = act.artifactUrl(artifactHtml);
            editorVizWeb.loadUrl(url);
        }
        refreshEditorHeader();
        clearEditorOutput();
    }

    private void enterVizEditorMode() {
        ensureEditorPanel();
        if (act.scriptEditorInput != null) act.scriptEditorInput.setVisibility(View.GONE);
        if (editorVizWeb != null) editorVizWeb.setVisibility(View.VISIBLE);
        if (editorMd != null) editorMd.setVisible(false);
        if (editorMdToggle != null) editorMdToggle.setVisibility(View.GONE);
        if (editorFindBar != null) editorFindBar.setVisibility(View.GONE);
        if (editorOutputWrap != null) editorOutputWrap.setVisibility(View.GONE);
        setEditorChromeForViz(true);
    }

    private void enterCodeEditorMode() {
        act.editorVizArtifact = null;
        if (vizControls != null) vizControls.clear();
        if (editorVizWeb != null) {
            editorVizWeb.stopLoading();
            editorVizWeb.loadUrl("about:blank");
            editorVizWeb.setVisibility(View.GONE);
        }
        if (act.scriptEditorInput != null) act.scriptEditorInput.setVisibility(View.VISIBLE);
        setEditorChromeForViz(false);
    }

    private void setEditorChromeForViz(boolean viz) {
        int gone = View.GONE;
        int visible = View.VISIBLE;
        syncEditorPaper();
        // The tool bar changes over smoothly when the file's kind of tools changes.
        if (editorUndoButton != null && (editorUndoButton.getVisibility() == visible) == viz) {
            act.animateToolbarChange();
        }
        if (editorUndoButton != null) editorUndoButton.setVisibility(viz ? gone : visible);
        if (editorRedoButton != null) editorRedoButton.setVisibility(viz ? gone : visible);
        if (editorFindToggle != null) editorFindToggle.setVisibility(viz ? gone : visible);
        // On a phone the bar has room for the file's main tools only; View only and Run are in
        // its More menu there (OverflowMenu), so the bar stays one centred pill.
        boolean roomy = !act.compactScreen();
        if (editorViewOnlyToggle != null) editorViewOnlyToggle.setVisibility(viz || !roomy ? gone : visible);
        if (editorRunButton != null) editorRunButton.setVisibility(viz || !roomy ? gone : visible);
        act.refreshFileDivider();
    }

    /** Whether the touch {@code ev} (in raw coordinates) is on {@code v}, shown. */
    private static boolean touchInView(View v, MotionEvent ev) {
        if (v == null || !v.isShown()) return false;
        int[] at = new int[2];
        v.getLocationOnScreen(at);
        float x = ev.getRawX();
        float y = ev.getRawY();
        return x >= at[0] && x < at[0] + v.getWidth() && y >= at[1] && y < at[1] + v.getHeight();
    }

    /**
     * Extensions that are never source. Loading one into the editor decodes a binary
     * as text and hands EditText a megabyte of garbage to line-break.
     */
    private static final java.util.Set<String> EDITOR_BINARY_EXTS = new java.util.HashSet<>(
            java.util.Arrays.asList(
                    "docx", "doc", "xlsx", "xls", "pptx", "ppt", "odt", "ods", "odp",
                    "pdf", "zip", "gz", "tar", "7z", "rar", "jar", "apk",
                    "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "tiff",
                    "mp3", "mp4", "wav", "mov", "avi", "mkv", "webm", "ogg",
                    "ttf", "otf", "woff", "woff2", "so", "dll", "dylib", "bin",
                    "pyc", "class", "o", "a", "npy", "npz", "db", "sqlite",
                    "viz"));

    private static String extensionOf(String path) {
        if (path == null) return "";
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        if (dot <= slash || dot == path.length() - 1) return "";
        return path.substring(dot + 1).toLowerCase(java.util.Locale.US);
    }

    /** Cheap sniff for content that is not text, whatever the name says. */
    private static boolean looksBinary(String text) {
        if (text == null || text.isEmpty()) return false;
        int n = Math.min(text.length(), 4000);
        int odd = 0;
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (c == '\0') return true;
            // Control characters outside tab/newline/CR, and the replacement char a
            // failed UTF-8 decode leaves behind.
            if ((c < 0x09) || (c > 0x0D && c < 0x20) || c == 0xFFFD) odd++;
        }
        return odd * 100 / n > 5;
    }

    /**
     * Why this file must not go into the editor, or null if it may.
     *
     * <p>A 1.08MB .docx restored into the editor at launch was enough to hang the main
     * thread inside LineBreaker for over five seconds — the app ANR'd on every open.
     */
    private String editorRefusal(String path, String text) {
        if (EDITOR_BINARY_EXTS.contains(extensionOf(path))) {
            return "Not a text file: ." + extensionOf(path);
        }
        if (looksBinary(text)) return "Not a text file (binary content)";
        return null;
    }

    /** Keep the buffer to something the layout pass can chew through. */
    private String clampEditorText(String text) {
        if (text == null) return "";
        if (text.length() <= MainActivity.MAX_EDITOR_BUFFER_CHARS) return text;
        return text.substring(0, MainActivity.MAX_EDITOR_BUFFER_CHARS)
                + "\n\n… truncated at " + MainActivity.MAX_EDITOR_BUFFER_CHARS + " characters …\n";
    }

    void loadEditorFile(final String path) {
        ensureEditorPanel();
        if (act.scriptEditorInput == null) return;
        enterCodeEditorMode();
        if (EDITOR_BINARY_EXTS.contains(extensionOf(path))) {
            act.scriptEditorPath = null;
            act.openFile = null;
            setEditorText("");
            act.scriptEditorInput.setHint("Not a text file: ." + extensionOf(path));
            refreshEditorHeader();
            return;
        }
        if (!path.equals(act.scriptEditorPath)) mdPreview = true;
        act.scriptEditorPath = path;
        act.openFile = path;
        act.rememberLastEditorFile(path);
        setEditorText("");
        act.scriptEditorInput.setHint("Loading…");
        syncMarkdownView();
        clearEditorOutput();
        refreshEditorHeader();
        act.workspace.readFile(path, new BridgeClient.Callback<BridgeClient.FileContent>() {
            @Override
            public void onSuccess(BridgeClient.FileContent file) {
                if (act.isDead() || act.scriptEditorInput == null) return;
                if (!path.equals(act.scriptEditorPath)) return;
                String restored = act.pendingEditorText;
                act.pendingEditorText = null;
                String text = restored != null ? restored : file.text;
                String refusal = editorRefusal(path, text);
                if (refusal != null) {
                    setEditorText("");
                    act.scriptEditorInput.setHint(refusal);
                    syncMarkdownView();
                    setEditorDirty(false);
                    return;
                }
                act.scriptEditorInput.setHint(null);
                // A new, empty note opens ready to write in, not as an empty page.
                if (text == null || text.trim().isEmpty()) mdPreview = false;
                editorClampedPath = text != null && text.length() > MainActivity.MAX_EDITOR_BUFFER_CHARS ? path : null;
                setEditorText(clampEditorText(text));
                setEditorDirty(restored != null && !restored.equals(file.text));
                editorBasePath = path;
                editorBaseText = file.text != null ? file.text : "";
                refreshFindCount();
            }

            @Override
            public void onError(String message) {
                if (act.isDead() || act.scriptEditorInput == null) return;
                if (!path.equals(act.scriptEditorPath)) return;
                String restored = act.pendingEditorText;
                act.pendingEditorText = null;
                if (restored != null) {
                    String refusal = editorRefusal(path, restored);
                    if (refusal != null) {
                        setEditorText("");
                        act.scriptEditorInput.setHint(refusal);
                        syncMarkdownView();
                        return;
                    }
                    act.scriptEditorInput.setHint(null);
                    setEditorText(clampEditorText(restored));
                    setEditorDirty(true);
                    return;
                }
                act.scriptEditorInput.setHint("Failed to load: " + message);
                syncMarkdownView();
            }
        });
    }

    private void setEditorText(String text) {
        if (act.scriptEditorInput == null) return;
        editorLoading = true;
        act.scriptEditorInput.setInitialText(text);
        editorLoading = false;
        setEditorDirty(false);
        syncMarkdownView();
    }

    private boolean markdownOpen() {
        return act.editorVizArtifact == null && MarkdownViewer.isMarkdown(act.scriptEditorPath);
    }

    /**
     * Shows the rendered view over the source while a Markdown file is open in preview, with
     * the buffer's current text (unsaved edits included); hides it otherwise.
     */
    private void syncMarkdownView() {
        if (editorMd == null) return;
        boolean show = markdownOpen() && mdPreview;
        if (show) {
            CharSequence t = act.scriptEditorInput != null ? act.scriptEditorInput.getText() : null;
            CharSequence hint = act.scriptEditorInput != null ? act.scriptEditorInput.getHint() : null;
            // While loading (or refused), the source pane's hint says why: show that, not "empty".
            boolean waiting = (t == null || t.length() == 0) && hint != null && hint.length() > 0;
            if (act.scriptEditorInput != null) {
                act.scriptEditorInput.setVisibility(waiting ? View.VISIBLE : View.GONE);
            }
            editorMd.setVisible(!waiting);
            if (!waiting) {
                editorMd.show(act.scriptEditorPath, t == null ? "" : t.toString());
                act.hideSoftKeyboard();
            }
        } else {
            editorMd.setVisible(false);
            if (act.scriptEditorInput != null && act.editorVizArtifact == null) {
                act.scriptEditorInput.setVisibility(View.VISIBLE);
            }
        }
        syncEditorChrome();
    }

    /** Back: a Markdown file shown as source goes back to its rendered view. */
    boolean backFromMarkdownSource() {
        if (act.editorCollapsed || !markdownOpen() || mdPreview || editorMd == null) return false;
        if (act.scriptEditorInput != null) act.scriptEditorInput.clearFocus();
        toggleMarkdownPreview();
        return true;
    }

    private void toggleMarkdownPreview() {
        if (!markdownOpen()) return;
        mdPreview = !mdPreview;
        syncMarkdownView();
        if (!mdPreview && act.scriptEditorInput != null && !act.editorViewOnly) {
            act.scriptEditorInput.requestFocus();
        }
    }

    /** Header icons for what is open: a viz, a rendered Markdown file, or source. */
    private void syncEditorChrome() {
        boolean viz = act.editorVizArtifact != null;
        boolean md = !viz && MarkdownViewer.isMarkdown(act.scriptEditorPath);
        boolean rendered = md && mdPreview;
        setEditorChromeForViz(viz || rendered);
        if (rendered && editorFindBar != null && editorFindBar.getVisibility() == View.VISIBLE) {
            editorFindBar.setVisibility(View.GONE);
            refreshEditorFindToggleLook();
        }
        if (editorMdToggle != null) {
            if ((editorMdToggle.getVisibility() == View.VISIBLE) != md) act.animateToolbarChange();
            editorMdToggle.setVisibility(md ? View.VISIBLE : View.GONE);
            act.refreshFileDivider();
            // Runs on every keystroke (via the header): only touch the icon when it changes.
            if (!Boolean.valueOf(rendered).equals(editorMdToggle.getTag())) {
                editorMdToggle.setTag(rendered);
                editorMdToggle.setImageResource(rendered ? R.drawable.ic_edit : R.drawable.ic_description);
                editorMdToggle.setContentDescription(rendered ? "Edit source" : "Show rendered");
            }
        }
    }

    private void setEditorDirty(boolean dirty) {
        boolean changed = act.editorDirty != dirty;
        act.editorDirty = dirty;
        refreshEditorHeader();
        if (changed) act.persistence.scheduleSave();
        act.saveHandler.removeCallbacks(editorAutoSaveRunnable);
        if (dirty && act.scriptEditorPath != null) {
            act.saveHandler.postDelayed(editorAutoSaveRunnable, EDITOR_AUTOSAVE_MS);
        }
    }

    private static String baseName(String path) {
        if (path == null) return "";
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private void refreshEditorHeader() {
        if (act.folderExplorer != null) act.folderExplorer.syncCurrent();
        syncEditorPaper();
        if (editorTitle == null) return;
        String name = act.scriptEditorPath == null ? "No file open" : baseName(act.scriptEditorPath);
        if (act.editorVizArtifact != null) {
            editorTitle.setText(name);
            setEditorChromeForViz(true);
            return;
        }
        syncEditorChrome();
        editorTitle.setText(act.editorDirty && !act.editorViewOnly ? name + "  •" : name);
        if (editorRunButton != null) {
            editorRunButton.setAlpha(act.scriptEditorPath == null || editorRunning ? 0.4f : 1f);
        }
        float editAlpha = act.editorViewOnly ? 0.35f : 1f;
        if (editorUndoButton != null) {
            editorUndoButton.setAlpha(editAlpha);
            editorUndoButton.setEnabled(!act.editorViewOnly);
        }
        if (editorRedoButton != null) {
            editorRedoButton.setAlpha(editAlpha);
            editorRedoButton.setEnabled(!act.editorViewOnly);
        }
        if (findReplaceOne != null) {
            findReplaceOne.setAlpha(editAlpha);
            findReplaceOne.setEnabled(!act.editorViewOnly);
        }
        if (findReplaceAll != null) {
            findReplaceAll.setAlpha(editAlpha);
            findReplaceAll.setEnabled(!act.editorViewOnly);
        }
        if (replaceInput != null) {
            replaceInput.setEnabled(!act.editorViewOnly);
            replaceInput.setAlpha(editAlpha);
        }
        refreshEditorFindToggleLook();
        refreshEditorViewOnlyToggleLook();
    }

    private void toggleEditorViewOnly() {
        setEditorViewOnly(!act.editorViewOnly);
    }

    void setEditorViewOnly(boolean viewOnly) {
        act.editorViewOnly = viewOnly;
        if (act.scriptEditorInput != null) {
            act.scriptEditorInput.setViewOnly(viewOnly);
            if (viewOnly) act.hideSoftKeyboard();
        }
        refreshEditorHeader();
        act.persistence.scheduleSave();
    }

    private void refreshEditorViewOnlyToggleLook() {
        if (editorViewOnlyToggle == null) return;
        act.applyIconSelected(editorViewOnlyToggle, act.editorViewOnly);
    }

    private void toggleEditorFindBar() {
        if (editorFindBar == null) return;
        boolean show = editorFindBar.getVisibility() != View.VISIBLE;
        editorFindBar.setVisibility(show ? View.VISIBLE : View.GONE);
        refreshEditorFindToggleLook();
        if (show && findInput != null) {
            findInput.requestFocus();
            act.showSoftKeyboard(findInput);
        } else if (act.scriptEditorInput != null) {
            act.scriptEditorInput.requestFocus();
        }
    }

    private void refreshEditorFindToggleLook() {
        if (editorFindToggle == null) return;
        boolean on = editorFindBar != null && editorFindBar.getVisibility() == View.VISIBLE;
        act.applyIconSelected(editorFindToggle, on);
    }

    // ---- run ----

    private void runEditorFile() {
        if (act.scriptEditorPath == null || editorRunning || act.editorVizArtifact != null) return;
        if (!act.computers.requireHost("Running scripts")) return;
        final String path = act.scriptEditorPath;
        // Running the disk copy of a file with pending edits would be a lie; save first.
        if (act.editorDirty) {
            saveScriptEditor(() -> act.syncThen(() -> startEditorRun(path)));
        } else {
            act.syncThen(() -> startEditorRun(path));
        }
    }

    private void startEditorRun(final String path) {
        if (editorRunning) return;
        setEditorRunning(true);
        showEditorOutput();
        if (editorOutput != null) editorOutput.setText("");
        if (editorOutputStatus != null) editorOutputStatus.setText("Running " + baseName(path) + "…");
        act.bridge.scriptMeta(path, new BridgeClient.Callback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject meta) {
                if (act.isDead()) return;
                act.scriptMetaCache.put(path, meta.toString());
                executeEditorRun(path, defaultArgsFromParams(meta.optJSONObject("params")));
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                executeEditorRun(path, new JSONObject());
            }
        });
    }

    private void executeEditorRun(final String path, JSONObject args) {
        act.bridge.runScript(path, args != null ? args : new JSONObject(),
                new BridgeClient.Callback<BridgeClient.RunResult>() {
                    @Override
                    public void onSuccess(BridgeClient.RunResult value) {
                        if (act.isDead()) return;
                        setEditorRunning(false);
                        StringBuilder sb = new StringBuilder();
                        if (value.stdout != null) sb.append(value.stdout);
                        if (value.stderr != null && !value.stderr.isEmpty()) {
                            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
                            sb.append(value.stderr);
                        }
                        if (sb.length() == 0) sb.append(value.ok ? "(no output)" : "(failed)");
                        if (editorOutput != null) editorOutput.setText(sb.toString());
                        if (editorOutputStatus != null) {
                            editorOutputStatus.setText("exit " + value.exitCode);
                            editorOutputStatus.setTextColor(
                                    value.ok ? act.M3_ON_SURFACE_VARIANT : MainActivity.INK_COLORS[3]);
                        }
                        if (value.ok) act.vizImages.refreshImagesAfterScript(path, value.stdout, value.stderr);
                    }

                    @Override
                    public void onError(String message) {
                        if (act.isDead()) return;
                        setEditorRunning(false);
                        if (editorOutput != null) editorOutput.setText("error: " + message);
                        if (editorOutputStatus != null) {
                            editorOutputStatus.setText("failed");
                            editorOutputStatus.setTextColor(MainActivity.INK_COLORS[3]);
                        }
                    }
                });
    }

    private void setEditorRunning(boolean running) {
        editorRunning = running;
        if (editorRunSpinner != null) {
            editorRunSpinner.setVisibility(running ? View.VISIBLE : View.GONE);
        }
        refreshEditorHeader();
    }

    private void showEditorOutput() {
        if (editorOutputWrap != null) editorOutputWrap.setVisibility(View.VISIBLE);
    }

    private void clearEditorOutput() {
        if (editorOutput != null) editorOutput.setText("");
        if (editorOutputStatus != null) {
            editorOutputStatus.setText("");
            editorOutputStatus.setTextColor(act.M3_ON_SURFACE_VARIANT);
        }
        if (editorOutputWrap != null) editorOutputWrap.setVisibility(View.GONE);
    }

    // ---- panel ----

    private void toggleEditorPanel() {
        ensureEditorPanel();
        if (act.editorCollapsed) {
            showEditorPanel();
        } else {
            requestCloseEditor();
        }
    }

    void showEditorPanel() {
        act.closeOtherPanelsIfCompact("editor");
        ensureEditorPanel();
        animateEditorSlide(false);
    }

    private void hideEditorPanel() {
        if (act.editorPanel == null) return;
        if (act.scriptEditorInput != null && act.scriptEditorInput.hasFocus()) {
            act.scriptEditorInput.clearFocus();
            act.hideSoftKeyboard();
        }
        animateEditorSlide(true);
    }

    /** Autosave then hide — no confirm dialog. */
    /** Android back: closes the editor panel (saving first). */
    void closeEditorPanel() {
        requestCloseEditor();
    }

    private void requestCloseEditor() {
        if (act.editorDirty && act.scriptEditorPath != null) {
            saveScriptEditorQuiet(() -> hideEditorPanel());
        } else {
            hideEditorPanel();
        }
    }

    void ensureEditorPanel() {
        if (act.rootLayout == null) return;
        if (act.editorPanel == null) buildEditorPanel();

        if (act.editorPanelLp == null) {
            act.editorPanelLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        act.editorPanelLp.width = ViewGroup.LayoutParams.MATCH_PARENT;
        act.editorPanelLp.height = ViewGroup.LayoutParams.MATCH_PARENT;
        // Over the page, under the tool bar: an open file is shown as the document is.
        act.placeUnderTopBar(act.editorPanel, act.editorPanelLp);
        refreshEditorPanelBackground();
        refreshEditorChrome();
        refreshEditorCodeStyle();
        ensureEditorResizeHandle();
        syncEditorResizeHandleVisibility();
        act.explorer.syncExplorerResizeHandleVisibility();
    }

    private void buildEditorPanel() {
        // Horizontal swipe anywhere in the panel slides it closed (same as explorer).
        act.editorPanel = new FrameLayout(act) {
            @Override
            public void setTranslationX(float x) {
                // Hidden while out of view (MainActivity.settleOffscreenPanels): moving back in
                // has to show it, or the slide would never draw.
                act.revealPanel(this, x);
                super.setTranslationX(x);
            }

            // An open file is the page, not a panel: no sideways swipe slides it away.
            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                if (!editorPanelDragging) return super.onTouchEvent(ev);
                if (editorVelocityTracker != null) editorVelocityTracker.addMovement(ev);
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_MOVE:
                        setEditorTranslation(
                                editorSlideStartTx + (ev.getRawX() - editorSlideStartRawX));
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: {
                        float vx = 0f;
                        if (editorVelocityTracker != null) {
                            editorVelocityTracker.computeCurrentVelocity(1000);
                            vx = editorVelocityTracker.getXVelocity();
                            editorVelocityTracker.recycle();
                            editorVelocityTracker = null;
                        }
                        snapEditorFromGesture(vx);
                        editorPanelDragging = false;
                        syncEditorResizeHandleVisibility();
                        return true;
                    }
                    default:
                        return true;
                }
            }
        };
        act.editorPanel.setBackgroundColor(0x00000000);
        act.editorPanel.setElevation(0f);
        act.editorPanel.setClickable(true);
        act.editorPanel.setClipChildren(true);
        act.editorPanel.setClipToPadding(true);

        editorScrim = new View(act);
        editorScrim.setClickable(false);
        editorScrim.setFocusable(false);
        act.editorPanel.addView(editorScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        editorShell = new LinearLayout(act);
        editorShell.setOrientation(LinearLayout.VERTICAL);
        editorShell.setPadding(
                act.dp(MainActivity.SPACE_LG), act.statusBarHeight() + act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_LG));
        act.editorPanel.addView(editorShell, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // The open file's tools live in the app's tool bar (MainActivity#syncFileToolbar), which
        // shows them in place of the pen tools while a file is open: the file is the page then.
        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        fileTools = header;

        editorTitle = new TextView(act);
        editorTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        editorTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        editorTitle.setMaxLines(1);
        editorTitle.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        editorTitle.setMaxWidth(act.dp(act.compactScreen() ? 140 : 240));
        editorTitle.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        editorTitle.setPadding(act.dp(MainActivity.SPACE_MD), 0, act.dp(MainActivity.SPACE_MD), 0);

        editorUndoButton = editorIcon(R.drawable.ic_undo, "Undo",
                v -> {
                    if (act.editorViewOnly || act.scriptEditorInput == null) return;
                    act.scriptEditorInput.undo();
                });
        header.addView(editorUndoButton);
        editorRedoButton = editorIcon(R.drawable.ic_redo, "Redo",
                v -> {
                    if (act.editorViewOnly || act.scriptEditorInput == null) return;
                    act.scriptEditorInput.redo();
                });
        header.addView(editorRedoButton);
        editorFindToggle = editorIcon(R.drawable.ic_search, "Find / replace", v -> toggleEditorFindBar());
        header.addView(editorFindToggle);
        editorViewOnlyToggle = editorIcon(R.drawable.ic_visibility, "View only",
                v -> toggleEditorViewOnly());
        header.addView(editorViewOnlyToggle);
        editorRunButton = editorIcon(R.drawable.ic_play, "Run file", v -> runEditorFile());
        header.addView(editorRunButton);
        editorMdToggle = editorIcon(R.drawable.ic_edit, "Edit source", v -> toggleMarkdownPreview());
        editorMdToggle.setVisibility(View.GONE);
        header.addView(editorMdToggle);

        editorFindBar = buildFindBar();
        editorFindBar.setVisibility(View.GONE);
        editorShell.addView(editorFindBar, MainActivity.matchWrap());

        editorTextWrap = new FrameLayout(act);
        editorTextWrapBg = new GradientDrawable();
        editorTextWrapBg.setCornerRadius(0f);
        editorTextWrapBg.setColor(ThemeConfig.codeStyleById(act.codeStyleId).paper);
        editorTextWrap.setBackground(editorTextWrapBg);
        editorTextWrap.setClipToOutline(true);

        act.scriptEditorInput = new CodeEditorView(act);
        act.scriptEditorInput.setHint("Open a file from the explorer");
        act.scriptEditorInput.setPadding(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD));
        act.scriptEditorInput.setCodeStyle(ThemeConfig.codeStyleById(act.codeStyleId));
        act.scriptEditorInput.setSoftWrap(true);
        act.scriptEditorInput.setViewOnly(act.editorViewOnly);
        // The EditText scrolls itself; a wrapping ScrollView would zero out getScrollY()
        // and defeat the gutter's visible-line culling.
        act.scriptEditorInput.setVerticalScrollBarEnabled(true);
        act.scriptEditorInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void afterTextChanged(android.text.Editable s) {
                if (!editorLoading && !act.editorViewOnly && act.editorVizArtifact == null) {
                    setEditorDirty(true);
                }
            }
        });
        editorTextWrap.addView(act.scriptEditorInput, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        editorVizWeb = new WebView(act);
        editorVizWeb.getSettings().setJavaScriptEnabled(true);
        editorVizWeb.getSettings().setDomStorageEnabled(true);
        // Laid out at the view's own width, never as a 980px desktop page shrunk to fit.
        editorVizWeb.getSettings().setUseWideViewPort(false);
        editorVizWeb.getSettings().setLoadWithOverviewMode(false);
        editorVizWeb.getSettings().setSupportZoom(false);
        ThemeGuard.bind(editorVizWeb, theme -> editorVizWeb.setBackgroundColor(theme.surface));
        editorVizWeb.setVisibility(View.GONE);
        editorVizWeb.setVerticalScrollBarEnabled(true);
        editorVizWeb.setHorizontalScrollBarEnabled(false);
        editorVizWeb.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        // The page's controls are drawn natively under it (VizControls); it only hears values.
        editorVizWeb.addJavascriptInterface(new VizBridge(), "InkNative");
        editorVizWeb.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                // A (re)loaded page starts from its own defaults; it declares its controls again.
                if (vizControls != null) vizControls.clear();
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                return WebRendererGone.handle(view, detail);
            }
        });
        editorTextWrap.addView(editorVizWeb, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        editorMd = new MarkdownViewer(act, this::openMarkdownLink);
        editorTextWrap.addView(editorMd.web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        editorShell.addView(editorTextWrap, inputLp);

        vizControls = new VizControls(act, (id, value) -> sendToViz(vizSetMessage(id, value)));
        LinearLayout.LayoutParams vcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vcLp.gravity = Gravity.CENTER_HORIZONTAL;
        editorShell.addView(vizControls.view, vcLp);

        editorOutputWrap = new LinearLayout(act);
        editorOutputWrap.setOrientation(LinearLayout.VERTICAL);
        editorOutputWrap.setVisibility(View.GONE);
        editorOutputWrap.setPadding(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD));
        editorOutputBg = new GradientDrawable();
        editorOutputBg.setCornerRadius(act.dp(10));
        editorOutputWrap.setBackground(editorOutputBg);

        LinearLayout outHeader = new LinearLayout(act);
        outHeader.setOrientation(LinearLayout.HORIZONTAL);
        outHeader.setGravity(Gravity.CENTER_VERTICAL);
        editorRunSpinner = new ProgressBar(act);
        editorRunSpinner.setIndeterminate(true);
        editorRunSpinner.setVisibility(View.GONE);
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(act.dp(14), act.dp(14));
        spinLp.rightMargin = act.dp(MainActivity.SPACE_SM);
        outHeader.addView(editorRunSpinner, spinLp);
        editorOutputStatus = new TextView(act);
        editorOutputStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        editorOutputStatus.setMaxLines(1);
        editorOutputStatus.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        outHeader.addView(editorOutputStatus, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        editorOutputClear = new TextView(act);
        editorOutputClear.setText("Clear");
        editorOutputClear.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        editorOutputClear.setPadding(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_XS), act.dp(MainActivity.SPACE_XS));
        editorOutputClear.setOnClickListener(v -> clearEditorOutput());
        outHeader.addView(editorOutputClear);
        editorOutputWrap.addView(outHeader, MainActivity.matchWrap());

        editorOutputScroll = new ScrollView(act);
        editorOutput = new TextView(act);
        editorOutput.setTypeface(Typeface.MONOSPACE);
        editorOutput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        editorOutput.setTextIsSelectable(true);
        editorOutputScroll.addView(editorOutput, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams outLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, act.dp(150));
        outLp.topMargin = act.dp(MainActivity.SPACE_SM);
        editorOutputWrap.addView(editorOutputScroll, outLp);

        LinearLayout.LayoutParams outWrapLp = MainActivity.matchWrap();
        outWrapLp.setMargins(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD),
                act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD));
        editorShell.addView(editorOutputWrap, outWrapLp);
    }

    private GradientDrawable editorScrimBg;
    private int editorScrimColor;

    /** What the open file is drawn on: the code style's paper, or the app's surface for a page. */
    private int editorPaperColor() {
        boolean page = act.editorVizArtifact != null
                || (MarkdownViewer.isMarkdown(act.scriptEditorPath) && mdPreview);
        return page ? act.M3_SURFACE : ThemeConfig.codeStyleById(act.codeStyleId).paper;
    }

    /** The strip under the tool bar takes the file's colour, so there is no seam. */
    private void syncEditorPaper() {
        if (editorScrimBg == null) return;
        int c = editorPaperColor();
        if (c == editorScrimColor) return;
        editorScrimColor = c;
        editorScrimBg.setColor(c);
    }

    void refreshEditorPanelBackground() {
        if (editorScrim == null) return;
        // Full screen like a page: square, no border; under the tool bar in the file's own colour.
        editorScrimBg = new GradientDrawable();
        editorScrimColor = editorPaperColor();
        editorScrimBg.setColor(editorScrimColor);
        editorScrim.setBackground(editorScrimBg);
        if (act.editorPanel != null) {
            act.editorPanel.setBackgroundColor(0x00000000);
            applyEditorPanelClip();
        }
        if (editorTextWrapBg != null) {
            editorTextWrapBg.setCornerRadius(0f);
            if (editorTextWrap != null) editorTextWrap.setBackground(editorTextWrapBg);
        }
        // Edge to edge; the top leaves the tool bar its room.
        if (editorShell != null) {
            editorShell.setPadding(0, act.topBarBottomPx() + act.dp(MainActivity.SPACE_SM), 0, 0);
        }
    }

    private void applyEditorPanelClip() {
        if (editorShell == null) return;
        // Scrim paints the rounded shape; do not clip header icons against the corner.
        editorShell.setClipToOutline(false);
        editorShell.setClipChildren(false);
        editorShell.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
    }

    /** Theme colours are mutable fields, so every cached drawable is rebuilt here. */
    void refreshEditorChrome() {
        if (editorTitle != null) editorTitle.setTextColor(act.M3_ON_SURFACE);
        ImageView[] icons = {
                editorUndoButton, editorRedoButton, editorRunButton,
                editorFindToggle, editorViewOnlyToggle, editorMdToggle
        };
        for (ImageView v : icons) {
            if (v != null) act.applyIconSelected(v, false);
        }
        refreshEditorFindToggleLook();
        refreshEditorViewOnlyToggleLook();
        if (act.scriptEditorInput != null) {
            act.scriptEditorInput.setHintTextColor(act.M3_ON_SURFACE_VARIANT);
        }
        if (editorOutputBg != null) {
            editorOutputBg.setColor(act.M3_SURFACE_CONTAINER_HIGHEST);
            if (editorOutputWrap != null) editorOutputWrap.setBackground(editorOutputBg);
        }
        if (editorOutputStatus != null) editorOutputStatus.setTextColor(act.M3_ON_SURFACE_VARIANT);
        if (editorOutputClear != null) editorOutputClear.setTextColor(act.M3_ON_SURFACE_VARIANT);
        if (editorOutput != null) editorOutput.setTextColor(act.M3_ON_SURFACE);
        if (editorRunSpinner != null && Build.VERSION.SDK_INT >= 21) {
            editorRunSpinner.getIndeterminateDrawable().setColorFilter(
                    new PorterDuffColorFilter(act.M3_PRIMARY, PorterDuff.Mode.SRC_IN));
        }
        if (findCount != null) findCount.setTextColor(act.M3_ON_SURFACE_VARIANT);
        if (findReplaceOne != null) findReplaceOne.setTextColor(act.M3_ON_SURFACE_VARIANT);
        if (findReplaceAll != null) findReplaceAll.setTextColor(act.M3_PRIMARY);
        applyEditorFieldTheme(findInput);
        applyEditorFieldTheme(replaceInput);
        if (act.editorToggleButton != null) act.applyIconSelected(act.editorToggleButton, !act.editorCollapsed);
        refreshEditorHeader();
    }

    void refreshEditorCodeStyle() {
        if (act.scriptEditorInput == null) return;
        ThemeConfig.CodeStyle style = ThemeConfig.codeStyleById(act.codeStyleId);
        act.scriptEditorInput.setCodeStyle(style);
        if (editorTextWrapBg != null) {
            editorTextWrapBg.setColor(style.paper);
            if (editorTextWrap != null) editorTextWrap.setBackground(editorTextWrapBg);
        }
    }

    void applyEditorCollapsed(boolean collapsed) {
        act.editorCollapsed = collapsed;
        // Budgets depend on which panels are open.
        act.rebudgetPanelWidths(act.editorPanel);
        if (act.folderExplorer != null) act.folderExplorer.syncCurrent();
        if (act.editorSlideAnim != null) act.editorSlideAnim.cancel();
        ensureEditorPanel();
        if (act.editorPanel != null) {
            act.editorPanel.setTranslationX(
                    collapsed ? editorClosedTranslation() : editorOpenTranslation());
            act.editorPanel.setVisibility(View.VISIBLE);
        }
        if (act.editorToggleButton != null) act.applyIconSelected(act.editorToggleButton, !collapsed);
        if (act.centerPane != null) act.centerPane.setTranslationX(0f);
        if (!collapsed && editorVizStale && act.editorPanel != null) act.editorPanel.post(this::reloadEditorViz);
        if (act.editorPanel != null) {
            act.editorPanel.animate().cancel();
            act.editorPanel.setAlpha(1f);
            act.editorPanel.setTranslationY(0f);
        }
        act.syncFileToolbar(false);
        syncEditorResizeHandleVisibility();
        act.updateCenterPaneInsets();
        act.updateToolPillPosition();
    }

    /** Open position sits just inboard of the explorer so neither panel covers the other. */
    /** The editor covers the whole screen; the explorer slides over it, not beside it. */
    private float editorOpenTranslation() {
        return 0f;
    }

    float editorClosedTranslation() {
        return act.explorerOnLeft ? -editorPanelWidth() : editorPanelWidth();
    }

    /** Keeps the editor flush against the explorer while the explorer slides. */
    void syncEditorOffset() {
        if (act.editorPanel == null || act.editorCollapsed || editorPanelDragging) return;
        // Don't fight the editor's own open/close slide; that animation's end
        // callback re-applies the open translation once it settles.
        if (act.editorSlideAnim != null && act.editorSlideAnim.isRunning()) return;
        act.editorPanel.setTranslationX(editorOpenTranslation());
        if (act.editorResizing || isEditorFullyExpanded()) {
            positionEditorResizeHandle();
        }
        refreshEditorPanelBackground();
        act.explorer.refreshExplorerPanelBackground();
    }

    /** How much of the screen edge the editor occupies, explorer offset included. */
    int visibleEditorWidthPx() {
        if (act.editorPanel == null) return 0;
        float tx = act.editorPanel.getTranslationX();
        int visible = Math.round(editorPanelWidth() + (act.explorerOnLeft ? tx : -tx));
        return Math.max(0, visible);
    }

    /** A file is always shown full screen, on the tablet as on the phone. */
    int editorPanelWidth() {
        return act.screenWidthPx();
    }

    private void applyEditorPanelWidth(int widthPx) {
        act.editorPanelWidthPx = act.clampSidePanelWidth(widthPx, act.dp(MainActivity.EDITOR_PANEL_MIN_W));
        if (act.editorPanelLp != null && act.editorPanel != null) {
            act.editorPanelLp.width = editorPanelWidth();
            act.editorPanel.setLayoutParams(act.editorPanelLp);
        }
        if (!act.editorCollapsed && act.editorPanel != null) {
            act.editorPanel.setTranslationX(editorOpenTranslation());
        }
        syncEditorResizeHandleVisibility();
        act.explorer.syncExplorerResizeHandleVisibility();
        refreshEditorPanelBackground();
        act.explorer.refreshExplorerPanelBackground();
        act.rebudgetPanelWidths(act.editorPanel);
        act.updateCenterPaneInsets();
        act.updateToolPillPosition();
    }

    private void ensureEditorResizeHandle() {
        if (act.rootLayout == null) return;
        if (act.editorResizeHandle == null) {
            FrameLayout handle = new FrameLayout(act);
            handle.setClickable(true);
            handle.setFocusable(true);
            handle.setContentDescription("Drag to resize editor");
            handle.setVisibility(View.INVISIBLE);
            handle.setElevation(0f);
            View pill = new View(act);
            act.editorResizeGrip = pill;
            FrameLayout.LayoutParams gripLp = new FrameLayout.LayoutParams(
                    act.dp(MainActivity.CHAT_RESIZE_PILL_W), act.dp(MainActivity.CHAT_RESIZE_PILL_H));
            gripLp.gravity = Gravity.CENTER;
            handle.addView(pill, gripLp);
            handle.setOnTouchListener((v, event) -> {
                if (act.editorPanel == null || act.editorCollapsed) return false;
                editorResizeLastRawX = event.getRawX();
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        v.getParent().requestDisallowInterceptTouchEvent(true);
                        editorPanelDragging = false;
                        act.editorResizing = true;
                        editorResizeStartWidth = editorPanelWidth();
                        editorResizePendingWidth = editorResizeStartWidth;
                        editorResizeStartRawX = editorResizeLastRawX;
                        setEditorResizeHandleVisible(true);
                        positionEditorResizeHandle();
                        if (act.editorResizeHandle != null) act.editorResizeHandle.bringToFront();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        if (!act.editorResizing) return true;
                        float dx = event.getRawX() - editorResizeStartRawX;
                        int delta = act.explorerOnLeft ? Math.round(dx) : Math.round(-dx);
                        applyEditorPanelWidth(editorResizeStartWidth + delta);
                        editorResizePendingWidth = editorPanelWidth();
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        v.getParent().requestDisallowInterceptTouchEvent(false);
                        if (act.editorResizing) {
                            act.editorResizing = false;
                            applyEditorPanelWidth(editorResizePendingWidth);
                            act.persistence.scheduleSave();
                            syncEditorResizeHandleVisibility();
                        }
                        return true;
                    default:
                        return false;
                }
            });
            act.editorResizeHandle = handle;
        }
        act.refreshSidePanelHandleLook(act.editorResizeHandle, act.editorResizeGrip);
        syncEditorResizeHandleVisibility();
    }

    private void setEditorResizeHandleVisible(boolean visible) {
        if (act.editorResizeHandle == null) return;
        act.editorResizeHandle.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
        if (act.editorResizeGrip != null) {
            act.editorResizeGrip.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
        }
    }

    /** True only when the panel is fully open (not mid-slide / collapsing). */
    private boolean isEditorFullyExpanded() {
        if (act.editorCollapsed || act.editorPanel == null || editorPanelDragging) return false;
        return Math.abs(act.editorPanel.getTranslationX() - editorOpenTranslation()) < 0.5f;
    }

    /**
     * Resize pill: visible only while fully expanded (or actively resizing),
     * matching the chat panel.
     */
    void syncEditorResizeHandleVisibility() {
        // Full screen: nothing to resize.
        boolean show = false;
        setEditorResizeHandleVisible(show);
        if (show) positionEditorResizeHandle();
    }

    private void positionEditorResizeHandle() {
        if (act.rootLayout == null || act.editorResizeHandle == null) return;
        if (act.editorCollapsed || act.editorPanel == null) {
            setEditorResizeHandleVisible(false);
            return;
        }
        int hw = act.dp(MainActivity.CHAT_RESIZE_HANDLE_W);
        int hh = act.dp(MainActivity.CHAT_RESIZE_HANDLE_H);
        int rootW = act.rootLayout.getWidth();
        int rootH = act.rootLayout.getHeight();
        if (rootW <= 0 || rootH <= 0) {
            act.rootLayout.post(this::positionEditorResizeHandle);
            return;
        }
        int editorW = editorPanelWidth();
        float tx = act.editorPanel.getTranslationX();
        int edgeX = act.explorerOnLeft
                ? Math.round(editorW + tx)
                : Math.round(rootW - editorW + tx);
        int left = Math.max(0, Math.min(edgeX - hw / 2, rootW - hw));
        int top = Math.max(0, (rootH - hh) / 2);

        if (editorResizeHandleLp == null) {
            editorResizeHandleLp = new FrameLayout.LayoutParams(hw, hh);
        }
        editorResizeHandleLp.width = hw;
        editorResizeHandleLp.height = hh;
        editorResizeHandleLp.gravity = Gravity.TOP | Gravity.START;
        editorResizeHandleLp.leftMargin = left;
        editorResizeHandleLp.topMargin = top;
        editorResizeHandleLp.rightMargin = 0;
        editorResizeHandleLp.bottomMargin = 0;

        if (act.editorResizeHandle.getParent() != act.rootLayout) {
            if (act.editorResizeHandle.getParent() instanceof ViewGroup) {
                ((ViewGroup) act.editorResizeHandle.getParent()).removeView(act.editorResizeHandle);
            }
            act.rootLayout.addView(act.editorResizeHandle, editorResizeHandleLp);
        } else {
            act.editorResizeHandle.setLayoutParams(editorResizeHandleLp);
        }
        if (act.editorResizeGrip != null) {
            FrameLayout.LayoutParams gripLp = (FrameLayout.LayoutParams) act.editorResizeGrip.getLayoutParams();
            if (gripLp == null) {
                gripLp = new FrameLayout.LayoutParams(act.dp(MainActivity.CHAT_RESIZE_PILL_W), act.dp(MainActivity.CHAT_RESIZE_PILL_H));
            }
            gripLp.width = act.dp(MainActivity.CHAT_RESIZE_PILL_W);
            gripLp.height = act.dp(MainActivity.CHAT_RESIZE_PILL_H);
            gripLp.gravity = Gravity.CENTER;
            gripLp.leftMargin = 0;
            gripLp.rightMargin = 0;
            act.editorResizeGrip.setLayoutParams(gripLp);
        }
        act.refreshSidePanelHandleLook(act.editorResizeHandle, act.editorResizeGrip);
        if (act.editorResizeHandle.getVisibility() == View.VISIBLE) {
            act.editorResizeHandle.bringToFront();
        }
    }

    /**
     * Opens or closes the file in place, as switching documents does: it fades in rising a
     * little, and fades out; the tool bar changes over with it. No slide from the side.
     */
    private void animateEditorSlide(boolean collapsedEnd) {
        if (act.editorPanel == null) return;
        if (act.editorSlideAnim != null) act.editorSlideAnim.cancel();
        boolean was = act.editorCollapsed;
        act.editorCollapsed = collapsedEnd;
        if (act.folderExplorer != null) act.folderExplorer.syncCurrent();
        final View p = act.editorPanel;
        p.animate().cancel();
        if (!collapsedEnd) {
            p.setTranslationX(editorOpenTranslation());
            p.setVisibility(View.VISIBLE);
            if (was) {
                p.setAlpha(0f);
                p.setTranslationY(act.dp(12));
                p.animate().alpha(1f).translationY(0f)
                        .setDuration(Motion.ENTER_MS)
                        .setInterpolator(Motion.EMPHASIZED_DECELERATE)
                        .start();
            } else {
                p.setAlpha(1f);
                p.setTranslationY(0f);
            }
        } else if (!was) {
            p.animate().alpha(0f).translationY(act.dp(8))
                    .setDuration(Motion.EXIT_MS)
                    .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                    .withEndAction(() -> {
                        if (!act.editorCollapsed) return;
                        p.setTranslationX(editorClosedTranslation());
                        p.setTranslationY(0f);
                        p.setAlpha(1f);
                    })
                    .start();
        }
        if (collapsedEnd) {
            if (act.scriptEditorInput != null && act.scriptEditorInput.hasFocus()) {
                act.scriptEditorInput.clearFocus();
                act.hideSoftKeyboard();
            }
        }
        if (act.editorToggleButton != null) {
            act.applyIconSelected(act.editorToggleButton, !collapsedEnd);
        }
        setEditorResizeHandleVisible(false);
        act.syncFileToolbar(true);
        refreshEditorPanelBackground();
        act.updateCenterPaneInsets();
        act.persistence.scheduleSave();
    }

    private void setEditorTranslation(float tx) {
        if (act.editorPanel == null) return;
        float closed = editorClosedTranslation();
        float open = editorOpenTranslation();
        if (act.explorerOnLeft) {
            tx = Math.max(closed, Math.min(open, tx));
        } else {
            tx = Math.min(closed, Math.max(open, tx));
        }
        act.editorPanel.setTranslationX(tx);
        if (Math.abs(tx - open) > 0.5f) {
            setEditorResizeHandleVisible(false);
        }
        positionEditorResizeHandle();
        act.updateToolPillPosition();
    }

    private void snapEditorFromGesture(float velocityX) {
        float closed = editorClosedTranslation();
        float open = editorOpenTranslation();
        float tx = act.editorPanel != null ? act.editorPanel.getTranslationX() : closed;
        float span = closed - open;
        float progress = Math.abs(span) < 1f
                ? (act.editorCollapsed ? 1f : 0f)
                : (tx - open) / span;
        float fling = act.explorerOnLeft ? -velocityX : velocityX;
        animateEditorSlide(act.panelSnapsClosed(progress, fling, act.editorCollapsed));
    }

    /** A tool bar button, as the pen tools' (they sit in the same pill). */
    private ImageView editorIcon(int iconRes, String description, View.OnClickListener onClick) {
        ImageView v = act.iconBtn(iconRes, () -> {});
        v.setOnClickListener(onClick);
        v.setContentDescription(description);
        v.setLayoutParams(act.iconLp());
        return v;
    }

    /** Find/replace strip for the code editor. */
    private View buildFindBar() {
        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_SM));

        findInput = editorField("Find");
        LinearLayout.LayoutParams findLp =
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f);
        bar.addView(findInput, findLp);

        findCount = new TextView(act);
        findCount.setTextColor(act.M3_ON_SURFACE_VARIANT);
        findCount.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        findCount.setPadding(act.dp(MainActivity.SPACE_MD), 0, act.dp(MainActivity.SPACE_MD), 0);
        bar.addView(findCount);

        bar.addView(editorIcon(R.drawable.ic_chevron_left, "Previous match",
                v -> stepFind(false)));
        bar.addView(editorIcon(R.drawable.ic_chevron_right, "Next match",
                v -> stepFind(true)));

        replaceInput = editorField("Replace");
        LinearLayout.LayoutParams repLp =
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        repLp.leftMargin = act.dp(MainActivity.SPACE_MD);
        bar.addView(replaceInput, repLp);

        findReplaceOne = new TextView(act);
        findReplaceOne.setText("Replace");
        findReplaceOne.setTextColor(act.M3_ON_SURFACE_VARIANT);
        findReplaceOne.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        findReplaceOne.setPadding(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_SM));
        findReplaceOne.setOnClickListener(v -> {
            if (act.editorViewOnly || act.scriptEditorInput == null) return;
            act.scriptEditorInput.replaceSelection(text(replaceInput));
            stepFind(true);
        });
        bar.addView(findReplaceOne);

        findReplaceAll = new TextView(act);
        findReplaceAll.setText("All");
        findReplaceAll.setTextColor(act.M3_PRIMARY);
        findReplaceAll.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        findReplaceAll.setPadding(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM));
        findReplaceAll.setOnClickListener(v -> {
            if (act.editorViewOnly || act.scriptEditorInput == null) return;
            int n = act.scriptEditorInput.replaceAll(text(findInput), text(replaceInput), false);
            findCount.setText(n + " replaced");
        });
        bar.addView(findReplaceAll);

        findInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void afterTextChanged(android.text.Editable s) {
                refreshFindCount();
            }
        });
        return bar;
    }

    EditText editorField(String hint) {
        EditText e = new EditText(act);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        e.setPadding(act.dp(MainActivity.SPACE_XL), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_XL), act.dp(MainActivity.SPACE_MD));
        applyEditorFieldTheme(e);
        return e;
    }

    private void applyEditorFieldTheme(EditText e) {
        if (e == null) return;
        e.setTextColor(act.M3_ON_SURFACE);
        e.setHintTextColor(act.M3_ON_SURFACE_VARIANT);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(12));
        // Slightly raised vs the dialog surface so the field is visible on dark themes.
        bg.setColor(act.M3_SURFACE_CONTAINER_HIGHEST);
        bg.setStroke(act.dp(1), (act.M3_OUTLINE_VARIANT & 0x00FFFFFF) | 0x66000000);
        e.setBackground(bg);
    }

    static String text(EditText e) {
        return e == null || e.getText() == null ? "" : e.getText().toString();
    }

    private void refreshFindCount() {
        if (act.scriptEditorInput == null || findCount == null) return;
        String needle = text(findInput);
        if (needle.isEmpty()) {
            findCount.setText("");
            return;
        }
        findCount.setText(String.valueOf(act.scriptEditorInput.countMatches(needle, false)));
    }

    private void stepFind(boolean forward) {
        if (act.scriptEditorInput == null) return;
        String needle = text(findInput);
        if (needle.isEmpty()) return;
        int caret = Math.max(0, act.scriptEditorInput.getSelectionEnd());
        int at = forward
                ? act.scriptEditorInput.findNext(needle, caret, false)
                : act.scriptEditorInput.findPrevious(
                        needle, Math.max(0, act.scriptEditorInput.getSelectionStart()), false);
        if (at < 0) {
            findCount.setText("0");
            return;
        }
        act.scriptEditorInput.selectRange(at, needle.length());
        refreshFindCount();
    }

    private void saveScriptEditor() {
        saveScriptEditor(null);
    }

    void saveScriptEditorQuiet() {
        saveScriptEditorQuiet(null);
    }

    void saveScriptEditorQuiet(final Runnable after) {
        saveScriptEditor(after, false);
    }

    private void saveScriptEditor(final Runnable after) {
        saveScriptEditor(after, true);
    }

    private void saveScriptEditor(final Runnable after, boolean announce) {
        if (act.editorVizArtifact != null || act.scriptEditorPath == null || act.scriptEditorInput == null) {
            if (after != null) after.run();
            return;
        }
        if (act.scriptEditorPath.toLowerCase(java.util.Locale.US).endsWith(".viz")) {
            if (after != null) after.run();
            return;
        }
        final String path = act.scriptEditorPath;
        if (path.equals(editorClampedPath)) {
            // Only the beginning is in the editor: saving it would cut the file short. The
            // edits stay in the editor; the file stays whole.
            act.saveHandler.removeCallbacks(editorAutoSaveRunnable);
            if (announce || !path.equals(clampWarned)) {
                clampWarned = path;
                act.conversations.appendChat("warn", path + " is too long to edit here, so changes to it are not saved"
                        + " (only its first " + MainActivity.MAX_EDITOR_BUFFER_CHARS + " characters are shown).");
            }
            if (after != null) after.run();
            return;
        }
        final String text = act.scriptEditorInput.getText() != null
                ? act.scriptEditorInput.getText().toString() : "";
        final String base = path.equals(editorBasePath) ? editorBaseText : null;
        if (base == null) {
            writeEditorFile(path, text, after, announce);
            return;
        }
        // Still the file the editor read? If something else changed it meanwhile (sync brought
        // another device's edit, the agent rewrote it), that version is kept beside this one.
        act.workspace.readFile(path, new BridgeClient.Callback<BridgeClient.FileContent>() {
            @Override
            public void onSuccess(BridgeClient.FileContent disk) {
                if (act.isDead()) return;
                String now = disk != null && disk.text != null ? disk.text : "";
                if (!now.equals(base) && !now.equals(text)) {
                    keepOtherVersion(path, now);
                }
                writeEditorFile(path, text, after, announce);
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                // Gone or unreadable: nothing there to keep.
                writeEditorFile(path, text, after, announce);
            }
        });
    }

    /** Saves the version found on disk under a conflict name, and says where it went. */
    private void keepOtherVersion(String path, String other) {
        String copy = conflictCopyName(path);
        act.workspace.writeFile(copy, other, new BridgeClient.Callback<BridgeClient.FileContent>() {
            @Override
            public void onSuccess(BridgeClient.FileContent file) {
                if (act.isDead()) return;
                act.conversations.appendChat("warn", path + " was changed elsewhere while you edited it. "
                        + "Your version is saved; the other one is kept as " + copy + ".");
                act.refreshFileViews();
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                act.conversations.appendChat("warn", "could not keep the other version of " + path + ": " + message);
            }
        });
    }

    /** "name (conflict).ext", or (conflict 2), … when that is taken here. */
    private String conflictCopyName(String path) {
        int slash = path.lastIndexOf('/');
        String dir = slash >= 0 ? path.substring(0, slash + 1) : "";
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int n = 1; n < 1000; n++) {
            String candidate = dir + stem + (n == 1 ? " (conflict)" : " (conflict " + n + ")") + ext;
            try {
                if (act.localWorkspace == null || act.workspace != act.localWorkspace
                        || !act.localWorkspace.resolve(candidate).exists()) {
                    return candidate;
                }
            } catch (Exception e) {
                return candidate;
            }
        }
        return dir + stem + " (conflict " + System.currentTimeMillis() + ")" + ext;
    }

    private void writeEditorFile(final String path, final String text, final Runnable after, boolean announce) {
        act.workspace.writeFile(path, text, new BridgeClient.Callback<BridgeClient.FileContent>() {
            @Override
            public void onSuccess(BridgeClient.FileContent file) {
                if (act.isDead()) return;
                editorBasePath = path;
                editorBaseText = text;
                if (path.equals(act.scriptEditorPath)) {
                    String current = act.scriptEditorInput != null && act.scriptEditorInput.getText() != null
                            ? act.scriptEditorInput.getText().toString() : "";
                    // Typed on while the save was under way: still unsaved.
                    setEditorDirty(!current.equals(text));
                }
                act.persistence.scheduleSave();
                if (announce) act.conversations.appendChat("system", "saved " + path);
                if (after != null) after.run();
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                act.conversations.appendChat("warn", "save failed: " + message);
                if (after != null) after.run();
            }
        });
    }

    /** A reload asked for while the editor was out of sight; done when it opens. */
    private boolean editorVizStale;

    // ---- The open visualization's controls, drawn natively ---------------------------------

    private VizControls vizControls;

    /** What the page (artifact.js) tells the app: its controls, and values it set itself. */
    private final class VizBridge {
        @android.webkit.JavascriptInterface
        public void post(String json) {
            act.runOnUiThread(() -> onVizMessage(json));
        }
    }

    private void onVizMessage(String json) {
        if (act.isDead() || vizControls == null || act.editorVizArtifact == null) return;
        try {
            JSONObject m = new JSONObject(json);
            String type = m.optString("type");
            if ("controls".equals(type)) {
                org.json.JSONArray arr = m.optJSONArray("controls");
                vizControls.setSpec(arr != null ? arr.toString() : "[]");
            } else if ("value".equals(type)) {
                vizControls.setValue(m.optString("id"), m.opt("value"));
            }
        } catch (Exception ignored) {
        }
    }

    static String vizSetMessage(String id, Object value) {
        try {
            JSONObject m = new JSONObject();
            m.put("type", "set");
            m.put("id", id);
            m.put("value", value);
            return m.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private void sendToViz(String json) {
        if (editorVizWeb == null) return;
        editorVizWeb.evaluateJavascript("window.Ink&&Ink._receive(" + JSONObject.quote(json) + ")", null);
    }

    void reloadEditorViz() {
        if (act.editorVizArtifact == null || editorVizWeb == null) return;
        // Every sync pass that changed files reloaded this page, panel open or not.
        if (act.editorCollapsed || !editorVizWeb.isShown()) {
            editorVizStale = true;
            return;
        }
        editorVizStale = false;
        String url = act.artifactUrl(act.editorVizArtifact);
        editorVizWeb.loadUrl(url + (url.indexOf('?') >= 0 ? '&' : '?') + "t=" + System.currentTimeMillis());
    }

    private void loadInitialFile() {
        openWorkspaceFile("demo/hello.py", true);
    }

    private void openWorkspaceFile(String path, boolean resetView) {
        // Code no longer sits on the canvas — open (or seed) it in the editor panel.
        act.openFile = path;
        if (resetView) {
            // Expand the editor on first boot so the demo file is visible.
            ensureEditorPanel();
            applyEditorCollapsed(false);
        }
        act.workspace.readFile(path, new BridgeClient.Callback<BridgeClient.FileContent>() {
            @Override
            public void onSuccess(BridgeClient.FileContent value) {
                if (act.isDead()) return;
                act.openFile = value.path;
                openScriptEditor(value.path);
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                if ("demo/hello.py".equals(path)) {
                    // Seed a tiny demo buffer when the workspace file is missing.
                    ensureEditorPanel();
                    act.scriptEditorPath = path;
                    act.openFile = path;
                    setEditorText(
                            "\"\"\"Tiny demo file for Inkside.\"\"\"\n\n"
                                    + "def greet(names):\n"
                                    + "    out = []\n"
                                    + "    for name in names:\n"
                                    + "        out.append(f\"hello, {name}\")\n"
                                    + "    return out\n");
                    setEditorDirty(true);
                    applyEditorCollapsed(false);
                    refreshEditorChrome();
                } else {
                    act.conversations.appendChat("warn", message);
                }
            }
        });
    }

    void refreshOpenFiles() {
        // Reload the file currently open in the editor (if any) after an agent turn.
        if (act.scriptEditorPath == null || act.scriptEditorPath.isEmpty()) return;
        if (act.editorVizArtifact != null) {
            reloadEditorViz();
            return;
        }
        if (act.editorDirty) return; // don't clobber unsaved local edits
        final String path = act.scriptEditorPath;
        act.workspace.readFile(path, new BridgeClient.Callback<BridgeClient.FileContent>() {
            @Override
            public void onSuccess(BridgeClient.FileContent file) {
                if (act.isDead()) return;
                if (!path.equals(act.scriptEditorPath) || act.editorDirty || act.editorVizArtifact != null) return;
                String fresh = file.text != null ? file.text : "";
                editorBasePath = path;
                editorBaseText = fresh;
                String shown = act.scriptEditorInput != null && act.scriptEditorInput.getText() != null
                        ? act.scriptEditorInput.getText().toString() : null;
                if (fresh.equals(shown)) return;  // nothing new: keep the cursor where it is
                editorClampedPath = fresh.length() > MainActivity.MAX_EDITOR_BUFFER_CHARS ? path : null;
                setEditorText(clampEditorText(fresh));
                setEditorDirty(false);
                refreshEditorChrome();
            }

            @Override
            public void onError(String message) {
                /* keep current buffer */
            }
        });
    }

    private void showWorkspacePicker() {
        act.workspace.listFiles(act.workspaceDir, new BridgeClient.Callback<BridgeClient.DirListing>() {
            @Override
            public void onSuccess(BridgeClient.DirListing value) {
                if (act.isDead()) return;
                act.workspaceDir = value.path;
                List<String> labels = new ArrayList<>();
                List<BridgeClient.FileEntry> entries = new ArrayList<>();
                if (value.parent != null) {
                    labels.add("..");
                    entries.add(null);
                }
                for (BridgeClient.FileEntry e : value.items) {
                    labels.add((e.type.equals("dir") ? "[dir] " : "") + e.name);
                    entries.add(e);
                }
                new M3Dialog.Builder(act)
                        .setTitle(value.path)
                        .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                            BridgeClient.FileEntry e = entries.get(which);
                            if (e == null) {
                                act.workspaceDir = value.parent;
                                showWorkspacePicker();
                                return;
                            }
                            if ("dir".equals(e.type)) {
                                act.workspaceDir = e.path;
                                showWorkspacePicker();
                            } else {
                                openWorkspaceFile(e.path, false);
                            }
                        })
                        .setNegativeButton("Close", null)
                        .show();
            }

            @Override
            public void onError(String message) {
                if (act.isDead()) return;
                act.conversations.appendChat("warn", "files: " + message);
            }
        });
    }
}
