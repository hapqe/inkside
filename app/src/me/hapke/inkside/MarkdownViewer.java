package me.hapke.inkside;

import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import org.json.JSONObject;
import java.util.Locale;

/**
 * The editor panel's rendered view of a Markdown file ({@code assets/chat/markdown.html}).
 * The page is the chat's renderer (marked, KaTeX, sanitize.js) on its own: it shows the
 * text it is handed, asks for workspace images by path and hands back taps on links to
 * other workspace files. Owned by {@link CodeEditor}.
 */
final class MarkdownViewer {
    private static final String PAGE = "file:///android_asset/chat/markdown.html";
    /** Images bigger than this stay out of the page (it holds them as data: URLs). */
    private static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;

    interface Host {
        /** A link in the document to {@code path} (workspace-relative, already resolved). */
        void openWorkspaceLink(String path);
    }

    private final MainActivity act;
    private final Host host;
    final WebView web;
    private boolean ready;
    /** The text last asked for; shown once the page has loaded. */
    private String text;
    /** The shown file, for resolving its relative links and images. */
    private String path;
    /** Bumped per render, so an image read for an earlier render is not put into this one. */
    private int generation;

    static boolean isMarkdown(String path) {
        if (path == null) return false;
        String n = path.toLowerCase(Locale.US);
        return n.endsWith(".md") || n.endsWith(".markdown") || n.endsWith(".mdown")
                || n.endsWith(".mkd") || n.endsWith(".mkdn");
    }

    MarkdownViewer(MainActivity act, Host host) {
        this.act = act;
        this.host = host;
        web = new WebView(act);
        web.setVisibility(View.GONE);
        web.setVerticalScrollBarEnabled(true);
        web.setHorizontalScrollBarEnabled(false);
        web.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setAllowFileAccess(true);
        // KaTeX loads its fonts from file:///android_asset/chat/fonts/ (as the chat does).
        try {
            ws.getClass().getMethod("setAllowFileAccessFromFileURLs", boolean.class).invoke(ws, true);
        } catch (Throwable ignored) {
        }
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                ready = false;
                return WebRendererGone.handle(view, detail);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                // http(s)/mailto go to the browser; nothing else ever loads in here.
                return ChatView.leaveChatPage(view, request);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!url.startsWith(PAGE)) return;
                ready = true;
                applyTheme(ThemeConfig.current());
                flush();
            }
        });
        web.addJavascriptInterface(new Bridge(), "MdBridge");
        ThemeGuard.bind(web, this::applyTheme);
        web.loadUrl(PAGE);
    }

    /** Shows {@code markdown}, the content of {@code filePath}. */
    void show(String filePath, String markdown) {
        path = filePath;
        text = markdown != null ? markdown : "";
        flush();
    }

    private void flush() {
        if (!ready || text == null) return;
        generation++;
        web.evaluateJavascript("render(" + JSONObject.quote(text) + ","
                + JSONObject.quote("This file is empty") + ")", null);
    }

    private void applyTheme(ThemeConfig.AppTheme theme) {
        web.setBackgroundColor(theme.surface);
        if (!ready) return;
        web.evaluateJavascript(ChatView.chatThemeJs(theme), null);
    }

    void setVisible(boolean visible) {
        web.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible && !ready && web.getUrl() == null) web.loadUrl(PAGE);
    }

    boolean isVisible() {
        return web.getVisibility() == View.VISIBLE;
    }

    private static String imageMime(String path) {
        String n = path.toLowerCase(Locale.US);
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".svg")) return null;   // could carry script; not shown
        if (n.endsWith(".bmp")) return "image/bmp";
        return null;
    }

    /** Called from the page (on its own thread): every call is handed to the main thread. */
    private final class Bridge {
        @JavascriptInterface
        public void openLink(String target) {
            act.runOnUiThread(() -> {
                if (act.isDead()) return;
                String p = MarkdownLinks.resolve(path, target);
                if (p == null) {
                    act.snackbar("Can't open this link", false);
                    return;
                }
                host.openWorkspaceLink(p);
            });
        }

        @JavascriptInterface
        public void loadImage(int index, String src) {
            act.runOnUiThread(() -> {
                if (act.isDead() || act.workspace == null) return;
                final int gen = generation;
                final String p = MarkdownLinks.resolve(path, src);
                final String mime = p == null ? null : imageMime(p);
                if (mime == null) {
                    answer(gen, index, "");
                    return;
                }
                act.workspace.readFileBytes(p, new BridgeClient.Callback<byte[]>() {
                    @Override
                    public void onSuccess(byte[] data) {
                        if (data == null || data.length == 0 || data.length > MAX_IMAGE_BYTES) {
                            answer(gen, index, "");
                            return;
                        }
                        answer(gen, index, "data:" + mime + ";base64,"
                                + android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP));
                    }

                    @Override
                    public void onError(String message) {
                        answer(gen, index, "");
                    }
                });
            });
        }

        private void answer(int gen, int index, String dataUrl) {
            if (act.isDead() || gen != generation || !ready) return;
            web.evaluateJavascript("setImage(" + index + "," + JSONObject.quote(dataUrl) + ")", null);
        }
    }
}
