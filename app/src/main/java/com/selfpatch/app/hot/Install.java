package com.selfpatch.app.hot;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** Silent self-install: Shizuku shell (pm install -r, detached script that also relaunches) or PackageInstaller fallback. */
final class Install {
    private static final String TAG = "SelfPatch";
    private static final String TMP = "/data/local/tmp/";

    private Install() { }

    static String run(Context ctx, File apk, File files) {
        Turbo.attach(ctx);
        String bad = verify(apk);
        if (bad != null) return "ERR\nAPK pre-flight failed: " + bad;
        Turbo.Scope boost = Turbo.begin("install");
        try {
            return install(ctx, apk, files);
        } finally {
            boost.close();
        }
    }

    private static String install(Context ctx, File apk, File files) {
        String pkg = ctx.getPackageName();
        String why;
        try {
            if (shizuku()) return viaShizuku(apk, pkg);
            why = "Shizuku not running or not authorized";
        } catch (Throwable t) {
            why = "Shizuku path failed: " + t;
            Log.w(TAG, why, t);
        }
        File flag = new File(files, "sp-relaunch");
        try {
            flag.createNewFile();
            return viaPi(ctx, apk, why);
        } catch (Throwable t) {
            flag.delete();
            return "ERR\nINSTALL FAILED (" + why + "; PackageInstaller: " + t + ")";
        }
    }

