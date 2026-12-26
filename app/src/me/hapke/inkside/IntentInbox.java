package me.hapke.inkside;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/**
 * Where shares (Android's share menu) and the launcher's document shortcuts arrive. It holds
 * the right to read what was shared only while it runs, so it copies that into the app's
 * inbox first ({@link ShareImport#stash}), then brings up {@link MainActivity}, which takes
 * the inbox in on resume. A document shortcut leaves its path for MainActivity the same way
 * ({@link AppShortcuts#PREF_PENDING_OPEN}). No window of its own.
 */
public final class IntentInbox extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final Intent in = getIntent();
        if (in != null && AppShortcuts.ACTION_OPEN_DOCUMENT.equals(in.getAction())) {
            String path = in.getStringExtra(AppShortcuts.EXTRA_PATH);
            if (path != null && !path.isEmpty()) {
                getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE).edit()
                        .putString(AppShortcuts.PREF_PENDING_OPEN, path).commit();
            }
            openApp();
            return;
        }
        if (!ShareImport.isShare(in)) {
            finish();
            return;
        }
        new Thread(() -> {
            int n = ShareImport.stash(this, in);
            runOnUiThread(() -> {
                if (n == 0) {
                    String why = ShareImport.lastStashError;
                    Toast.makeText(this, why != null ? "Inkside could not read it: " + why
                            : "Nothing Inkside could import in what was shared", Toast.LENGTH_LONG).show();
                    finish();
                    return;
                }
                openApp();
            });
        }, "cc-share-stash").start();
    }

    private void openApp() {
        Intent main = new Intent(this, MainActivity.class);
        main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(main);
        finish();
        overridePendingTransition(0, 0);
    }
}
