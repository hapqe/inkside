package me.hapke.inkside;

import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

/**
 * All Projects view and switching the active project.
 * Split out of {@link MainActivity}; reaches shared state through {@code act}.
 */
final class Projects {
    /**
     * The Shared project at the top of the workspace: the only place for documents that
     * belong to no other project. Nothing new is created outside a project.
     */
    static final String SHARED = "Shared";

    /** Where a new file meant for {@code dir} goes: {@code dir}, or Shared when it is no project's. */
    static String orShared(String dir) {
        return dir == null || dir.trim().isEmpty() || ".".equals(dir.trim()) ? SHARED : dir;
    }

    private final MainActivity act;

    Projects(MainActivity act) {
        this.act = act;
    }

    void ensureAllProjectsView() {
        if (act.rootLayout == null) return;
        if (act.allProjectsView == null) {
            act.allProjectsView = new AllProjectsView(act, act.workspace, new AllProjectsView.CreatePdfListener() {
                @Override
                public void onOpenProject(String path, String name) {
                    // Opening a project from the library picks up where you left off in it.
                    String last = lastDocumentIn(path);
                    enterProject(path, name, last);
                    if (last == null) showProjectStart(path);
                }

                @Override
                public void onOpenSharedPdf(String path) {
                    // A search finds PDFs inside projects too: each opens in its own.
                    openFromLibrary(path);
                }

                @Override
                public void onDeletedNotice(String path, String trashed) {
                    TrashDialog.offerUndo(act, path, trashed);
                }

                @Override
                public String emptyBecause() {
                    return act.computers.syncing()
                            ? "Fetching your documents from " + act.computers.workspaceName() : null;
                }

                @Override
                public void onCreateSharedPdf(String relativePath) {
                    final String path = relativePath.startsWith("/")
                            ? relativePath.substring(1) : relativePath;
                    new Thread(() -> {
                        try {
                            ensureSharedProjectSync();
                            byte[] bytes = PdfDocumentIo.createBlankA4(1);
                            // Never over a document that has the name already.
                            final String made = act.workspace.uploadFileSync(path, bytes);
                            act.runOnUiThread(() -> {
                                if (act.isDead()) return;
                                act.appCreatedDocs.add(made);
                                // Made to be written in: it opens, as a new project does.
                                openFromLibrary(made);
                            });
                        } catch (Exception e) {
                            act.runOnUiThread(() -> {
                                if (!act.isDead()) {
                                    act.snackbar("Could not create the PDF: " + e.getMessage(), true);
                                }
                            });
                        }
                    }).start();
                }

                @Override
                public void onShowMenu(View anchor) {
                    act.overflowMenu.showOverflowMenu(anchor, true);
                }

                @Override
                public void onDeleted(String path) {
                    forgetDeleted(path);
                }

                @Override
                public void onMoved(String from, String to) {
                    followMoved(from, to);
                }

                @Override
                public void onLibraryMessage(String msg) {
                    if (msg != null && !msg.isEmpty()) {
                        act.snackbar(msg, false);
                    }
                }
            });
            act.allProjectsView.setVisibility(View.GONE);
            // Its height comes from liftPanel each time it is shown (Zen may have changed).
            act.allProjectsView.setTopInset(act.statusBarHeight());
            applyAllProjectsTheme();
        }
        reattachAllProjectsView();
    }

    /** Keep the library overlay attached after {@code rootLayout.removeAllViews()}. */
    /** Three fingers on the library: the canvas's document switcher. */
    private void wireDocSwitch() {
        act.allProjectsView.docSwitchGesture = new AllProjectsView.DocSwitchGesture() {
            @Override
            public boolean enabled() {
                return act.canvas == null || act.canvas.isThreeFingerDocs();
            }

            @Override
            public void start(float x, float y, boolean up) {
                act.beginDocSwitchInWindow(x, y, up);
            }

            @Override
            public void drag(float dy) {
                if (act.docSwitcher != null) act.docSwitcher.drag(dy);
            }

            @Override
            public void end() {
                act.endDocSwitch();
            }

            @Override
            public void swipe() {
                act.swipeToLastDocument();
            }
        };
    }

    boolean libraryOpen() {
        return act.allProjectsView != null && act.allProjectsView.getVisibility() == View.VISIBLE;
    }

    /** A document picked while the library is up: leave the library into it, in its project. */
    void openFromLibrary(String pdf) {
        act.workspace.projectOf(pdf, new BridgeClient.Callback<String[]>() {
            @Override
            public void onSuccess(String[] value) {
                if (act.isDead()) return;
                if (value != null && value[0] != null && !value[0].isEmpty()) {
                    enterProject(value[0], value[1] != null ? value[1] : projectDisplayName(value[0]), pdf);
                } else {
                    openSharedPdfFromLibrary(pdf);
                }
            }

            @Override
            public void onError(String message) {
                if (!act.isDead()) openSharedPdfFromLibrary(pdf);
            }
        });
    }

