package com.selfpatch.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.io.File;

/** Fallback relaunch after a PackageInstaller self-update (only when the hot layer left the sp-relaunch flag). */
public class RelaunchReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        File f = new File(c.getFilesDir(), "sp-relaunch");
        if (!f.exists()) return;
        f.delete();
        Intent l = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        if (l != null) {
            l.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(l);
        }
    }
}
