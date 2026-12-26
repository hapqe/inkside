package me.hapke.inkside;

import android.graphics.Outline;
import android.graphics.Path;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

/**
 * The folder explorer side panel: building, sliding and resizing it.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class ExplorerPanel {
    private final MainActivity act;

    private View explorerScrim;

    private boolean explorerPanelDragging = false;
    /** A second finger came down in this touch: it is not a one-finger drag of the panel. */
    private boolean explorerMultiTouch = false;
    private float explorerSlideStartRawX;
    private float explorerSlideStartTx;
    private float explorerDragStartRawX;
    private float explorerDragStartRawY;

    private FrameLayout.LayoutParams explorerResizeHandleLp;

    private int explorerResizeStartWidth;
    private int explorerResizePendingWidth;
    private float explorerResizeStartRawX;
    private float explorerResizeLastRawX;

    private static final int EXPLORER_EDGE_DRAG_W = 24;

    ExplorerPanel(MainActivity act) {
        this.act = act;
    }

    /**
     * How far the editor must shift to clear the explorer.
     *
     * <p>Uses the live on-screen width while the explorer is dragging or sliding so
     * the editor tracks it frame-by-frame. When settled and open, uses the full
     * panel width so a transient 0-width reading cannot leave the editor underneath.
     */
    /** On a phone the explorer leaves this much of the screen beside it, in dp. */
    private static final int EXPLORER_PHONE_GAP = 56;
    /** ... and is as wide as a phone's drawer otherwise: file names need the room. */
    private static final int EXPLORER_PHONE_W = 320;

    int explorerOpenOffsetPx() {
        if (act.explorerCollapsed || act.explorerPanel == null) return 0;
        if (explorerPanelDragging
                || (act.explorerSlideAnim != null && act.explorerSlideAnim.isRunning())) {
            return act.visibleExplorerWidthPx();
        }
        return explorerPanelWidth();
    }

    int explorerPanelWidth() {
        if (act.explorerPanelWidthPx <= 0) act.explorerPanelWidthPx = act.dp(MainActivity.EXPLORER_PANEL_W);
        // Phone: a side panel too, not the whole screen; a strip of what is behind stays in view.
        if (act.compactScreen()) {
            return Math.min(act.dp(EXPLORER_PHONE_W), act.screenWidthPx() - act.dp(EXPLORER_PHONE_GAP));
        }
        return act.clampSidePanelWidth(act.explorerPanelWidthPx, act.dp(MainActivity.EXPLORER_PANEL_MIN_W));
    }

    private void applyExplorerPanelWidth(int widthPx) {
        act.explorerPanelWidthPx = act.clampSidePanelWidth(widthPx, act.dp(MainActivity.EXPLORER_PANEL_MIN_W));
        if (act.explorerPanelLp != null && act.explorerPanel != null) {
            act.explorerPanelLp.width = explorerPanelWidth();
            act.explorerPanel.setLayoutParams(act.explorerPanelLp);
        }
        act.codeEditor.syncEditorOffset();
        syncExplorerResizeHandleVisibility();
        act.codeEditor.syncEditorResizeHandleVisibility();
        refreshExplorerPanelBackground();
        act.codeEditor.refreshEditorPanelBackground();
        act.rebudgetPanelWidths(act.explorerPanel);
        act.updateCenterPaneInsets();
        act.updateToolPillPosition();
    }

    private void ensureExplorerResizeHandle() {
        if (act.rootLayout == null) return;
        if (act.explorerResizeHandle == null) {
            FrameLayout handle = new FrameLayout(act);
            handle.setClickable(true);
            handle.setFocusable(true);
            handle.setContentDescription("Drag to resize explorer");
            handle.setVisibility(View.INVISIBLE);
            handle.setElevation(0f);
            View pill = new View(act);
            act.explorerResizeGrip = pill;
            FrameLayout.LayoutParams gripLp = new FrameLayout.LayoutParams(
                    act.dp(MainActivity.CHAT_RESIZE_PILL_W), act.dp(MainActivity.CHAT_RESIZE_PILL_H));
            gripLp.gravity = Gravity.CENTER;
            handle.addView(pill, gripLp);
            handle.setOnTouchListener((v, event) -> {
                if (act.explorerPanel == null || act.explorerCollapsed) return false;
                explorerResizeLastRawX = event.getRawX();
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        v.getParent().requestDisallowInterceptTouchEvent(true);
                        explorerPanelDragging = false;
                        act.explorerResizing = true;
                        explorerResizeStartWidth = explorerPanelWidth();
                        explorerResizePendingWidth = explorerResizeStartWidth;
                        explorerResizeStartRawX = explorerResizeLastRawX;
                        setExplorerResizeHandleVisible(true);
                        positionExplorerResizeHandle();
                        if (act.explorerResizeHandle != null) act.explorerResizeHandle.bringToFront();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        if (!act.explorerResizing) return true;
                        float dx = event.getRawX() - explorerResizeStartRawX;
                        int delta = act.explorerOnLeft ? Math.round(dx) : Math.round(-dx);
                        applyExplorerPanelWidth(explorerResizeStartWidth + delta);
                        explorerResizePendingWidth = explorerPanelWidth();
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        v.getParent().requestDisallowInterceptTouchEvent(false);
                        if (act.explorerResizing) {
                            act.explorerResizing = false;
                            applyExplorerPanelWidth(explorerResizePendingWidth);
                            act.persistence.scheduleSave();
                            syncExplorerResizeHandleVisibility();
                        }
                        return true;
                    default:
                        return false;
                }
            });
            act.explorerResizeHandle = handle;
        }
        act.refreshSidePanelHandleLook(act.explorerResizeHandle, act.explorerResizeGrip);
        syncExplorerResizeHandleVisibility();
    }

    private void setExplorerResizeHandleVisible(boolean visible) {
        if (act.explorerResizeHandle == null) return;
        act.explorerResizeHandle.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
        if (act.explorerResizeGrip != null) {
            act.explorerResizeGrip.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
        }
    }

    private boolean isExplorerFullyExpanded() {
        if (act.explorerCollapsed || act.explorerPanel == null || explorerPanelDragging) return false;
        return Math.abs(act.explorerPanel.getTranslationX()) < 0.5f;
    }

    void syncExplorerResizeHandleVisibility() {
        boolean show = !act.compactScreen() && (act.explorerResizing || isExplorerFullyExpanded());
        setExplorerResizeHandleVisible(show);
        if (show) positionExplorerResizeHandle();
    }

    private void positionExplorerResizeHandle() {
        if (act.rootLayout == null || act.explorerResizeHandle == null) return;
        if (act.explorerCollapsed || act.explorerPanel == null) {
            setExplorerResizeHandleVisible(false);
            return;
        }
        int hw = act.dp(MainActivity.CHAT_RESIZE_HANDLE_W);
        int hh = act.dp(MainActivity.CHAT_RESIZE_HANDLE_H);
        int rootW = act.rootLayout.getWidth();
        int rootH = act.rootLayout.getHeight();
        if (rootW <= 0 || rootH <= 0) {
            act.rootLayout.post(this::positionExplorerResizeHandle);
            return;
        }
        int explorerW = explorerPanelWidth();
        float tx = act.explorerPanel.getTranslationX();
        int edgeX = act.explorerOnLeft
                ? Math.round(explorerW + tx)
                : Math.round(rootW - explorerW + tx);
        int left = Math.max(0, Math.min(edgeX - hw / 2, rootW - hw));
        int top = Math.max(0, (rootH - hh) / 2);

        if (explorerResizeHandleLp == null) {
            explorerResizeHandleLp = new FrameLayout.LayoutParams(hw, hh);
        }
        explorerResizeHandleLp.width = hw;
        explorerResizeHandleLp.height = hh;
        explorerResizeHandleLp.gravity = Gravity.TOP | Gravity.START;
        explorerResizeHandleLp.leftMargin = left;
        explorerResizeHandleLp.topMargin = top;
        explorerResizeHandleLp.rightMargin = 0;
        explorerResizeHandleLp.bottomMargin = 0;

        if (act.explorerResizeHandle.getParent() != act.rootLayout) {
            if (act.explorerResizeHandle.getParent() instanceof ViewGroup) {
                ((ViewGroup) act.explorerResizeHandle.getParent()).removeView(act.explorerResizeHandle);
            }
            act.rootLayout.addView(act.explorerResizeHandle, explorerResizeHandleLp);
        } else {
            act.explorerResizeHandle.setLayoutParams(explorerResizeHandleLp);
        }
        if (act.explorerResizeGrip != null) {
            FrameLayout.LayoutParams gripLp = (FrameLayout.LayoutParams) act.explorerResizeGrip.getLayoutParams();
            if (gripLp == null) {
                gripLp = new FrameLayout.LayoutParams(act.dp(MainActivity.CHAT_RESIZE_PILL_W), act.dp(MainActivity.CHAT_RESIZE_PILL_H));
            }
            gripLp.width = act.dp(MainActivity.CHAT_RESIZE_PILL_W);
            gripLp.height = act.dp(MainActivity.CHAT_RESIZE_PILL_H);
            gripLp.gravity = Gravity.CENTER;
            gripLp.leftMargin = 0;
            gripLp.rightMargin = 0;
            act.explorerResizeGrip.setLayoutParams(gripLp);
        }
        act.refreshSidePanelHandleLook(act.explorerResizeHandle, act.explorerResizeGrip);
        if (act.explorerResizeHandle.getVisibility() == View.VISIBLE) {
            act.explorerResizeHandle.bringToFront();
        }
    }

    void toggleFolderExplorer() {
        if (act.rootLayout == null) return;
        ensureExplorerPanel();
        if (act.explorerCollapsed) {
            showFolderExplorer();
        } else {
            hideFolderExplorer();
        }
    }

    private void showFolderExplorer() {
        act.closeOtherPanelsIfCompact("explorer");
        ensureExplorerPanel();
        if (act.folderExplorer != null) act.folderExplorer.onShown();
        animateExplorerSlide(false);
    }

    /** Phone: the strip beside the explorer closes it at a tap, as a side sheet does. */
    private View outsideCatcher;

    private void showOutsideCatcher() {
        if (!act.compactScreen() || act.rootLayout == null || act.explorerPanel == null) return;
        if (outsideCatcher == null) {
            outsideCatcher = new View(act);
            outsideCatcher.setContentDescription("Close the explorer");
            outsideCatcher.setBackgroundColor(0xFF000000); // theme-ok: a scrim, see dimBehind
            outsideCatcher.setAlpha(0f);
            outsideCatcher.setOnTouchListener((v, ev) -> {
                // Already on its way out: the page gets its touches back at once.
                if (act.explorerCollapsed && !explorerPanelDragging) return false;
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) hideFolderExplorer();
                return true;
            });
        }
        if (outsideCatcher.getParent() != act.rootLayout) {
            if (outsideCatcher.getParent() instanceof ViewGroup) {
                ((ViewGroup) outsideCatcher.getParent()).removeView(outsideCatcher);
            }
            act.rootLayout.addView(outsideCatcher, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            outsideCatcher.bringToFront();
        }
        act.explorerPanel.bringToFront();
        if (act.explorerEdgeDrag != null) act.explorerEdgeDrag.bringToFront();
    }

    /** What is beside the explorer on a phone darkens as far as the explorer is out. */
    private void dimBehind(float translationX) {
        if (outsideCatcher == null) return;
        float closed = Math.abs(explorerClosedTranslation());
        float out = closed < 1f ? 0f : 1f - Math.min(1f, Math.abs(translationX) / closed);
        outsideCatcher.setAlpha(0.5f * out);
        fadeChatButton(out);
    }

    /** The chat button floats above the scrim: it leaves with the page instead of shining through. */
    private void fadeChatButton(float out) {
        View b = act.chatCanvasFab;
        if (b == null || !act.chatCollapsed || !act.aiEnabled) return;
        if (b.getVisibility() == View.GONE) return;
        b.setAlpha(1f - out);
        b.setVisibility(out > 0.98f ? View.INVISIBLE : View.VISIBLE);
    }

    private void hideOutsideCatcher() {
        if (act.compactScreen()) fadeChatButton(0f);
        if (outsideCatcher != null && outsideCatcher.getParent() instanceof ViewGroup) {
            ((ViewGroup) outsideCatcher.getParent()).removeView(outsideCatcher);
        }
    }

    /**
     * A quick note from the explorer's Inbox, as a text box in the middle of the view — as if
     * pasted there. On a phone the explorer covers the page, so it goes away to show the box.
     */
    private void placeQuickNote(String text) {
        if (text == null || text.trim().isEmpty()) return;
        if (act.canvas == null) {
            act.snackbar("Open a document first", false);
            return;
        }
        float[] c = act.canvas.getViewCenterWorld();
        act.canvas.addTextFieldWithText(text.trim(), c[0], c[1]);
        act.persistence.scheduleSave();
        act.canvasAgent.pushCanvasStateToBridge();
        if (act.compactScreen()) hideFolderExplorer();
    }

    void hideFolderExplorer() {
        if (act.explorerPanel == null) return;
        if (act.folderExplorer != null) {
            act.folderExplorer.persistScroll();
            // A search is for finding one file now; the next opening shows the list again.
            act.folderExplorer.clearSearch();
        }
        animateExplorerSlide(true);
    }

    void ensureExplorerPanel() {
        if (act.rootLayout == null) return;
        FolderExplorerView.ensurePrefsLoaded(act);
        if (act.explorerPanel == null) {
            // Intercept horizontal swipes inside the panel to slide it (same as chat).
            act.explorerPanel = new FrameLayout(act) {
                @Override
                public void setTranslationX(float x) {
                    dimBehind(x);
                    // Hidden while out of view (MainActivity.settleOffscreenPanels): moving back in
                    // has to show it, or the slide would never draw.
                    act.revealPanel(this, x);
                    super.setTranslationX(x);
                }

                @Override
                public boolean onInterceptTouchEvent(MotionEvent ev) {
                    if (act.explorerCollapsed || explorerPanelDragging) return false;
                    final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
                    // Only one finger drags the explorer itself closed: two are a pinch or
                    // a scroll, never a slide of the panel.
                    if (ev.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN) explorerMultiTouch = true;
                    if (explorerMultiTouch && ev.getActionMasked() != MotionEvent.ACTION_DOWN) return false;
                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            explorerMultiTouch = false;
                            explorerDragStartRawX = ev.getRawX();
                            explorerDragStartRawY = ev.getRawY();
                            explorerSlideStartRawX = ev.getRawX();
                            explorerSlideStartTx = getTranslationX();
                            return false;
                        case MotionEvent.ACTION_MOVE: {
                            float dx = ev.getRawX() - explorerDragStartRawX;
                            float dy = ev.getRawY() - explorerDragStartRawY;
                            if (Math.abs(dx) < slop && Math.abs(dy) < slop) return false;
                            if (Math.abs(dx) <= Math.abs(dy) * MainActivity.PANEL_SWIPE_RATIO) return false;
                            boolean towardClose = act.explorerOnLeft ? dx < 0f : dx > 0f;
                            if (!towardClose) return false;
                            explorerPanelDragging = true;
                            setExplorerResizeHandleVisible(false);
                            if (act.explorerSlideAnim != null) act.explorerSlideAnim.cancel();
                                    if (act.explorerVelocityTracker != null) act.explorerVelocityTracker.recycle();
                            act.explorerVelocityTracker = VelocityTracker.obtain();
                            act.explorerVelocityTracker.addMovement(ev);
                            return true;
                        }
                        default:
                            return explorerPanelDragging;
                    }
                }

                @Override
                public boolean onTouchEvent(MotionEvent ev) {
                    if (!explorerPanelDragging) return super.onTouchEvent(ev);
                    if (act.explorerVelocityTracker != null) act.explorerVelocityTracker.addMovement(ev);
                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_MOVE:
                            setExplorerTranslation(
                                    explorerSlideStartTx + (ev.getRawX() - explorerSlideStartRawX));
                            return true;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL: {
                            float vx = 0f;
                            if (act.explorerVelocityTracker != null) {
                                act.explorerVelocityTracker.computeCurrentVelocity(1000);
                                vx = act.explorerVelocityTracker.getXVelocity();
                                act.explorerVelocityTracker.recycle();
                                act.explorerVelocityTracker = null;
                            }
                            snapExplorerFromGesture(vx);
                            explorerPanelDragging = false;
                            syncExplorerResizeHandleVisibility();
                            act.codeEditor.syncEditorResizeHandleVisibility();
                            return true;
                        }
                        default:
                            return true;
                    }
                }
            };
            act.explorerPanel.setBackgroundColor(0x00000000);
            act.explorerPanel.setElevation(0f);
            act.explorerPanel.setClickable(true);
            act.explorerPanel.setClipChildren(true);
            act.explorerPanel.setClipToPadding(true);

            explorerScrim = new View(act);
            explorerScrim.setClickable(false);
            explorerScrim.setFocusable(false);
            act.explorerPanel.addView(explorerScrim, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            act.folderExplorer = new FolderExplorerView(act, act.workspace, new FolderExplorerView.Listener() {
                @Override
                public void onOpenFile(String path) {
                    if (PackageOpener.handles(path)) {
                        act.packageOpener.open(path);
                        return;
                    }
                    act.codeEditor.openScriptEditor(path);
                    // A file is shown full screen: the explorer gets out of its way.
                    hideFolderExplorer();
                }

                @Override
                public void onOpenPdfDocument(String path) {
                    act.documents.openPdfDocument(path);
                    if (act.compactScreen()) hideFolderExplorer();
                }

                @Override
                public void onOpenViz(String path) {
                    act.codeEditor.openVizFile(path);
                    hideFolderExplorer();
                }

                @Override
                public void onCreatePdfDocument() {
                    act.documents.promptCreatePdfDocument();
                }

                @Override
                public void onDeletedNotice(String path, String trashed) {
                    TrashDialog.offerUndo(act, path, trashed);
                }

                @Override
                public void onFilesMutated() {
                    act.refreshFileViews();
                }

                @Override
                public void onPullToSync(Runnable done) {
                    act.computers.syncFromPull(done);
                }

                @Override
                public void onPathChanged(String from, String to) {
                    act.canvasAgent.onWorkspacePathChanged(from, to);
                    RecentFiles.pathChanged(act, from, to);
                }

                @Override
                public void onPlaceViz(String path) {
                    act.artifacts.placeVizOnPage(path, null);
                    if (act.compactScreen()) hideFolderExplorer();
                }

                @Override
                public String currentPath() {
                    if (!act.editorCollapsed && act.scriptEditorPath != null) return act.scriptEditorPath;
                    return act.canvas != null ? act.canvas.getDocumentPath() : null;
                }

                @Override
                public void onUploadInto(String dir) {
                    act.transfers.startUploadInto(dir);
                }

                @Override
                public void onUploadAs(String dir, String role) {
                    act.transfers.startUploadInto(dir, role);
                }

                @Override
                public void onCameraInto(String dir) {
                    act.photos.camera(PhotoPicker.toFolder(dir));
                }

                @Override
                public void onGalleryInto(String dir) {
                    act.photos.gallery(PhotoPicker.toFolder(dir), true);
                }

                @Override
                public void onDownload(String path, boolean isDir) {
                    act.downloads.start(path, isDir);
                }

                @Override
                public void onDownloadFile(String path) {
                    act.downloads.start(path, false);
                }

                @Override
                public void onPrintForNeoPen(String path) {
                    act.neoPen.printExisting(path);
                }

                @Override
                public boolean neoPenAvailable() {
                    return act.neoPen.available();
                }

                @Override
                public void onUseInChat(String path, String role) {
                    act.conversations.attachWorkspaceFile(path, role);
                }

                @Override
                public void onAddToChat(String path, boolean isDir) {
                    act.conversations.attachWorkspaceFile(path, "", isDir);
                }

                @Override
                public void onExplorerMessage(String message) {
                    if (message != null && !message.isEmpty()) {
                        act.snackbar(message, false);
                    }
                }

                @Override
                public void onAddImageToCanvas(String path) {
                    act.canvasDrops.addAssetToCanvasCenter(path, false);
                }

                @Override
                public void onDismiss() {
                    hideFolderExplorer();
                }

                @Override
                public void onPlaceQuickNote(String text) {
                    placeQuickNote(text);
                }
            });
            act.folderExplorer.setTopInset(act.statusBarHeight());
            act.explorerPanel.addView(act.folderExplorer, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            act.explorerEdgeDrag = new View(act);
            act.explorerEdgeDragLp = new FrameLayout.LayoutParams(
                    act.dp(EXPLORER_EDGE_DRAG_W), ViewGroup.LayoutParams.MATCH_PARENT);
            attachExplorerSlideDrag(act.explorerEdgeDrag);
        }

        if (act.explorerPanelLp == null) {
            act.explorerPanelLp = new FrameLayout.LayoutParams(
                    explorerPanelWidth(), ViewGroup.LayoutParams.MATCH_PARENT);
        }
        act.explorerPanelLp.width = explorerPanelWidth();
        act.explorerPanelLp.height = ViewGroup.LayoutParams.MATCH_PARENT;
        act.explorerPanelLp.gravity = act.explorerOnLeft ? Gravity.START : Gravity.END;

        if (act.explorerPanel.getParent() != act.rootLayout) {
            if (act.explorerPanel.getParent() instanceof ViewGroup) {
                ((ViewGroup) act.explorerPanel.getParent()).removeView(act.explorerPanel);
            }
            act.rootLayout.addView(act.explorerPanel, act.explorerPanelLp);
        } else {
            act.explorerPanel.setLayoutParams(act.explorerPanelLp);
        }

        if (act.explorerEdgeDrag != null) {
            // Outer screen edge — open when collapsed, close when expanded (same as chat).
            act.explorerEdgeDragLp.gravity = act.explorerOnLeft ? Gravity.START : Gravity.END;
            if (act.explorerEdgeDrag.getParent() != act.rootLayout) {
                if (act.explorerEdgeDrag.getParent() instanceof ViewGroup) {
                    ((ViewGroup) act.explorerEdgeDrag.getParent()).removeView(act.explorerEdgeDrag);
                }
                act.rootLayout.addView(act.explorerEdgeDrag, act.explorerEdgeDragLp);
            } else {
                act.explorerEdgeDrag.setLayoutParams(act.explorerEdgeDragLp);
            }
        }

        if (act.folderExplorer != null) {
            act.folderExplorer.applyTheme(
                    act.M3_SURFACE_CONTAINER,
                    act.M3_ON_SURFACE,
                    act.M3_ON_SURFACE_VARIANT,
                    act.M3_PRIMARY,
                    act.M3_PRIMARY_CONTAINER,
                    act.M3_ON_PRIMARY_CONTAINER,
                    act.M3_OUTLINE_VARIANT);
            act.folderExplorer.setTopInset(act.statusBarHeight());
        }
        refreshExplorerPanelBackground();
        ensureExplorerResizeHandle();
        syncExplorerResizeHandleVisibility();
        act.chatView.layoutChatOverlayViews();
    }

    void refreshExplorerPanelBackground() {
        if (explorerScrim == null) return;
        // A side panel on every screen, over the canvas or an open file: rounded on the inner edge.
        float[] radii = explorerCornerRadii();
        GradientDrawable g = new GradientDrawable();
        g.setColor(act.M3_SURFACE_CONTAINER);
        g.setCornerRadii(radii);
        SketchStyle.border(g, act.getResources().getDisplayMetrics().density);
        explorerScrim.setBackground(g);
        if (act.explorerPanel != null) {
            act.explorerPanel.setBackgroundColor(0x00000000);
            applyExplorerPanelClip();
        }
    }

    private float[] explorerCornerRadii() {
        return act.panelCornerRadii(act.explorerOnLeft, true, false, act.dp(MainActivity.CHAT_BG_CORNER));
    }

    private void applyExplorerPanelClip() {
        if (act.folderExplorer == null) return;
        act.folderExplorer.setClipToOutline(true);
        act.folderExplorer.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                int w = view.getWidth();
                int h = view.getHeight();
                if (w <= 0 || h <= 0) return;
                float[] radii = explorerCornerRadii();
                Path path = new Path();
                path.addRoundRect(0, 0, w, h, radii, Path.Direction.CW);
                outline.setPath(path);
            }
        });
        act.folderExplorer.invalidateOutline();
    }

    void applyExplorerCollapsed(boolean collapsed) {
        act.explorerCollapsed = collapsed;
        if (collapsed) hideOutsideCatcher();
        else if (act.explorerPanel != null) showOutsideCatcher();
        // Budgets depend on which panels are open.
        act.rebudgetPanelWidths(act.explorerPanel);
        if (act.explorerSlideAnim != null) act.explorerSlideAnim.cancel();
        ensureExplorerPanel();
        if (act.explorerPanel != null) {
            act.explorerPanel.setTranslationX(collapsed ? explorerClosedTranslation() : 0f);
            act.explorerPanel.setVisibility(View.VISIBLE);
        }
        if (act.openFileButton != null) act.applyIconSelected(act.openFileButton, !collapsed);
        act.codeEditor.syncEditorOffset();
        if (collapsed) {
            setExplorerResizeHandleVisible(false);
        } else {
            syncExplorerResizeHandleVisibility();
        }
        act.codeEditor.syncEditorResizeHandleVisibility();
        if (act.centerPane != null) act.centerPane.setTranslationX(0f);
        act.updateCenterPaneInsets();
        act.updateToolPillPosition();
    }

    float explorerClosedTranslation() {
        return act.explorerOnLeft ? -explorerPanelWidth() : explorerPanelWidth();
    }

    private void animateExplorerSlide(boolean collapsedEnd) {
        if (act.explorerPanel == null) return;
        if (act.explorerSlideAnim != null) act.explorerSlideAnim.cancel();
        int oldLeft = act.centerPane != null ? act.centerPane.getPaddingLeft() : 0;
        int oldRight = act.centerPane != null ? act.centerPane.getPaddingRight() : 0;
        act.explorerCollapsed = collapsedEnd;
        // Budgets depend on which panels are open.
        act.rebudgetPanelWidths(act.explorerPanel);
        // Closing, it goes once the panel is out: it fades with it.
        if (!collapsedEnd) showOutsideCatcher();
        // Keep the editor glued to the explorer's live edge for the whole slide —
        // a one-shot sync at the start used the still-closed width (0) and left the
        // editor under the explorer until something else nudged it.
        act.explorerSlideAnim = act.slidePanelTo(
                act.explorerPanel, collapsedEnd ? explorerClosedTranslation() : 0f,
                act.codeEditor::syncEditorOffset,
                () -> {
                    syncExplorerResizeHandleVisibility();
                    if (act.explorerCollapsed) hideOutsideCatcher();
                });
        act.codeEditor.syncEditorOffset();
        if (collapsedEnd) {
            setExplorerResizeHandleVisible(false);
        } else {
            syncExplorerResizeHandleVisibility();
        }
        act.codeEditor.syncEditorResizeHandleVisibility();
        if (act.openFileButton != null) act.applyIconSelected(act.openFileButton, !collapsedEnd);
        refreshExplorerPanelBackground();
        act.codeEditor.refreshEditorPanelBackground();
        act.updateCenterPaneInsets();
        act.persistence.scheduleSave();
    }

    private void attachExplorerSlideDrag(View dragRegion) {
        final int slop = ViewConfiguration.get(act).getScaledTouchSlop();
        dragRegion.setOnTouchListener((v, event) -> {
            if (act.explorerPanel == null) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (act.explorerSlideAnim != null) act.explorerSlideAnim.cancel();
                    if (act.explorerVelocityTracker != null) act.explorerVelocityTracker.recycle();
                    act.explorerVelocityTracker = VelocityTracker.obtain();
                    act.explorerVelocityTracker.addMovement(event);
                    explorerDragStartRawX = event.getRawX();
                    explorerDragStartRawY = event.getRawY();
                    explorerSlideStartRawX = event.getRawX();
                    explorerSlideStartTx = act.explorerPanel.getTranslationX();
                    explorerPanelDragging = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (act.explorerVelocityTracker != null) act.explorerVelocityTracker.addMovement(event);
                    float dx = event.getRawX() - explorerDragStartRawX;
                    float dy = event.getRawY() - explorerDragStartRawY;
                    if (!explorerPanelDragging) {
                        if (Math.abs(dx) < slop && Math.abs(dy) < slop) return true;
                        if (Math.abs(dx) <= Math.abs(dy) * MainActivity.PANEL_SWIPE_RATIO) return true;
                        explorerPanelDragging = true;
                        showOutsideCatcher();
                        setExplorerResizeHandleVisible(false);
                    }
                    float next = explorerSlideStartTx + (event.getRawX() - explorerSlideStartRawX);
                    setExplorerTranslation(next);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    float vx = 0f;
                    if (act.explorerVelocityTracker != null) {
                        act.explorerVelocityTracker.addMovement(event);
                        act.explorerVelocityTracker.computeCurrentVelocity(1000);
                        vx = act.explorerVelocityTracker.getXVelocity();
                        act.explorerVelocityTracker.recycle();
                        act.explorerVelocityTracker = null;
                    }
                    // Also when a finger only caught it on its way and let go again.
                    float rest = act.explorerCollapsed ? explorerClosedTranslation() : 0f;
                    if (explorerPanelDragging || Math.abs(act.explorerPanel.getTranslationX() - rest) > 0.5f) {
                        snapExplorerFromGesture(vx);
                    }
                    explorerPanelDragging = false;
                    syncExplorerResizeHandleVisibility();
                    act.codeEditor.syncEditorResizeHandleVisibility();
                    return true;
                }
                default:
                    return false;
            }
        });
    }

    private void setExplorerTranslation(float tx) {
        if (act.explorerPanel == null) return;
        float closed = explorerClosedTranslation();
        if (act.explorerOnLeft) {
            if (tx > 0f) tx = 0f;
            if (tx < closed) tx = closed;
        } else {
            if (tx < 0f) tx = 0f;
            if (tx > closed) tx = closed;
        }
        act.explorerPanel.setTranslationX(tx);
        if (Math.abs(tx) > 0.5f) {
            setExplorerResizeHandleVisible(false);
        }
        act.codeEditor.syncEditorOffset();
        positionExplorerResizeHandle();
        act.updateToolPillPosition();
    }

    private void snapExplorerFromGesture(float velocityX) {
        float closed = explorerClosedTranslation();
        float tx = act.explorerPanel != null ? act.explorerPanel.getTranslationX() : closed;
        float progress;
        if (Math.abs(closed) < 1f) {
            progress = act.explorerCollapsed ? 1f : 0f;
        } else if (act.explorerOnLeft) {
            progress = tx / closed;
        } else {
            progress = tx / closed;
        }
        float fling = act.explorerOnLeft ? -velocityX : velocityX;
        animateExplorerSlide(act.panelSnapsClosed(progress, fling, act.explorerCollapsed));
    }
}
