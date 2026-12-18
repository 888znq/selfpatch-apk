package com.selfpatch.app.hot;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** On-device manifest patch without aapt2: uses-permission add/remove and application android:label, applied to the installed binary manifest. */
final class ManifestEdit {
    private static final Pattern PERM = Pattern.compile("<uses-permission\\b[^>]*?android:name\\s*=\\s*\"([^\"]+)\"[^>]*>");
    private static final Pattern LABEL = Pattern.compile("(<application\\b[^>]*?)\\sandroid:label\\s*=\\s*\"([^\"]*)\"");

    private ManifestEdit() { }

    /** Returns the new binary manifest, or null when there is nothing this editor can apply. Unapplied edits are added to notes. */
    static byte[] apply(byte[] bin, String oldSrc, String newSrc, List<String> notes) throws Exception {
        if (oldSrc == null) oldSrc = "";
        if (newSrc == null) newSrc = "";
        Set<String> op = perms(oldSrc);
        Set<String> np = perms(newSrc);
        List<String> add = new ArrayList<String>();
        List<String> rem = new ArrayList<String>();
        for (String s : np) if (!op.contains(s)) add.add(s);
        for (String s : op) if (!np.contains(s)) rem.add(s);
        String ol = label(oldSrc);
        String nl = label(newSrc);
        String lab = null;
        if (nl != null && !nl.equals(ol)) {
            if (nl.startsWith("@")) notes.add("manifest label reference " + nl + " NOT applied (needs aapt2; use a literal label)");
            else lab = nl;
        }
        if (!norm(oldSrc).equals(norm(newSrc))) notes.add("manifest edits other than uses-permission/application label NOT applied (needs aapt2)");
        if (add.isEmpty() && rem.isEmpty() && lab == null) return null;
        return edit(bin, add, rem, lab);
    }

    private static Set<String> perms(String s) {
        Set<String> r = new LinkedHashSet<String>();
        Matcher m = PERM.matcher(s);
        while (m.find()) r.add(m.group(1));
        return r;
    }

    private static String label(String s) {
        Matcher m = LABEL.matcher(s);
        return m.find() ? m.group(2) : null;
    }

    private static String norm(String s) {
        s = PERM.matcher(s).replaceAll("");
        s = LABEL.matcher(s).replaceAll("$1");
        return s.replaceAll("\\s+", " ").trim();
    }

    private static byte[] edit(byte[] b, List<String> add, List<String> rem, String lab) throws Exception {
        if (Zip.u16(b, 0) != 3 || Zip.u16(b, 8) != 1) throw new Exception("unexpected binary manifest layout");
        int poolSize = Zip.i32(b, 12);
        int sc = Zip.i32(b, 16);
        int fl = Zip.i32(b, 24);
        int ss = Zip.i32(b, 28);
        if (Zip.i32(b, 20) != 0) throw new Exception("manifest string styles unsupported");
        List<String> s = new ArrayList<String>();
        for (int i = 0; i < sc; i++) s.add(str(b, 8 + ss + Zip.i32(b, 8 + 28 + 4 * i), (fl & 0x100) != 0));
        List<int[]> ch = new ArrayList<int[]>();
        for (int o = 8 + poolSize; o + 8 <= b.length; ) {
            int sz = Zip.i32(b, o + 4);
            ch.add(new int[] {o, sz});
            o += sz;
        }
        byte[][] data = new byte[ch.size()][];
        Set<Integer> drop = new HashSet<Integer>();
        Set<String> have = new HashSet<String>();
        int lastEnd = -1;
        int ns = -1;
        int nm = -1;
        int el = -1;
        boolean labDone = lab == null;
        for (int i = 0; i < ch.size(); i++) {
            int o = ch.get(i)[0];
            data[i] = Arrays.copyOfRange(b, o, o + ch.get(i)[1]);
            if (Zip.u16(b, o) != 0x0102) continue;
            String en = s.get(Zip.i32(b, o + 20));
            int cnt = Zip.u16(b, o + 28);
            if (en.equals("uses-permission")) {
                String pn = null;
                for (int k = 0; k < cnt; k++) {
                    int a = o + 36 + 20 * k;
                    if (s.get(Zip.i32(b, a + 4)).equals("name")) {
                        int v = Zip.i32(b, a + 8);
                        if (v < 0) v = Zip.i32(b, a + 16);
                        pn = s.get(v);
                        ns = Zip.i32(b, a);
                        nm = Zip.i32(b, a + 4);
                    }
                }
                el = Zip.i32(b, o + 20);
                have.add(pn);
                if (i + 1 >= ch.size() || Zip.u16(b, ch.get(i + 1)[0]) != 0x0103) throw new Exception("unexpected uses-permission layout");
                if (rem.contains(pn)) {
                    drop.add(i);
                    drop.add(i + 1);
                }
                lastEnd = i + 1;
            } else if (en.equals("application") && lab != null) {
                for (int k = 0; k < cnt; k++) {
                    int ra = 36 + 20 * k;
                    if (s.get(Zip.i32(b, o + ra + 4)).equals("label")) {
                        int li = s.size();
                        s.add(lab);
                        w32(data[i], ra + 8, li);
                        data[i][ra + 15] = 3;
                        w32(data[i], ra + 16, li);
                        labDone = true;
                    }
                }
            }
        }
        if (!labDone) throw new Exception("application has no android:label attribute in the installed manifest (cannot add one without aapt2)");
        List<byte[]> fresh = new ArrayList<byte[]>();
        for (String p : add) {
            if (have.contains(p)) continue;
            if (lastEnd < 0 || ns < 0) throw new Exception("installed manifest has no uses-permission to copy the layout from");
            int vi = s.size();
            s.add(p);
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            w16(o, 0x0102); w16(o, 16); w32(o, 56); w32(o, 1); w32(o, -1);
            w32(o, -1); w32(o, el); w16(o, 0x14); w16(o, 0x14); w16(o, 1); w16(o, 0); w16(o, 0); w16(o, 0);
            w32(o, ns); w32(o, nm); w32(o, vi); w16(o, 8); o.write(0); o.write(3); w32(o, vi);
            w16(o, 0x0103); w16(o, 16); w32(o, 24); w32(o, 1); w32(o, -1); w32(o, -1); w32(o, el);
            fresh.add(o.toByteArray());
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < data.length; i++) {
            if (!drop.contains(i)) body.write(data[i], 0, data[i].length);
            if (i == lastEnd) for (byte[] c : fresh) body.write(c, 0, c.length);
        }
        byte[] pool = pool(s);
        ByteArrayOutputStream r = new ByteArrayOutputStream();
        w16(r, 3);
        w16(r, 8);
        w32(r, 8 + pool.length + body.size());
        r.write(pool, 0, pool.length);
        r.write(body.toByteArray(), 0, body.size());
        return r.toByteArray();
    }

