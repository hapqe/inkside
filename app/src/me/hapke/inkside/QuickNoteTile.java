package me.hapke.inkside;

import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * The "Quick note" tile in Quick Settings: opens {@link QuickNoteActivity} and closes the
 * shade. On a locked phone it asks to unlock first (the note goes into the workspace). Tiles
 * are added by the user from the shade's edit screen; nothing here runs until then.
 */
public final class QuickNoteTile extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile tile = getQsTile();
        if (tile == null) return;
        // An action, not an on/off switch: always shown as ready to tap.
        tile.setState(Tile.STATE_INACTIVE);
        tile.setLabel("Quick note");
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_quick_note));
        tile.updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (isLocked()) {
            unlockAndRun(this::open);
        } else {
            open();
        }
    }

    private void open() {
        Intent note = new Intent(this, QuickNoteActivity.class)
                .setAction(QuickNoteActivity.ACTION_QUICK_NOTE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            // Android 14+ only takes a PendingIntent here (the Intent form throws for apps
            // targeting 34 and later).
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, note,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        } else {
            startActivityAndCollapse(note);
        }
    }
}
