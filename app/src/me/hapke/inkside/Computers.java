package me.hapke.inkside;

import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * The remote side of the workspace: the tablet always holds the documents; a connected
 * computer holds a copy of them (kept in step by {@link RemoteSync}) and adds the agent,
 * scripts and voice. One computer at a time; disconnecting stops the sync and the agent, and
 * connecting again brings both back. A computer is connected with nothing but an access
 * token (see {@link HostLink#decode}). Reaches shared state through {@code act}.
 */
final class Computers {
    private final MainActivity act;
    private boolean reconnecting;
    /** What the sync last reported, for the Settings block. */
    private String syncText = "";
    private boolean syncBusy;
    private boolean syncError;
    private TextView syncLabel;
    private android.widget.ProgressBar syncBar;
    private float syncFraction;

    Computers(MainActivity act) {
        this.act = act;
    }

    /** True when a computer (its agent, scripts, voice) is linked and switched on. */
    boolean hasHost() {
        return act.pairedHost != null;
    }

    /** What the workspace is called in menus: the computer's name, or "This tablet". */
    String workspaceName() {
        if (act.pairedHost != null) return act.pairedHost.name;
        return "This tablet";
    }

    /** A pass is running right now. */
    boolean syncing() {
        return hasHost() && syncBusy;
    }

    /** Sync state, from {@link RemoteSync}; updates the Settings block if it is showing. */
    void onSyncStatus(String text, boolean busy, boolean error) {
        syncText = text;
        syncBusy = busy;
        syncError = error;
        styleSyncViews();
        if (act.allProjectsView != null) act.allProjectsView.refreshEmpty();
    }

    /** How far the running pass is (done of total changes); drives the progress bar. */
    void onSyncProgress(int done, int total, boolean busy) {
        syncFraction = total <= 0 ? 0f : Math.min(1f, done / (float) total);
        syncBusy = busy;
        styleSyncViews();
    }

    /**
     * Sync now, and say what came of it. A pass that finds nothing to do, or fails, used to look
     * exactly like a button that does nothing.
     */
    void syncNowReporting() {
        if (act.remoteSync == null) {
            act.snackbar("Not connected to a computer", true);
            return;
        }
        act.snackbar("Syncing\u2026", false);
        act.remoteSync.syncNow(() -> {
            if (act.isDead()) return;
            String text = syncText == null || syncText.isEmpty() ? "Done" : syncText;
            act.snackbar(text, syncError);
        });
    }

    /**
     * The explorer's list was pulled down: a pass, then the file lists read again. The spinning
     * ring says it is running, so no "Syncing…" first; the result follows as a snackbar.
     * {@code done} runs once, on the main thread.
     */
    void syncFromPull(Runnable done) {
        if (act.remoteSync == null) {
            act.refreshFileViews();
            act.snackbar("Not connected to a computer", true);
            done.run();
            return;
        }
        act.remoteSync.syncNow(() -> {
            if (!act.isDead()) {
                act.refreshFileViews();
                String text = syncText == null || syncText.isEmpty() ? "Done" : syncText;
                act.snackbar(text, syncError);
            }
            done.run();
        });
    }

    private void styleSyncViews() {
        if (syncBar != null && syncBar.isAttachedToWindow()) {
            syncBar.setVisibility(syncBusy ? View.VISIBLE : View.INVISIBLE);
            syncBar.setProgress(Math.round(syncFraction * 1000f));
        }
        if (syncLabel != null && syncLabel.isAttachedToWindow()) {
            // Problems in words, and what a running pass is busy with.
            syncLabel.setVisibility(syncError || (syncBusy && syncText != null && !syncText.isEmpty())
                    ? View.VISIBLE : View.GONE);
            syncLabel.setTextColor(syncError ? M3Dialog.ERROR : act.M3_ON_SURFACE_VARIANT);
            syncLabel.setText(syncText);
        }
    }

    /**
     * For features that run on a computer (chat, scripts, dictation): true when one is
     * linked and on; otherwise explains and offers to connect or switch the link on.
     */
    boolean requireHost(String feature) {
        if (hasHost()) return true;
        new M3Dialog.Builder(act)
                .setTitle(feature + " needs a computer")
                .setMessage("Connect a computer running the Inkside host to use it.")
                .setPositiveButton("Connect", (d, w) -> showConnect())
                .setNegativeButton("Not now", null)
                .show();
        return false;
    }

    /** The Remote entry in ⋮: sync now or disconnect; or connect when nothing is linked. */
    void showRemoteMenu() {
        final PairedHosts.Host linked = PairedHosts.remote(act);
        if (linked == null) {
            showConnect();
            return;
        }
        new M3Dialog.Builder(act)
                .setTitle(linked.name)
                .setItems(new String[]{"Sync now", "Disconnect"}, (d, which) -> {
                    if (which == 0) {
                        syncNowReporting();
                    } else {
                        confirmDisconnect(linked);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Connecting is just an access token: from a tester's invite, or printed by your host. */
    void showConnect() {
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(line("Paste your access token. Testers get one from us; on your own computer "
                + "the Inkside host prints one when it starts (or run npm run token).",
                M3Dialog.onSurfaceVariant, 14));
        final android.widget.EditText token = field("Access token",
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        body.addView(token, fieldLp());
        TextView status = line("", M3Dialog.onSurfaceVariant, 13);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(View.GONE);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = act.dp(MainActivity.SPACE_MD);
        body.addView(status, slp);
        final boolean[] busy = new boolean[1];
        final M3Dialog[] dialog = new M3Dialog[1];
        Runnable go = () -> {
            String t = token.getText().toString().trim();
            if (t.isEmpty() || busy[0]) return;
            busy[0] = true;
            status.setTextColor(M3Dialog.onSurfaceVariant);
            status.setText("Connecting\u2026");
            status.setVisibility(View.VISIBLE);
            HostLink.connect(act, t, new HostLink.Result<PairedHosts.Host>() {
                @Override
                public void onSuccess(PairedHosts.Host host) {
                    if (dialog[0] != null) dialog[0].dismiss();
                    onConnected(host);
                }

                @Override
                public void onError(String message) {
                    busy[0] = false;
                    String m = message == null || message.isEmpty() ? "Could not connect" : message;
                    status.setTextColor(M3Dialog.ERROR);
                    status.setText(m.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + m.substring(1));
                }
            });
        };
        dialog[0] = new M3Dialog.Builder(act)
                .setTitle("Connect a computer")
                .setView(body)
                .setPositiveButton("Connect", (d, w) -> go.run())
                .setNegativeButton("Cancel", null)
                .requireText(token)
                .keepOpen()
                .show();
    }

    private android.widget.EditText field(String hint, int inputType) {
        android.widget.EditText f = new android.widget.EditText(act);
        f.setInputType(inputType);
        f.setHint(hint);
        f.setTextColor(M3Dialog.onSurface);
        f.setHintTextColor(M3Dialog.outlineVariant);
        f.setSingleLine(true);
        return f;
    }

    private LinearLayout.LayoutParams fieldLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = act.dp(MainActivity.SPACE_MD);
        return lp;
    }

    private void onConnected(PairedHosts.Host host) {
        // One computer at a time: connecting a new one replaces the old.
        for (PairedHosts.Host other : PairedHosts.all(act)) {
            if (!other.id.equals(host.id)) PairedHosts.remove(act, other.id);
        }
        PairedHosts.setRemote(act, host.id);
        PairedHosts.setEnabled(act, true);
        // Said after the restart: before it, the restart took the message away at once.
        notice = "Connected to " + host.name;
        restart();
    }

    /** To be said once the activity is back from {@link #restart}. */
    private static String notice;

    void sayNotice() {
        String text = notice;
        notice = null;
        if (text != null) act.rootLayout.postDelayed(() -> act.snackbar(text, true), 600L);
    }

    private void confirmDisconnect(PairedHosts.Host host) {
        new M3Dialog.Builder(act)
                .setTitle("Disconnect " + host.name + "?")
                .setMessage("Your documents stay on this device and on the computer.")
                .setPositiveButton("Disconnect", (d, w) -> {
                    PairedHosts.remove(act, host.id);
                    notice = "Disconnected from " + host.name;
                    restart();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Saves the session and restarts the activity on the new setting. */
    private void restart() {
        if (!act.restoring) act.persistence.saveSessionNow(true);
        act.recreate();
    }

    /**
     * The computer stopped answering where it used to: try its other known addresses
     * and quietly switch to one that answers.
     */
    void reconnect() {
        final PairedHosts.Host host = act.pairedHost;
        if (host == null || reconnecting || host.urls.size() < 2) return;
        reconnecting = true;
        new Thread(() -> {
            String url = HostLink.reachableUrl(host, 4000);
            act.runOnUiThread(() -> {
                reconnecting = false;
                if (url != null) useUrl(host, url);
            });
        }, "reconnect").start();
    }

    /**
     * The addresses the computer says it answers at (its public one, its tailnet and LAN ones).
     * New ones are kept after those already known, so {@link #reconnect} has somewhere to go when
     * the one in use stops answering — a tablet connected over the tailnet works away from it.
     */
    void learnUrls(org.json.JSONArray urls) {
        final PairedHosts.Host host = act.pairedHost;
        if (host == null || urls == null) return;
        boolean added = false;
        for (int i = 0; i < urls.length(); i++) {
            String u = urls.optString(i, "").trim();
            while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
            if (!u.startsWith("http://") && !u.startsWith("https://")) continue;
            if (!host.urls.contains(u)) {
                host.urls.add(u);
                added = true;
            }
        }
        if (added) PairedHosts.save(act, host);
    }

    private void useUrl(PairedHosts.Host host, String url) {
        reconnecting = false;
        if (act.isDead() || url.equals(act.bridge.getBaseUrl())) return;
        if (!host.urls.contains(url)) host.urls.add(url);
        host.preferUrl(url);
        PairedHosts.save(act, host);
        act.bridge.setBaseUrl(url);
        act.bridge.stopEvents();
        act.canvasAgent.startCanvasEvents();
        act.bridgeStatus.checkBridgeHealthNow();
    }

    // ---- Settings ----------------------------------------------------------------

    private TextView line(String text, int color, float sp) {
        TextView t = new TextView(act);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return t;
    }

    private LinearLayout row(View label, View action) {
        LinearLayout r = new LinearLayout(act);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, act.dp(MainActivity.SPACE_SM), 0, act.dp(MainActivity.SPACE_SM));
        r.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (action != null) {
            r.addView(action, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        return r;
    }

    /** The Remote block in Settings: the computer, a progress bar while syncing, Live sync, a link to the guide. */
    View settingsRows() {
        LinearLayout wrap = new LinearLayout(act);
        wrap.setOrientation(LinearLayout.VERTICAL);

        final PairedHosts.Host linked = PairedHosts.remote(act);
        if (linked == null) {
            wrap.addView(row(line("No computer", act.M3_ON_SURFACE_VARIANT, 14),
                    act.panelAction("Connect", true, this::showConnect)));
        } else {
            LinearLayout actions = new LinearLayout(act);
            actions.addView(act.panelAction("Sync now", false, this::syncNowReporting));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.leftMargin = act.dp(MainActivity.SPACE_SM);
            actions.addView(act.panelAction("Disconnect", false, () -> confirmDisconnect(linked)), dlp);
            wrap.addView(row(line(linked.name, act.M3_ON_SURFACE, 14), actions));

            syncBar = new android.widget.ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
            syncBar.setMax(1000);
            syncBar.setProgressTintList(android.content.res.ColorStateList.valueOf(act.M3_PRIMARY));
            syncBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(act.M3_OUTLINE_VARIANT));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, act.dp(4));
            blp.topMargin = act.dp(MainActivity.SPACE_XS);
            wrap.addView(syncBar, blp);
            syncLabel = line("", M3Dialog.ERROR, 12);
            wrap.addView(syncLabel);
            wrap.addView(act.settingsPanel.settingsSwitchItem(R.drawable.ic_sync, "Live sync",
                    "Changes reach the other side within seconds. Off: only with Sync now",
                    PairedHosts.liveSync(act), liveOn -> {
                        PairedHosts.setLiveSync(act, liveOn);
                        if (act.remoteSync != null) act.remoteSync.setLive(liveOn);
                    }), MainActivity.matchWrap());
            styleSyncViews();
        }
        TextView guide = act.panelAction("Setup guide on GitHub", false, () -> {
            try {
                act.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse(AboutDialog.REPO_URL + "#readme")));
            } catch (Exception e) {
                act.statusToast("No browser available");
            }
        });
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.topMargin = act.dp(MainActivity.SPACE_SM);
        wrap.addView(guide, glp);
        return act.settingsPanel.settingsBlock(R.drawable.ic_link, "Your computer",
                "Keeps a copy of your documents, and runs the AI assistant, scripts and voice", wrap);
    }
}
