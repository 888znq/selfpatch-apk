package com.selfpatch.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.File;
import java.util.function.BiFunction;

/**
 * Frozen host: owns the Gemini WebView, the source project, the patch/build pipeline and the hot UI loader.
 * The visible UI (Gemini pane + bottom bar) comes from the hot-loaded class com.selfpatch.app.hot.Boot.
 */
public class MainActivity extends Activity {
    private static final String TAG = "SelfPatch";
    private static final String HOME = "https://gemini.google.com/app";

    private static final String INJECT_JS =
        "(function(t){"
        + "var q=['rich-textarea .ql-editor','div.ql-editor[contenteditable=true]','div[role=textbox][contenteditable=true]','div[contenteditable=true]','textarea'];"
        + "var ed=null;for(var i=0;i<q.length&&!ed;i++){ed=document.querySelector(q[i]);}"
        + "if(!ed)return 'noeditor';"
        + "ed.focus();"
        + "try{document.execCommand('selectAll',false,null);document.execCommand('delete',false,null);}catch(e){}"
        + "try{var dt=new DataTransfer();dt.setData('text/plain',t);"
        + "ed.dispatchEvent(new ClipboardEvent('paste',{clipboardData:dt,bubbles:true,cancelable:true}));}catch(e){}"
        + "setTimeout(function(){var cur=(ed.innerText||ed.value||'').trim();"
        + "if(cur.length<10){var ok=false;try{ok=document.execCommand('insertText',false,t);}catch(e){}"
        + "cur=(ed.innerText||ed.value||'').trim();"
        + "if(!ok||cur.length<10){if(ed.tagName==='TEXTAREA'){ed.value=t;}else{ed.textContent=t;}"
        + "ed.dispatchEvent(new Event('input',{bubbles:true}));}}},300);"
        + "return 'inserted';})";

    private static final String SEND_JS =
        "(function(){var s=['button[aria-label*=Send]','button.send-button','button[mattooltip*=Send]'];"
        + "for(var i=0;i<s.length;i++){var b=document.querySelector(s[i]);"
        + "if(b&&!b.disabled&&b.getAttribute('aria-disabled')!=='true'){b.click();return 'sent';}}"
        + "return 'nosend';})()";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout holder;
    private WebView web;
    private Project project;
    private boolean coldStart = true;

