package me.hapke.inkside;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.Date;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A quick note from the Quick Settings tile ({@link QuickNoteTile}). Not an app of its own:
 * no launcher shortcut, no share target, no button; the notes show in the explorer's Inbox
 * ({@link QuickNotesInbox}). A small box over whatever is on screen with the keyboard already open. The first line is
 * the title. Leaving it in any way (back, a tap outside, home) keeps the note: it is added to
 * {@link QuickNotes#REL_PATH} in the workspace; an empty note is dropped.
 *
 * <p>Opens fast because it touches nothing else of the app: no MainActivity, no documents,
 * no workspace object — only the notes file.
 */
public final class QuickNoteActivity extends Activity {
    // The app's spacing and the dialog corner (M3Dialog), so the sheet looks like Inkside's own.
    private static final int SPACE_XS = MainActivity.SPACE_XS;
    private static final int SPACE_SM = MainActivity.SPACE_SM;
    private static final int SPACE_MD = MainActivity.SPACE_MD;
    private static final int SPACE_LG = MainActivity.SPACE_LG;
    private static final int SPACE_XL = MainActivity.SPACE_XL;
    private static final int CARD_RADIUS = 28;

    static final String ACTION_QUICK_NOTE = "me.hapke.inkside.QUICK_NOTE";

    /** Opens a quick note over {@code from} (the note button in the phone layout). */
    static void open(Context from) {
        Intent i = new Intent(from, QuickNoteActivity.class).setAction(ACTION_QUICK_NOTE);
        if (!(from instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        from.startActivity(i);
    }

    /** One saver for all quick notes: saves land in the order they were made. */
    private static final ExecutorService SAVER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "quick-note-save");
        t.setDaemon(false);
        return t;
    });

    private EditText text;
    private LinearLayout card;
    private boolean saved;
    private ThemeConfig.AppTheme theme;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // The app's own palette, read from the saved setting (MainActivity is not loaded).
        theme = ThemeConfig.loadSaved(this);
        // Same theme → same value MainActivity sets; gives the Inkside themes their ink border.
        SketchStyle.setTheme(theme);

        getWindow().setDecorFitsSystemWindows(false);
        // Before setContentView the decor does not exist yet, and on Android 15 (marble)
        // PhoneWindow.getInsetsController() then throws instead of returning null:
        // getDecorView() installs it.
        getWindow().getDecorView();
        // The app's bar handling: no nav bar (a swipe brings it), icons in the theme. The
        // keyboard opens at once, and on Android 15 its window paints a light strip over a
        // hidden status bar (see ImeStatusBar), so there the status bar stays out while the
        // keyboard is up and only goes with it.
        WindowInsetsController barCtl = getWindow().getInsetsController();
        if (barCtl != null) {
            barCtl.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            barCtl.hide(ImeStatusBar.needed() ? WindowInsets.Type.navigationBars() : WindowInsets.Type.systemBars());
        }
        ImeStatusBar.applyIcons(getWindow(), theme.light);
        ImeStatusBar.follow(getWindow(), null);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);

        FrameLayout root = new FrameLayout(this);
        root.setClipChildren(false);
        // A tap beside the box closes it (and keeps the note).
        root.setOnClickListener(v -> finish());

        card = buildCard(savedInstanceState);
        root.addView(card, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            layoutCard();
            return WindowInsets.CONSUMED;
        });
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) layoutCard();
        });
        setContentView(root);
        ThemeGuard.watch(root);

        text.requestFocus();
        // stateAlwaysVisible usually opens the keyboard; ask again once the window has focus.
        text.post(() -> {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(text, InputMethodManager.SHOW_IMPLICIT);
        });
    }

    /**
     * The sheet, in the app's dialog look ({@link M3Dialog}): a rounded surface-container card
     * with a hairline outline (the ink border and hard shadow under the Inkside themes), a
     * section label like the explorer's, the text field, and a row of pill buttons.
     */
    private LinearLayout buildCard(Bundle savedInstanceState) {
        int surface = theme.surfaceContainerHigh | 0xFF000000;
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(SPACE_XL + SPACE_SM), dp(SPACE_XL), dp(SPACE_XL + SPACE_SM), dp(SPACE_XL));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(CARD_RADIUS));
        bg.setColor(surface);
        bg.setStroke(Math.max(1, dp(1)), (theme.outlineVariant & 0x00FFFFFF) | 0x33000000);
        col.setBackground(bg);
        col.setClickable(true); // a tap on the card is not a tap outside it
        col.setOnClickListener(v -> text.requestFocus());

        // Header: the note icon and "Quick note" in the section-label style, where it goes on the right.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        Drawable d = getDrawable(R.drawable.ic_quick_note);
        if (d != null) {
            d = d.mutate();
            d.setTintList(ColorStateList.valueOf(theme.primary));
            icon.setImageDrawable(d);
        }
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        iconLp.rightMargin = dp(SPACE_MD + SPACE_XS);
        header.addView(icon, iconLp);
        TextView title = new TextView(this);
        title.setText("Quick note");
        title.setTextColor(theme.primary);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView where = new TextView(this);
        where.setText(QuickNotes.REL_PATH);
        where.setTextColor(theme.onSurfaceVariant);
        where.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        where.setMaxLines(1);
        where.setEllipsize(TextUtils.TruncateAt.START);
        header.addView(where);
        col.addView(header, matchWrap());

        text = new EditText(this) {
            @Override
            public boolean onKeyPreIme(int keyCode, KeyEvent event) {
                // Back closes the note at once, not just the keyboard first.
                if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                    finish();
                    return true;
                }
                return keyCode == KeyEvent.KEYCODE_BACK || super.onKeyPreIme(keyCode, event);
            }
        };
        text.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT);
        text.setGravity(Gravity.TOP | Gravity.START);
        text.setHint("Write a note — the first line is its title");
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        text.setTextColor(theme.onSurface);
        text.setHintTextColor(theme.onSurfaceVariant);
        text.setHighlightColor((theme.primary & 0x00FFFFFF) | 0x40000000);
        themeCursor(text);
        text.setMinLines(3);
        text.setMaxLines(12);
        text.setVerticalScrollBarEnabled(true);
        // The field look of M3Dialog's text fields: a filled, rounded box on the card.
        GradientDrawable field = new GradientDrawable();
        field.setCornerRadius(dp(12));
        field.setColor(theme.surfaceContainerHighest | 0xFF000000);
        field.setStroke(Math.max(1, dp(1)), (theme.outlineVariant & 0x00FFFFFF) | 0x66000000);
        SketchStyle.border(field, getResources().getDisplayMetrics().density);
        text.setBackground(field);
        text.setPadding(dp(SPACE_XL), dp(SPACE_LG + SPACE_XS), dp(SPACE_XL), dp(SPACE_LG + SPACE_XS));
        if (savedInstanceState != null) {
            text.setText(savedInstanceState.getCharSequence("text"));
        } else {
            addShared(getIntent());
        }
        LinearLayout.LayoutParams textLp = matchWrap();
        textLp.topMargin = dp(SPACE_LG + SPACE_XS);
        col.addView(text, textLp);

        // Buttons, as in the app's dialogs: a text button and a filled pill, at the end.
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        discardButton = button("Discard", false, v -> discard());
        buttons.addView(discardButton);
        buttons.addView(button("Save to Inbox", true, v -> finish()));
        LinearLayout.LayoutParams buttonsLp = matchWrap();
        buttonsLp.topMargin = dp(SPACE_LG + SPACE_XS);
        col.addView(buttons, buttonsLp);

        SketchStyle.elevate(col, 6);
        return col;
    }

    /**
     * A phone gets a sheet along the bottom, just above the keyboard (as the assistant does); a
     * tablet a card centred near the top, wide enough to write in with the pen, which leaves
     * room for the keyboard or the pen's handwriting panel below.
     */
    private void layoutCard() {
        View root = (View) card.getParent();
        if (root == null || root.getWidth() == 0) return;
        int w = root.getWidth() - root.getPaddingLeft() - root.getPaddingRight();
        boolean compact = getResources().getConfiguration().screenWidthDp < 600;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        int cw = compact ? w - 2 * dp(SPACE_LG) : Math.min(w - 2 * dp(SPACE_XL * 2), dp(560));
        int gravity = compact ? Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
                : Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        int top = compact ? 0 : dp(SPACE_XL * 4);
        int bottom = compact ? dp(SPACE_LG) : 0;
        if (lp.width != cw || lp.gravity != gravity || lp.topMargin != top || lp.bottomMargin != bottom) {
            lp.width = cw;
            lp.gravity = gravity;
            lp.topMargin = top;
            lp.bottomMargin = bottom;
            card.setLayoutParams(lp);
        }
        // Pen-friendly on a tablet: a taller field to write in, and bigger buttons.
        text.setMinLines(compact ? 3 : 5);
    }

    /** M3Dialog's buttons: 40 dp tall pills, medium 14 sp; filled = primary container. */
    private TextView button(String label, boolean filled, View.OnClickListener onClick) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setGravity(Gravity.CENTER);
        b.setTextColor(filled ? theme.onPrimaryContainer : theme.primary);
        int side = dp(filled ? 24 : 16);
        b.setPadding(side, 0, side, 0);
        b.setMinHeight(dp(40));
        GradientDrawable content = new GradientDrawable();
        content.setCornerRadius(dp(999));
        content.setColor(filled ? theme.primaryContainer : 0x00000000);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(999));
        mask.setColor(0xFFFFFFFF);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(
                (theme.onSurface & 0x00FFFFFF) | 0x29000000), content, mask));
        if (filled) SketchStyle.outline(b, 2);
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40));
        lp.leftMargin = dp(SPACE_LG);
        b.setLayoutParams(lp);
        return b;
    }

    /** The cursor and selection handles in the theme's primary instead of the platform's. */
    private void themeCursor(EditText e) {
        GradientDrawable cursor = new GradientDrawable();
        cursor.setColor(theme.primary);
        cursor.setSize(Math.max(2, dp(2)), dp(20));
        e.setTextCursorDrawable(cursor);
        ColorStateList tint = ColorStateList.valueOf(theme.primary);
        Drawable[] handles = {e.getTextSelectHandle(), e.getTextSelectHandleLeft(), e.getTextSelectHandleRight()};
        for (int i = 0; i < handles.length; i++) {
            if (handles[i] == null) continue;
            handles[i] = handles[i].mutate();
            handles[i].setTintList(tint);
        }
        if (handles[0] != null) e.setTextSelectHandle(handles[0]);
        if (handles[1] != null) e.setTextSelectHandleLeft(handles[1]);
        if (handles[2] != null) e.setTextSelectHandleRight(handles[2]);
    }

    /** Close without keeping the note. A note with text asks first (one stray pen tap). */
    private void discard() {
        CharSequence t = text.getText();
        if (t == null || t.toString().trim().isEmpty()) {
            saved = true;
            finish();
            return;
        }
        if (discardArmed) {
            saved = true;
            finish();
            return;
        }
        discardArmed = true;
        discardButton.setText("Tap again to discard");
        text.postDelayed(() -> {
            discardArmed = false;
            discardButton.setText("Discard");
        }, 3000);
    }

    private boolean discardArmed;
    private TextView discardButton;

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    /** singleTask: a share or another tap on the tile while the box is open adds to it. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        addShared(intent);
    }

    /**
     * Text shared to "Quick note" goes into the box (after what is there), the cursor at the
     * end, so it is kept as is by just closing, or given a title first. A shared subject
     * (a page's title, an email's subject) becomes the first line when the text does not
     * already start with it.
     */
    private void addShared(Intent in) {
        String shared = sharedText(in);
        if (shared == null || text == null) return;
        CharSequence had = text.getText();
        String now = had == null || had.toString().trim().isEmpty()
                ? shared : had.toString().replaceAll("\\s+$", "") + "\n\n" + shared;
        text.setText(now);
        text.setSelection(text.length());
    }

    static String sharedText(Intent in) {
        if (in == null || !Intent.ACTION_SEND.equals(in.getAction())) return null;
        CharSequence t = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
        String body = t == null ? "" : t.toString().trim();
        String subject = in.getStringExtra(Intent.EXTRA_SUBJECT);
        subject = subject == null ? "" : subject.trim().replace('\n', ' ');
        if (body.isEmpty()) return subject.isEmpty() ? null : subject;
        if (subject.isEmpty() || body.startsWith(subject)) return body;
        return subject + "\n" + body;
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (text != null) out.putCharSequence("text", text.getText());
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (isFinishing()) save();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Left without closing (home, another app, the screen went off): the note is kept now
        // and the box goes, so coming back is a fresh note rather than one saved twice.
        if (!isFinishing() && !isChangingConfigurations()) {
            save();
            finish();
        }
    }

    private void save() {
        if (saved || text == null) return;
        saved = true;
        String block = QuickNotes.block(text.getText().toString(), new Date());
        if (block == null) return; // empty: nothing to keep
        Context app = getApplicationContext();
        File root = Profiles.localWorkspaceRoot(app);
        File file = new File(root, QuickNotes.REL_PATH);
        File lock = new File(app.getNoBackupFilesDir(), "quick-notes.lock");
        Handler main = new Handler(Looper.getMainLooper());
        SAVER.execute(() -> {
            try {
                QuickNotes.append(file, block, lock);
                LocalWorkspace.changedOutside(root);
                main.post(() -> Toast.makeText(app, "Saved to Inbox", Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                android.util.Log.w("InksideQuickNote", "could not save the note", e);
                main.post(() -> Toast.makeText(app, "Could not save the note: " + e.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        });
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
