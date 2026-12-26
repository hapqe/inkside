package me.hapke.inkside;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Files of the workspace that are installed rather than opened, tapped in the explorer:
 * <ul>
 *   <li>{@code .apk}: handed to the system installer, which asks the user to confirm;</li>
 *   <li>{@code .inkext}: an extension package, as from Settings → Extensions;</li>
 *   <li>{@code .inkmod}: a root module signed on the computer. Inkside has no root: it only
 *       lays the file into its own folder, where the device's devlink module checks the
 *       signature, installs it and answers in {@code <name>.result}.</li>
 * </ul>
 */
final class PackageOpener {
    private static final String ACTION_STATUS = "me.hapke.inkside.SHARED_INSTALL_STATUS";
    /** devlink looks into the folder every 10 s; a module's own install script takes its time. */
    private static final long MODULE_WAIT_MS = 120_000;

    private final MainActivity act;
    private final Handler main = new Handler(Looper.getMainLooper());
    private BroadcastReceiver receiver;
    private boolean busy;

    PackageOpener(MainActivity act) {
        this.act = act;
    }

    static boolean handles(String path) {
        if (path == null) return false;
        String n = path.toLowerCase(Locale.ROOT);
        return n.endsWith(".apk") || n.endsWith(".inkext") || n.endsWith(".inkmod");
    }

    /** Asks, then installs the workspace file at {@code path}. */
    void open(String path) {
        final File f;
        try {
            f = act.localWorkspace.resolve(path);
        } catch (Exception e) {
            act.snackbar("Can't open " + path, true);
            return;
        }
        if (!f.isFile()) {
            act.snackbar(f.getName() + " is not on this device yet: sync first", true);
            return;
        }
        if (busy) {
            act.snackbar("Still installing", false);
            return;
        }
        String n = f.getName().toLowerCase(Locale.ROOT);
        if (n.endsWith(".apk")) askApk(f);
        else if (n.endsWith(".inkext")) {
            ask("Install extension?", f.getName(), () -> act.extensions.onPackagePicked(Uri.fromFile(f)));
        } else {
            ask("Install root module?", f.getName() + "\n\nIt takes effect after a restart.", () -> installModule(f));
        }
    }

    private void ask(String title, String message, Runnable yes) {
        new M3Dialog.Builder(act)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("Install", (d, w) -> yes.run())
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---- Apps ------------------------------------------------------------------------

    private void askApk(File apk) {
        PackageManager pm = act.getPackageManager();
        PackageInfo info = pm.getPackageArchiveInfo(apk.getPath(), 0);
        if (info == null || info.applicationInfo == null) {
            act.snackbar(apk.getName() + " is not a whole APK", true);
            return;
        }
        info.applicationInfo.sourceDir = apk.getPath();
        info.applicationInfo.publicSourceDir = apk.getPath();
        CharSequence label = pm.getApplicationLabel(info.applicationInfo);
        String text = info.packageName + "\nVersion " + info.versionName;
        if (info.packageName.equals(act.getPackageName())) text += "\n\nInkside closes while it is updated.";
        ask("Install " + label + "?", text, () -> installApk(apk));
    }

    private void installApk(File apk) {
        if (!act.getPackageManager().canRequestPackageInstalls()) {
            // Android asks once per app before it may install others.
            act.snackbar("Allow Inkside to install apps, then tap the file again", true);
            act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + act.getPackageName())));
            return;
        }
        busy = true;
        act.snackbar("Installing…", false);
        listenForStatus();
        new Thread(() -> {
            PackageInstaller pi = act.getPackageManager().getPackageInstaller();
            int id = -1;
            try {
                id = pi.createSession(new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL));
                try (PackageInstaller.Session s = pi.openSession(id)) {
                    try (InputStream in = new FileInputStream(apk);
                         OutputStream os = s.openWrite("app.apk", 0, apk.length())) {
                        copy(in, os);
                        s.fsync(os);
                    }
                    Intent i = new Intent(ACTION_STATUS).setPackage(act.getPackageName());
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT
                            | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    s.commit(PendingIntent.getBroadcast(act, id, i, flags).getIntentSender());
                }
            } catch (Exception e) {
                if (id != -1) {
                    try {
                        pi.abandonSession(id);
                    } catch (Exception ignored) {
                    }
                }
                done("Not installed: " + e.getMessage());
            }
        }, "shared-install").start();
    }

    private void listenForStatus() {
        if (receiver != null) return;
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    // Whatever becomes of the system's dialog, another file may be tapped now.
                    busy = false;
                    Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (confirm != null) act.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    return;
                }
                if (status == PackageInstaller.STATUS_SUCCESS) {
                    done("Installed");
                } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
                    done("Not installed");
                } else if (status == PackageInstaller.STATUS_FAILURE_CONFLICT) {
                    done("Not installed: the installed app is signed differently");
                } else {
                    String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    done("Not installed" + (msg != null ? ": " + msg : ""));
                }
            }
        };
        IntentFilter f = new IntentFilter(ACTION_STATUS);
        if (Build.VERSION.SDK_INT >= 33) act.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        else act.registerReceiver(receiver, f);
    }

    // ---- Root modules ------------------------------------------------------------------

    private void installModule(File module) {
        File dir = act.getExternalFilesDir("modules");
        if (dir == null) {
            act.snackbar("No storage for the module", true);
            return;
        }
        busy = true;
        act.snackbar("Checking the module…", true);
        final File drop = new File(dir, module.getName());
        final File result = new File(dir, module.getName() + ".result");
        new Thread(() -> {
            // Under another name until it is whole: devlink takes *.inkmod only.
            File part = new File(dir, module.getName() + ".part");
            try {
                result.delete();
                try (InputStream in = new FileInputStream(module); OutputStream os = new FileOutputStream(part)) {
                    copy(in, os);
                }
                if (!part.renameTo(drop)) throw new Exception("could not hand it over");
                long until = SystemClock.elapsedRealtime() + MODULE_WAIT_MS;
                while (SystemClock.elapsedRealtime() < until) {
                    if (result.isFile() && result.length() > 0) {
                        String said;
                        try (InputStream in = new FileInputStream(result)) {
                            byte[] buf = new byte[4096];
                            int n = in.read(buf);
                            said = new String(buf, 0, Math.max(0, n), StandardCharsets.UTF_8).trim();
                        }
                        result.delete();
                        done(said);
                        return;
                    }
                    Thread.sleep(500);
                }
                done(drop.exists()
                        ? "Nothing on this device took the module (devlink 1.3.0 or newer is needed)"
                        : "The module is still being installed");
                drop.delete();
            } catch (Exception e) {
                done("Not installed: " + e.getMessage());
            } finally {
                part.delete();
            }
        }, "shared-module").start();
    }

    // ---- Small helpers -----------------------------------------------------------------

    private void done(String message) {
        main.post(() -> {
            busy = false;
            act.snackbar(message, true);
        });
    }

    private static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[64 * 1024];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
    }

    void destroy() {
        if (receiver != null) act.unregisterReceiver(receiver);
        receiver = null;
    }
}
