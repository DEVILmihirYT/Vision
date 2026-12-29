package com.devilmihir.vision;

import android.Manifest;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile so the user can toggle Vision ON/OFF (or jump into
 * Settings with long-press) even when the launcher icon is hidden.
 */
public class VisionTileService extends TileService {

    public static void requestRefresh(Context ctx) {
        try {
            requestListeningState(ctx.getApplicationContext(),
                    new ComponentName(ctx.getApplicationContext(), VisionTileService.class));
        } catch (Throwable ignored) {}
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        Prefs prefs = new Prefs(this);
        boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;

        if (!prefs.isEnrolled() || !mic) {
            openSettings();
            return;
        }

        if (prefs.isRunning()) {
            prefs.setUserStopped(true);
            try {
                Intent stop = new Intent(this, VisionService.class)
                        .setAction(VisionService.ACTION_STOP);
                startService(stop);
            } catch (Throwable ignored) {
                try { stopService(new Intent(this, VisionService.class)); } catch (Throwable ignored2) {}
            }
        } else {
            prefs.setUserStopped(false);
            try {
                Intent start = new Intent(this, VisionService.class)
                        .setAction(VisionService.ACTION_START);
                startForegroundService(start);
            } catch (Throwable t) {
                openSettings();
                return;
            }
        }
        updateTile();
    }

    private void openSettings() {
        try {
            Intent i = new Intent(this, MainActivity.class)
                    .putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (Build.VERSION.SDK_INT >= 34) {
                PendingIntent pi = PendingIntent.getActivity(this, 31, i,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                startActivityAndCollapse(pi);
            } else {
                startActivityAndCollapse(i);
            }
        } catch (Throwable ignored) {}
    }

    private void updateTile() {
        try {
            Tile tile = getQsTile();
            if (tile == null) return;
            Prefs prefs = new Prefs(this);
            boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
            if (!prefs.isEnrolled() || !mic) {
                tile.setState(Tile.STATE_INACTIVE);
                tile.setLabel("Vision");
                if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle("Setup");
            } else if (prefs.isRunning()) {
                tile.setState(Tile.STATE_ACTIVE);
                tile.setLabel("Vision");
                if (Build.VERSION.SDK_INT >= 29) {
                    tile.setSubtitle(prefs.isSleeping() ? "Sleeping" : "Listening");
                }
            } else {
                tile.setState(Tile.STATE_INACTIVE);
                tile.setLabel("Vision");
                if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle("Off");
            }
            tile.updateTile();
        } catch (Throwable ignored) {}
    }
}
