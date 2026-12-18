package com.selfpatch.app;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses the strict patch format (FILE header, SPLIT, BLOCK, DELETE) and applies it atomically to the on-phone source tree. */
final class Patcher {
    static final class Result {
        boolean ok;
        String error = "";
        final List<String> changed = new ArrayList<String>();
    }

    private static final String FENCE = "\u0060\u0060\u0060";
    private static final String SPLIT = "===SPLIT===";
    private static final String DELETE = "===DELETE===";
    private static final Pattern HEADER = Pattern.compile("^\\s*={3,}\\s*FILE:\\s*(.+?)\\s*={2,}\\s*$");
    private static final Pattern BLOCK = Pattern.compile("(?m)^===BLOCK===[ \\t]*$");

    private Patcher() { }

    /** Cut the patch out of clipboard text: starts at the first FILE header, ends before the closing fence. Null if none. */
    static String extract(String clip) {
        String t = clip.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = t.split("\n", -1);
        int start = -1;
        for (int i = 0; i < lines.length; i++) {
            if (HEADER.matcher(lines[i]).matches()) {
                start = i;
                break;
            }
        }
        if (start < 0) return null;
        int end = lines.length;
        for (int i = start + 1; i < lines.length; i++) {
            if (lines[i].trim().startsWith(FENCE)) {
                end = i;
                break;
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < end; i++) sb.append(lines[i]).append('\n');
        return sb.toString();
    }

    static Result apply(File root, String raw) {
        Result r = new Result();
        String text = raw.replace("\r\n", "\n").replace('\r', '\n');
        String[] chunks = BLOCK.split(text);
        Map<String, String> staged = new LinkedHashMap<String, String>();
        Set<String> deleted = new HashSet<String>();

        for (String chunk : chunks) {
            String cleaned = trimNl(chunk.replace("===END_PATCH===", ""));
            if (cleaned.trim().isEmpty()) continue;
            List<String> lines = new ArrayList<String>(Arrays.asList(cleaned.split("\n", -1)));

            int h = -1;
            String path = null;
            for (int i = 0; i < lines.size(); i++) {
                Matcher m = HEADER.matcher(lines.get(i));
                if (m.matches()) {
                    h = i;
                    path = m.group(1).trim().replace('\\', '/');
                    break;
                }
            }
            if (h < 0) return fail(r, "A patch block is missing its FILE header.");
            if (path.isEmpty() || path.startsWith("/") || Arrays.asList(path.split("/")).contains("..")) {
                return fail(r, "Invalid file path: " + path);
            }

            List<String> body = new ArrayList<String>(lines.subList(h + 1, lines.size()));
            int s = -1;
            for (int i = 0; i < body.size(); i++) {
                if (body.get(i).trim().equals(SPLIT)) {
                    s = i;
                    break;
                }
            }
            if (s < 0) {
                if (join(body).trim().equals(DELETE)) {
                    staged.remove(path);
                    deleted.add(path);
                    continue;
                }
                return fail(r, path + ": missing the split marker line.");
            }

            List<String> oldL = trimBlank(new ArrayList<String>(body.subList(0, s)));
            List<String> newL = trimBlank(new ArrayList<String>(body.subList(s + 1, body.size())));

            if (oldL.isEmpty()) {
                if (newL.size() == 1 && newL.get(0).trim().equals(DELETE)) {
                    staged.remove(path);
                    deleted.add(path);
                    continue;
                }
                if (newL.isEmpty()) return fail(r, path + ": empty OLD and empty NEW.");
                staged.put(path, join(newL) + "\n");
                deleted.remove(path);
                continue;
            }

            String cur;
            if (staged.containsKey(path)) cur = staged.get(path);
            else if (deleted.contains(path)) cur = null;
            else cur = readFile(new File(root, path));
            if (cur == null) return fail(r, path + ": file not found, cannot match OLD lines.");

            List<String> curL = new ArrayList<String>(Arrays.asList(cur.split("\n", -1)));
            int at = -1;
            int count = 0;
            for (int i = 0; i + oldL.size() <= curL.size(); i++) {
                boolean same = true;
                for (int j = 0; j < oldL.size(); j++) {
                    if (!rtrim(curL.get(i + j)).equals(rtrim(oldL.get(j)))) {
                        same = false;
                        break;
                    }
                }
                if (same) {
                    if (at < 0) at = i;
                    count++;
                }
            }
            if (count != 1) {
                return fail(r, path + ": OLD lines matched " + count + " times (must match exactly once). Nothing changed.");
            }
            for (int j = 0; j < oldL.size(); j++) curL.remove(at);
            curL.addAll(at, newL);
            staged.put(path, join(curL));
            deleted.remove(path);
        }

        if (staged.isEmpty() && deleted.isEmpty()) return fail(r, "No valid patch edits found.");

        try {
            for (Map.Entry<String, String> e : staged.entrySet()) {
                File f = new File(root, e.getKey());
                File dir = f.getParentFile();
                if (dir != null) dir.mkdirs();
                Project.writeText(f, e.getValue());
                r.changed.add(e.getKey());
            }
            for (String d : deleted) {
                File f = new File(root, d);
                if (f.exists()) f.delete();
                r.changed.add("-" + d);
            }
        } catch (IOException e) {
            return fail(r, "Write failed: " + e.getMessage());
        }
        r.ok = true;
        return r;
    }

    private static Result fail(Result r, String msg) {
        r.ok = false;
        r.error = msg;
        return r;
    }

    private static String readFile(File f) {
        if (!f.isFile()) return null;
        return Project.readText(f).replace("\r\n", "\n");
    }

    private static String join(List<String> l) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(l.get(i));
        }
        return sb.toString();
    }

    private static String rtrim(String s) {
        int e = s.length();
        while (e > 0 && Character.isWhitespace(s.charAt(e - 1))) e--;
        return s.substring(0, e);
    }

    private static String trimNl(String s) {
        int a = 0;
        int b = s.length();
        while (a < b && s.charAt(a) == '\n') a++;
        while (b > a && s.charAt(b - 1) == '\n') b--;
        return s.substring(a, b);
    }

    private static List<String> trimBlank(List<String> l) {
        while (!l.isEmpty() && l.get(0).trim().isEmpty()) l.remove(0);
        while (!l.isEmpty() && l.get(l.size() - 1).trim().isEmpty()) l.remove(l.size() - 1);
        return l;
    }
}
