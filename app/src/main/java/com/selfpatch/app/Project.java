package com.selfpatch.app;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The editable source tree that lives on the phone: extracted from assets/src.txt, listed, and packed into the Gemini payload. */
final class Project {
    static final String TAG = "SelfPatch";
    static final String HOT_DIR = "app/src/main/java/com/selfpatch/app/hot";

    private static final String MARK = "@@@SPFILE ";
    private static final int MAX_FILE = 90000;
    private static final int MAX_TOTAL = 260000;

    // The AI rules live in the project file AI_RULES.md; the hot layer (Payload.java) builds the payload from it.

    final File root;
    private final Context ctx;

    Project(Context ctx) {
        this.ctx = ctx;
        this.root = new File(ctx.getFilesDir(), "proj");
    }

    File hotDir() {
        return new File(ctx.getFilesDir(), "hot");
    }

    /** Extract the bundled source on first run, or when the APK carries a different bundle than the one extracted. */
    void ensure() throws IOException {
        byte[] bundle = readAll(ctx.getAssets().open("src.txt"));
        String id = sha1(bundle);
        File idFile = new File(ctx.getFilesDir(), "proj.id");
        if (root.isDirectory() && id.equals(readText(idFile).trim())) return;
        deleteTree(root);
        deleteTree(hotDir());
        String[] lines = new String(bundle, StandardCharsets.UTF_8).split("\n", -1);
        int n = lines.length;
        if (n > 0 && lines[n - 1].isEmpty()) n--;
        String path = null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            String line = lines[i];
            if (line.startsWith(MARK)) {
                writeEntry(path, sb);
                path = line.substring(MARK.length()).trim();
                sb.setLength(0);
            } else if (path != null) {
                sb.append(line).append('\n');
            }
        }
        writeEntry(path, sb);
        writeText(idFile, id);
        Log.i(TAG, "source extracted " + id);
    }

    private void writeEntry(String path, StringBuilder sb) throws IOException {
        if (path == null || path.isEmpty()) return;
        File f = new File(root, path);
        File dir = f.getParentFile();
        if (dir != null) dir.mkdirs();
        writeText(f, sb.toString());
    }

    List<String> tree() {
        List<String> out = new ArrayList<String>();
        walk(root, "", out);
        Collections.sort(out);
        return out;
    }

    private void walk(File dir, String prefix, List<String> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String rel = prefix.isEmpty() ? f.getName() : prefix + "/" + f.getName();
            if (f.isDirectory()) walk(f, rel, out);
            else out.add(rel);
        }
    }

    /** Rules + user prompt + file tree + source of every code file, ready to paste into Gemini. */
    String payload(String userPrompt) {
        List<String> tree = tree();
        StringBuilder sb = new StringBuilder(64 * 1024);
        sb.append(readText(new File(root, "AI_RULES.md")));
        String p = userPrompt == null ? "" : userPrompt.trim();
        sb.append("\n######## USER INSTRUCTION ########\n");
        sb.append(p.isEmpty() ? "(none yet - ask me what I want)" : p).append('\n');
        sb.append("\n######## FILE TREE (").append(tree.size()).append(" files) ########\n");
        for (String rel : tree) {
            sb.append(rel).append(" (").append(new File(root, rel).length()).append(" bytes)\n");
        }
        sb.append("\n######## SOURCE FILES ########\n");
        int total = 0;
        for (String rel : tree) {
            if (!wanted(rel)) continue;
            File f = new File(root, rel);
            if (f.length() > MAX_FILE || total > MAX_TOTAL) {
                sb.append("==== FILE: ").append(rel).append(" ====\n(omitted: too large for this payload)\n");
                continue;
            }
            String text = readText(f);
            total += text.length();
            sb.append("==== FILE: ").append(rel).append(" ====\n").append(text);
            if (!text.endsWith("\n")) sb.append('\n');
        }
        return sb.toString();
    }

    private static boolean wanted(String rel) {
        if (rel.endsWith(".java") || rel.endsWith(".kt") || rel.endsWith(".kts")
            || rel.endsWith(".gradle") || rel.endsWith(".properties") || rel.endsWith(".json")) return true;
        if (rel.endsWith("AndroidManifest.xml")) return true;
        return rel.endsWith(".xml") && (rel.contains("/res/values/") || rel.contains("/res/xml/"));
    }

    // ---------------------------------------------------------------- small file helpers

    static String readText(File f) {
        try {
            return new String(readAll(new FileInputStream(f)), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    static void writeText(File f, String s) throws IOException {
        FileOutputStream o = new FileOutputStream(f);
        try {
            o.write(s.getBytes(StandardCharsets.UTF_8));
        } finally {
            o.close();
        }
    }

    static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(1 << 16);
            byte[] buf = new byte[1 << 14];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        } finally {
            in.close();
        }
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    private static String sha1(byte[] b) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(b);
            StringBuilder s = new StringBuilder();
            for (byte x : d) s.append(String.format("%02x", x));
            return s.toString();
        } catch (Exception e) {
            return String.valueOf(b.length);
        }
    }
}
