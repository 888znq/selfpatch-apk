package com.selfpatch.app.hot;

import android.app.Activity;
import android.content.Context;
import android.util.Log;
import android.webkit.WebView;
import android.widget.Toast;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Level 2: full on-device APK rebuild (compile, dex overlay, manifest patch, v2 sign) + silent install + relaunch. */
public final class Level2 {
    public interface Progress {
        void step(String s);
    }

    private static final class Fail extends Exception {
        Fail(String m) {
            super(m);
        }
    }

    private static final String TAG = "SelfPatch";
    private static final String JAVA = "app/src/main/java/";
    private static final String MANI = "app/src/main/AndroidManifest.xml";
    private static final String ASSETS = "app/src/main/assets/";
    private static final Pattern DEP = Pattern.compile("(?:implementation|api|compileOnly)\\(\\s*\"([^\":]+):([^\":]+):([^\"]+)\"\\s*\\)");
    private static final Set<String> EXT = new HashSet<String>(Arrays.asList("java", "kt", "kts", "xml", "gradle", "properties", "json", "md"));
    private static final Set<String> SKIP = new HashSet<String>(Arrays.asList(".git", ".gradle", ".idea", "build", "scripts", ".github", "node_modules"));

    private Level2() { }

    /** Runs the whole pipeline on a big-stack thread. Returns "OK..." or "ERR\n...". */
    public static String run(final Activity act, final WebView web, final List<String> changed, final Progress p) {
        final String[] out = new String[1];
        Thread t = new Thread(null, new Runnable() {
            @Override
            public void run() {
                try {
                    out[0] = go(act, web, p);
                } catch (Fail f) {
                    out[0] = "ERR\nLEVEL 2 FAILED: " + f.getMessage();
                } catch (Throwable e) {
                    Log.e(TAG, "level2 failed", e);
                    out[0] = "ERR\nLEVEL 2 FAILED:\n" + Log.getStackTraceString(e);
                }
            }
        }, "sp-l2", 64L * 1024 * 1024);
        t.start();
        try {
            t.join();
        } catch (InterruptedException e) {
            return "ERR\nLevel 2 interrupted";
        }
        return out[0];
    }

