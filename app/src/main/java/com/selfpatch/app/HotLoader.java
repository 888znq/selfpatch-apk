package com.selfpatch.app;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.Toast;

import com.selfpatch.app.hot.Boot;

import dalvik.system.DexClassLoader;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.function.BiFunction;

/**
 * Loads the newest hot dex jar with a child-first class loader (only for com.selfpatch.app.hot.*).
 * Falls back to the Boot class built into the APK if there is no jar, loading fails, or the previous launch crashed.
 */
final class HotLoader {
    private static final String TAG = "SelfPatch";
    private static final String PREFIX = "com.selfpatch.app.hot.";

    private HotLoader() { }

    private static final class ChildFirst extends DexClassLoader {
        ChildFirst(String dexPath, ClassLoader parent) {
            super(dexPath, null, null, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith(PREFIX)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    try {
                        c = findClass(name);
                    } catch (ClassNotFoundException ignored) {
                        c = null;
                    }
                }
                if (c != null) {
                    if (resolve) resolveClass(c);
                    return c;
                }
            }
            return super.loadClass(name, resolve);
        }
    }

    static View create(Activity act, WebView web, BiFunction<String, String, String> host, File hotDir, boolean coldStart) {
        final File flag = new File(hotDir, "hot.pending");
        File jar = newest(hotDir);
        if (jar != null && coldStart && flag.exists()) {
            Log.w(TAG, "previous hot load crashed, dropping " + jar.getName());
            jar.delete();
            Project.deleteTree(new File(hotDir, "oat"));
            flag.delete();
            jar = null;
        }
        if (jar != null) {
            try {
                flag.createNewFile();
                ChildFirst cl = new ChildFirst(jar.getAbsolutePath(), HotLoader.class.getClassLoader());
                Class<?> c = cl.loadClass(PREFIX + "Boot");
                Method m = c.getMethod("create", Activity.class, WebView.class, BiFunction.class);
                View v = (View) m.invoke(null, act, web, host);
                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        flag.delete();
                    }
                }, 3000);
                return v;
            } catch (Throwable t) {
                Throwable c = (t instanceof InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
                Log.e(TAG, "hot load failed, using built-in UI", c);
                Toast.makeText(act, "Hot UI failed (" + c + "), using built-in UI", Toast.LENGTH_LONG).show();
                flag.delete();
                jar.delete();
                if (web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
            }
        }
        return Boot.create(act, web, host);
    }

    private static File newest(File dir) {
        File[] fs = dir.listFiles();
        File best = null;
        if (fs != null) {
            for (File f : fs) {
                String n = f.getName();
                if (n.startsWith("hot-") && n.endsWith(".jar") && (best == null || f.lastModified() > best.lastModified())) {
                    best = f;
                }
            }
        }
        return best;
    }
}