    private static byte[] pool(List<String> s) throws Exception {
        ByteArrayOutputStream d = new ByteArrayOutputStream();
        int[] off = new int[s.size()];
        for (int i = 0; i < s.size(); i++) {
            off[i] = d.size();
            byte[] u = s.get(i).getBytes("UTF-8");
            len8(d, s.get(i).length());
            len8(d, u.length);
            d.write(u, 0, u.length);
            d.write(0);
        }
        while (d.size() % 4 != 0) d.write(0);
        int start = 28 + 4 * s.size();
        ByteArrayOutputStream r = new ByteArrayOutputStream();
        w16(r, 1); w16(r, 28); w32(r, start + d.size()); w32(r, s.size()); w32(r, 0); w32(r, 0x100); w32(r, start); w32(r, 0);
        for (int x : off) w32(r, x);
        r.write(d.toByteArray(), 0, d.size());
        return r.toByteArray();
    }

    private static void len8(ByteArrayOutputStream o, int n) {
        if (n > 0x7f) {
            o.write((n >> 8) | 0x80);
            o.write(n & 0xff);
        } else {
            o.write(n);
        }
    }

    private static int l8(byte[] b, int[] p) {
        int x = b[p[0]++] & 0xff;
        if ((x & 0x80) != 0) x = ((x & 0x7f) << 8) | (b[p[0]++] & 0xff);
        return x;
    }

    private static String str(byte[] b, int o, boolean u8) throws Exception {
        if (u8) {
            int[] p = {o};
            l8(b, p);
            int n = l8(b, p);
            return new String(b, p[0], n, "UTF-8");
        }
        int n = Zip.u16(b, o);
        o += 2;
        if ((n & 0x8000) != 0) {
            n = ((n & 0x7fff) << 16) | Zip.u16(b, o);
            o += 2;
        }
        return new String(b, o, n * 2, "UTF-16LE");
    }

    private static void w16(ByteArrayOutputStream o, int v) {
        o.write(v);
        o.write(v >> 8);
    }

    private static void w32(ByteArrayOutputStream o, int v) {
        w16(o, v);
        w16(o, v >> 16);
    }

    private static void w32(byte[] d, int p, int v) {
        d[p] = (byte) v;
        d[p + 1] = (byte) (v >> 8);
        d[p + 2] = (byte) (v >> 16);
        d[p + 3] = (byte) (v >> 24);
    }
}
