package me.hapke.inkside;

import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;

/**
 * The toolbar's overflow dropdown and the recent documents menu.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class OverflowMenu {
    private final MainActivity act;

    private FrameLayout overflowOverlay;
    /** Opens the list the shown submenu came from; null for a menu that is no submenu. */
    private Runnable submenuParent;

    /** Android back in a submenu: up to the list it came from, as its own back row does. */
    boolean backFromSubmenu(View overlay) {
        Runnable up = submenuParent;
        if (up == null || overlay != overflowOverlay) return false;
        up.run();
        return true;
    }

    OverflowMenu(MainActivity act) {
        this.act = act;
    }

    void dismissOverflowMenu() {
        final FrameLayout overlay = overflowOverlay;
        overflowOverlay = null;
        submenuParent = null;
        if (overlay == null || act.rootLayout == null) return;
        overlay.setClickable(false);
        overlay.setOnClickListener(null);
        View menu = overlay.getChildCount() > 0 ? overlay.getChildAt(0) : null;
        if (menu == null) {
            act.rootLayout.removeView(overlay);
            return;
        }
        menu.animate().cancel();
        menu.setPivotY(0f);
        menu.animate()
                .alpha(0f)
                .translationY(-act.dp(8))
                .scaleY(0.92f)
                .setDuration(Motion.EXIT_MS - 30)
                .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                .withEndAction(() -> act.rootLayout.removeView(overlay))
                .start();
    }

    /** Dropdown surface shared by the three-dot and recent-documents menus. */
    private LinearLayout buildDropdownMenu() {
        LinearLayout menu = new LinearLayout(act);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setPadding(0, act.dp(MainActivity.SPACE_SM), 0, act.dp(MainActivity.SPACE_SM));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(act.dp(18));
        // The same card as M3Menu's: every menu in the app is one kind of thing.
        bg.setColor(act.M3_SURFACE_CONTAINER_HIGHEST | 0xFF000000);
        bg.setStroke(Math.max(1, act.dp(1) / 2), (act.M3_OUTLINE_VARIANT & 0x00FFFFFF) | 0x66000000);
        menu.setBackground(bg);
        SketchStyle.elevate(menu, 8);
        menu.setClickable(true);
        menu.setOnClickListener(v -> {});
        return menu;
    }

    /** Slide down from under the anchor while fading in. */
    void animateDropdownIn(View menu) {
        menu.animate().cancel();
        menu.setAlpha(0f);
        menu.setTranslationY(-act.dp(10));
        menu.setPivotY(0f);
        menu.setScaleX(0.96f);
        menu.setScaleY(0.92f);
        menu.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(Motion.ENTER_MS)
                .setInterpolator(Motion.LAND)
                .start();
    }

    /** Small dropdown under the three-dot button. */
    void showOverflowMenu() {
        showOverflowMenu(act.phoneToolMenu != null
                ? act.phoneToolMenu.anchorFor(act.settingsButton) : act.settingsButton, false);
    }

    /**
     * The ⋮ menu under {@code anchor}. From the All Projects library ({@code library})
     * it leaves out what needs an open document, and the way to the library itself.
     * Kept short: related actions sit in submenus (Document, Learning, More), each opened
     * in place of the main list with a row back at its top.
     */
    void showOverflowMenu(View anchor, boolean library) {
        if (overflowOverlay != null) {
            dismissOverflowMenu();
            return;
        }
        if (act.rootLayout == null || anchor == null) return;

        LinearLayout menu = buildDropdownMenu();
        menu.setPadding(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD));
        boolean fileOpen = !library && !act.editorCollapsed && act.editorPanel != null
                && act.scriptEditorPath != null;
        if (fileOpen) {
            // A file is the document on screen: its name, and on a phone the tools the bar has
            // no room for. The PDF's Document menu is for when the PDF is back.
            TextView name = new TextView(act);
            name.setText(DocSwitcherView.title(act.scriptEditorPath));
            name.setTextColor(act.M3_ON_SURFACE_VARIANT);
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            name.setPadding(act.dp(16), act.dp(MainActivity.SPACE_MD), act.dp(16), act.dp(MainActivity.SPACE_MD));
            menu.addView(name, MainActivity.matchWrap());
            if (act.compactScreen() && act.codeEditor.sourceShown()) {
                addOverflowRow(menu, overflowItem(R.drawable.ic_visibility,
                        act.editorViewOnly ? "Edit" : "View only", () -> {
                    dismissOverflowMenu();
                    act.codeEditor.toggleViewOnly();
                }));
                addOverflowRow(menu, overflowItem(R.drawable.ic_play, "Run", () -> {
                    dismissOverflowMenu();
                    act.codeEditor.runOpenFile();
                }));
            }
            addMenuDivider(menu);
        }
        if (!library) {
            addOverflowRow(menu, overflowItem(R.drawable.ic_folder_open, "All Projects", () -> {
                dismissOverflowMenu();
                act.projects.showAllProjects();
            }));
            if (!fileOpen) {
                addOverflowRow(menu, submenuItem(R.drawable.ic_pages, "Document",
                        () -> showDocumentMenu(anchor)));
            }
        }
        // The agent explains at this page: speaking, writing and drawing, with a pointer.
        if (!library && !fileOpen && act.professor.available()) {
            addOverflowRow(menu, overflowItem(R.drawable.ic_professor,
                    act.professor.isActive() ? "End Professor mode" : "Professor mode", () -> {
                dismissOverflowMenu();
                if (act.professor.isActive()) act.professor.end();
                else act.professor.start();
            }));
        }
        addOverflowRow(menu, submenuItem(R.drawable.ic_lightbulb, "Learning",
                () -> showLearningMenu(anchor, library)));
        addOverflowRow(menu, overflowItem(R.drawable.ic_delete, "Recently deleted", () -> {
            dismissOverflowMenu();
            TrashDialog.show(act);
        }));
        // App-level settings are a different kind of thing from the actions above.
        addMenuDivider(menu);
        addOverflowRow(menu, overflowItem(R.drawable.ic_settings, "Settings", () -> {
            dismissOverflowMenu();
            act.settingsPanel.showOptionsMenu();
        }));
        final PairedHosts.Host linked = PairedHosts.remote(act);
        addOverflowRow(menu, overflowItem(R.drawable.ic_link,
                linked == null ? "Connect a computer" : "Computer: " + linked.name, () -> {
            dismissOverflowMenu();
            act.computers.showRemoteMenu();
        }));
        addOverflowRow(menu, submenuItem(R.drawable.ic_more, "More",
                () -> showMoreMenu(anchor, library)));
        showDropdownUnder(anchor, menu);
    }

    /** A submenu in place of the main list: a row back, a divider, then its rows. */
    private LinearLayout openSubmenu(View anchor, boolean library, String title) {
        removeOverlayNow();
        LinearLayout menu = buildDropdownMenu();
        menu.setPadding(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD));
        Runnable up = () -> {
            removeOverlayNow();
            showOverflowMenu(anchor, library);
        };
        submenuParent = up;
        View back = overflowItem(R.drawable.ic_chevron_left, title, up);
        back.setContentDescription("Back from " + title);
        addOverflowRow(menu, back);
        addMenuDivider(menu);
        return menu;
    }

    /** ⋮ → Document: how the open document looks, is shown, and leaves the app. */
    private void showDocumentMenu(View anchor) {
        if (act.rootLayout == null || anchor == null) return;
        LinearLayout menu = openSubmenu(anchor, false, "Document");
        addOverflowRow(menu, overflowItem(R.drawable.ic_palette, "Page styling", () -> {
            dismissOverflowMenu();
            act.pageStyle.showPageStyleMenu();
        }));
        addOverflowRow(menu, overflowItem(R.drawable.ic_present,
                act.presentation != null ? "Stop presenting" : "Present", () -> {
            dismissOverflowMenu();
            act.slideshow.togglePresentation();
        }));
        addOverflowRow(menu, overflowItem(R.drawable.ic_fullscreen, "Zen mode", () -> {
            dismissOverflowMenu();
            act.zen.enterZenMode();
        }));
        if (act.canvas != null && act.canvas.hasDocument()) {
            addOverflowRow(menu, overflowItem(R.drawable.ic_download, "Export PDF", () -> {
                dismissOverflowMenu();
                act.pdfExport.exportCurrentPdf();
            }));
            if (act.neoPen.available()) {
                addOverflowRow(menu, overflowItem(R.drawable.ic_ink, "Print for NeoPen", () -> {
                    dismissOverflowMenu();
                    act.neoPen.printExisting(act.canvas.getDocumentPath());
                }));
            }
            // Every copy of this document's handwriting that was kept when something replaced it.
            addOverflowRow(menu, overflowItem(R.drawable.ic_history, "Earlier versions", () -> {
                dismissOverflowMenu();
                InkVersions.show(act);
            }));
        }
        showDropdownUnder(anchor, menu);
    }

    /**
     * ⋮ → Learning: what to study next (across every project),
     * progress, the weekly goal and the study week.
     */
    private void showLearningMenu(View anchor, boolean library) {
        if (act.rootLayout == null || anchor == null) return;
        LinearLayout menu = openSubmenu(anchor, library, "Learning");
        boolean host = act.aiEnabled && act.computers.hasHost();
        if (host) {
            addOverflowRow(menu, overflowItem(R.drawable.ic_bolt, "What to do next", () -> {
                dismissOverflowMenu();
                act.studyNext.showWhatNext();
            }));
            addOverflowRow(menu, overflowItem(R.drawable.ic_check_circle, "Learning progress", () -> {
                dismissOverflowMenu();
                new LearningDialog(act).show();
            }));
            // A goal belongs to a project; the library has none open.
            if (!library) {
                addOverflowRow(menu, overflowItem(R.drawable.ic_timer, "Weekly goal", () -> {
                    dismissOverflowMenu();
                    act.studyNext.pickWeeklyGoal();
                }));
            }
        }
        addOverflowRow(menu, overflowItem(R.drawable.ic_calendar, "Study week", () -> {
            dismissOverflowMenu();
            new StudyWeekDialog(act).show();
        }));
        showDropdownUnder(anchor, menu);
    }

    /** ⋮ → More: the rarely needed rest. */
    private void showMoreMenu(View anchor, boolean library) {
        if (act.rootLayout == null || anchor == null) return;
        LinearLayout menu = openSubmenu(anchor, library, "More");
        addOverflowRow(menu, overflowItem(R.drawable.ic_star, "Quick favorites", () -> {
            dismissOverflowMenu();
            act.favorites.showFavoritesArranger();
        }));
        // A separate test install has another package: releases update the real app only.
        if ("me.hapke.inkside".equals(act.getPackageName())) {
            addOverflowRow(menu, overflowItem(R.drawable.ic_sync, "Update", () -> {
                dismissOverflowMenu();
                act.updater.show();
            }));
        }
        addOverflowRow(menu, overflowItem(R.drawable.ic_info, "About", () -> {
            dismissOverflowMenu();
            AboutDialog.show(act);
        }));
        showDropdownUnder(anchor, menu);
    }

    /** Takes the open dropdown away at once, for another to replace it. */
    private void removeOverlayNow() {
        FrameLayout overlay = overflowOverlay;
        overflowOverlay = null;
        submenuParent = null;
        if (overlay != null && act.rootLayout != null) act.rootLayout.removeView(overlay);
    }

    private void addMenuDivider(LinearLayout menu) {
        View divider = m3MenuDivider();
        LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) divider.getLayoutParams();
        dlp.topMargin = act.dp(MainActivity.SPACE_SM);
        dlp.bottomMargin = act.dp(MainActivity.SPACE_SM);
        menu.addView(divider, dlp);
    }

    /** Opens {@code menu} under {@code anchor}, right-aligned to it, over everything else. */
    private void showDropdownUnder(View anchor, LinearLayout menu) {
        FrameLayout overlay = new FrameLayout(act);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> dismissOverflowMenu());
        int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        int[] rootLoc = new int[2];
        act.rootLayout.getLocationInWindow(rootLoc);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                act.dp(OVERFLOW_MENU_W), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.topMargin = loc[1] - rootLoc[1] + anchor.getHeight() + act.dp(MainActivity.SPACE_SM);
        // Right-align to the button so the menu never runs off the edge.
        lp.leftMargin = Math.max(act.dp(MainActivity.SPACE_SM),
                loc[0] - rootLoc[0] + anchor.getWidth() - act.dp(OVERFLOW_MENU_W));
        aboveIfNoRoom(anchor, loc[1] - rootLoc[1], menu, act.dp(OVERFLOW_MENU_W), lp);
        overlay.addView(menu, lp);
        // Above the floating chat, which otherwise sat over the menu's rows.
        act.liftPanel(overlay);
        act.rootLayout.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overflowOverlay = overlay;
        animateDropdownIn(menu);
    }

    private static final int OVERFLOW_MENU_W = 244;

    /**
     * A menu that would run off the bottom opens above its button instead (the phone's floating
     * tools button sits at the bottom of the screen).
     */
    private void aboveIfNoRoom(View anchor, int anchorTop, View menu, int menuW, FrameLayout.LayoutParams lp) {
        int rootH = act.rootLayout.getHeight();
        if (rootH <= 0) return;
        menu.measure(View.MeasureSpec.makeMeasureSpec(menuW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int h = menu.getMeasuredHeight();
        int gap = act.dp(MainActivity.SPACE_SM);
        if (lp.topMargin + h <= rootH - gap) return;
        lp.topMargin = Math.max(act.statusBarHeight() + gap, anchorTop - gap - h);
        // Taller than the room above: it scrolls (its own scroll view) instead of running off.
        if (lp.topMargin + h > anchorTop - gap) lp.height = Math.max(act.dp(120), anchorTop - gap - lp.topMargin);
    }

    /** The selection bar's ⋮: layer, flip and presentation visibility of the selection. */
    void showSelectionMenu(View anchor) {
        if (overflowOverlay != null) {
            dismissOverflowMenu();
            return;
        }
        final CodeCanvasView canvas = act.canvas;
        if (act.rootLayout == null || anchor == null || canvas == null) return;
        FrameLayout overlay = new FrameLayout(act);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> dismissOverflowMenu());

        LinearLayout menu = buildDropdownMenu();
        menu.setPadding(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD));
        addOverflowRow(menu, overflowItem(R.drawable.ic_layer_front, "Move to first layer", () -> {
            dismissOverflowMenu();
            if (canvas.moveSelectionToLayer(true)) act.persistence.scheduleSave();
        }));
        addOverflowRow(menu, overflowItem(R.drawable.ic_layer_back, "Move to last layer", () -> {
            dismissOverflowMenu();
            if (canvas.moveSelectionToLayer(false)) act.persistence.scheduleSave();
        }));
        final int[] look = canvas.selectionShapeLook();
        if (look != null) {
            // A shape stays editable: another shape in the same frame, its fill, its line.
            addOverflowRow(menu, overflowItem(R.drawable.ic_shapes, "Change shape", () -> {
                dismissOverflowMenu();
                act.penTools.showShapePicker(look[0], act.M3_ON_SURFACE, look[1], kind -> {
                    if (canvas.setSelectionShapeKind(kind)) act.persistence.scheduleSave();
                });
            }));
            addOverflowRow(menu, overflowItem(R.drawable.ic_format_color_fill, "Fill", () -> {
                dismissOverflowMenu();
                act.penTools.showShapeColorPicker("Fill", look[1], color -> {
                    if (canvas.setSelectionShapeFill(color)) act.persistence.scheduleSave();
                });
            }));
            addOverflowRow(menu, overflowItem(R.drawable.ic_line_style, "Line style", () -> {
                dismissOverflowMenu();
                showShapeLineDialog(canvas, look[2]);
            }));
        }
        if (canvas.selectionHasThickness()) {
            addOverflowRow(menu, overflowItem(R.drawable.ic_tune, "Thickness", () -> {
                dismissOverflowMenu();
                showThicknessDialog(canvas);
            }));
        }
        addOverflowRow(menu, overflowItem(R.drawable.ic_sticker, "Save as sticker", () -> {
            dismissOverflowMenu();
            act.stickers.saveSelection();
        }));
        addOverflowRow(menu, overflowItem(R.drawable.ic_star, "Add to quick favorites", () -> {
            dismissOverflowMenu();
            String sid = act.stickers.storeSelection(false);
            // Opens the Quick favorites menu on the new entry, to place it on the ring.
            if (sid != null) FavoritesStore.get(act).setFavorite(FavoritesStore.stickerId(sid), true);
        }));
        if (canvas.selectionHasInkOrImages()) {
            addOverflowRow(menu, overflowItem(R.drawable.ic_flip_horizontal, "Flip horizontal", () -> {
                dismissOverflowMenu();
                if (canvas.flipSelection(true)) act.persistence.scheduleSave();
            }));
            addOverflowRow(menu, overflowItem(R.drawable.ic_flip_vertical, "Flip vertical", () -> {
                dismissOverflowMenu();
                if (canvas.flipSelection(false)) act.persistence.scheduleSave();
            }));
        }
        View divider = m3MenuDivider();
        LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) divider.getLayoutParams();
        dlp.topMargin = act.dp(MainActivity.SPACE_SM);
        dlp.bottomMargin = act.dp(MainActivity.SPACE_SM);
        menu.addView(divider, dlp);
        // Hidden in presentation: shown on the tablet, left off the slide.
        final boolean hidden = canvas.selectionPresentHidden();
        addOverflowRow(menu, overflowItem(
                hidden ? R.drawable.ic_visibility : R.drawable.ic_visibility_off,
                hidden ? "Show in presentation" : "Hide in presentation", () -> {
            dismissOverflowMenu();
            if (!canvas.hasActiveSelection()) return;
            boolean nowHidden = canvas.togglePresentHidden();
            act.persistence.scheduleSave();
            act.snackbar(nowHidden ? "Hidden in the presentation"
                    : "Shown in the presentation", false);
        }));

        int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        int[] rootLoc = new int[2];
        act.rootLayout.getLocationInWindow(rootLoc);
        int menuW = act.dp(SELECTION_MENU_W);
        menu.measure(View.MeasureSpec.makeMeasureSpec(menuW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int gap = act.dp(MainActivity.SPACE_SM);
        int anchorTop = loc[1] - rootLoc[1];
        int below = anchorTop + anchor.getHeight() + gap;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                menuW, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        // Under the button, or above it when the selection sits low on the screen.
        if (below + menu.getMeasuredHeight() > act.rootLayout.getHeight() - gap) {
            lp.topMargin = Math.max(gap, anchorTop - gap - menu.getMeasuredHeight());
        } else {
            lp.topMargin = below;
        }
        lp.leftMargin = Math.max(gap, Math.min(
                act.rootLayout.getWidth() - menuW - gap,
                loc[0] - rootLoc[0] + anchor.getWidth() - menuW));
        overlay.addView(menu, lp);
        act.liftPanel(overlay);
        act.rootLayout.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overflowOverlay = overlay;
        animateDropdownIn(menu);
    }

    private static final int SELECTION_MENU_W = 244;

    /** The selected shapes' border: solid, dashed, dotted…; applied as it is tapped. */
    private void showShapeLineDialog(CodeCanvasView canvas, int current) {
        View row = act.settingsPanel.optionsSegmentRow(PenTools.LINE_SHORT, current, i -> {
            if (canvas.setSelectionShapeDash(i)) act.persistence.scheduleSave();
        });
        new M3Dialog.Builder(act)
                .setTitle("Line style")
                .setView(row)
                .setPositiveButton("Done", null)
                .show();
    }

    /** A slider for the selection's line width, previewed on the page as it moves. */
    private void showThicknessDialog(CodeCanvasView canvas) {
        final float start = canvas.selectionThickness();
        // Slider in tenths of a world unit, 0.5 to 40.
        final int min = 5, max = 400;
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        Material3Slider slider = new Material3Slider(act);
        slider.setMax(max - min);
        slider.setProgress(Math.round(Math.max(min, Math.min(max, start * 10f))) - min);
        act.tintSeekBar(slider);
        final TextView value = new TextView(act);
        value.setTextColor(act.M3_ON_SURFACE);
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        value.setGravity(Gravity.END);
        value.setMinWidth(act.dp(40));
        value.setText(formatThickness(start));
        box.addView(slider, new LinearLayout.LayoutParams(0, act.dp(40), 1f));
        box.addView(value);
        final boolean[] started = new boolean[1];
        slider.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                float w = (progress + min) / 10f;
                value.setText(formatThickness(w));
                if (!started[0]) {
                    canvas.beginThicknessEdit();
                    started[0] = true;
                }
                canvas.setSelectionThickness(w);
            }

            @Override public void onStartTrackingTouch(android.widget.SeekBar seekBar) {}

            @Override public void onStopTrackingTouch(android.widget.SeekBar seekBar) {}
        });
        new M3Dialog.Builder(act)
                .setTitle("Thickness")
                .setView(box)
                .setPositiveButton("Done", null)
                .setOnDismissListener(d -> {
                    if (started[0]) {
                        canvas.endThicknessEdit();
                        act.persistence.scheduleSave();
                    }
                })
                .show();
    }

    private static String formatThickness(float w) {
        return w >= 10f ? String.valueOf(Math.round(w)) : String.format(java.util.Locale.ROOT, "%.1f", w);
    }



    /** What the chat's + button offers; opens above the button. */
    void showAttachMenu(View anchor) {
        if (overflowOverlay != null) {
            dismissOverflowMenu();
            return;
        }
        if (act.rootLayout == null || anchor == null) return;
        FrameLayout overlay = new FrameLayout(act);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> dismissOverflowMenu());

        LinearLayout menu = buildDropdownMenu();
        menu.setPadding(act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD), act.dp(MainActivity.SPACE_MD));
        // The chat's model and effort, as on the composer chip (shown where the chip is).
        if (act.modelChoice != null && act.aiEnabled && act.computers.hasHost() && !act.modelChoice.fixed) {
            act.modelChoice.ensureCatalog();
            ChatSession chat = act.conversations.findChat(act.activeChatId);
            addOverflowRow(menu, overflowItem(R.drawable.ic_model,
                    "Model: " + act.modelChoice.describeChat(chat), () -> {
                dismissOverflowMenu();
                act.modelChoice.showChatMenu(anchor, act.conversations.findChat(act.activeChatId));
            }));
            addMenuDivider(menu);
        }
        addOverflowRow(menu, overflowItem(R.drawable.ic_upload, "Upload file", () -> {
            dismissOverflowMenu();
            act.conversations.openAttachmentPicker(act.attachRoleMode);
        }));
        addOverflowRow(menu, overflowItem(R.drawable.ic_photo_camera, "Camera", () -> {
            dismissOverflowMenu();
            act.photos.camera(PhotoPicker.toChat(act.attachRoleMode));
        }));
        addOverflowRow(menu, overflowItem(R.drawable.ic_image, "Gallery", () -> {
            dismissOverflowMenu();
            act.photos.gallery(PhotoPicker.toChat(act.attachRoleMode), true);
        }));
        addMenuDivider(menu);
        // Toggles, not actions: they stay as set (the menu stays open) and shape what is
        // uploaded and asked next. A file has one role, so reference and goal exclude
        // each other.
        final Material3Switch[] roles = new Material3Switch[2];
        addOverflowRow(menu, toggleItem(R.drawable.ic_description, "As reference",
                "reference".equals(act.attachRoleMode), (sw, on) -> {
            roles[0] = sw;
            if (on && roles[1] != null) roles[1].setChecked(false, true);
            act.attachRoleMode = on ? "reference" : ("reference".equals(act.attachRoleMode) ? "" : act.attachRoleMode);
            act.conversations.refreshAttachButton();
        }));
        addOverflowRow(menu, toggleItem(R.drawable.ic_check_circle, "As learning goal",
                "goal".equals(act.attachRoleMode), (sw, on) -> {
            roles[1] = sw;
            if (on && roles[0] != null) roles[0].setChecked(false, true);
            act.attachRoleMode = on ? "goal" : ("goal".equals(act.attachRoleMode) ? "" : act.attachRoleMode);
            act.conversations.refreshAttachButton();
        }));
        addOverflowRow(menu, toggleItem(R.drawable.ic_viz, "Visualization",
                act.visualizeMode, (sw, on) -> {
            act.visualizeMode = on;
            act.conversations.refreshAttachButton();
        }));
        // Voice mode for this chat (the Quick chat has its own): replies read aloud.
        if (act.aiEnabled && act.computers.hasHost()) {
            addOverflowRow(menu, toggleItem(R.drawable.ic_volume_up, "Voice mode",
                    VoiceMode.get(act).isOn(false), (sw, on) -> VoiceMode.get(act).setOn(false, on, act.bridge)));
            // Brief replies (one switch for the device; the Quick chat's header has it too).
            addOverflowRow(menu, toggleItem(R.drawable.ic_short_text, "Short answers",
                    ShortAnswers.isOn(act), (sw, on) -> ShortAnswers.setOn(act, on)));
            // Which microphone dictation records with: this device's or one the phone lends.
            addOverflowRow(menu, overflowItem(R.drawable.ic_mic, "Microphone: " + act.dictation.micLabel(), () -> {
                dismissOverflowMenu();
                act.dictation.showMicMenu(act.chatMicButton != null && act.chatMicButton.isShown()
                        ? act.chatMicButton : anchor);
            }));
        }

        int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        int[] rootLoc = new int[2];
        act.rootLayout.getLocationInWindow(rootLoc);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                act.dp(OVERFLOW_MENU_W), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.START;
        lp.bottomMargin = act.rootLayout.getHeight() - (loc[1] - rootLoc[1]) + act.dp(MainActivity.SPACE_SM);
        lp.leftMargin = Math.max(act.dp(MainActivity.SPACE_SM), loc[0] - rootLoc[0]);
        overlay.addView(menu, lp);
        // Above the floating chat, which otherwise sat over the menu's rows.
        act.liftPanel(overlay);
        act.rootLayout.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overflowOverlay = overlay;
        menu.setAlpha(0f);
        menu.setTranslationY(act.dp(10));
        menu.animate().alpha(1f).translationY(0f).setDuration(Motion.ENTER_MS)
                .setInterpolator(Motion.LAND).start();
    }

    /** Rows of the ⋮ menu, a little air between them. */
    private void addOverflowRow(LinearLayout menu, View row) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        // Between rows only; the divider brings its own margins.
        int n = menu.getChildCount();
        if (n > 0 && menu.getChildAt(n - 1) instanceof ViewGroup) {
            lp.topMargin = act.dp(MainActivity.SPACE_XS);
        }
        menu.addView(row, lp);
    }

    private View m3MenuDivider() {
        View line = new View(act);
        line.setBackgroundColor((act.M3_OUTLINE_VARIANT & 0x00FFFFFF) | 0x44000000);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, act.dp(1) / 2));
        lp.leftMargin = act.dp(MainActivity.SPACE_MD);
        lp.rightMargin = act.dp(MainActivity.SPACE_MD);
        line.setLayoutParams(lp);
        return line;
    }

    /** Most-recent-first, no duplicates, current document at the front. */
    void noteRecentDoc(String path) {
        if (path == null || path.isEmpty()) return;
        // Every document opening passes here: a running study session carries on in it.
        if (act.studyLog != null) act.studyLog.switchDocument(path);
        // Remember it as its project's last document (opening that project reopens it).
        for (String project : new java.util.ArrayList<>(act.lastDocByProject.keySet())) {
            if (!path.startsWith(project + "/")) continue;
            act.lastDocByProject.put(project, path);
        }
        if (act.activeProjectPath != null && path.startsWith(act.activeProjectPath + "/")) {
            act.lastDocByProject.put(act.activeProjectPath, path);
        }
        act.recentDocs.remove(path);
        act.recentDocs.add(0, path);
        while (act.recentDocs.size() > MainActivity.RECENT_DOCS_MAX) act.recentDocs.remove(act.recentDocs.size() - 1);
        syncQuickSwitchButton();
        act.shortcuts.scheduleUpdate();
    }

    /**
     * A file opened in place (code, Markdown, a visualization) is a document like a PDF: it
     * goes into the same recents, so the quick switcher and the three-finger switcher list it.
     * Only the list: study sessions and a project's "last document" stay with the PDFs.
     */
    void noteRecentFile(String path) {
        if (path == null || path.isEmpty()) return;
        act.recentDocs.remove(path);
        act.recentDocs.add(0, path);
        while (act.recentDocs.size() > MainActivity.RECENT_DOCS_MAX) act.recentDocs.remove(act.recentDocs.size() - 1);
        syncQuickSwitchButton();
        act.persistence.scheduleSave();
    }

    /**
     * Opens the most recently opened document other than the one on screen — flip
     * back and forth between two documents.
     */
    void openLastDocument() {
        String last = lastDocument(false);
        if (last != null) act.openRecent(last);
        else act.snackbar("No other document opened yet", false);
    }

    /** The most recently opened PDF other than the one on screen, or null. */
    String lastDocument() {
        return lastDocument(true);
    }

    /** The most recently opened document (a PDF, or with {@code pdfOnly} false any file) other than the one on screen. */
    String lastDocument(boolean pdfOnly) {
        String current = act.currentDocumentPath();
        for (String p : new java.util.ArrayList<>(act.recentDocs)) {
            if (p != null && !p.isEmpty() && !p.equals(current)
                    && (!pdfOnly || p.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf"))) {
                return p;
            }
        }
        return null;
    }

    /** True when there is somewhere else to go. */
    private boolean hasOtherRecentDoc() {
        String current = act.currentDocumentPath();
        for (String p : act.recentDocs) {
            if (p != null && !p.isEmpty() && !p.equals(current)) return true;
        }
        return false;
    }

    void syncQuickSwitchButton() {
        if (act.quickSwitchButton == null) return;
        act.quickSwitchButton.setAlpha(hasOtherRecentDoc() ? 1f : 0.45f);
    }

    /** The recent documents, newest first, with the open one marked. */
    void showRecentDocsMenu() {
        if (act.rootLayout == null || act.quickSwitchButton == null) return;
        if (overflowOverlay != null) dismissOverflowMenu();
        String current = act.currentDocumentPath();

        FrameLayout overlay = new FrameLayout(act);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> dismissOverflowMenu());

        LinearLayout menu = buildDropdownMenu();
        menu.setPadding(act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_LG), act.dp(MainActivity.SPACE_LG));

        LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        boolean any = false;
        for (String path : new java.util.ArrayList<>(act.recentDocs)) {
            if (path == null || path.isEmpty()) continue;
            final String target = path;
            boolean open = target.equals(current);
            View row = recentDocRow(target, open, () -> {
                dismissOverflowMenu();
                if (!open) act.openRecent(target);
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            // Spacing, not hairlines, separates the rows.
            if (any) rlp.topMargin = act.dp(MainActivity.SPACE_XS * 2);
            list.addView(row, rlp);
            any = true;
        }
        if (!any) {
            TextView empty = overflowItem("No documents opened yet", this::dismissOverflowMenu);
            empty.setTextColor(act.M3_ON_SURFACE_VARIANT);
            list.addView(empty);
        }
        // Eight two-line rows can outgrow a landscape screen; scroll rather than clip.
        android.widget.ScrollView scroll = new android.widget.ScrollView(act);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(list);
        int maxH = Math.round(act.rootLayout.getHeight() * 0.7f);
        menu.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (maxH > 0) {
            list.measure(View.MeasureSpec.makeMeasureSpec(act.dp(304), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            if (list.getMeasuredHeight() > maxH) {
                scroll.getLayoutParams().height = maxH;
            }
        }

        View anchor = act.phoneToolMenu != null
                ? act.phoneToolMenu.anchorFor(act.quickSwitchButton) : act.quickSwitchButton;
        int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        int[] rootLoc = new int[2];
        act.rootLayout.getLocationInWindow(rootLoc);
        int menuW = act.cardWidth(320);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                menuW, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.topMargin = loc[1] - rootLoc[1] + anchor.getHeight() + act.dp(MainActivity.SPACE_SM);
        lp.leftMargin = Math.max(act.dp(MainActivity.SPACE_SM), loc[0] - rootLoc[0] - act.dp(100));
        if (anchor != act.quickSwitchButton) {
            // The phone's floating button, bottom right: right-aligned to it, above it.
            lp.leftMargin = Math.max(act.dp(MainActivity.SPACE_SM),
                    loc[0] - rootLoc[0] + anchor.getWidth() - menuW);
        }
        aboveIfNoRoom(anchor, loc[1] - rootLoc[1], menu, menuW, lp);
        overlay.addView(menu, lp);
        // Above the floating chat, which otherwise sat over the menu's rows.
        act.liftPanel(overlay);
        act.rootLayout.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overflowOverlay = overlay;
        animateDropdownIn(menu);
    }

    /**
     * One recent document: a PDF icon, the name, and the folder it lives in beneath,
     * as an M3 two-line list item. The one already open is marked rather than hidden,
     * so the list reads as history rather than as a set of somewhere-elses.
     */
    private View recentDocRow(String path, boolean open, Runnable onTap) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(act.dp(56));
        row.setPadding(act.dp(16), act.dp(10), act.dp(16), act.dp(10));
        row.setClickable(true);
        row.setOnClickListener(v -> onTap.run());
        if (open) {
            GradientDrawable selected = new GradientDrawable();
            selected.setCornerRadius(act.dp(12));
            selected.setColor((act.M3_PRIMARY_CONTAINER & 0x00FFFFFF) | 0x66000000);
            row.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf((act.M3_PRIMARY & 0x00FFFFFF) | 0x33000000),
                    selected, null));
        } else {
            GradientDrawable mask = new GradientDrawable();
            mask.setCornerRadius(act.dp(12));
            mask.setColor(0xFFFFFFFF);
            row.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf((act.M3_PRIMARY & 0x00FFFFFF) | 0x33000000),
                    null, mask));
        }

        ImageView icon = new ImageView(act);
        icon.setImageResource(DocSwitcherView.iconFor(path));
        icon.setColorFilter(new PorterDuffColorFilter(
                open ? act.M3_PRIMARY : act.M3_ON_SURFACE_VARIANT, PorterDuff.Mode.SRC_IN));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(act.dp(22), act.dp(22));
        ilp.rightMargin = act.dp(16);
        row.addView(icon, ilp);

        LinearLayout text = new LinearLayout(act);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(act);
        name.setText(docDisplayName(path));
        name.setTextColor(open ? act.M3_PRIMARY : act.M3_ON_SURFACE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        name.setTypeface(Typeface.create(open ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        text.addView(name);
        String folder = docFolderName(path);
        if (!folder.isEmpty()) {
            TextView sub = new TextView(act);
            sub.setText(folder);
            sub.setTextColor(act.M3_ON_SURFACE_VARIANT);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            sub.setSingleLine(true);
            // Folders run deep; the part that tells them apart is the end.
            sub.setEllipsize(android.text.TextUtils.TruncateAt.START);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = act.dp(2);
            text.addView(sub, slp);
        }
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (open) {
            // A check, as in every menu that marks the one in use ("Open" read as a button).
            ImageView badge = new ImageView(act);
            badge.setImageResource(R.drawable.ic_check);
            badge.setContentDescription("Open now");
            badge.setColorFilter(new PorterDuffColorFilter(act.M3_PRIMARY, PorterDuff.Mode.SRC_IN));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(act.dp(20), act.dp(20));
            blp.leftMargin = act.dp(12);
            row.addView(badge, blp);
        }
        return row;
    }

    /** Folder part of a workspace path, or "" for the workspace root. */
    private static String docFolderName(String path) {
        if (path == null) return "";
        int slash = path.lastIndexOf('/');
        if (slash <= 0) return "";
        String folder = path.substring(0, slash);
        while (folder.startsWith("./")) folder = folder.substring(2);
        return folder.equals(".") ? "" : folder;
    }

    /** File name without the folder or the .pdf. */
    private static String docDisplayName(String path) {
        if (path == null || path.isEmpty()) return "";
        String name = path;
        int slash = name.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < name.length()) name = name.substring(slash + 1);
        String low = name.toLowerCase(java.util.Locale.ROOT);
        if (low.endsWith(".pdf") || low.endsWith(".viz")) {
            name = name.substring(0, name.length() - 4);
        }
        return name;
    }

    private TextView overflowItem(String label, Runnable onTap) {
        TextView row = new TextView(act);
        row.setText(label);
        row.setTextColor(act.M3_ON_SURFACE);
        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        row.setPadding(act.dp(MainActivity.SPACE_XL), act.dp(MainActivity.SPACE_LG + 2), act.dp(MainActivity.SPACE_XL), act.dp(MainActivity.SPACE_LG + 2));
        row.setBackground(menuRowRipple());
        row.setOnClickListener(v -> onTap.run());
        return row;
    }

    /** Icon + label menu row, icon tinted like the tool bar's idle icons. */
    private View overflowItem(int iconRes, String label, Runnable onTap) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(act.dp(46));
        row.setPadding(act.dp(12), act.dp(MainActivity.SPACE_MD), act.dp(14), act.dp(MainActivity.SPACE_MD));
        row.setBackground(menuRowRipple());
        row.setClickable(true);
        row.setOnClickListener(v -> onTap.run());

        ImageView icon = new ImageView(act);
        icon.setImageResource(iconRes);
        icon.setColorFilter(new PorterDuffColorFilter(act.M3_ON_SURFACE_VARIANT, PorterDuff.Mode.SRC_IN));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(act.dp(20), act.dp(20));
        ilp.rightMargin = act.dp(14);
        row.addView(icon, ilp);

        TextView text = new TextView(act);
        text.setText(label);
        text.setTextColor(act.M3_ON_SURFACE);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        row.addView(text, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    /** Called with the row's switch once when built (on == current state, for wiring), then on each change. */
    private interface ToggleChange {
        void changed(Material3Switch sw, boolean on);
    }

    /** A row with a switch at its end; tapping anywhere on the row flips it. */
    private View toggleItem(int iconRes, String label, boolean checked, ToggleChange onChange) {
        final Material3Switch sw = new Material3Switch(act);
        LinearLayout row = (LinearLayout) overflowItem(iconRes, label, () -> {
            // setChecked does not call the switch's listener; a tap on the row reports itself.
            boolean on = !sw.isChecked();
            sw.setChecked(on, true);
            onChange.changed(sw, on);
        });
        sw.applyColors(act.M3_PRIMARY, act.M3_PRIMARY_CONTAINER, act.M3_SURFACE_CONTAINER_HIGHEST,
                act.M3_OUTLINE_VARIANT, act.M3_ON_SURFACE);
        sw.setChecked(checked);
        sw.setContentDescription(label);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.leftMargin = act.dp(MainActivity.SPACE_SM);
        swLp.rightMargin = act.dp(MainActivity.SPACE_SM);
        row.addView(sw, swLp);
        onChange.changed(sw, checked);
        sw.setOnCheckedChangeListener((v, on) -> onChange.changed(sw, on));
        return row;
    }

    /** A row that opens a submenu: the item, with an arrow at its end. */
    private View submenuItem(int iconRes, String label, Runnable open) {
        LinearLayout row = (LinearLayout) overflowItem(iconRes, label, open);
        ImageView arrow = new ImageView(act);
        arrow.setImageResource(R.drawable.ic_chevron_right);
        arrow.setColorFilter(new PorterDuffColorFilter(act.M3_ON_SURFACE_VARIANT, PorterDuff.Mode.SRC_IN));
        row.addView(arrow, new LinearLayout.LayoutParams(act.dp(20), act.dp(20)));
        return row;
    }

    /** Press feedback in the theme's primary, inset so it reads as a rounded pill. */
    private android.graphics.drawable.Drawable menuRowRipple() {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(act.dp(12));
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((act.M3_PRIMARY & 0x00FFFFFF) | 0x33000000),
                null, mask);
    }
}
