package com.selfpatch.app.hot;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/** APK zip reader (raw entry copy) and writer: 4-byte aligned stored entries, APK Signature Scheme v2. */
final class Zip {
    static final class E {
        String name;
        int flags, method, time, date;
        long crc, csize, usize, lho;
    }

    private final RandomAccessFile f;
    final List<E> list = new ArrayList<E>();
    private final Map<String, E> map = new HashMap<String, E>();

    private Zip(RandomAccessFile f) {
        this.f = f;
    }

    static int u16(byte[] b, int o) { return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8); }
    static int i32(byte[] b, int o) { return u16(b, o) | (u16(b, o + 2) << 16); }

    static byte[] le(long v, int n) {
        byte[] r = new byte[n];
        for (int i = 0; i < n; i++) r[i] = (byte) (v >>> (8 * i));
        return r;
    }

    static byte[] cat(byte[]... a) {
        int n = 0;
        for (byte[] x : a) n += x.length;
        byte[] r = new byte[n];
        int o = 0;
        for (byte[] x : a) {
            System.arraycopy(x, 0, r, o, x.length);
            o += x.length;
        }
        return r;
    }

    static byte[] lp(byte[] b) { return cat(le(b.length, 4), b); }

    static Zip open(File file) throws IOException {
        Zip z = new Zip(new RandomAccessFile(file, "r"));
        long len = z.f.length();
        int tail = (int) Math.min(len, 70000);
        byte[] t = new byte[tail];
        z.f.seek(len - tail);
        z.f.readFully(t);
        int e = -1;
        for (int i = tail - 22; i >= 0; i--) {
            if (i32(t, i) == 0x06054b50) {
                e = i;
                break;
            }
        }
        if (e < 0) throw new IOException("no zip end record in " + file);
        int n = u16(t, e + 10);
        long cdSize = i32(t, e + 12) & 0xffffffffL;
        long cdOff = i32(t, e + 16) & 0xffffffffL;
        byte[] cd = new byte[(int) cdSize];
        z.f.seek(cdOff);
        z.f.readFully(cd);
        int p = 0;
        for (int i = 0; i < n; i++) {
            if (i32(cd, p) != 0x02014b50) throw new IOException("bad central directory");
            E x = new E();
            x.flags = u16(cd, p + 8);
            x.method = u16(cd, p + 10);
            x.time = u16(cd, p + 12);
            x.date = u16(cd, p + 14);
            x.crc = i32(cd, p + 16) & 0xffffffffL;
            x.csize = i32(cd, p + 20) & 0xffffffffL;
            x.usize = i32(cd, p + 24) & 0xffffffffL;
            int nl = u16(cd, p + 28);
            int el = u16(cd, p + 30);
            int cl = u16(cd, p + 32);
            x.lho = i32(cd, p + 42) & 0xffffffffL;
            x.name = new String(cd, p + 46, nl, "UTF-8");
            z.list.add(x);
            z.map.put(x.name, x);
            p += 46 + nl + el + cl;
        }
        return z;
    }

    boolean has(String n) { return map.containsKey(n); }

    private long dataOff(E e) throws IOException {
        byte[] h = new byte[30];
        f.seek(e.lho);
        f.readFully(h);
        return e.lho + 30 + u16(h, 26) + u16(h, 28);
    }

    byte[] read(String name) throws IOException {
        E e = map.get(name);
        if (e == null) return null;
        byte[] raw = new byte[(int) e.csize];
        f.seek(dataOff(e));
        f.readFully(raw);
        if (e.method == 0) return raw;
        Inflater inf = new Inflater(true);
        inf.setInput(raw);
        byte[] out = new byte[(int) e.usize];
        int n = 0;
        try {
            while (n < out.length && !inf.finished()) {
                int r = inf.inflate(out, n, out.length - n);
                if (r == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                n += r;
            }
        } catch (java.util.zip.DataFormatException x) {
            throw new IOException(x);
        } finally {
            inf.end();
        }
        return out;
    }

    void pipe(E e, Writer w) throws IOException {
        f.seek(dataOff(e));
        byte[] buf = new byte[1 << 16];
        long left = e.csize;
        while (left > 0) {
            int n = f.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) throw new IOException("unexpected end of zip");
            w.out(buf, 0, n);
            left -= n;
        }
    }

    void close() {
        try {
            f.close();
        } catch (IOException ignored) {
        }
    }

    static final class Writer {
        private final OutputStream os;
        private long pos;
        private final List<E> cd = new ArrayList<E>();
        private final byte[] buf = new byte[1 << 20];
        private int bn;
        private final ByteArrayOutputStream digs = new ByteArrayOutputStream();
        private int chunks;

        Writer(OutputStream os) {
            this.os = os;
        }

        void out(byte[] b, int off, int len) throws IOException {
            os.write(b, off, len);
            pos += len;
            feed(b, off, len);
        }

        private void feed(byte[] b, int off, int len) {
            while (len > 0) {
                int n = Math.min(len, buf.length - bn);
                System.arraycopy(b, off, buf, bn, n);
                bn += n;
                off += n;
                len -= n;
                if (bn == buf.length) flush();
            }
        }

        private void flush() {
            if (bn == 0) return;
            try {
                MessageDigest m = MessageDigest.getInstance("SHA-256");
                m.update((byte) 0xa5);
                m.update(le(bn, 4));
                m.update(buf, 0, bn);
                byte[] d = m.digest();
                digs.write(d, 0, d.length);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            chunks++;
            bn = 0;
        }

        private void header(E e) throws IOException {
            byte[] nb = e.name.getBytes("UTF-8");
            int align = e.method == 0 ? (e.name.endsWith(".so") ? 4096 : 4) : 1;
            int hl = 30 + nb.length;
            int pad = align <= 1 ? 0 : (int) ((align - ((pos + hl) % align)) % align);
            if (pad > 0 && pad < 4) pad += align;
            byte[] ex = new byte[pad];
            if (pad > 0) {
                ex[0] = 0x35;
                ex[1] = (byte) 0xD9;
                ex[2] = (byte) ((pad - 4) & 0xff);
                ex[3] = (byte) ((pad - 4) >> 8);
            }
            e.lho = pos;
            byte[] h = cat(le(0x04034b50L, 4), le(20, 2), le(e.flags, 2), le(e.method, 2), le(e.time, 2), le(e.date, 2),
                le(e.crc, 4), le(e.csize, 4), le(e.usize, 4), le(nb.length, 2), le(pad, 2), nb, ex);
            out(h, 0, h.length);
            cd.add(e);
        }

        void copy(Zip z, E s, String name) throws IOException {
            E e = new E();
            e.name = name;
            e.flags = (s.flags & ~8) | (name.getBytes("UTF-8").length == name.length() ? 0 : 0x800);
            e.method = s.method;
            e.time = s.time;
            e.date = s.date;
            e.crc = s.crc;
            e.csize = s.csize;
            e.usize = s.usize;
            header(e);
            z.pipe(s, this);
        }

        void add(String name, byte[] data, boolean store) throws IOException {
            E e = new E();
            e.name = name;
            e.flags = name.getBytes("UTF-8").length == name.length() ? 0 : 0x800;
            e.date = 0x5C21;
            e.usize = data.length;
            CRC32 c = new CRC32();
            c.update(data);
            e.crc = c.getValue();
            byte[] body = data;
            if (!store) {
                Deflater d = new Deflater(6, true);
                d.setInput(data);
                d.finish();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] t = new byte[1 << 14];
                while (!d.finished()) {
                    int n = d.deflate(t);
                    bo.write(t, 0, n);
                }
                d.end();
                if (bo.size() < data.length) {
                    body = bo.toByteArray();
                    e.method = 8;
                }
            }
            e.csize = body.length;
            header(e);
            out(body, 0, body.length);
        }

        /** Writes signing block, central directory and end record; closes the stream. */
        void finish(PrivateKey key, X509Certificate cert) throws Exception {
            flush();
            long cdOff = pos;
            ByteArrayOutputStream cb = new ByteArrayOutputStream();
            for (E e : cd) {
                byte[] nb = e.name.getBytes("UTF-8");
                byte[] r = cat(le(0x02014b50L, 4), le(20, 2), le(20, 2), le(e.flags, 2), le(e.method, 2), le(e.time, 2), le(e.date, 2),
                    le(e.crc, 4), le(e.csize, 4), le(e.usize, 4), le(nb.length, 2), le(0, 2), le(0, 2), le(0, 2), le(0, 2), le(0, 4), le(e.lho, 4), nb);
                cb.write(r, 0, r.length);
            }
            byte[] cdb = cb.toByteArray();
            feed(cdb, 0, cdb.length);
            flush();
            byte[] eocd = cat(le(0x06054b50L, 4), le(0, 2), le(0, 2), le(cd.size(), 2), le(cd.size(), 2), le(cdb.length, 4), le(cdOff, 4), le(0, 2));
            feed(eocd, 0, eocd.length);
            flush();
            MessageDigest m = MessageDigest.getInstance("SHA-256");
            m.update((byte) 0x5a);
            m.update(le(chunks, 4));
            m.update(digs.toByteArray());
            byte[] top = m.digest();

            String ka = key.getAlgorithm();
            int id;
            String sa;
            if ("RSA".equals(ka)) {
                id = 0x0103;
                sa = "SHA256withRSA";
            } else if ("EC".equals(ka)) {
                id = 0x0201;
                sa = "SHA256withECDSA";
            } else {
                throw new IOException("unsupported signing key type " + ka);
            }
            byte[] signed = cat(lp(lp(cat(le(id, 4), lp(top)))), lp(lp(cert.getEncoded())), lp(new byte[0]));
            Signature sg = Signature.getInstance(sa);
            sg.initSign(key);
            sg.update(signed);
            byte[] sig = sg.sign();
            byte[] signer = cat(lp(signed), lp(lp(cat(le(id, 4), lp(sig)))), lp(cert.getPublicKey().getEncoded()));
            byte[] value = lp(lp(signer));
            byte[] pair = cat(le(value.length + 4, 8), le(0x7109871aL, 4), value);
            byte[] block = cat(le(pair.length + 24, 8), pair, le(pair.length + 24, 8), "APK Sig Block 42".getBytes("US-ASCII"));
            os.write(block);
            os.write(cdb);
            os.write(cat(le(0x06054b50L, 4), le(0, 2), le(0, 2), le(cd.size(), 2), le(cd.size(), 2), le(cdb.length, 4), le(cdOff + block.length, 4), le(0, 2)));
            os.close();
        }
    }
}
