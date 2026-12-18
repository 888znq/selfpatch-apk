package com.selfpatch.app.hot;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Hardware boost for the patch/build/relaunch loop: favoured priority, CPU awake, ADPF hint, all-core pool, thermal back-off. Best effort, never throws. */
final class Turbo {
    private static final String TAG = "SelfPatch";
    private static final long TARGET_NS = 10000000L;
    private static volatile Context app;

    private Turbo() { }

    static void attach(Context c) {
        if (c == null) return;
        Context a = c.getApplicationContext();
        app = a != null ? a : c;
    }

    private static Context ctx() {
        Context c = app;
        if (c != null) return c;
        try {
            Object o = Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
            if (o instanceof Context) app = (Context) o;
        } catch (Throwable ignored) {
        }
        return app;
    }

    static int cores() {
        int n = Runtime.getRuntime().availableProcessors();
        return n < 1 ? 1 : n;
    }

    /** 0 none ... 6 shutdown, -1 unknown. */
    static int thermal(Context c) {
        try {
            if (c == null || Build.VERSION.SDK_INT < 29) return -1;
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm == null ? -1 : pm.getCurrentThermalStatus();
        } catch (Throwable t) {
            return -1;
        }
    }

    static void prio(int p) {
        try {
            Process.setThreadPriority(p);
        } catch (Throwable ignored) {
        }
    }

    private static Method method(Object o, String name, Class<?>... types) {
        try {
            return o.getClass().getMethod(name, types);
        } catch (Throwable t) {
            return null;
        }
    }

    static Scope begin(String name) {
        return new Scope(name, ctx());
    }

    /** One burst of heavy work; close() restores priority and releases the wake lock and the hint session. */
    static final class Scope {
        private final String name;
        private final int threads;
        private final int oldPrio;
        private final long t0 = System.nanoTime();
        private PowerManager.WakeLock wake;
        private Object hint;
        private volatile boolean open = true;

        Scope(String name, Context c) {
            this.name = name;
            int th = thermal(c);
            int n = cores();
            threads = th >= 4 ? Math.max(2, n / 4) : th >= 3 ? Math.max(2, n / 2) : n;
            int p = 0;
            try {
                p = Process.getThreadPriority(Process.myTid());
            } catch (Throwable ignored) {
            }
            oldPrio = p;
            prio(Process.THREAD_PRIORITY_DISPLAY);
            lock(c);
            adpf(c);
            Log.i(TAG, "TURBO " + name + " cores=" + n + " threads=" + threads + " thermal=" + th + " wake=" + (wake != null) + " adpf=" + (hint != null));
        }

        private void lock(Context c) {
            try {
                if (c == null || c.checkSelfPermission("android.permission.WAKE_LOCK") != PackageManager.PERMISSION_GRANTED) return;
                PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                PowerManager.WakeLock w = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SelfPatch:" + name);
                w.setReferenceCounted(false);
                w.acquire(600000L);
                wake = w;
            } catch (Throwable ignored) {
            }
        }

        /** ADPF hint session: reporting every cycle as late makes the system raise CPU capacity for this thread. */
        private void adpf(Context c) {
            try {
                if (c == null || Build.VERSION.SDK_INT < 31) return;
                Object mgr = c.getSystemService("performance_hint");
                Method create = mgr == null ? null : method(mgr, "createHintSession", int[].class, long.class);
                if (create == null) return;
                final Object h = create.invoke(mgr, new int[] {Process.myTid()}, Long.valueOf(TARGET_NS));
                final Method rep = h == null ? null : method(h, "reportActualWorkDuration", long.class);
                if (rep == null) return;
                hint = h;
                Thread t = new Thread(null, new Runnable() {
                    @Override
                    public void run() {
                        Long late = Long.valueOf(TARGET_NS * 2L);
                        while (open) {
                            try {
                                rep.invoke(h, late);
                                Thread.sleep(16L);
                            } catch (Throwable e) {
                                return;
                            }
                        }
                    }
                }, "sp-adpf");
                t.setDaemon(true);
                t.start();
            } catch (Throwable ignored) {
            }
        }

        /** Worker pool with one favoured-priority thread per usable core. Caller shuts it down. */
        ExecutorService pool() {
            final ConcurrentLinkedQueue<Integer> tids = new ConcurrentLinkedQueue<Integer>();
            final AtomicInteger seq = new AtomicInteger();
            ThreadPoolExecutor ex = new ThreadPoolExecutor(threads, threads, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), new ThreadFactory() {
                @Override
                public Thread newThread(final Runnable r) {
                    Thread t = new Thread(null, new Runnable() {
                        @Override
                        public void run() {
                            prio(Process.THREAD_PRIORITY_DISPLAY);
                            tids.add(Integer.valueOf(Process.myTid()));
                            r.run();
                        }
                    }, "sp-" + name + "-" + seq.incrementAndGet(), 8L * 1024L * 1024L);
                    t.setDaemon(true);
                    return t;
                }
            });
            ex.prestartAllCoreThreads();
            adopt(tids);
            return ex;
        }

        /** Android 14+: put the pool threads under the same ADPF session. */
        private void adopt(ConcurrentLinkedQueue<Integer> tids) {
            try {
                Method set = hint == null ? null : method(hint, "setThreads", int[].class);
                if (set == null) return;
                long end = System.nanoTime() + 300000000L;
                while (tids.size() < threads && System.nanoTime() < end) Thread.sleep(5L);
                Integer[] snap = tids.toArray(new Integer[0]);
                int[] all = new int[snap.length + 1];
                all[0] = Process.myTid();
                for (int i = 0; i < snap.length; i++) all[i + 1] = snap[i].intValue();
                set.invoke(hint, (Object) all);
            } catch (Throwable ignored) {
            }
        }

        void close() {
            if (!open) return;
            open = false;
            try {
                Method m = hint == null ? null : method(hint, "close");
                if (m != null) m.invoke(hint);
            } catch (Throwable ignored) {
            }
            try {
                if (wake != null && wake.isHeld()) wake.release();
            } catch (Throwable ignored) {
            }
            prio(oldPrio);
            Log.i(TAG, "TURBO " + name + " done in " + ((System.nanoTime() - t0) / 1000000L) + "ms");
        }
    }
}
