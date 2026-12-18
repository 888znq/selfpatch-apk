package com.selfpatch.app.hot;

import android.content.Context;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * On-device Kotlin: a real Android-built JDK 17 + kotlinc ("runtime pack", one download) is copied to /data/local/tmp/sp-krt
 * through Shizuku (the shell domain may execute there, the app domain may not) and kept warm as a localhost compile server.
 * Level2 sends the sources, the server returns .class files, ECJ and D8 continue as before.
 */
final class KotlinRt {
    private static final String TAG = "SelfPatch";
    private static final String BASE = "/data/local/tmp/sp-krt";
    private static final String JDK = BASE + "/usr/lib/jvm/java-17-openjdk";
    private static final String VER = "1";
    private static final int PORT = 18777;
    private static final String PACK_URL = "https://github.com/888znq/selfpatch-apk/releases/download/krt/sp-krt.zip";
    private static final String KILL = "P=$(cat " + BASE + "/pid 2>/dev/null); if [ -n \"$P\" ] && [ \"$P\" != \"$$\" ] && grep -q SpKServer /proc/$P/cmdline 2>/dev/null; then kill $P; sleep 0.5; fi";

    private KotlinRt() { }

    /** Returns null on success (Kotlin .class files are in out), else the error text. */
    static String compile(Context ctx, File aj, List<File> libs, File src, File out, Level2.Progress p) throws Exception {
        long t0 = System.currentTimeMillis();
        if (!Install.shizuku()) return "Kotlin build needs Shizuku running and authorized (it launches the bundled JVM from /data/local/tmp).";
        String token = token(ctx);
        if (!ping(token)) {
            String e = startServer(ctx, token, p);
            if (e != null) return e;
        }
        p.step("L2: kotlin compiling");
        String r = request(aj, libs, src, out, token);
        Log.i(TAG, "KOTLIN compile " + (System.currentTimeMillis() - t0) + "ms -> " + (r == null ? "OK" : "errors"));
        return r;
    }

    // ------------------------------------------------------------------ server lifecycle

    private static String startServer(Context ctx, String token, Level2.Progress p) throws Exception {
        String ver = first(sh("cat " + BASE + "/ver 2>/dev/null"));
        String has = first(sh("[ -x " + JDK + "/bin/java ] && echo yes"));
        if (!VER.equals(ver) || !"yes".equals(has)) {
            String e = installPack(ctx, p);
            if (e != null) return e;
        }
        p.step("L2: starting kotlin jvm");
        String script = "mkdir -p " + BASE + "/w " + BASE + "/libs " + BASE + "/tmp; "
            + KILL + "; rm -f " + BASE + "/pid; cd " + BASE + "/w; "
            + "export LD_LIBRARY_PATH=" + BASE + "/usr/lib:" + JDK + "/lib:" + JDK + "/lib/server JAVA_HOME=" + JDK
            + " HOME=" + BASE + "/w TMPDIR=" + BASE + "/tmp; "
            + "nohup " + JDK + "/bin/java -Xmx1280m -XX:+UseSerialGC -XX:-UsePerfData"
            + " -Djava.io.tmpdir=" + BASE + "/tmp -Djava.awt.headless=true -Djava.net.preferIPv4Stack=true"
            + " -Dfile.encoding=UTF-8 -Dkotlin.environment.keepalive=true"
            + " -cp '" + BASE + "/kotlinc/lib/*:" + BASE + "/server/sp-kserver.jar' SpKServer " + PORT + " " + token + " " + BASE
            + " > " + BASE + "/log 2>&1 < /dev/null &";
        sh(script);
        long end = System.currentTimeMillis() + 45000L;
        while (System.currentTimeMillis() < end) {
            if (ping(token)) {
                Log.i(TAG, "KOTLIN jvm started");
                return null;
            }
            Thread.sleep(400);
        }
        return "Kotlin JVM did not answer within 45 s. Log (" + BASE + "/log):\n" + clip(sh("tail -n 40 " + BASE + "/log 2>&1"), 4000);
    }

