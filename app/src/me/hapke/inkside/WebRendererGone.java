package me.hapke.inkside;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebView;

/**
 * All of the app's WebViews (chat, mini chat, LaTeX, artifacts, the editor's preview) share one
 * renderer process. Android may kill it to free memory while the app is in the background, and
 * when a WebView does not handle that, Android kills the whole app with it: the next time it
 * opened, everything loaded again from scratch. Now the dead WebViews are dropped and the
 * activity is rebuilt once, inside the same process (its state saved on the way, as on any
 * restart), which brings fresh WebViews.
 */
final class WebRendererGone {
    private static final String TAG = "InksideWeb";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static boolean rebuildPosted;

    private WebRendererGone() {}

    /** For {@code WebViewClient.onRenderProcessGone}: always handled (true). */
    static boolean handle(WebView view, RenderProcessGoneDetail detail) {
        Log.w(TAG, "WebView renderer gone (" + (detail != null && detail.didCrash() ? "crashed" : "killed")
                + "), rebuilding the screen");
        try {
            if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
            view.destroy();
        } catch (Throwable t) {
            Log.w(TAG, "dropping the dead WebView: " + t);
        }
        final Activity activity = activityOf(view.getContext());
        if (activity != null && !rebuildPosted) {
            rebuildPosted = true;
            MAIN.post(() -> {
                rebuildPosted = false;
                if (!activity.isFinishing() && !activity.isDestroyed()) activity.recreate();
            });
        }
        return true;
    }

    private static Activity activityOf(Context c) {
        while (c instanceof ContextWrapper) {
            if (c instanceof Activity) return (Activity) c;
            c = ((ContextWrapper) c).getBaseContext();
        }
        return null;
    }
}
