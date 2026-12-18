package com.selfpatch.app;

import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import com.android.tools.r8.CompilationMode;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.Diagnostic;
import com.android.tools.r8.DiagnosticsHandler;
import com.android.tools.r8.OutputMode;

import org.eclipse.jdt.core.compiler.batch.BatchCompiler;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** On-device build: ECJ compiles the hot Java package against android.jar, D8 turns the classes into a read-only dex jar. */
final class Toolchain {
    private static final String TAG = "SelfPatch";

    private Toolchain() { }

    /** Returns null on success, otherwise the error text shown to the user. */
    static String build(final Context ctx, final Project p) {
        final String[] out = new String[1];
        Thread t = new Thread(null, new Runnable() {
            @Override
            public void run() {
                try {
                    boost();
                    out[0] = compile(ctx, p);
                } catch (Throwable e) {
                    out[0] = "Toolchain crashed: " + clip(Log.getStackTraceString(e), 3000);
                }
            }
        }, "sp-build", 64L * 1024 * 1024);
        t.start();
        try {
            t.join();
        } catch (InterruptedException e) {
            return "Build interrupted";
        }
        return out[0];
    }

    private static String compile(Context ctx, Project p) throws Exception {
        long t0 = SystemClock.elapsedRealtime();

        File tc = new File(ctx.getFilesDir(), "tc");
        tc.mkdirs();
        File androidJar = new File(tc, "android.jar");
        if (!androidJar.isFile() || androidJar.length() < 1000000L) copyAsset(ctx, "android.jar", androidJar);

        File src = new File(p.root, Project.HOT_DIR);
        if (!src.isDirectory()) return "Hot source folder missing: " + Project.HOT_DIR;

        // build cache: identical hot sources + identical toolchain APK + identical android.jar -> reuse the current hot jar
        File stampFile = new File(tc, "hot.stamp");
        String stamp = stampOf(ctx, src, androidJar);
        String[] last = Project.readText(stampFile).trim().split("\n");
        if (stamp.length() > 0 && last.length == 2 && last[0].equals(stamp) && new File(p.hotDir(), last[1]).isFile()) {
            Log.i(TAG, "BUILD hot cache hit " + last[1] + " in " + (SystemClock.elapsedRealtime() - t0) + "ms");
            return null;
        }

        File classes = new File(ctx.getCacheDir(), "hot-classes");
        Project.deleteTree(classes);
        classes.mkdirs();

        String ap = androidJar.getAbsolutePath();
        String[] args = new String[] {
            "-source", "1.8", "-target", "1.8", "-encoding", "UTF-8",
            "-nowarn", "-proc:none", "-g:lines",
            "-bootclasspath", ap,
            "-classpath", ap,
            "-d", classes.getAbsolutePath(),
            src.getAbsolutePath()
        };
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        boolean ok = BatchCompiler.compile(args, pw, pw, null);
        pw.flush();
        String log = sw.toString().replace(p.root.getAbsolutePath() + "/", "");
        if (!ok) return "ECJ compile errors:\n" + clip(log, 12000);
        long t1 = SystemClock.elapsedRealtime();

        List<Path> cls = new ArrayList<Path>();
        collect(classes, cls);
        if (cls.isEmpty()) return "ECJ produced no .class files";

        File hot = p.hotDir();
        hot.mkdirs();
        File out = new File(hot, "hot-" + System.currentTimeMillis() + ".jar");
        final StringBuilder diag = new StringBuilder();
        DiagnosticsHandler dh = new DiagnosticsHandler() {
            @Override
            public void error(Diagnostic d) {
                diag.append(d.getDiagnosticMessage()).append('\n');
            }
        };
        try {
            D8Command cmd = D8Command.builder(dh)
                .addProgramFiles(cls)
                .addLibraryFiles(androidJar.toPath())
                .setMinApiLevel(26)
                .setMode(CompilationMode.RELEASE)
                .setOutput(out.toPath(), OutputMode.DexIndexed)
                .build();
            runD8(cmd);
        } catch (Throwable e) {
            out.delete();
            return "D8 failed: " + e + "\n" + clip(diag.toString(), 4000);
        }
        out.setReadOnly();

        File[] old = hot.listFiles();
        if (old != null) {
            for (File f : old) {
                if (!f.equals(out) && f.getName().startsWith("hot-")) f.delete();
            }
        }
        Project.deleteTree(new File(hot, "oat"));
        try {
            Project.writeText(stampFile, stamp + "\n" + out.getName());
        } catch (Exception e) {
            Log.w(TAG, "build stamp not saved: " + e);
        }
        Log.i(TAG, "BUILD hot ecj " + (t1 - t0) + "ms, d8 " + (SystemClock.elapsedRealtime() - t1) + "ms, cores " + Runtime.getRuntime().availableProcessors());
        return null;
    }