    private final BiFunction<String, String, String> bridge = new BiFunction<String, String, String>() {
        @Override
        public String apply(String cmd, String arg) {
            return handle(cmd, arg == null ? "" : arg);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        holder = new FrameLayout(this);
        holder.setBackgroundColor(0xFF0B0B0F);
        setContentView(holder);
        project = new Project(this);
        try {
            project.ensure();
        } catch (Throwable t) {
            Log.e(TAG, "source extract failed", t);
            toast("Source extract failed: " + t);
        }
        web = makeWeb();
        mountUi();
        web.loadUrl(startUrl());
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (web != null) {
            if (web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
            web.destroy();
        }
    }

    /** (Re)build the visible UI from the hot layer; keeps the same WebView so the Gemini login/chat survives. */
    private void mountUi() {
        if (web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
        holder.removeAllViews();
        View v = HotLoader.create(this, web, bridge, project.hotDir(), coldStart);
        coldStart = false;
        holder.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private WebView makeWeb() {
        WebView w = new WebView(this);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUserAgentString(chromeUa());
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(w, true);
        w.setWebViewClient(new WebViewClient());
        w.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                request.grant(request.getResources());
            }
        });
        return w;
    }

    /** Reopen the Gemini chat the user was in before a Level 2 reinstall (saved by the hot layer). */
    private String startUrl() {
        try {
            File f = new File(getFilesDir(), "sp-url.txt");
            if (f.isFile()) {
                String u = Project.readText(f).trim();
                if (u.startsWith("https://gemini.google.com/")) return u;
            }
        } catch (Throwable ignored) {
        }
        return HOME;
    }

    /** Plain mobile-Chrome user agent (no "wv" marker) so Google sign-in accepts the WebView. */
    private String chromeUa() {
        String major = "124";
        try {
            PackageInfo pi = WebView.getCurrentWebViewPackage();
            if (pi != null && pi.versionName != null) major = pi.versionName.split("\\.")[0];
        } catch (Throwable ignored) {
        }
        return "Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE + "; " + Build.MODEL
            + ") AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + major + ".0.0.0 Mobile Safari/537.36";
    }

    // ---------------------------------------------------------------- bridge for the hot layer

    private String handle(String cmd, String arg) {
        try {
            if ("payload".equals(cmd)) return project.payload(arg);
            if ("clip".equals(cmd)) return clipText();
            if ("copy".equals(cmd)) {
                copy(arg);
                return "OK";
            }
            if ("inject".equals(cmd)) {
                final String text = arg;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        inject(text);
                    }
                });
                return "OK";
            }
            if ("build".equals(cmd)) return build(arg);
        } catch (Throwable t) {
            return "ERR\n" + Log.getStackTraceString(t);
        }
        return "ERR\nunknown host command: " + cmd;
    }

    /** Extract patch from clipboard text, apply it, compile hot layer, reload UI. Runs on a worker thread. */
    private String build(String clip) {
        long t0 = SystemClock.elapsedRealtime();
        String patch = Patcher.extract(clip);
        if (patch == null) {
            return "ERR\nNo patch found in clipboard (expected a block that starts with a FILE header line).";
        }
        Patcher.Result r = Patcher.apply(project.root, patch);
        if (!r.ok) return "ERR\nPATCH REJECTED (nothing changed):\n" + r.error;

        boolean other = false;
        for (String c : r.changed) {
            if (!(c.startsWith(Project.HOT_DIR + "/") || c.startsWith("-" + Project.HOT_DIR + "/"))) other = true;
        }
        if (other) {
            StringBuilder lv = new StringBuilder("L2");
            for (String c : r.changed) lv.append('\n').append(c);
            return lv.toString();
        }
        String err = Toolchain.build(this, project);
        if (err != null) return "ERR\nBUILD FAILED (patch IS applied to " + r.changed + "):\n" + err;

        final long sec = (SystemClock.elapsedRealtime() - t0) / 1000;
        ui.post(new Runnable() {
            @Override
            public void run() {
                mountUi();
                toast("Build OK in " + sec + "s - reloaded");
            }
        });
        return "OK\n" + r.changed;
    }

    private void inject(final String text) {
        String js = INJECT_JS + "(" + jsq(text) + ")";
        web.evaluateJavascript(js, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String v) {
                if (v != null && v.contains("noeditor")) {
                    copy(text);
                    toast("Gemini editor not found: text copied, paste it into Gemini");
                    return;
                }
                trySend(0);
            }
        });
    }

    private void trySend(final int attempt) {
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                web.evaluateJavascript(SEND_JS, new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String v) {
                        if (v != null && v.contains("\"sent\"")) return;
                        if (attempt < 8) trySend(attempt + 1);
                        else toast("Text is in Gemini - tap Send");
                    }
                });
            }
        }, attempt == 0 ? 1500 : 800);
    }

    private static String jsq(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') b.append("\\\"");
            else if (c == '\\') b.append("\\\\");
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("\\r");
            else if (c == 0x2028) b.append("\\u2028");
            else if (c == 0x2029) b.append("\\u2029");
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        b.append('"');
        return b.toString();
    }

    private String clipText() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return "";
        ClipData d = cm.getPrimaryClip();
        if (d == null || d.getItemCount() == 0) return "";
        CharSequence t = d.getItemAt(0).coerceToText(this);
        return t == null ? "" : t.toString();
    }

    private void copy(String s) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("selfpatch", s));
        } catch (Throwable t) {
            Log.e(TAG, "copy failed", t);
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private void postToast(final String s) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                toast(s);
            }
        });
    }
}