    private static String go(Activity act, WebView web, Progress p) throws Exception {
        long t0 = System.currentTimeMillis();
        Context ctx = act.getApplicationContext();
        File files = ctx.getFilesDir();
        File proj = new File(files, "proj");
        File work = new File(files, "l2");
        work.mkdirs();
        p.step("L2: scanning");
        saveUrl(act, web, files);
        Zip old = Zip.open(new File(ctx.getApplicationInfo().sourceDir));
        byte[] sb = old.read("assets/src.txt");
        Map<String, String> snap = parse(sb == null ? "" : new String(sb, "UTF-8"));
        Map<String, String> cur = tree(proj);
        boolean java = false;
        boolean mani = false;
        boolean any = false;
        List<String> notes = new ArrayList<String>();
        Map<String, byte[]> repl = new HashMap<String, byte[]>();
        Set<String> drop = new HashSet<String>();
        Set<String> keys = new TreeSet<String>(snap.keySet());
        keys.addAll(cur.keySet());
        for (String k : keys) {
            String a = snap.get(k);
            String b = cur.get(k);
            if (a != null && a.equals(b)) continue;
            any = true;
            if (k.startsWith(JAVA)) {
                if (k.endsWith(".java") || k.endsWith(".kt")) java = true;
                else notes.add("non-Java/Kotlin source ignored: " + k);
            } else if (k.equals(MANI)) {
                mani = true;
            } else if (k.startsWith(ASSETS)) {
                String n = "assets/" + k.substring(ASSETS.length());
                if (b == null) drop.add(n);
                else repl.put(n, b.getBytes("UTF-8"));
            } else if (k.startsWith("app/src/main/res/")) {
                notes.add("res/ change NOT applied (needs aapt2): " + k);
            } else if (k.endsWith(".kts") || k.endsWith(".gradle") || k.endsWith("gradle.properties")) {
                notes.add("gradle change NOT applied on device (needs a PC build): " + k);
            }
        }
        if (!any) {
            old.close();
            return "OK\nNothing to rebuild: the installed APK already matches the source tree.";
        }
        Object[] id = key(ctx);

        byte[] dex = null;
        if (java) {
            p.step("L2: compiling");
            File tc = new File(files, "tc");
            tc.mkdirs();
            File aj = new File(tc, "android.jar");
            if (!aj.isFile() || aj.length() < 1000000L) copyAsset(ctx, "android.jar", aj);
            List<File> libs = new ArrayList<File>();
            String gr = cur.get("app/build.gradle.kts");
            Matcher m = DEP.matcher(gr == null ? "" : gr);
            while (m.find()) libs.add(Tools.lib(new File(tc, "libs"), m.group(1), m.group(2), m.group(3)));
            File cls = new File(work, "classes");
            Project0.delete(cls);
            cls.mkdirs();
            File kcls = new File(work, "kclasses");
            Project0.delete(kcls);
            kcls.mkdirs();
            boolean kt = false;
            for (String k : cur.keySet()) {
                if (k.startsWith(JAVA) && k.endsWith(".kt")) {
                    kt = true;
                    break;
                }
            }
            List<File> ecjLibs = libs;
            if (kt) {
                boolean std = false;
                for (File l : libs) {
                    if (l.getName().contains("kotlin-stdlib")) std = true;
                }
                if (!std) libs.add(Tools.lib(new File(tc, "libs"), "org.jetbrains.kotlin", "kotlin-stdlib", "1.9.24"));
                p.step("L2: kotlin");
                String kerr = KotlinRt.compile(ctx, aj, libs, new File(proj, JAVA), kcls, p);
                if (kerr != null) throw new Fail(kerr);
                ecjLibs = new ArrayList<File>(libs);
                ecjLibs.add(kcls);
            }
            String err = Tools.ecj(aj, ecjLibs, new File(proj, JAVA), cls, proj.getAbsolutePath() + "/");
            if (err != null) throw new Fail(err);
            List<File> cf = new ArrayList<File>();
            collect(cls, cf);
            collect(kcls, cf);
            if (cf.isEmpty()) throw new Fail("ECJ produced no .class files");
            p.step("L2: dexing");
            File dexOut = new File(work, "dex");
            Project0.delete(dexOut);
            dexOut.mkdirs();
            err = Tools.d8(aj, libs, cf, dexOut);
            if (err != null) throw new Fail(err);
            File d1 = new File(dexOut, "classes.dex");
            if (!d1.isFile() || new File(dexOut, "classes2.dex").exists()) throw new Fail("D8 output unexpected (host dex must be a single classes.dex)");
            dex = Tools.readAll(new java.io.FileInputStream(d1));
        }
        byte[] newMani = null;
        if (mani) {
            p.step("L2: manifest");
            newMani = ManifestEdit.apply(old.read("AndroidManifest.xml"), snap.get(MANI), cur.get(MANI), notes);
        }

        p.step("L2: packaging");
        File outApk = new File(work, "new.apk");
        OutputStream fo = new BufferedOutputStream(new FileOutputStream(outApk), 1 << 16);
        Zip.Writer w = new Zip.Writer(fo);
        boolean overlay = old.has("assets/sp-overlay");
        for (Zip.E e : old.list) {
            String n = e.name;
            if (n.startsWith("META-INF/") && (n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC") || n.equals("META-INF/MANIFEST.MF"))) continue;
            if (n.equals("assets/src.txt") || drop.contains(n) || repl.containsKey(n)) continue;
            if (n.equals("AndroidManifest.xml") && newMani != null) continue;
            if (dex != null && n.matches("classes\\d*\\.dex")) {
                if (overlay) {
                    if (!n.equals("classes.dex")) w.copy(old, e, n);
                } else {
                    w.copy(old, e, n.equals("classes.dex") ? "classes2.dex" : "classes" + (Integer.parseInt(n.substring(7, n.length() - 4)) + 1) + ".dex");
                }
                continue;
            }
            w.copy(old, e, n);
        }
        if (dex != null) {
            w.add("classes.dex", dex, false);
            if (!overlay) w.add("assets/sp-overlay", new byte[] {1}, false);
        }
        if (newMani != null) w.add("AndroidManifest.xml", newMani, false);
        for (Map.Entry<String, byte[]> e : repl.entrySet()) w.add(e.getKey(), e.getValue(), false);
        w.add("assets/src.txt", bundle(cur).getBytes("UTF-8"), false);
        w.finish((PrivateKey) id[0], (X509Certificate) id[1]);
        old.close();

        p.step("L2: installing");
        long upd = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime;
        File st = new File(files, "sp-status.txt");
        StringBuilder wn = new StringBuilder();
        for (String n : notes) wn.append(n.replace('\n', ' ')).append(" | ");
        Project0.write(st, "state=installing\nt0=" + t0 + "\nupd=" + upd + "\nwarn=" + wn + "\n");
        String r = Install.run(ctx, outApk, files);
        if (!r.startsWith("OK")) st.delete();
        return r;
    }

    /** Called from Boot.create in the NEW process after a reinstall: shows the persisted build status once. */
    public static void reportPending(Activity act) {
        try {
            File f = new File(act.getFilesDir(), "sp-status.txt");
            if (!f.isFile()) return;
            String s = Payload.read(f);
            f.delete();
            if (!s.contains("state=installing")) return;
            long t0 = num(s, "t0");
            long upd = num(s, "upd");
            long now = act.getPackageManager().getPackageInfo(act.getPackageName(), 0).lastUpdateTime;
            String warn = "";
            Matcher m = Pattern.compile("(?m)^warn=(.*)$").matcher(s);
            if (m.find() && m.group(1).trim().length() > 0) warn = "\nNot applied: " + m.group(1).trim();
            String msg = now > upd ? "Build OK in " + (System.currentTimeMillis() - t0) / 1000 + "s - reinstalled" + warn : "Previous install did not complete";
            Toast.makeText(act, msg, Toast.LENGTH_LONG).show();
        } catch (Throwable e) {
            Log.w(TAG, "status report failed", e);
        }
    }

    private static long num(String s, String k) {
        Matcher m = Pattern.compile("(?m)^" + k + "=(\\d+)").matcher(s);
        return m.find() ? Long.parseLong(m.group(1)) : 0L;
    }

    private static void saveUrl(final Activity act, final WebView web, File files) throws Exception {
        final String[] u = new String[1];
        final CountDownLatch l = new CountDownLatch(1);
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    u[0] = web.getUrl();
                } catch (Throwable ignored) {
                }
                l.countDown();
            }
        });
        l.await(2, TimeUnit.SECONDS);
        if (u[0] != null && u[0].startsWith("https://gemini.google.com/")) Project0.write(new File(files, "sp-url.txt"), u[0]);
    }

    private static Object[] key(Context ctx) throws Exception {
        InputStream in;
        try {
            in = ctx.getAssets().open("sp-sign.bin");
        } catch (IOException e) {
            throw new Fail("signing key is not bundled in this APK. Do the ONE last PC build (gradlew.bat assembleDebug) so assets/sp-sign.bin is packed.");
        }
        DataInputStream d = new DataInputStream(in);
        byte[] k = new byte[d.readInt()];
        d.readFully(k);
        int n = d.readInt();
        X509Certificate cert = null;
        for (int i = 0; i < n; i++) {
            byte[] c = new byte[d.readInt()];
            d.readFully(c);
            if (i == 0) cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(c));
        }
        d.close();
        PrivateKey pk = null;
        for (String a : new String[] {"RSA", "EC"}) {
            try {
                pk = KeyFactory.getInstance(a).generatePrivate(new PKCS8EncodedKeySpec(k));
                break;
            } catch (Exception ignored) {
            }
        }
        if (pk == null || cert == null) throw new Fail("cannot parse assets/sp-sign.bin");
        return new Object[] {pk, cert};
    }

    private static void copyAsset(Context ctx, String name, File dst) throws Exception {
        byte[] d = Tools.readAll(ctx.getAssets().open(name));
        FileOutputStream o = new FileOutputStream(dst);
        try {
            o.write(d);
        } finally {
            o.close();
        }
    }

    private static void collect(File dir, List<File> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) collect(f, out);
            else if (f.getName().endsWith(".class")) out.add(f);
        }
    }

    /** Same walk and filters as the gradle bundleHotAssets task, so tree and bundle compare 1:1. */
    private static Map<String, String> tree(File root) {
        Map<String, String> m = new TreeMap<String, String>();
        walk(root, "", m);
        return m;
    }

    private static void walk(File d, String pre, Map<String, String> m) {
        File[] fs = d.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String rel = pre.isEmpty() ? f.getName() : pre + "/" + f.getName();
            if (f.isDirectory()) {
                if (!SKIP.contains(f.getName())) walk(f, rel, m);
            } else {
                String n = f.getName();
                int i = n.lastIndexOf('.');
                String ext = i < 0 ? "" : n.substring(i + 1);
                if (EXT.contains(ext) && f.length() < 200000 && !n.equals("local.properties")) m.put(rel, Payload.read(f));
            }
        }
    }

    private static String bundle(Map<String, String> cur) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : cur.entrySet()) {
            sb.append("@@@SPFILE ").append(e.getKey()).append('\n').append(e.getValue());
            if (!e.getValue().endsWith("\n")) sb.append('\n');
        }
        return sb.toString();
    }

    /** Mirror of Project.ensure() parsing of assets/src.txt. */
    private static Map<String, String> parse(String bundle) {
        Map<String, String> m = new TreeMap<String, String>();
        String[] lines = bundle.split("\n", -1);
        int n = lines.length;
        if (n > 0 && lines[n - 1].isEmpty()) n--;
        String path = null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            String line = lines[i];
            if (line.startsWith("@@@SPFILE ")) {
                if (path != null && !path.isEmpty()) m.put(path, sb.toString());
                path = line.substring(10).trim();
                sb.setLength(0);
            } else if (path != null) {
                sb.append(line).append('\n');
            }
        }
        if (path != null && !path.isEmpty()) m.put(path, sb.toString());
        return m;
    }

    /** Tiny file helpers (host Project is not visible to hot code). */
    private static final class Project0 {
        static void delete(File f) {
            if (!f.exists()) return;
            File[] k = f.listFiles();
            if (k != null) for (File c : k) delete(c);
            f.delete();
        }

        static void write(File f, String s) throws IOException {
            FileOutputStream o = new FileOutputStream(f);
            try {
                o.write(s.getBytes("UTF-8"));
            } finally {
                o.close();
            }
        }
    }
}
