package me.hapke.inkside;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.service.media.MediaBrowserService;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@code inkside.media}: browse and play what a music app on the device offers, through the
 * media browser service it has for Android Auto and the like. Only the packages the manifest
 * names under {@code players}. The calls block, so they come from a worker thread.
 */
final class ExtensionMedia {
    private static final long CONNECT_MS = 8_000L, LOAD_MS = 15_000L, START_MS = 8_000L;
    /** How long the connection is kept after play, until the player holds itself in the foreground. */
    private static final long HOLD_MS = 20_000L;
    private static final int MAX_ITEMS = 1000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private ExtensionMedia() {}

    /** {app, parent?} → [{id, title, playable, browsable}]: the children of {@code parent} (the root without one). */
    static JSONArray browse(Context ctx, ExtensionStore.Ext ext, JSONObject p) throws Exception {
        MediaBrowser browser = connect(ctx, ext, p.optString("app", ""));
        try {
            String parent = p.optString("parent", "");
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<List<MediaBrowser.MediaItem>> got = new AtomicReference<>();
            MAIN.post(() -> browser.subscribe(parent.isEmpty() ? browser.getRoot() : parent,
                    new MediaBrowser.SubscriptionCallback() {
                        @Override
                        public void onChildrenLoaded(String id, List<MediaBrowser.MediaItem> children) {
                            got.set(children);
                            done.countDown();
                        }

                        @Override
                        public void onError(String id) {
                            done.countDown();
                        }
                    }));
            if (!done.await(LOAD_MS, TimeUnit.MILLISECONDS) || got.get() == null) {
                throw new Exception("the music app did not list its library");
            }
            JSONArray out = new JSONArray();
            for (MediaBrowser.MediaItem item : got.get()) {
                if (out.length() >= MAX_ITEMS) break;
                CharSequence title = item.getDescription().getTitle();
                out.put(new JSONObject()
                        .put("id", item.getMediaId())
                        .put("title", title == null ? "" : title.toString())
                        .put("playable", item.isPlayable())
                        .put("browsable", item.isBrowsable()));
            }
            return out;
        } finally {
            MAIN.post(browser::disconnect);
        }
    }

    /** {app, id} → {playing}: starts the item; {@code playing} false when it had not started in time. */
    static JSONObject play(Context ctx, ExtensionStore.Ext ext, JSONObject p) throws Exception {
        String id = p.optString("id", "");
        if (id.isEmpty()) throw new Exception("nothing to play");
        MediaBrowser browser = connect(ctx, ext, p.optString("app", ""));
        try {
            MediaController controller = new MediaController(ctx, browser.getSessionToken());
            controller.getTransportControls().playFromMediaId(id, null);
            boolean playing = false;
            long end = System.currentTimeMillis() + START_MS;
            // The first moment may still show what played before.
            Thread.sleep(1500);
            while (!playing && System.currentTimeMillis() < end) {
                PlaybackState s = controller.getPlaybackState();
                playing = s != null && s.getState() == PlaybackState.STATE_PLAYING;
                if (!playing) Thread.sleep(250);
            }
            return new JSONObject().put("playing", playing);
        } finally {
            MAIN.postDelayed(browser::disconnect, HOLD_MS);
        }
    }

    private static MediaBrowser connect(Context ctx, ExtensionStore.Ext ext, String app) throws Exception {
        if (!ext.players.contains(app)) throw new Exception("this extension's manifest does not list " + app + " under players");
        List<ResolveInfo> services = ctx.getPackageManager()
                .queryIntentServices(new Intent(MediaBrowserService.SERVICE_INTERFACE).setPackage(app), 0);
        if (services.isEmpty()) throw new Exception("the music app " + app + " is not installed");
        ComponentName service = new ComponentName(app, services.get(0).serviceInfo.name);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<MediaBrowser> made = new AtomicReference<>();
        AtomicReference<Boolean> connected = new AtomicReference<>(false);
        MAIN.post(() -> {
            MediaBrowser b = new MediaBrowser(ctx.getApplicationContext(), service, new MediaBrowser.ConnectionCallback() {
                @Override
                public void onConnected() {
                    connected.set(true);
                    done.countDown();
                }

                @Override
                public void onConnectionFailed() {
                    done.countDown();
                }
            }, null);
            made.set(b);
            b.connect();
        });
        if (!done.await(CONNECT_MS, TimeUnit.MILLISECONDS) || !connected.get()) {
            MAIN.post(() -> {
                if (made.get() != null) made.get().disconnect();
            });
            throw new Exception("the music app did not let Inkside connect");
        }
        return made.get();
    }
}
