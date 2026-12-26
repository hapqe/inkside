package me.hapke.inkside;

import java.util.ArrayDeque;
import java.util.Deque;

/** Links and images in a workspace Markdown file, as workspace paths ({@link MarkdownViewer}). */
final class MarkdownLinks {
    private MarkdownLinks() {}

    /**
     * {@code target} as written in the document at {@code docPath}, as a workspace path, or
     * null if it leaves the workspace or is no path at all. Query and fragment are dropped;
     * a leading "/" means the workspace root.
     */
    static String resolve(String docPath, String target) {
        if (target == null) return null;
        String t = target.trim();
        int cut = t.length();
        int q = t.indexOf('?');
        int h = t.indexOf('#');
        if (q >= 0) cut = Math.min(cut, q);
        if (h >= 0) cut = Math.min(cut, h);
        t = t.substring(0, cut);
        if (t.startsWith("<") && t.endsWith(">")) t = t.substring(1, t.length() - 1);
        try {
            t = java.net.URLDecoder.decode(t.replace("+", "%2B"), "UTF-8");
        } catch (Exception ignored) {
        }
        if (t.isEmpty() || t.indexOf('\0') >= 0) return null;
        Deque<String> parts = new ArrayDeque<>();
        if (!t.startsWith("/") && docPath != null) {
            int slash = docPath.lastIndexOf('/');
            if (slash > 0) {
                for (String p : docPath.substring(0, slash).split("/")) {
                    if (!p.isEmpty() && !p.equals(".")) parts.addLast(p);
                }
            }
        }
        for (String p : t.split("/")) {
            if (p.isEmpty() || p.equals(".")) continue;
            if (p.equals("..")) {
                if (parts.isEmpty()) return null;   // above the workspace root
                parts.removeLast();
            } else {
                parts.addLast(p);
            }
        }
        if (parts.isEmpty()) return null;
        return String.join("/", parts);
    }

}
