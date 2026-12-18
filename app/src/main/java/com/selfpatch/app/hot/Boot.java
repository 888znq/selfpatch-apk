package com.selfpatch.app.hot;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiFunction;

/** Hot-reloadable UI: Gemini pane on top, bottom bar with prompt box, Payload button and Paste & Build button. */
public final class Boot {
    private Boot() { }

    public static View create(final Activity act, WebView web, final BiFunction<String, String, String> host) {
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0B0B0F);
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF16161D);
        int pad = dp(act, 6);
        bar.setPadding(pad, pad, pad, pad);

        final EditText in = new EditText(act);
        in.setHint("Prompt for Gemini...");
        in.setHintTextColor(0xFF8A8A99);
        in.setTextColor(Color.WHITE);
        in.setTextSize(14);
        in.setMaxLines(4);
        in.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        bar.addView(in, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button payload = button(act, "Payload");
        final Button build = button(act, "Paste & Build");
        bar.addView(payload);
        bar.addView(build);
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        payload.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String text = Payload.build(new File(act.getFilesDir(), "proj"), in.getText().toString());
                host.apply("inject", text);
                toast(act, "Payload sent to Gemini (" + (text.length() / 1000) + "k chars)");
            }
        });

        build.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String clip = host.apply("clip", "");
                if (clip == null || clip.trim().isEmpty()) {
                    toast(act, "Clipboard is empty - copy the patch from Gemini first");
                    return;
                }
                runBuild(act, web, host, build, clip);
            }
        });
        Level2.reportPending(act);
        try {
            KotlinSelfTest.selfTest(act);
        } catch (Throwable t) {
            android.util.Log.w("SelfPatch", "KOTLIN selftest not available: " + t);
            toast(act, "Kotlin stdlib missing in installed APK - do one PC build (gradlew.bat assembleDebug)");
        }
        return root;
    }

    private static void runBuild(final Activity act, final WebView web, final BiFunction<String, String, String> host, final Button btn, final String clip) {
        btn.setEnabled(false);
        btn.setText("Building...");
        new Thread(null, new Runnable() {
            @Override
            public void run() {
                String r0 = host.apply("build", clip);
                if (r0 != null && r0.startsWith("L2\n")) {
                    List<String> ch = new ArrayList<String>(Arrays.asList(r0.substring(3).split("\n")));
                    r0 = Level2.run(act, web, ch, new Level2.Progress() {
                        @Override
                        public void step(final String s) {
                            act.runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    btn.setText(s);
                                }
                            });
                        }
                    });
                }
                final String res = r0;
                act.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        btn.setEnabled(true);
                        btn.setText("Paste & Build");
                        if (res == null || !res.startsWith("OK")) showError(act, host, res == null ? "ERR\nno result" : res);
                    }
                });
            }
        }, "sp-ui-build").start();
    }

    private static void showError(final Activity act, final BiFunction<String, String, String> host, String res) {
        final String err = res.startsWith("ERR\n") ? res.substring(4) : res;
        TextView tv = new TextView(act);
        tv.setText(err.length() > 8000 ? err.substring(0, 8000) + "\n..." : err);
        tv.setTextIsSelectable(true);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(11);
        int pad = dp(act, 12);
        tv.setPadding(pad, pad, pad, pad);
        ScrollView sv = new ScrollView(act);
        sv.addView(tv);
        new AlertDialog.Builder(act)
            .setTitle("Build failed")
            .setView(sv)
            .setPositiveButton("Copy", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int w) {
                    host.apply("copy", err);
                    toast(act, "Error copied");
                }
            })
            .setNeutralButton("Ask Gemini", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int w) {
                    String e = err.length() > 6000 ? err.substring(0, 6000) + "\n..." : err;
                    host.apply("inject", "BUILD FAILED after applying your last patch. The patch is ALREADY applied, so give the fix as a new patch "
                        + "in the strict format against the CURRENT code (your last NEW code is the context). Error:\n" + e);
                    toast(act, "Error sent to Gemini");
                }
            })
            .setNegativeButton("Close", null)
            .show();
    }

    private static Button button(Activity act, String label) {
        Button b = new Button(act);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        int h = dp(act, 10);
        b.setPadding(h, 0, h, 0);
        return b;
    }

    private static int dp(Activity act, int v) {
        return (int) (v * act.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static void toast(Activity act, String s) {
        Toast.makeText(act, s, Toast.LENGTH_SHORT).show();
    }
}
