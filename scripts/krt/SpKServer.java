import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Warm Kotlin compile server (runs inside the bundled JDK as shell uid). Protocol: see KotlinRt.java. */
public final class SpKServer {
    private static String token;
    private static String base;
    private static volatile long last = System.currentTimeMillis();
    private static final AtomicInteger active = new AtomicInteger();
    private static final long IDLE_MS = 20L * 60L * 1000L;

    public static void main(String[] a) throws Exception {
        int port = Integer.parseInt(a[0]);
        token = a[1];
        base = a[2];
        ServerSocket ss = new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"));
        Files.write(new File(base, "pid").toPath(), String.valueOf(ProcessHandle.current().pid()).getBytes("UTF-8"));
        System.out.println("SpKServer up on " + port);
        Thread w = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(30000L);
                } catch (InterruptedException e) {
                    return;
                }
                if (active.get() == 0 && System.currentTimeMillis() - last > IDLE_MS) {
                    new File(base, "pid").delete();
                    Runtime.getRuntime().halt(0);
                }
            }
        });
        w.setDaemon(true);
        w.start();
        while (true) {
            final Socket s = ss.accept();
            Thread t = new Thread(null, () -> serve(s), "sp-conn", 256L << 20);
            t.setDaemon(true);
            t.start();
        }
    }

    private static void serve(Socket s) {
        active.incrementAndGet();
        try {
            s.setSoTimeout(600000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 16));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 1 << 16));
            if (!"SPK1".equals(in.readUTF()) || !token.equals(in.readUTF())) return;
            String op = in.readUTF();
            if (op.equals("ping")) {
                out.writeUTF("PONG");
                out.flush();
            } else if (op.equals("compile")) {
                compile(in, out);
            }
        } catch (Throwable t) {
            System.out.println("conn error: " + t);
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
            last = System.currentTimeMillis();
            active.decrementAndGet();
        }
    }

    private static synchronized void compile(DataInputStream in, DataOutputStream out) throws Exception {
        long t0 = System.currentTimeMillis();
        File libs = new File(base, "libs");
        libs.mkdirs();
        int nl = in.readInt();
        String[] names = new String[nl];
        List<String> need = new ArrayList<>();
        for (int i = 0; i < nl; i++) {
            names[i] = new File(in.readUTF()).getName();
            long size = in.readLong();
            File f = new File(libs, names[i]);
            if (!f.isFile() || f.length() != size) need.add(names[i]);
        }
        out.writeInt(need.size());
        for (String n : need) out.writeUTF(n);
        out.flush();
        byte[] buf = new byte[1 << 16];
        for (String n : need) {
            long left = in.readLong();
            File f = new File(libs, n);
            File tmp = new File(libs, n + ".tmp");
            FileOutputStream fo = new FileOutputStream(tmp);
            try {
                while (left > 0) {
                    int k = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (k < 0) throw new EOFException();
                    fo.write(buf, 0, k);
                    left -= k;
                }
            } finally {
                fo.close();
            }
            f.delete();
            tmp.renameTo(f);
        }

        File w = new File(base, "w");
        File src = new File(w, "src");
        File cls = new File(w, "out");
        del(src);
        del(cls);
        src.mkdirs();
        cls.mkdirs();
        String root = src.getCanonicalPath() + File.separator;
        int ns = in.readInt();
        List<String> kt = new ArrayList<>();
        for (int i = 0; i < ns; i++) {
            String rel = in.readUTF();
            int len = in.readInt();
            byte[] d = new byte[len];
            in.readFully(d);
            File f = new File(src, rel);
            if (!f.getCanonicalPath().startsWith(root)) continue;
            f.getParentFile().mkdirs();
            Files.write(f.toPath(), d);
            if (rel.endsWith(".kt")) kt.add(f.getPath());
        }

        StringBuilder cp = new StringBuilder();
        boolean std = false;
        for (String n : names) {
            if (cp.length() > 0) cp.append(':');
            cp.append(new File(libs, n).getPath());
            if (n.contains("kotlin-stdlib")) std = true;
        }
        if (!std) cp.append(':').append(base).append("/kotlinc/lib/kotlin-stdlib.jar");

        List<String> args = new ArrayList<>();
        args.add("-no-stdlib");
        args.add("-no-reflect");
        args.add("-no-jdk");
        args.add("-jvm-target");
        args.add("1.8");
        args.add("-module-name");
        args.add("sphot");
        args.add("-nowarn");
        args.add("-Xjava-source-roots=" + src.getPath());
        args.add("-classpath");
        args.add(cp.toString());
        args.add("-d");
        args.add(cls.getPath());
        args.addAll(kt);

        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(bo, true, "UTF-8");
        String status;
        try {
            Class<?> c = Class.forName("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler");
            Object comp = c.getDeclaredConstructor().newInstance();
            Method m = c.getMethod("exec", PrintStream.class, String[].class);
            status = String.valueOf(m.invoke(comp, ps, (Object) args.toArray(new String[0])));
        } catch (InvocationTargetException e) {
            e.getCause().printStackTrace(ps);
            status = "INTERNAL_ERROR";
        } catch (Throwable e) {
            e.printStackTrace(ps);
            status = "INTERNAL_ERROR";
        }
        ps.flush();
        String log = bo.toString("UTF-8").replace(src.getPath() + "/", "").replaceAll("(?m)^src/", "");
        if (log.length() > 15000) log = log.substring(0, 15000) + "\n...";

        if (!status.equals("OK")) {
            out.writeUTF(status);
            out.writeUTF(log);
            out.flush();
            System.out.println("compile " + status + " in " + (System.currentTimeMillis() - t0) + "ms");
            return;
        }
        List<File> cl = new ArrayList<>();
        walk(cls, cl);
        out.writeUTF("OK");
        out.writeUTF(log);
        out.writeInt(cl.size());
        int cut = cls.getPath().length() + 1;
        for (File f : cl) {
            byte[] d = Files.readAllBytes(f.toPath());
            out.writeUTF(f.getPath().substring(cut));
            out.writeInt(d.length);
            out.write(d);
        }
        out.flush();
        System.out.println("compile OK " + cl.size() + " classes in " + (System.currentTimeMillis() - t0) + "ms");
    }

    private static void walk(File d, List<File> out) {
        File[] fs = d.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) walk(f, out);
            else if (f.getName().endsWith(".class")) out.add(f);
        }
    }

    private static void del(File f) {
        if (!f.exists()) return;
        File[] k = f.listFiles();
        if (k != null) for (File c : k) del(c);
        f.delete();
    }
}
