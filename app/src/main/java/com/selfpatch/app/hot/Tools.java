package com.selfpatch.app.hot;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/** ECJ + D8 through reflection (they live in the APK class loader) and the Maven jar downloader for the compile classpath. */
final class Tools {
    private Tools() { }

    /** Returns null on success, else the compiler error text. */
    static String ecj(File aj, List<File> libs, File src, File out, String strip) throws Exception {
        Turbo.Scope boost = Turbo.begin("ecj");
        try {
            return ecjRun(aj, libs, src, out, strip);
        } finally {
            boost.close();
        }
    }

    private static String ecjRun(File aj, List<File> libs, File src, File out, String strip) throws Exception {
        StringBuilder cp = new StringBuilder(aj.getPath());
        for (File l : libs) cp.append(File.pathSeparator).append(l.getPath());
        String[] args = {"-source", "1.8", "-target", "1.8", "-encoding", "UTF-8", "-nowarn", "-proc:none", "-g:lines",
            "-bootclasspath", aj.getPath(), "-classpath", cp.toString(), "-d", out.getPath(), src.getPath()};
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        Class<?> bc = Class.forName("org.eclipse.jdt.core.compiler.batch.BatchCompiler");
        Class<?> pg = Class.forName("org.eclipse.jdt.core.compiler.CompilationProgress");
        Boolean ok = (Boolean) bc.getMethod("compile", String[].class, PrintWriter.class, PrintWriter.class, pg).invoke(null, args, pw, pw, null);
        pw.flush();
        if (ok.booleanValue()) return null;
        return "ECJ compile errors:\n" + clip(sw.toString().replace(strip, ""), 12000);
    }

    /** Returns null on success; writes classes.dex into out. */
    static String d8(File aj, List<File> libs, List<File> classes, File out) {
        List<String> a = new ArrayList<String>();
        a.add("--release");
        a.add("--min-api");
        a.add("26");
        a.add("--lib");
        a.add(aj.getPath());
        for (File l : libs) {
            a.add("--classpath");
            a.add(l.getPath());
        }
        a.add("--output");
        a.add(out.getPath());
        for (File c : classes) a.add(c.getPath());
        PrintStream oe = System.err;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        System.setErr(new PrintStream(bo, true));
        try {
            Class<?> og = Class.forName("com.android.tools.r8.origin.Origin");
            Class<?> dc = Class.forName("com.android.tools.r8.D8Command");
            Object b = dc.getMethod("parse", String[].class, og).invoke(null, a.toArray(new String[0]), og.getMethod("unknown").invoke(null));
            Object cmd = b.getClass().getMethod("build").invoke(b);
            runD8(dc, cmd);
            return null;
        } catch (Throwable t) {
            Throwable c = (t instanceof InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            return "D8 failed: " + c + "\n" + clip(bo.toString(), 4000);
        } finally {
            System.setErr(oe);
        }
    }

    /** Download (once) the compile-time jar of a Maven dependency: Google Maven first, then Maven Central; aar -> classes.jar. */
    static File lib(File dir, String g, String a, String v) throws Exception {
        dir.mkdirs();
        File out = new File(dir, g + "_" + a + "_" + v + ".jar");
        if (out.length() > 1000 && zipOk(out)) return out;
        String p = g.replace('.', '/') + "/" + a + "/" + v + "/" + a + "-" + v;
        String[] bases = {"https://dl.google.com/android/maven2/", "https://repo1.maven.org/maven2/"};
        for (String base : bases) {
            for (String ext : new String[] {".jar", ".aar"}) {
                byte[] d = get(base + p + ext);
                if (d == null) continue;
                if (ext.equals(".aar")) d = entry(d, "classes.jar");
                if (d == null) continue;
                File tmp = new File(out.getPath() + ".tmp");
                FileOutputStream fo = new FileOutputStream(tmp);
                try {
                    fo.write(d);
                } finally {
                    fo.close();
                }
                if (!tmp.renameTo(out)) throw new IOException("cannot store " + out.getName());
                return out;
            }
        }
        throw new IOException("cannot download " + g + ":" + a + ":" + v + " from Google Maven or Maven Central");
    }

    /** HTTP GET that retries network errors, 5xx, 408 and 429; any other 4xx is a final miss. Null when nothing usable came back. */
    private static byte[] get(String u) {
        for (int i = 0; i < 3; i++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(u).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(60000);
                c.setRequestProperty("User-Agent", "SelfPatch-Build/2");
                int rc = c.getResponseCode();
                if (rc == 200) return readAll(c.getInputStream());
                if (rc >= 400 && rc < 500 && rc != 408 && rc != 429) return null;
            } catch (Exception e) {
                // network hiccup: retry below
            } finally {
                if (c != null) c.disconnect();
            }
            try {
                Thread.sleep(350L * (i + 1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /** A cached jar counts only when it opens as a zip (a truncated download no longer poisons every later build). */
    private static boolean zipOk(File f) {
        ZipFile z = null;
        try {
            z = new ZipFile(f);
            return z.entries().hasMoreElements();
        } catch (Exception e) {
            return false;
        } finally {
            if (z != null) {
                try {
                    z.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** D8 on every core (favoured threads, wake lock, ADPF) when this D8 offers run(command, executor); D8's own pool otherwise. */
    private static void runD8(Class<?> dc, Object cmd) throws Exception {
        Class<?> d8 = Class.forName("com.android.tools.r8.D8");
        Method two = null;
        try {
            two = d8.getMethod("run", dc, ExecutorService.class);
        } catch (NoSuchMethodException e) {
            two = null;
        }
        if (two == null) {
            d8.getMethod("run", dc).invoke(null, cmd);
            return;
        }
        Turbo.Scope boost = Turbo.begin("d8");
        ExecutorService ex = boost.pool();
        try {
            two.invoke(null, cmd, ex);
        } finally {
            ex.shutdown();
            boost.close();
        }
    }

    private static byte[] entry(byte[] zip, String name) throws IOException {
        ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip));
        ZipEntry e;
        while ((e = z.getNextEntry()) != null) {
            if (e.getName().equals(name)) return readAll(z);
        }
        return null;
    }

    static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(1 << 16);
            byte[] b = new byte[1 << 15];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return bo.toByteArray();
        } finally {
            in.close();
        }
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "\n...";
    }
}
