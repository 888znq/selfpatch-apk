package com.selfpatch.app.hot;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Builds the Gemini payload from AI_RULES.md + user prompt + file tree + sources (hot layer, so it is patchable). */
final class Payload {
    private Payload() { }

    static String build(File root, String prompt) {
        List<String> tree = new ArrayList<String>();
        walk(root, "", tree);
        Collections.sort(tree);
        StringBuilder sb = new StringBuilder(64 * 1024);
        sb.append(rules(read(new File(root, "AI_RULES.md")))).append('\n');
        String p = prompt == null ? "" : prompt.trim();
        sb.append("\n######## USER INSTRUCTION ########\n").append(p.isEmpty() ? "(none yet - ask me what I want)" : p).append('\n');
        sb.append("\n######## FILE TREE (").append(tree.size()).append(" files) ########\n");
        for (String rel : tree) sb.append(rel).append(" (").append(new File(root, rel).length()).append(" bytes)\n");
        sb.append("\n######## SOURCE FILES ########\n");
        int total = 0;
        for (String rel : tree) {
            if (!wanted(rel)) continue;
            File f = new File(root, rel);
            if (f.length() > 90000 || total > 260000) {
                sb.append("==== FILE: ").append(rel).append(" ====\n(omitted: too large for this payload)\n");
                continue;
            }
            String t = read(f);
            total += t.length();
            sb.append("==== FILE: ").append(rel).append(" ====\n").append(t);
            if (!t.endsWith("\n")) sb.append('\n');
        }
        return sb.toString();
    }

    private static String rules(String s) {
        return s.replaceAll("<<FILE ([^>]+)>>", "==== FILE: $1 ====").replace("<<SPLIT>>", "===SPLIT===")
            .replace("<<BLOCK>>", "===BLOCK===").replace("<<DELETE>>", "===DELETE===");
    }

    private static boolean wanted(String r) {
        if (r.equals("AI_RULES.md")) return false;
        if (r.endsWith(".java") || r.endsWith(".kt") || r.endsWith(".kts") || r.endsWith(".gradle") || r.endsWith(".properties") || r.endsWith(".json")) return true;
        if (r.endsWith("AndroidManifest.xml")) return true;
        return r.endsWith(".xml") && (r.contains("/res/values/") || r.contains("/res/xml/"));
    }

    private static void walk(File d, String pre, List<String> out) {
        File[] fs = d.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String rel = pre.isEmpty() ? f.getName() : pre + "/" + f.getName();
            if (f.isDirectory()) walk(f, rel, out);
            else out.add(rel);
        }
    }

    static String read(File f) {
        try {
            InputStream in = new FileInputStream(f);
            try {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[1 << 14];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                return bo.toString("UTF-8");
            } finally {
                in.close();
            }
        } catch (Exception e) {
            return "";
        }
    }
}