    private static String installPack(Context ctx, Level2.Progress p) throws Exception {
        File ext = ctx.getExternalFilesDir(null);
        if (ext == null) return "App external storage is not available, cannot stage the Kotlin runtime pack.";
        File zip = new File(ext, "sp-krt.zip");
        File dir = new File(ext, "krt-x");
        del(dir);
        String e = null;
        String zp = zip.getAbsolutePath();
        String local = sh("rm -f '" + zp + "'; for f in /sdcard/Download/sp-krt.zip /data/local/tmp/sp-krt.zip; do if [ -s $f ]; then cp $f '" + zp + "' && chmod 666 '" + zp + "' && echo SP_LOCAL; break; fi; done");
        if (local.contains("SP_LOCAL") && zip.isFile() && zip.length() > 1000000L) {
            Log.i(TAG, "KOTLIN runtime pack taken from local file");
        } else {
            e = download(zip, p);
        }
        if (e != null) return e;
        p.step("L2: unpacking kotlin runtime");
        unzip(zip, dir);
        zip.delete();
        p.step("L2: installing kotlin runtime");
        long t0 = System.currentTimeMillis();
        String r = sh(KILL + "; rm -rf " + BASE + " && cp -r " + dir.getAbsolutePath() + " " + BASE + " && chmod -R 755 " + BASE
            + " && mkdir -p " + BASE + "/w " + BASE + "/libs " + BASE + "/tmp && [ -x " + JDK + "/bin/java ] && echo SP_OK");
        del(dir);
        if (!r.contains("SP_OK")) return "Installing the Kotlin runtime into " + BASE + " failed:\n" + clip(r, 3000);
        Log.i(TAG, "KOTLIN runtime installed in " + (System.currentTimeMillis() - t0) + "ms");
        return null;
    }

