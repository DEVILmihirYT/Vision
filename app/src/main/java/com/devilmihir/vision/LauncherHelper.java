package com.devilmihir.vision;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

/**
 * Controls visibility of the launcher icon alias (.LauncherAlias).
 * When hidden, Vision disappears from the home screen / app drawer while
 * staying installed in Settings -> Apps (for uninstall) and reachable from
 * the notification Settings button, Quick Settings tile, or voice command
 * "open vision settings".
 */
public final class LauncherHelper {
    private static final String ALIAS_SUFFIX = ".LauncherAlias";

    private LauncherHelper() {}

    private static ComponentName aliasComponent(Context ctx) {
        return new ComponentName(ctx.getPackageName(), ctx.getPackageName() + ALIAS_SUFFIX);
    }

    public static boolean isIconHidden(Context ctx) {
        try {
            PackageManager pm = ctx.getPackageManager();
            int state = pm.getComponentEnabledSetting(aliasComponent(ctx));
            return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        } catch (Throwable t) {
            return new Prefs(ctx).isIconHidden();
        }
    }

    public static boolean setIconHidden(Context ctx, boolean hide) {
        try {
            PackageManager pm = ctx.getPackageManager();
            int want = hide
                    ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
            pm.setComponentEnabledSetting(
                    aliasComponent(ctx),
                    want,
                    PackageManager.DONT_KILL_APP);
            new Prefs(ctx).setIconHidden(hide);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