    static boolean shizuku() {
        try {
            Class<?> s = Class.forName("rikka.shizuku.Shizuku");
            if (!((Boolean) s.getMethod("pingBinder").invoke(null)).booleanValue()) return false;
            return ((Integer) s.getMethod("checkSelfPermission").invoke(null)).intValue() == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String sh(String script, File inFile, byte[] inBytes) throws Exception {
        Class<?> s = Class.forName("rikka.shizuku.Shizuku");
        Method m = s.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
        m.setAccessible(true);
        Process p = (Process) m.invoke(null, new String[] {"sh", "-c", "(" + script + ") 2>&1"}, null, null);
        OutputStream o = p.getOutputStream();
        if (inFile != null) {
            InputStream in = new FileInputStream(inFile);
            try {
                byte[] b = new byte[1 << 16];
                int n;
                while ((n = in.read(b)) > 0) o.write(b, 0, n);
            } finally {
                in.close();
            }
        } else if (inBytes != null) {
            o.write(inBytes);
        }
        o.close();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        InputStream is = p.getInputStream();
        byte[] b = new byte[4096];
        int n;
        while ((n = is.read(b)) > 0) bo.write(b, 0, n);
        p.waitFor();
        return bo.toString("UTF-8") + "\n#exit=" + p.exitValue();
    }

    private static String viaShizuku(File apk, String pkg) throws Exception {
        sh("rm -f " + TMP + "sp-install.out " + TMP + "sp-new.apk", null, null);
        String r = sh("cat > " + TMP + "sp-new.apk && chmod 644 " + TMP + "sp-new.apk", apk, null);
        if (!r.contains("#exit=0")) return "ERR\nStaging the APK through Shizuku failed:\n" + r;
        String script = script(pkg);
        r = sh("cat > " + TMP + "sp-install.sh", null, script.getBytes("UTF-8"));
        if (!r.contains("#exit=0")) return "ERR\nWriting the install script failed:\n" + r;
        sh("nohup sh " + TMP + "sp-install.sh > /dev/null 2>&1 &", null, null);
        Pattern rc = Pattern.compile("(?m)^rc=(\\d+)");
        long end = System.currentTimeMillis() + 240000L;
        while (System.currentTimeMillis() < end) {
            Thread.sleep(800);
            String o = sh("cat " + TMP + "sp-install.out 2>/dev/null", null, null);
            Matcher m = rc.matcher(o);
            if (m.find()) {
                if (m.group(1).equals("0")) return "OK\nInstalled through Shizuku; the app is being replaced, reopens at once and is watched for crashes (rolls back on failure).";
                return "ERR\npm install failed:\n" + o + hint(o);
            }
        }
        return "ERR\nTimed out waiting for the Shizuku install script (" + TMP + "sp-install.out).";
    }

    /** Detached install script: keeps the old build for rollback, installs, relaunches at once, then watches the new build and rolls back if it crashes. */
    private static String script(String pkg) {
        String[] s = {
            "P=" + pkg,
            "O=" + TMP + "sp-install.out",
            "N=" + TMP + "sp-new.apk",
            "V=" + TMP + "sp-prev.apk",
            "say() { log -t SelfPatch \"$1\"; }",
            "perf() { cmd power set-fixed-performance-mode-enabled $1 >/dev/null 2>&1; }",
            "perf true",
            "OLD=$(pm path $P 2>/dev/null | head -n 1 | sed 's/^package://')",
            "rm -f $V",
            "if [ -n \"$OLD\" ]; then cp \"$OLD\" $V 2>/dev/null; fi",
            "pm install -r -t -d -i $P $N > $O 2>&1",
            "RC=$?",
            "echo rc=$RC >> $O",
            "if [ $RC -ne 0 ]; then",
            "  say \"install failed rc=$RC: $(tail -n 2 $O | tr '\\n' ' ')\"",
            "  perf false; rm -f $N $V; exit 0",
            "fi",
            "go() {",
            "  n=0",
            "  while [ $n -lt 30 ]; do",
            "    r=$(am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $P/.MainActivity 2>&1)",
            "    case \"$r\" in *Error*|*Exception*) n=$((n+1)); sleep 0.25;; *) return 0;; esac",
            "  done",
            "  return 1",
            "}",
            "PIDOK=0; [ -n \"$(pidof system_server)\" ] && PIDOK=1",
            "C0=$(logcat -b crash -d 2>/dev/null | grep -c \"$P\")",
            "sleep 0.3",
            "BAD=",
            "go || BAD=\"launch failed\"",
            "W=0",
            "while [ -z \"$BAD\" ] && [ $W -lt 24 ]; do",
            "  sleep 0.5; W=$((W+1))",
            "  C1=$(logcat -b crash -d 2>/dev/null | grep -c \"$P\")",
            "  if [ \"${C1:-0}\" -gt \"${C0:-0}\" ]; then BAD=\"fatal exception\"; fi",
            "  if [ -z \"$BAD\" ] && [ $PIDOK -eq 1 ] && [ $W -ge 8 ] && [ -z \"$(pidof $P)\" ]; then BAD=\"process died\"; fi",
            "done",
            "if [ -n \"$BAD\" ]; then",
            "  say \"WATCHDOG new build failed: $BAD\"",
            "  logcat -b crash -d 2>/dev/null | grep -A 14 \"FATAL EXCEPTION\" | tail -n 30 | while IFS= read -r l; do log -p e -t SelfPatch \"crash> $l\"; done",
            "  if [ -s $V ]; then",
            "    pm install -r -t -d -i $P $V >> $O 2>&1; echo rollback_rc=$? >> $O",
            "    sleep 0.3; go; say \"WATCHDOG rolled back to the previous build\"",
            "  else say \"WATCHDOG no previous build copy, rollback skipped\"; fi",
            "  echo \"watchdog=$BAD\" >> $O",
            "else echo watchdog=ok >> $O; fi",
            "perf false; rm -f $N $V"
        };
        StringBuilder b = new StringBuilder("#!/system/bin/sh\n");
        for (String l : s) b.append(l).append('\n');
        return b.toString();
    }

    /** Pre-flight (apksigner-verify lite): null when the APK looks installable, else the reason. Logs size, sha-256 and signature scheme. */
    static String verify(File apk) {
        if (apk == null || !apk.isFile() || apk.length() < 4096L) return "APK missing or too small";
        ZipFile z = null;
        try {
            z = new ZipFile(apk);
            if (z.getEntry("AndroidManifest.xml") == null) return "no AndroidManifest.xml inside";
            if (z.getEntry("classes.dex") == null) return "no classes.dex inside";
        } catch (Throwable t) {
            return "not a readable zip: " + t;
        } finally {
            if (z != null) {
                try {
                    z.close();
                } catch (Throwable ignored) {
                }
            }
        }
        String sig = scheme(apk);
        Log.i(TAG, "INSTALL pre-flight ok " + apk.length() + " bytes, sha256 " + sha256(apk) + ", signing " + sig);
        if (sig.equals("v1-only")) Log.w(TAG, "INSTALL warning: no APK Signature Scheme v2+ block; Android 11+ rejects this for targetSdk 30+");
        return null;
    }

    /** "v2+" when an APK Signing Block sits in front of the central directory, "v1-only" otherwise, "?" when unreadable. */
    private static String scheme(File apk) {
        RandomAccessFile r = null;
        try {
            r = new RandomAccessFile(apk, "r");
            long len = r.length();
            int max = (int) Math.min(len, 65557L);
            byte[] tail = new byte[max];
            r.seek(len - max);
            r.readFully(tail);
            for (int i = max - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4b && tail[i + 2] == 5 && tail[i + 3] == 6) {
                    long cd = (tail[i + 16] & 0xffL) | ((tail[i + 17] & 0xffL) << 8) | ((tail[i + 18] & 0xffL) << 16) | ((tail[i + 19] & 0xffL) << 24);
                    if (cd < 32L) return "v1-only";
                    byte[] magic = new byte[16];
                    r.seek(cd - 16L);
                    r.readFully(magic);
                    return "APK Sig Block 42".equals(new String(magic, "ISO-8859-1")) ? "v2+" : "v1-only";
                }
            }
            return "?";
        } catch (Throwable t) {
            return "?";
        } finally {
            if (r != null) {
                try {
                    r.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String sha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            InputStream in = new FileInputStream(f);
            try {
                byte[] b = new byte[1 << 16];
                int n;
                while ((n = in.read(b)) > 0) md.update(b, 0, n);
            } finally {
                in.close();
            }
            StringBuilder s = new StringBuilder();
            for (byte x : md.digest()) s.append(String.format("%02x", x));
            return s.substring(0, 16);
        } catch (Throwable t) {
            return "?";
        }
    }

    /** One-line fix hint for the usual pm install failures, so the next AI pass sees the cause immediately. */
    private static String hint(String o) {
        if (o.contains("UPDATE_INCOMPATIBLE") || o.contains("signatures do not match"))
            return "\nHINT: signature differs from the installed build; sign with the same keystore as the Gradle/CI build.";
        if (o.contains("NO_CERTIFICATES"))
            return "\nHINT: no valid signature; Android 11+ needs APK Signature Scheme v2 or newer for targetSdk 30+.";
        if (o.contains("VERSION_DOWNGRADE"))
            return "\nHINT: versionCode is lower than the installed build; raise it (only debuggable builds may downgrade).";
        if (o.contains("INSUFFICIENT_STORAGE"))
            return "\nHINT: not enough free storage on the phone.";
        if (o.contains("OLDER_SDK") || o.contains("NEWER_SDK"))
            return "\nHINT: minSdk/targetSdk in the manifest does not fit this device.";
        if (o.contains("VERIFICATION_FAILURE"))
            return "\nHINT: the package verifier (Play Protect) rejected the APK.";
        if (o.contains("DEXOPT") || o.contains("INVALID_APK") || o.contains("PARSE_FAILED"))
            return "\nHINT: the APK is malformed (dex, manifest or zip layout); rebuild it.";
        return "";
    }

    private static String viaPi(final Context ctx, File apk, String why) throws Exception {
        final String act = ctx.getPackageName() + ".INSTALL_STATUS";
        final CountDownLatch done = new CountDownLatch(1);
        final String[] res = new String[1];
        BroadcastReceiver rcv = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
                if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent a = (Intent) i.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (a != null) {
                        a.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        c.startActivity(a);
                    }
                    return;
                }
                res[0] = st == PackageInstaller.STATUS_SUCCESS ? "OK\nInstalled through PackageInstaller."
                    : "ERR\nPackageInstaller status " + st + ": " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                done.countDown();
            }
        };
        ctx.registerReceiver(rcv, new IntentFilter(act), Context.RECEIVER_NOT_EXPORTED);
        try {
            PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            sp.setAppPackageName(ctx.getPackageName());
            if (Build.VERSION.SDK_INT >= 31) sp.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
            int id = pi.createSession(sp);
            PackageInstaller.Session s = pi.openSession(id);
            OutputStream o = s.openWrite("base.apk", 0, apk.length());
            InputStream in = new FileInputStream(apk);
            try {
                byte[] b = new byte[1 << 16];
                int n;
                while ((n = in.read(b)) > 0) o.write(b, 0, n);
                s.fsync(o);
            } finally {
                in.close();
                o.close();
            }
            Intent it = new Intent(act).setPackage(ctx.getPackageName());
            s.commit(PendingIntent.getBroadcast(ctx, id, it, PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT).getIntentSender());
            if (!done.await(180, TimeUnit.SECONDS)) return "ERR\nPackageInstaller timed out (" + why + "). Confirm the update dialog if it is showing.";
            return res[0];
        } finally {
            try {
                ctx.unregisterReceiver(rcv);
            } catch (Throwable ignored) {
            }
        }
    }
}