    private static String download(File dst, Level2.Progress p) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(PACK_URL).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(60000);
            c.setInstanceFollowRedirects(true);
            int rc = c.getResponseCode();
            if (rc != 200) return "Kotlin runtime download failed: HTTP " + rc + " from " + PACK_URL + " (run the 'Build Kotlin runtime pack' GitHub workflow once).";
            long len = c.getContentLengthLong();
            File tmp = new File(dst.getPath() + ".part");
            InputStream in = c.getInputStream();
            FileOutputStream o = new FileOutputStream(tmp);
            try {
                byte[] b = new byte[1 << 16];
                long done = 0;
                int lastPct = -1;
                int n;
                while ((n = in.read(b)) > 0) {
                    o.write(b, 0, n);
                    done += n;
                    if (len > 0) {
                        int pct = (int) (done * 100L / len);
                        if (pct != lastPct && pct % 5 == 0) {
                            lastPct = pct;
                            p.step("L2: kotlin runtime " + pct + "%");
                        }
                    }
                }
            } finally {
                in.close();
                o.close();
            }
            dst.delete();
            if (!tmp.renameTo(dst)) return "Cannot store the downloaded Kotlin runtime pack.";
            return null;
        } catch (Throwable t) {
            return "Kotlin runtime download failed: " + t;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void unzip(File zip, File dir) throws IOException {
        dir.mkdirs();
        String root = dir.getCanonicalPath() + File.separator;
        ZipInputStream z = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip), 1 << 16));
        try {
            byte[] b = new byte[1 << 16];
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                File f = new File(dir, e.getName());
                if (!f.getCanonicalPath().startsWith(root)) continue;
                if (e.isDirectory()) {
                    f.mkdirs();
                    continue;
                }
                f.getParentFile().mkdirs();
                FileOutputStream o = new FileOutputStream(f);
                try {
                    int n;
                    while ((n = z.read(b)) > 0) o.write(b, 0, n);
                } finally {
                    o.close();
                }
            }
        } finally {
            z.close();
        }
    }

    // ------------------------------------------------------------------ compile request

    private static String request(File aj, List<File> libs, File src, File out, String token) throws Exception {
        List<File> all = new ArrayList<File>();
        all.add(aj);
        all.addAll(libs);
        List<File> srcs = new ArrayList<File>();
        sources(src, srcs);
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", PORT), 3000);
        s.setSoTimeout(600000);
        try {
            DataOutputStream o = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 1 << 16));
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 16));
            o.writeUTF("SPK1");
            o.writeUTF(token);
            o.writeUTF("compile");
            o.writeInt(all.size());
            for (File f : all) {
                o.writeUTF(f.getName());
                o.writeLong(f.length());
            }
            o.flush();
            int need = in.readInt();
            for (int i = 0; i < need; i++) {
                String n = in.readUTF();
                File f = null;
                for (File c : all) {
                    if (c.getName().equals(n)) {
                        f = c;
                        break;
                    }
                }
                if (f == null) throw new IOException("Kotlin runtime asked for unknown lib " + n);
                o.writeLong(f.length());
                InputStream fi = new FileInputStream(f);
                try {
                    byte[] b = new byte[1 << 16];
                    int k;
                    while ((k = fi.read(b)) > 0) o.write(b, 0, k);
                } finally {
                    fi.close();
                }
            }
            o.writeInt(srcs.size());
            String pre = src.getPath();
            for (File f : srcs) {
                byte[] d = Tools.readAll(new FileInputStream(f));
                o.writeUTF(f.getPath().substring(pre.length() + 1).replace(File.separatorChar, '/'));
                o.writeInt(d.length);
                o.write(d);
            }
            o.flush();
            String status = in.readUTF();
            String log = in.readUTF();
            if (!"OK".equals(status)) return "Kotlin compile errors (" + status + "):\n" + clip(log, 12000);
            int n = in.readInt();
            String root = out.getCanonicalPath() + File.separator;
            for (int i = 0; i < n; i++) {
                String rel = in.readUTF();
                int len = in.readInt();
                byte[] d = new byte[len];
                in.readFully(d);
                File f = new File(out, rel);
                if (!f.getCanonicalPath().startsWith(root)) continue;
                f.getParentFile().mkdirs();
                FileOutputStream fo = new FileOutputStream(f);
                try {
                    fo.write(d);
                } finally {
                    fo.close();
                }
            }
            if (n == 0) return "Kotlin compiler produced no .class files";
            return null;
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean ping(String token) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), 500);
            s.setSoTimeout(4000);
            DataOutputStream o = new DataOutputStream(s.getOutputStream());
            o.writeUTF("SPK1");
            o.writeUTF(token);
            o.writeUTF("ping");
            o.flush();
            return "PONG".equals(new DataInputStream(s.getInputStream()).readUTF());
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private static String token(Context ctx) throws IOException {
        File f = new File(ctx.getFilesDir(), "krt-token.txt");
        if (f.isFile()) {
            String t = new String(Tools.readAll(new FileInputStream(f)), "UTF-8").trim();
            if (t.length() >= 16) return t;
        }
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        FileOutputStream o = new FileOutputStream(f);
        try {
            o.write(sb.toString().getBytes("UTF-8"));
        } finally {
            o.close();
        }
        return sb.toString();
    }

    /** Shizuku shell (uid 2000): output of the script plus a trailing #exit line. */
    private static String sh(String script) throws Exception {
        Class<?> s = Class.forName("rikka.shizuku.Shizuku");
        Method m = s.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
        m.setAccessible(true);
        Process pr = (Process) m.invoke(null, new String[] {"sh", "-c", "(" + script + ") 2>&1"}, null, null);
        pr.getOutputStream().close();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        InputStream is = pr.getInputStream();
        byte[] b = new byte[4096];
        int n;
        while ((n = is.read(b)) > 0) bo.write(b, 0, n);
        pr.waitFor();
        return bo.toString("UTF-8") + "\n#exit=" + pr.exitValue();
    }

    private static String first(String s) {
        int i = s.indexOf('\n');
        return (i < 0 ? s : s.substring(0, i)).trim();
    }

    private static void sources(File d, List<File> out) {
        File[] fs = d.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) sources(f, out);
            else if (f.getName().endsWith(".kt") || f.getName().endsWith(".java")) out.add(f);
        }
    }

    private static void del(File f) {
        if (f == null || !f.exists()) return;
        File[] k = f.listFiles();
        if (k != null) for (File c : k) del(c);
        f.delete();
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "\n...";
    }
}