    void reattachAllProjectsView() {
        if (act.rootLayout == null || act.allProjectsView == null) return;
        if (act.allProjectsView.docSwitchGesture == null) wireDocSwitch();
        if (act.allProjectsView.getParent() == act.rootLayout) return;
        if (act.allProjectsView.getParent() instanceof ViewGroup) {
            ((ViewGroup) act.allProjectsView.getParent()).removeView(act.allProjectsView);
        }
        act.rootLayout.addView(act.allProjectsView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        act.allProjectsView.bringToFront();
    }

    void applyAllProjectsTheme() {
        if (act.allProjectsView == null) return;
        act.allProjectsView.applyTheme(
                act.M3_SURFACE, act.M3_SURFACE_CONTAINER_HIGH, act.M3_ON_SURFACE, act.M3_ON_SURFACE_VARIANT,
                act.M3_PRIMARY, act.M3_PRIMARY_CONTAINER, act.M3_ON_PRIMARY_CONTAINER, act.M3_OUTLINE_VARIANT);
    }

    void syncProjectsBackButton() {
        if (act.projectsBackButton == null) return;
        boolean libraryOpen = act.allProjectsView != null
                && act.allProjectsView.getVisibility() == View.VISIBLE;
        // Always available on the canvas — not only when activeProjectPath is set.
        act.setToolVisibility(act.projectsBackButton, libraryOpen ? View.GONE : View.VISIBLE);
        // Nothing in this pill means anything while the library itself is up.
        // On a phone the floating tools button stands in for the pill (PhoneToolMenu).
        boolean phoneButton = act.phoneToolMenu != null && act.phoneToolMenu.active();
        int navVis = libraryOpen || phoneButton ? View.GONE : View.VISIBLE;
        if (act.navPill != null && act.navPill.getVisibility() != navVis) {
            act.navPill.setVisibility(navVis);
            // Back at the width it had, it fires no resize: the tool pill must still make room.
            act.navPill.post(act::updateToolPillPosition);
        }
        if (!libraryOpen) {
            // No bringToFront: in a LinearLayout that reorders the children, which put
            // the back arrow to the right of the recents button in its own pill.
            act.applyIconSelected(act.projectsBackButton, false);
        }
    }

    void showAllProjects() {
        ensureAllProjectsView();
        if (act.activeProjectPath != null && !act.activeProjectPath.isEmpty()) {
            act.lastProjectPath = act.activeProjectPath;
        }
        act.documents.stashCurrentDocumentState();
        act.activeProjectPath = null;
        act.explorer.hideFolderExplorer();
        reattachAllProjectsView();
        if (act.allProjectsView != null) {
            act.allProjectsView.setVisibility(View.VISIBLE);
            act.liftPanel(act.allProjectsView);
            act.allProjectsView.bringToFront();
            act.allProjectsView.showAndReload();
            // On a phone the chat fills the screen: it steps aside for the library.
            if (act.compactScreen() && !act.chatCollapsed) act.chatView.animateChatToCollapsed();
            act.chatView.syncChatAboveLibrary();
        }
        hideFromReaders(true);
        syncProjectsBackButton();
        act.persistence.scheduleSave();
    }

    /** A screen reader does not walk through the page and its tools while the library covers them. */
    private void hideFromReaders(boolean covered) {
        if (act.centerPane == null) return;
        act.centerPane.setImportantForAccessibility(covered
                ? View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS : View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
    }

    private void hideAllProjects() {
        if (act.allProjectsView != null) act.allProjectsView.setVisibility(View.GONE);
        hideFromReaders(false);
        act.chatView.syncChatAboveLibrary();
        syncProjectsBackButton();
    }

    /**
     * Makes sure the Shared project exists (folder and marker), before a file is put in it.
     * Off the UI thread; a Shared that is already there is left alone.
     */
    void ensureSharedProjectSync() throws Exception {
        ensureSharedProjectSync(act.workspace, SHARED);
    }

    /** {@link #ensureSharedProjectSync()} for a file about to go into {@code dir}: only when it is Shared. */
    static void ensureSharedProjectSync(Workspace ws, String dir) throws Exception {
        if (ws == null || !SHARED.equals(dir)) return;
        try {
            ws.readFileBytesSync(SHARED + "/.ccproject");
            return;
        } catch (Exception missing) {
            // create it below
        }
        org.json.JSONObject meta = new org.json.JSONObject();
        meta.put("name", SHARED);
        ws.writeFileBytesSync(SHARED + "/.ccproject",
                (meta.toString(2) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static String projectDisplayName(String path) {
        if (path == null || path.isEmpty() || ".".equals(path)) return "Project";
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /**
     * Enter a project workspace. Optionally open {@code openPdfPath} after enter
     * (used for shared PDFs from All Projects).
     */
    /** The document most recently open inside {@code project}, or null (recents are newest first). */
    String lastDocumentIn(String project) {
        if (project == null || project.isEmpty()) return null;
        String prefix = project.endsWith("/") ? project : project + "/";
        String saved = act.lastDocByProject.get(project);
        if (saved != null && saved.startsWith(prefix)) return saved;
        for (String doc : act.recentDocs) {
            if (doc != null && doc.startsWith(prefix) && doc.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) return doc;
        }
        return null;
    }

    void enterProject(String path, String name, String openPdfPath) {
        if (path == null || path.isEmpty()) return;
        act.documents.stashCurrentDocumentState();
        act.activeProjectPath = path;
        act.lastProjectPath = path;
        hideAllProjects();
        applyProjectToExplorer();
        act.conversations.ensureChatsForActiveProject();
        syncProjectsBackButton();
        if (openPdfPath != null && !openPdfPath.isEmpty()) {
            act.documents.openPdfDocument(openPdfPath);
        } else {
            // Prefer restoring last document if it lives in this project; else leave canvas.
            act.persistence.scheduleSave();
        }
        act.persistence.scheduleSave();
    }

    /**
     * A project opened with nothing of it open before: the canvas must not go on showing a
     * document of another project. One of its PDFs opens; a project without any shows the
     * empty canvas with its New document button.
     */
    private void showProjectStart(String project) {
        if (act.canvas == null || act.workspace == null) return;
        final String dir = FavoritesStore.normalizePath(project);
        if (isInside(act.canvas.getDocumentPath(), dir)) return;
        java.util.ArrayDeque<String[]> todo = new java.util.ArrayDeque<>();
        todo.add(new String[]{project, "0"});
        findPdf(todo, pdf -> {
            if (act.isDead() || act.canvas == null || !project.equals(act.activeProjectPath)) return;
            // Something of this project opened meanwhile (a tap in the explorer): leave it.
            if (isInside(act.canvas.getDocumentPath(), dir)) return;
            if (pdf != null) {
                act.documents.openPdfDocument(pdf);
            } else if (act.canvas.hasDocument()) {
                act.documents.stashCurrentDocumentState();
                act.canvas.closeDocument();
                act.persistence.scheduleSave();
            }
        });
    }

    /** First PDF in the folders of {@code todo} ({path, depth}), breadth first, three levels deep. */
    private void findPdf(java.util.ArrayDeque<String[]> todo, java.util.function.Consumer<String> done) {
        String[] next = todo.poll();
        if (next == null) {
            done.accept(null);
            return;
        }
        final int depth = Integer.parseInt(next[1]);
        act.workspace.listFiles(next[0], new BridgeClient.Callback<BridgeClient.DirListing>() {
            @Override
            public void onSuccess(BridgeClient.DirListing value) {
                if (act.isDead()) return;
                if (value != null) {
                    for (BridgeClient.FileEntry e : value.items) {
                        if (e.name == null || e.name.startsWith(".")) continue;
                        if ("file".equals(e.type) && e.name.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) {
                            done.accept(e.path);
                            return;
                        }
                    }
                    for (BridgeClient.FileEntry e : value.items) {
                        if ("dir".equals(e.type) && e.name != null && !e.name.startsWith(".") && depth < 2) {
                            todo.add(new String[]{e.path, String.valueOf(depth + 1)});
                        }
                    }
                }
                findPdf(todo, done);
            }

            @Override
            public void onError(String message) {
                if (!act.isDead()) findPdf(todo, done);
            }
        });
    }

    /**
     * Opening a document (from recents, favourites, search, …) also opens the project
     * it lives in, so the explorer and the chats match what is on the canvas. Documents
     * outside any project leave the current project as it is.
     */
    void ensureProjectForDocument(String docPath) {
        if (act.bridge == null || docPath == null || docPath.isEmpty()) return;
        act.workspace.projectOf(docPath, new BridgeClient.Callback<String[]>() {
            @Override
            public void onSuccess(String[] value) {
                if (act.isDead() || value == null || value[0] == null || value[0].isEmpty()) return;
                String project = value[0];
                if (act.canvas == null || !docPath.equals(act.canvas.getDocumentPath())) return;
                if (project.equals(act.activeProjectPath)) return;
                enterProject(project, value[1] != null ? value[1] : projectDisplayName(project), null);
            }

            @Override
            public void onError(String message) {
                // Offline: stay where we are.
            }
        });
    }

    /** A project, folder or PDF went to the trash from the library. */
    private void forgetDeleted(String path) {
        String gone = FavoritesStore.normalizePath(path);
        String open = act.canvas != null ? act.canvas.getDocumentPath() : null;
        boolean openInside = isInside(open, gone);
        // The document on the canvas is going away: drop it first, so leaving the library
        // later does not stash its ink back under a path that no longer exists.
        if (openInside) act.canvas.closeDocument();
        act.canvasAgent.onWorkspacePathChanged(path, null);
        if (isInside(act.lastProjectPath, gone)) act.lastProjectPath = null;
        if (isInside(act.activeProjectPath, gone)) act.activeProjectPath = null;
        act.lastDocByProject.keySet().removeIf(p -> isInside(p, gone));
        act.persistence.scheduleSave();
    }

    /**
     * A project or folder was renamed or moved in the library: handwriting, recent documents,
     * the open document, its chats and the project the app is in move with it.
     */
    private void followMoved(String from, String to) {
        String f = FavoritesStore.normalizePath(from);
        String t = FavoritesStore.normalizePath(to);
        act.canvasAgent.onWorkspacePathChanged(from, to);
        if (isInside(act.lastProjectPath, f)) act.lastProjectPath = moved(act.lastProjectPath, f, t);
        boolean activeMoved = isInside(act.activeProjectPath, f);
        if (activeMoved) act.activeProjectPath = moved(act.activeProjectPath, f, t);
        java.util.Map<String, String> lastDocs = new java.util.HashMap<>();
        for (java.util.Map.Entry<String, String> e : act.lastDocByProject.entrySet()) {
            String k = isInside(e.getKey(), f) ? moved(e.getKey(), f, t) : e.getKey();
            String v = isInside(e.getValue(), f) ? moved(e.getValue(), f, t) : e.getValue();
            lastDocs.put(k, v);
        }
        act.lastDocByProject.clear();
        act.lastDocByProject.putAll(lastDocs);
        long now = System.currentTimeMillis();
        for (ChatSession c : act.chats) {
            if (!isInside(c.projectPath, f)) continue;
            c.projectPath = moved(c.projectPath, f, t);
            // Newer than the copy on other devices, so sync keeps this one.
            c.updatedAt = Math.max(now, c.updatedAt + 1);
        }
        if (activeMoved) applyProjectToExplorer();
        act.persistence.scheduleSave();
    }

    /** {@code p}, which lies inside {@code from}, as it is after {@code from} became {@code to}. */
    private static String moved(String p, String from, String to) {
        return to + FavoritesStore.normalizePath(p).substring(from.length());
    }

    private static boolean isInside(String p, String dir) {
        if (p == null || p.isEmpty()) return false;
        String n = FavoritesStore.normalizePath(p);
        return n.equals(dir) || n.startsWith(dir + "/");
    }

    private void openSharedPdfFromLibrary(String pdfPath) {
        String project = act.lastProjectPath;
        if (project == null || project.isEmpty()) {
            // Fall back: any known project chat's path, or require creating one.
            for (ChatSession c : act.chats) {
                if (c.projectPath != null && !c.projectPath.isEmpty() && !Conversations.isGlobal(c)) {
                    project = c.projectPath;
                    break;
                }
            }
        }
        if (project == null || project.isEmpty()) {
            // No project to open it beside yet: the Shared one is always there to be made.
            new Thread(() -> {
                try {
                    ensureSharedProjectSync();
                    act.runOnUiThread(() -> {
                        if (!act.isDead()) enterProject(SHARED, SHARED, pdfPath);
                    });
                } catch (Exception e) {
                    act.runOnUiThread(() -> {
                        if (!act.isDead()) act.snackbar("Could not open it: " + e.getMessage(), true);
                    });
                }
            }).start();
            return;
        }
        enterProject(project, projectDisplayName(project), pdfPath);
    }

    private void applyProjectToExplorer() {
        act.explorer.ensureExplorerPanel();
        if (act.folderExplorer == null || act.activeProjectPath == null) return;
        act.folderExplorer.setProjectContext(act.activeProjectPath, projectDisplayName(act.activeProjectPath));
        act.folderExplorer.applyTheme(
                act.M3_SURFACE, act.M3_ON_SURFACE, act.M3_ON_SURFACE_VARIANT, act.M3_PRIMARY,
                act.M3_PRIMARY_CONTAINER, act.M3_ON_PRIMARY_CONTAINER, act.M3_OUTLINE_VARIANT);
    }
}