    /** Favoured scheduler priority (nice -4, just below the UI thread) for the build thread and the D8 workers. */
    private static void boost() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        } catch (Throwable ignored) {
        }
    }

    /** Worker pool with one favoured-priority thread per core. */
    private static ExecutorService pool() {
        int n = Runtime.getRuntime().availableProcessors();
        if (n < 1) n = 1;
        final AtomicInteger seq = new AtomicInteger();
        ThreadPoolExecutor ex = new ThreadPoolExecutor(n, n, 20L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable r) {
                Thread t = new Thread(null, new Runnable() {
                    @Override
                    public void run() {
                        boost();
                        r.run();
                    }
                }, "sp-d8-" + seq.incrementAndGet(), 8L * 1024 * 1024);
                t.setDaemon(true);
                return t;
            }
        });
        ex.prestartAllCoreThreads();
        return ex;
    }

    /** D8 on every core when this D8 offers run(command, executor); D8's own pool otherwise. */
    private static void runD8(D8Command cmd) throws Throwable {
        Method two;
        try {
            two = D8.class.getMethod("run", D8Command.class, ExecutorService.class);
        } catch (NoSuchMethodException e) {
            two = null;
        }
        if (two == null) {
            D8.run(cmd);
            return;
        }
        ExecutorService ex = pool();
        try {
            two.invoke(null, cmd, ex);
        } catch (InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        } finally {
            ex.shutdown();
        }
    }

    /** SHA-1 over every hot source (path + bytes), the android.jar size and the running APK; empty when it cannot be computed. */
    private static String stampOf(Context ctx, File src, File androidJar) {
        try {
            List<File> files = new ArrayList<File>();
            javaFiles(src, files);
            Collections.sort(files);
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            String base = src.getAbsolutePath();
            byte[] buf = new byte[1 << 16];
            for (File f : files) {
                md.update(f.getAbsolutePath().substring(base.length()).getBytes("UTF-8"));
                md.update((byte) 0);
                InputStream in = new FileInputStream(f);
                try {
                    int n;
                    while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
                } finally {
                    in.close();
                }
                md.update((byte) 0);
            }
            File apk = new File(ctx.getApplicationInfo().sourceDir);
            md.update(("|" + androidJar.length() + "|" + apk.length() + "|" + apk.lastModified() + "|" + Build.VERSION.SDK_INT).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte x : md.digest()) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void javaFiles(File dir, List<File> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) javaFiles(f, out);
            else if (f.getName().endsWith(".java")) out.add(f);
        }
    }

    private static void collect(File dir, List<Path> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) collect(f, out);
            else if (f.getName().endsWith(".class")) out.add(f.toPath());
        }
    }

    private static void copyAsset(Context ctx, String name, File dst) throws Exception {
        File tmp = new File(dst.getPath() + ".tmp");
        InputStream in = ctx.getAssets().open(name);
        FileOutputStream o = new FileOutputStream(tmp);
        try {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        } finally {
            in.close();
            o.close();
        }
        dst.delete();
        tmp.renameTo(dst);
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "\n...";
    }
}
