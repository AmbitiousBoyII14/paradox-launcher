package com.paradox.guest;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Clean-room Milestone 4 Guest ART DEX Runtime & Multi-App Sandbox Host.
 * Compiled via javac + Android SDK d8 into assets/paradox_guest.jar (classes.dex),
 * extracted read-only (0444) to <guest_rootfs>/system/framework/paradox_guest.jar,
 * and executed directly by Android 14's /apex/com.android.art/bin/dalvikvm64
 * inside Paradox VM's rootless ptrace container.
 */
public final class GuestArtRuntime {

    private static Map<String, String> readGuestProps() {
        Map<String, String> map = new LinkedHashMap<>();
        String[] paths = new String[] { "/system/build.prop", "/data/property/props.conf" };
        for (String p : paths) {
            File f = new File(p);
            if (!f.isFile()) continue;
            try (BufferedReader br = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    int eq = line.indexOf('=');
                    if (eq > 0) {
                        map.put(line.substring(0, eq), line.substring(eq + 1));
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return map;
    }

    private static String sha256Hex(String input) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(input.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            int v = b & 0xFF;
            if (v < 16) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    private static int countPrimes(int limit) {
        boolean[] composite = new boolean[limit + 1];
        int count = 0;
        for (int i = 2; i <= limit; i++) {
            if (!composite[i]) {
                count++;
                if ((long) i * i <= limit) {
                    for (int j = i * i; j <= limit; j += i) {
                        composite[j] = true;
                    }
                }
            }
        }
        return count;
    }

    // Minimal recursive-descent scientific expression parser for Guest Calculator App
    private static final class ExprParser {
        private final String s;
        private int pos = 0;

        ExprParser(String expr) {
            this.s = expr.replace(" ", "");
        }

        double parse() {
            double v = parseAddSub();
            if (pos != s.length()) throw new IllegalArgumentException("Unexpected char at " + pos);
            return v;
        }

        private double parseAddSub() {
            double v = parseMulDiv();
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == '+') { pos++; v += parseMulDiv(); }
                else if (c == '-') { pos++; v -= parseMulDiv(); }
                else break;
            }
            return v;
        }

        private double parseMulDiv() {
            double v = parsePow();
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == '*') { pos++; v *= parsePow(); }
                else if (c == '/') { pos++; v /= parsePow(); }
                else break;
            }
            return v;
        }

        private double parsePow() {
            double base = parseUnary();
            if (pos < s.length() && s.charAt(pos) == '^') {
                pos++;
                return Math.pow(base, parsePow());
            }
            return base;
        }

        private double parseUnary() {
            if (pos < s.length() && s.charAt(pos) == '+') { pos++; return parseUnary(); }
            if (pos < s.length() && s.charAt(pos) == '-') { pos++; return -parseUnary(); }
            return parsePrimary();
        }

        private double parsePrimary() {
            if (pos < s.length() && s.charAt(pos) == '(') {
                pos++;
                double v = parseAddSub();
                if (pos >= s.length() || s.charAt(pos) != ')') throw new IllegalArgumentException("Missing ')'");
                pos++;
                return v;
            }
            int start = pos;
            if (pos < s.length() && Character.isLetter(s.charAt(pos))) {
                while (pos < s.length() && Character.isLetter(s.charAt(pos))) pos++;
                String fn = s.substring(start, pos).toLowerCase();
                if ("pi".equals(fn)) return Math.PI;
                if ("e".equals(fn)) return Math.E;
                if (pos < s.length() && s.charAt(pos) == '(') {
                    pos++;
                    double arg = parseAddSub();
                    if (pos >= s.length() || s.charAt(pos) != ')') throw new IllegalArgumentException("Missing ')'");
                    pos++;
                    if ("sqrt".equals(fn)) return Math.sqrt(arg);
                    if ("sin".equals(fn)) return Math.sin(arg);
                    if ("cos".equals(fn)) return Math.cos(arg);
                    if ("abs".equals(fn)) return Math.abs(arg);
                    if ("log".equals(fn)) return Math.log(arg);
                }
                throw new IllegalArgumentException("Unknown symbol: " + fn);
            }
            while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) pos++;
            if (pos == start) throw new IllegalArgumentException("Expected number at " + pos);
            return Double.parseDouble(s.substring(start, pos));
        }
    }

    private static void runCalcApp(String[] args, int offset) {
        String expr = "(2026 * 4) + sqrt(144) - (3 ^ 2)";
        if (args.length > offset) {
            StringBuilder sb = new StringBuilder();
            for (int i = offset; i < args.length; i++) {
                if (i > offset) sb.append(' ');
                sb.append(args[i]);
            }
            if (sb.length() > 0) expr = sb.toString();
        }
        double result = new ExprParser(expr).parse();
        String formatted = (Math.floor(result) == result && Math.abs(result) < 1e15)
            ? Long.toString((long) result)
            : String.format("%.6f", result);
        System.out.println("APP_CALC_OK pkg=com.paradox.guest.calc");
        System.out.println("expr=" + expr);
        System.out.println("result=" + formatted);
        System.out.println("vm=" + System.getProperty("java.vm.name", "ART") + " arch=" + System.getProperty("os.arch", "unknown"));
    }

    private static void runBenchApp() throws Exception {
        long t0 = System.nanoTime();
        int primes = countPrimes(50000); // 5133 primes <= 50000
        long t1 = System.nanoTime();

        String h = "paradox-m4-bench";
        for (int i = 0; i < 256; i++) {
            h = sha256Hex(h + "-" + i);
        }
        long t2 = System.nanoTime();

        int[] arr = new int[4096];
        int seed = 0x50584D34;
        for (int i = 0; i < arr.length; i++) {
            seed = seed * 1664525 + 1013904223;
            arr[i] = seed;
        }
        Arrays.sort(arr);
        long t3 = System.nanoTime();

        long sieveMs = Math.max(1L, (t1 - t0) / 1_000_000L);
        long shaMs = Math.max(1L, (t2 - t1) / 1_000_000L);
        long sortMs = Math.max(1L, (t3 - t2) / 1_000_000L);
        long totalMs = Math.max(1L, (t3 - t0) / 1_000_000L);

        System.out.println("ART_BENCH_OK pkg=com.paradox.guest.bench primes=" + primes +
            " sieve_ms=" + sieveMs + " sha256x256_ms=" + shaMs + " sort4k_ms=" + sortMs +
            " total_ms=" + totalMs + " sha256=" + h.substring(0, 16) +
            " sorted_min=" + arr[0]);
    }

    private static void runSysInfoApp(Map<String, String> props) {
        Runtime rt = Runtime.getRuntime();
        long maxMb = rt.maxMemory() / (1024L * 1024L);
        long usedKb = (rt.totalMemory() - rt.freeMemory()) / 1024L;
        boolean binderDev = new File("/dev/binder").exists();
        boolean fbDev = new File("/dev/graphics/fb0").exists() || new File("/dev/paradox_fb").exists();

        int pkgCount = 0;
        File pkgList = new File("/data/system/packages.list");
        if (pkgList.isFile()) {
            try (BufferedReader br = new BufferedReader(new FileReader(pkgList))) {
                while (br.readLine() != null) pkgCount++;
            } catch (Exception ignored) {
            }
        }

        System.out.println("APP_SYSINFO_OK pkg=com.paradox.guest.sysinfo");
        System.out.println("model=" + props.getOrDefault("ro.product.model", "Paradox VM") +
            " display=" + props.getOrDefault("ro.build.display.id", "ParadoxOS-14-M4") +
            " sdk=" + props.getOrDefault("ro.build.version.sdk", "34"));
        System.out.println("vm=" + System.getProperty("java.vm.name", "ART") + " " +
            System.getProperty("java.vm.version", "0") +
            " arch=" + System.getProperty("os.arch", "unknown") +
            " cpus=" + rt.availableProcessors());
        System.out.println("heap_used_kb=" + usedKb + " heap_max_mb=" + maxMb +
            " binder_dev=" + binderDev + " fb_dev=" + fbDev + " guest_pkgs=" + pkgCount);
    }

    private static void runNotesApp(String[] args, int offset) throws Exception {
        String sub = (args.length > offset) ? args[offset] : "read";
        File dir = new File("/data/data/com.paradox.guest.notes/files");
        if (!dir.exists()) dir.mkdirs();
        File notesFile = new File(dir, "notes.txt");

        if ("clear".equals(sub)) {
            if (notesFile.exists()) notesFile.delete();
            System.out.println("APP_NOTES_OK action=clear path=" + notesFile.getAbsolutePath());
            return;
        }
        if ("add".equals(sub) && args.length > offset + 1) {
            StringBuilder line = new StringBuilder();
            for (int i = offset + 1; i < args.length; i++) {
                if (i > offset + 1) line.append(' ');
                line.append(args[i]);
            }
            try (BufferedWriter bw = new BufferedWriter(new FileWriter(notesFile, true))) {
                bw.write(line.toString());
                bw.newLine();
            }
        } else if (!notesFile.exists()) {
            try (BufferedWriter bw = new BufferedWriter(new FileWriter(notesFile, false))) {
                bw.write("Paradox VM Milestone 4 Isolated App Sandbox Active");
                bw.newLine();
            }
        }

        List<String> lines = new ArrayList<>();
        if (notesFile.isFile()) {
            try (BufferedReader br = new BufferedReader(new FileReader(notesFile))) {
                String l;
                while ((l = br.readLine()) != null) {
                    if (!l.trim().isEmpty()) lines.add(l);
                }
            }
        }
        System.out.println("APP_NOTES_OK pkg=com.paradox.guest.notes count=" + lines.size() +
            " path=" + notesFile.getAbsolutePath());
        int start = Math.max(0, lines.size() - 8);
        for (int i = start; i < lines.size(); i++) {
            System.out.println("  [" + (i + 1) + "] " + lines.get(i));
        }
    }

    // =========================================================================
    // Milestone 5: Clean-Room Binary DEX Parser & Real PathClassLoader Execution
    // =========================================================================
    private static int readLeInt(byte[] b, int off) {
        return (b[off] & 0xFF)
            | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16)
            | ((b[off + 3] & 0xFF) << 24);
    }

    private static String readDexString(byte[] dex, int stringIdsOff, int idx) {
        int idPos = stringIdsOff + idx * 4;
        if (idPos < 0 || idPos + 4 > dex.length) return "";
        int dataOff = readLeInt(dex, idPos);
        if (dataOff < 0 || dataOff >= dex.length) return "";
        int p = dataOff;
        // Skip ULEB128 utf16_size
        for (int k = 0; k < 5 && p < dex.length; k++) {
            int bv = dex[p++] & 0xFF;
            if ((bv & 0x80) == 0) break;
        }
        int start = p;
        while (p < dex.length && dex[p] != 0) p++;
        try {
            return new String(dex, start, p - start, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static List<String> parseDexClasses(byte[] dex, int maxOut) {
        List<String> classes = new ArrayList<>();
        if (dex == null || dex.length < 112) return classes;
        if (dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x' || dex[3] != '\n') return classes;
        int stringIdsSize = readLeInt(dex, 56);
        int stringIdsOff = readLeInt(dex, 60);
        int typeIdsSize = readLeInt(dex, 64);
        int typeIdsOff = readLeInt(dex, 68);
        int classDefsSize = readLeInt(dex, 96);
        int classDefsOff = readLeInt(dex, 100);
        if (classDefsSize <= 0 || classDefsOff <= 0 || typeIdsOff <= 0 || stringIdsOff <= 0) return classes;

        int limit = Math.min(classDefsSize, maxOut);
        for (int i = 0; i < limit; i++) {
            int defOff = classDefsOff + i * 32;
            if (defOff + 4 > dex.length) break;
            int classTypeIdx = readLeInt(dex, defOff);
            if (classTypeIdx < 0 || classTypeIdx >= typeIdsSize) continue;
            int typePos = typeIdsOff + classTypeIdx * 4;
            if (typePos + 4 > dex.length) continue;
            int descStrIdx = readLeInt(dex, typePos);
            if (descStrIdx < 0 || descStrIdx >= stringIdsSize) continue;
            String desc = readDexString(dex, stringIdsOff, descStrIdx);
            if (desc.startsWith("L") && desc.endsWith(";") && desc.length() > 2) {
                classes.add(desc.substring(1, desc.length() - 1).replace('/', '.'));
            }
        }
        return classes;
    }

    private static byte[] readAllBytes(InputStream is, int maxBytes) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int total = 0;
        int n;
        while ((n = is.read(buf)) > 0) {
            int take = Math.min(n, maxBytes - total);
            bos.write(buf, 0, take);
            total += take;
            if (total >= maxBytes) break;
        }
        return bos.toByteArray();
    }

    private static void runExternalApk(String[] args, int offset) throws Exception {
        if (args.length <= offset) {
            System.err.println("Usage: art-run --apk <path/to/base.apk> [MainClass|--exec] [args...]");
            System.exit(2);
        }
        File apkFile = new File(args[offset]);
        if (!apkFile.isFile()) {
            System.err.println("APK_NOT_FOUND: " + apkFile.getAbsolutePath());
            System.exit(3);
        }

        int dexCount = 0;
        int entryCount = 0;
        boolean hasManifest = false;
        Set<String> abis = new LinkedHashSet<>();
        List<String> discoveredClasses = new ArrayList<>();
        int totalDexClasses = 0;

        try (ZipFile zf = new ZipFile(apkFile)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                entryCount++;
                String n = e.getName();
                if ("AndroidManifest.xml".equals(n)) hasManifest = true;
                if (n.endsWith(".dex") && !n.contains("/")) {
                    dexCount++;
                    if ("classes.dex".equals(n)) {
                        try (InputStream is = zf.getInputStream(e)) {
                            byte[] dexBytes = readAllBytes(is, 16 * 1024 * 1024);
                            if (dexBytes.length >= 104) {
                                totalDexClasses = readLeInt(dexBytes, 96);
                            }
                            discoveredClasses = parseDexClasses(dexBytes, 256);
                        } catch (Throwable ignored) {
                        }
                    }
                }
                if (n.startsWith("lib/") && n.endsWith(".so")) {
                    String[] parts = n.split("/");
                    if (parts.length >= 3) abis.add(parts[1]);
                }
            }
        }

        System.out.println("APK_INSPECT_OK file=" + apkFile.getAbsolutePath() +
            " size=" + apkFile.length() + " entries=" + entryCount +
            " dex=" + dexCount + " manifest=" + hasManifest +
            " classes=" + totalDexClasses +
            " abis=" + (abis.isEmpty() ? "dex-only" : String.join(",", abis)));

        // Instantiate real Android 14 ART dalvik.system.PathClassLoader (with lib/arm64 if extracted)
        String libDirPath = null;
        File parentDir = apkFile.getParentFile();
        if (parentDir != null) {
            File armLib = new File(parentDir, "lib/arm64");
            if (armLib.isDirectory()) libDirPath = armLib.getAbsolutePath();
        }
        String loaderName = "URLClassLoader";
        ClassLoader cl;
        try {
            Class<?> pcl = Class.forName("dalvik.system.PathClassLoader");
            loaderName = pcl.getName();
            if (libDirPath != null) {
                Constructor<?> c3 = pcl.getConstructor(String.class, String.class, ClassLoader.class);
                cl = (ClassLoader) c3.newInstance(apkFile.getAbsolutePath(), libDirPath, GuestArtRuntime.class.getClassLoader());
            } else {
                Constructor<?> c2 = pcl.getConstructor(String.class, ClassLoader.class);
                cl = (ClassLoader) c2.newInstance(apkFile.getAbsolutePath(), GuestArtRuntime.class.getClassLoader());
            }
        } catch (Throwable t) {
            cl = new java.net.URLClassLoader(
                new java.net.URL[] { apkFile.toURI().toURL() },
                GuestArtRuntime.class.getClassLoader());
        }

        String explicitMain = null;
        int forwardStart = offset + 1;
        if (args.length > offset + 1 && !"--exec".equals(args[offset + 1])) {
            explicitMain = args[offset + 1];
            forwardStart = offset + 2;
        } else if (args.length > offset + 1 && "--exec".equals(args[offset + 1])) {
            forwardStart = offset + 2;
        }
        String[] forwarded = new String[Math.max(0, args.length - forwardStart)];
        for (int i = 0; i < forwarded.length; i++) forwarded[i] = args[forwardStart + i];

        // Choose candidate classes to load via PathClassLoader (prioritize app classes over library classes)
        List<String> candidates = new ArrayList<>();
        if (explicitMain != null) {
            candidates.add(explicitMain);
        } else {
            for (String cn : discoveredClasses) {
                if (!cn.contains("$") && !cn.startsWith("androidx.") && !cn.startsWith("kotlin.") &&
                    !cn.startsWith("kotlinx.") && !cn.startsWith("android.support.") && !cn.startsWith("okhttp3.")) {
                    candidates.add(cn);
                }
            }
            for (String cn : discoveredClasses) {
                if (!cn.contains("$") && !candidates.contains(cn)) {
                    candidates.add(cn);
                }
                if (candidates.size() >= 12) break;
            }
        }

        String firstLoadedName = null;
        int firstLoadedMethods = 0;
        String firstLoadedSuper = "";
        Class<?> runnableMainClass = null;
        Method runnableMainMethod = null;

        int tried = 0;
        for (String cn : candidates) {
            if (tried++ >= 16) break;
            try {
                Class<?> loaded = cl.loadClass(cn);
                if (firstLoadedName == null) {
                    firstLoadedName = loaded.getName();
                    firstLoadedMethods = loaded.getDeclaredMethods().length;
                    firstLoadedSuper = (loaded.getSuperclass() != null) ? loaded.getSuperclass().getSimpleName() : "Object";
                }
                try {
                    Method mm = loaded.getDeclaredMethod("main", String[].class);
                    if (java.lang.reflect.Modifier.isStatic(mm.getModifiers()) &&
                        java.lang.reflect.Modifier.isPublic(mm.getModifiers())) {
                        runnableMainClass = loaded;
                        runnableMainMethod = mm;
                        break;
                    }
                } catch (NoSuchMethodException ignored) {
                }
            } catch (Throwable ignored) {
                // Skip Android framework subclasses that reference unavailable host android.* APIs
            }
        }

        if (firstLoadedName != null) {
            System.out.println("APK_DEX_LOAD_OK loader=" + loaderName +
                " loaded=" + firstLoadedName +
                " methods=" + firstLoadedMethods +
                " super=" + firstLoadedSuper);
        } else if (!discoveredClasses.isEmpty()) {
            System.out.println("APK_DEX_PARSED loader=" + loaderName +
                " sample_class=" + discoveredClasses.get(0) +
                " total=" + totalDexClasses);
        }

        if (runnableMainClass != null && runnableMainMethod != null) {
            System.out.println("APK_MAIN_EXEC_START class=" + runnableMainClass.getName());
            runnableMainMethod.invoke(null, (Object) forwarded);
            System.out.println("APK_MAIN_EXEC_OK class=" + runnableMainClass.getName());
        }
    }

    // =========================================================================
    // Milestone 5: Pure-Java Zero-JNI Graphical Surface Canvas (/dev/paradox_surface)
    // Shared zero-copy via FileChannel.map(READ_WRITE) with SurfaceFlinger!
    // =========================================================================
    private static final int SURF_MAGIC = 0x50585346;
    private static final int SURF_W = 540;
    private static final int SURF_H = 850;
    private static final int SURF_PIX_OFF = 4096;
    private static final int SURF_FILE_SZ = SURF_PIX_OFF + SURF_W * SURF_H * 4;
    private static final int SEV_TOUCH_DOWN = 1;
    private static final int SEV_KEY_BACK = 4;
    private static final int SEV_KEY_CHAR = 7;

    // Extra 5x7 glyphs beyond ASCII 95 (fixes '|' rendering as '?' on real hardware!)
    private static final byte[] GLYPH_PIPE   = new byte[] { 0x00, 0x00, 0x7F, 0x00, 0x00 };
    private static final byte[] GLYPH_LBRACE = new byte[] { 0x00, 0x08, 0x36, 0x41, 0x00 };
    private static final byte[] GLYPH_RBRACE = new byte[] { 0x00, 0x41, 0x36, 0x08, 0x00 };
    private static final byte[] GLYPH_TILDE  = new byte[] { 0x08, 0x04, 0x08, 0x10, 0x08 };

    private static final byte[][] FONT_5X7 = new byte[][] {
        {0x00,0x00,0x00,0x00,0x00}, {0x00,0x00,0x5F,0x00,0x00}, {0x00,0x07,0x00,0x07,0x00}, {0x14,0x7F,0x14,0x7F,0x14},
        {0x24,0x2A,0x7F,0x2A,0x12}, {0x23,0x13,0x08,0x64,0x62}, {0x36,0x49,0x55,0x22,0x50}, {0x00,0x05,0x03,0x00,0x00},
        {0x00,0x1C,0x22,0x41,0x00}, {0x00,0x41,0x22,0x1C,0x00}, {0x14,0x08,0x3E,0x08,0x14}, {0x08,0x08,0x3E,0x08,0x08},
        {0x00,0x50,0x30,0x00,0x00}, {0x08,0x08,0x08,0x08,0x08}, {0x00,0x60,0x60,0x00,0x00}, {0x20,0x10,0x08,0x04,0x02},
        {0x3E,0x51,0x49,0x45,0x3E}, {0x00,0x42,0x7F,0x40,0x00}, {0x42,0x61,0x51,0x49,0x46}, {0x21,0x41,0x45,0x4B,0x31},
        {0x18,0x14,0x12,0x7F,0x10}, {0x27,0x45,0x45,0x45,0x39}, {0x3C,0x4A,0x49,0x49,0x30}, {0x01,0x71,0x09,0x05,0x03},
        {0x36,0x49,0x49,0x49,0x36}, {0x06,0x49,0x49,0x29,0x1E}, {0x00,0x36,0x36,0x00,0x00}, {0x00,0x56,0x36,0x00,0x00},
        {0x08,0x14,0x22,0x41,0x00}, {0x14,0x14,0x14,0x14,0x14}, {0x00,0x41,0x22,0x14,0x08}, {0x02,0x01,0x51,0x09,0x06},
        {0x32,0x49,0x79,0x41,0x3E}, {0x7E,0x11,0x11,0x11,0x7E}, {0x7F,0x49,0x49,0x49,0x36}, {0x3E,0x41,0x41,0x41,0x22},
        {0x7F,0x41,0x41,0x22,0x1C}, {0x7F,0x49,0x49,0x49,0x41}, {0x7F,0x09,0x09,0x09,0x01}, {0x3E,0x41,0x49,0x49,0x7A},
        {0x7F,0x08,0x08,0x08,0x7F}, {0x00,0x41,0x7F,0x41,0x00}, {0x20,0x40,0x41,0x3F,0x01}, {0x7F,0x08,0x14,0x22,0x41},
        {0x7F,0x40,0x40,0x40,0x40}, {0x7F,0x02,0x0C,0x02,0x7F}, {0x7F,0x04,0x08,0x10,0x7F}, {0x3E,0x41,0x41,0x41,0x3E},
        {0x7F,0x09,0x09,0x09,0x06}, {0x3E,0x41,0x51,0x21,0x5E}, {0x7F,0x09,0x19,0x29,0x46}, {0x46,0x49,0x49,0x49,0x31},
        {0x01,0x01,0x7F,0x01,0x01}, {0x3F,0x40,0x40,0x40,0x3F}, {0x1F,0x20,0x40,0x20,0x1F}, {0x3F,0x40,0x38,0x40,0x3F},
        {0x63,0x14,0x08,0x14,0x63}, {0x07,0x08,0x70,0x08,0x07}, {0x61,0x51,0x49,0x45,0x43}, {0x00,0x7F,0x41,0x41,0x00},
        {0x02,0x04,0x08,0x10,0x20}, {0x00,0x41,0x41,0x7F,0x00}, {0x04,0x02,0x01,0x02,0x04}, {0x40,0x40,0x40,0x40,0x40}
    };

    private static int rgba(int r, int g, int b) {
        return (0xFF << 24) | ((b & 0xFF) << 16) | ((g & 0xFF) << 8) | (r & 0xFF);
    }

    private static int getSelfPid() {
        try {
            String name = new File("/proc/self").getCanonicalFile().getName();
            return Integer.parseInt(name);
        } catch (Exception e) {
            return 1000;
        }
    }

    public static final class SurfaceCanvas {
        final RandomAccessFile raf;
        final MappedByteBuffer map;
        final int[] back = new int[SURF_W * SURF_H];
        int frameSeq = 0;
        int evReadIdx = 0;

        public SurfaceCanvas() throws Exception {
            File f = new File("/dev/paradox_surface");
            this.raf = new RandomAccessFile(f, "rw");
            if (raf.length() < SURF_FILE_SZ) raf.setLength(SURF_FILE_SZ);
            this.map = raf.getChannel().map(FileChannel.MapMode.READ_WRITE, 0, SURF_FILE_SZ);
            this.map.order(ByteOrder.LITTLE_ENDIAN);
            if (map.getInt(0) != SURF_MAGIC) {
                map.putInt(0, SURF_MAGIC);
                map.putInt(4, 1);
                map.putInt(8, SURF_W);
                map.putInt(12, SURF_H);
            }
            this.evReadIdx = map.getInt(32); // start from latest touch index
            map.putInt(36, this.evReadIdx);
        }

        public void claimWindow(String title) {
            byte[] tb = title.getBytes();
            for (int i = 0; i < 32; i++) {
                map.put(48 + i, (i < tb.length && i < 31) ? tb[i] : (byte) 0);
            }
            map.putInt(24, getSelfPid());
            map.putInt(40, 0); // clear shutdown_req
            map.putInt(16, 1); // active = 1
        }

        public void releaseWindow() {
            try {
                map.putInt(16, 0);
                map.putInt(40, 0);
                raf.close();
            } catch (Exception ignored) {
            }
        }

        public boolean shouldShutdown() {
            return map.getInt(40) != 0 || map.getInt(16) == 0;
        }

        public int[] pollEvent() {
            int wi = map.getInt(32);
            if (evReadIdx == wi) return null;
            int slot = evReadIdx & 15;
            int off = 112 + slot * 16;
            int type = map.getInt(off);
            int x = map.getInt(off + 4);
            int y = map.getInt(off + 8);
            evReadIdx++;
            map.putInt(36, evReadIdx);
            return new int[] { type, x, y };
        }

        public void clear(int color) {
            Arrays.fill(back, color);
        }

        public void fillRect(int x, int y, int w, int h, int color) {
            int x0 = Math.max(0, x);
            int y0 = Math.max(0, y);
            int x1 = Math.min(SURF_W, x + w);
            int y1 = Math.min(SURF_H, y + h);
            for (int yy = y0; yy < y1; yy++) {
                Arrays.fill(back, yy * SURF_W + x0, yy * SURF_W + x1, color);
            }
        }

        public void strokeRect(int x, int y, int w, int h, int t, int color) {
            fillRect(x, y, w, t, color);
            fillRect(x, y + h - t, w, t, color);
            fillRect(x, y, t, h, color);
            fillRect(x + w - t, y, t, h, color);
        }

        public int getBackPixel(int x, int y) {
            if (x < 0 || y < 0 || x >= SURF_W || y >= SURF_H) return 0;
            return back[y * SURF_W + x];
        }

        public void drawText(int x, int y, int scale, int color, String s) {
            if (s == null) return;
            int cx = x;
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                byte[] glyph;
                if (ch == '|') glyph = GLYPH_PIPE;
                else if (ch == '{') glyph = GLYPH_LBRACE;
                else if (ch == '}') glyph = GLYPH_RBRACE;
                else if (ch == '~') glyph = GLYPH_TILDE;
                else {
                    if (ch >= 'a' && ch <= 'z') ch = (char) (ch - 'a' + 'A');
                    if (ch < 32 || ch > 95) ch = '?';
                    glyph = FONT_5X7[ch - 32];
                }
                for (int col = 0; col < 5; col++) {
                    int bits = glyph[col] & 0xFF;
                    for (int row = 0; row < 7; row++) {
                        if ((bits & (1 << row)) != 0) {
                            fillRect(cx + col * scale, y + row * scale, scale, scale, color);
                        }
                    }
                }
                cx += 6 * scale;
                if (cx > SURF_W - 8) break;
            }
        }

        public void drawButton(int x, int y, int w, int h, int bg, int border, int fg, int scale, String label) {
            fillRect(x, y, w, h, bg);
            strokeRect(x, y, w, h, 2, border);
            int tw = label.length() * 6 * scale;
            int th = 7 * scale;
            drawText(x + Math.max(6, (w - tw) / 2), y + Math.max(4, (h - th) / 2), scale, fg, label);
        }

        public void drawProgressBar(int x, int y, int w, int h, float frac, int trackCol, int fillCol) {
            fillRect(x, y, w, h, trackCol);
            int fw = Math.max(4, Math.min(w, (int) (w * Math.max(0f, Math.min(1f, frac)))));
            fillRect(x, y, fw, h, fillCol);
        }

        public void present() {
            map.position(SURF_PIX_OFF);
            map.asIntBuffer().put(back);
            frameSeq++;
            map.putInt(20, frameSeq);
        }
    }

    private static String readTextFileShort(String path, int maxLen) {
        File f = new File(path);
        if (!f.isFile()) return "";
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[maxLen];
            int n = fis.read(buf);
            if (n <= 0) return "";
            return new String(buf, 0, n, "UTF-8").trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static void runGuiCalc() throws Exception {
        final int cBg = rgba(13, 17, 23);
        final int cCard = rgba(24, 31, 42);
        final int cKey = rgba(33, 42, 56);
        final int cOp = rgba(38, 62, 92);
        final int cEq = rgba(36, 130, 72);
        final int cClr = rgba(140, 48, 52);
        final int cBorder = rgba(62, 82, 108);
        final int cAccent = rgba(88, 166, 255);
        final int cGreen = rgba(63, 185, 80);
        final int cText = rgba(235, 240, 245);
        final int cMuted = rgba(145, 160, 178);

        final String[][] keys = new String[][] {
            {"7", "8", "9", "/"},
            {"4", "5", "6", "*"},
            {"1", "2", "3", "-"},
            {"0", ".", "^", "+"},
            {"(", ")", "SQRT", "="},
            {"C", "DEL", "ANS", "EXIT"}
        };

        StringBuilder expr = new StringBuilder("(2026*4)+SQRT(144)-9");
        String resultStr = "= 8107";
        String lastAns = "8107";
        List<String> history = new ArrayList<>();
        history.add("(2026*4)+SQRT(144)-9 = 8107");

        SurfaceCanvas sc = new SurfaceCanvas();
        sc.claimWindow("CALCULATOR");
        try {
            boolean dirty = true;
            while (!sc.shouldShutdown()) {
                int[] ev;
                while ((ev = sc.pollEvent()) != null) {
                    if (ev[0] == SEV_KEY_BACK) return;
                    if (ev[0] == SEV_TOUCH_DOWN) {
                        int tx = ev[1], ty = ev[2];
                        int pad = 16;
                        int kw = (SURF_W - pad * 5) / 4;
                        int kh = 84;
                        int ky0 = 266;
                        for (int r = 0; r < keys.length; r++) {
                            for (int c = 0; c < 4; c++) {
                                int bx = pad + c * (kw + pad);
                                int by = ky0 + r * (kh + 10);
                                if (tx >= bx && tx <= bx + kw && ty >= by && ty <= by + kh) {
                                    String k = keys[r][c];
                                    if ("EXIT".equals(k)) return;
                                    if ("C".equals(k)) {
                                        expr.setLength(0);
                                        resultStr = "= 0";
                                    } else if ("DEL".equals(k)) {
                                        if (expr.length() > 0) expr.deleteCharAt(expr.length() - 1);
                                    } else if ("ANS".equals(k)) {
                                        expr.append(lastAns);
                                    } else if ("SQRT".equals(k)) {
                                        expr.append("sqrt(");
                                    } else if ("=".equals(k)) {
                                        try {
                                            double val = new ExprParser(expr.toString().toLowerCase()).parse();
                                            String fmt = (val == Math.rint(val) && Math.abs(val) < 1e12)
                                                ? Long.toString((long) val)
                                                : String.format("%.4f", val);
                                            resultStr = "= " + fmt;
                                            lastAns = fmt;
                                            history.add(expr.toString() + " = " + fmt);
                                            if (history.size() > 3) history.remove(0);
                                        } catch (Exception ex) {
                                            resultStr = "ERR: SYNTAX";
                                        }
                                    } else {
                                        expr.append(k);
                                    }
                                    dirty = true;
                                }
                            }
                        }
                    }
                }
                if (dirty) {
                    sc.clear(cBg);
                    sc.fillRect(16, 16, SURF_W - 32, 168, cCard);
                    sc.strokeRect(16, 16, SURF_W - 32, 168, 2, cAccent);
                    sc.drawText(30, 28, 2, cAccent, "PARADOX ART CALCULATOR");
                    String dispExpr = expr.length() == 0 ? "0" : expr.toString();
                    if (dispExpr.length() > 26) dispExpr = dispExpr.substring(dispExpr.length() - 26);
                    sc.drawText(30, 68, 2, cText, dispExpr);
                    sc.drawText(30, 118, 3, cGreen, resultStr);

                    // History strip
                    sc.fillRect(16, 194, SURF_W - 32, 62, cCard);
                    sc.strokeRect(16, 194, SURF_W - 32, 62, 1, cBorder);
                    int hy = 204;
                    for (String h : history) {
                        String line = h.length() > 40 ? h.substring(0, 40) : h;
                        sc.drawText(28, hy, 1, cMuted, line);
                        hy += 16;
                    }

                    int pad = 16;
                    int kw = (SURF_W - pad * 5) / 4;
                    int kh = 84;
                    int ky0 = 266;
                    for (int r = 0; r < keys.length; r++) {
                        for (int c = 0; c < 4; c++) {
                            int bx = pad + c * (kw + pad);
                            int by = ky0 + r * (kh + 10);
                            String k = keys[r][c];
                            int bg = cKey;
                            int bd = cBorder;
                            if ("=".equals(k)) { bg = cEq; bd = cGreen; }
                            else if ("C".equals(k) || "EXIT".equals(k)) { bg = cClr; bd = rgba(235, 90, 90); }
                            else if (c == 3 || "SQRT".equals(k) || "DEL".equals(k) || "ANS".equals(k)) { bg = cOp; bd = cAccent; }
                            sc.drawButton(bx, by, kw, kh, bg, bd, cText, k.length() <= 2 ? 3 : 2, k);
                        }
                    }
                    sc.present();
                    dirty = false;
                }
                Thread.sleep(20);
            }
        } finally {
            sc.releaseWindow();
        }
    }

    private static void runGuiBench() throws Exception {
        final int cBg = rgba(13, 17, 23);
        final int cCard = rgba(24, 31, 42);
        final int cBorder = rgba(62, 82, 108);
        final int cAccent = rgba(88, 166, 255);
        final int cGreen = rgba(63, 185, 80);
        final int cAmber = rgba(210, 153, 34);
        final int cPurple = rgba(163, 113, 247);
        final int cText = rgba(235, 240, 245);
        final int cMuted = rgba(145, 160, 178);

        SurfaceCanvas sc = new SurfaceCanvas();
        sc.claimWindow("ART BENCH");
        try {
            long primeMs = 0, shaMs = 0, sortMs = 0;
            int primes = 0, runs = 0;
            String digest = "";
            boolean needRun = true;

            while (!sc.shouldShutdown()) {
                if (needRun) {
                    runs++;
                    sc.clear(cBg);
                    sc.fillRect(16, 20, SURF_W - 32, 110, cCard);
                    sc.strokeRect(16, 20, SURF_W - 32, 110, 2, cAmber);
                    sc.drawText(32, 42, 2, cAmber, "RUNNING ART BENCHMARK...");
                    sc.drawText(32, 80, 2, cMuted, "50K PRIMES + 256X SHA256 + 4K SORT");
                    sc.present();

                    long t0 = System.nanoTime();
                    primes = countPrimes(50000);
                    primeMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);

                    long t1 = System.nanoTime();
                    String acc = "paradox-m5-bench";
                    for (int i = 0; i < 256; i++) acc = sha256Hex(acc + i);
                    digest = acc.substring(0, 16);
                    shaMs = Math.max(1L, (System.nanoTime() - t1) / 1_000_000L);

                    long t2 = System.nanoTime();
                    int[] arr = new int[4096];
                    int seed = 0x50415241;
                    for (int i = 0; i < arr.length; i++) {
                        seed = seed * 1664525 + 1013904223;
                        arr[i] = seed;
                    }
                    Arrays.sort(arr);
                    sortMs = Math.max(1L, (System.nanoTime() - t2) / 1_000_000L);
                    needRun = false;

                    long totalMs = primeMs + shaMs + sortMs;
                    Runtime rt = Runtime.getRuntime();
                    long usedKb = (rt.totalMemory() - rt.freeMemory()) / 1024L;
                    long maxKb = rt.maxMemory() / 1024L;

                    sc.clear(cBg);
                    sc.fillRect(16, 18, SURF_W - 32, 92, cCard);
                    sc.strokeRect(16, 18, SURF_W - 32, 92, 2, cGreen);
                    sc.drawText(30, 32, 2, cGreen, "ART CPU & CRYPTO BENCH #" + runs);
                    sc.drawText(30, 66, 2, cText, "TOTAL: " + totalMs + " MS  |  CPUS: " + rt.availableProcessors());

                    // Prime Card
                    sc.fillRect(16, 128, SURF_W - 32, 118, cCard);
                    sc.strokeRect(16, 128, SURF_W - 32, 118, 2, cBorder);
                    sc.drawText(30, 144, 2, cAccent, "SIEVE PRIMES (50K)");
                    sc.drawText(30, 174, 2, cText, "COUNT: " + primes + "   TIME: " + primeMs + " MS");
                    sc.drawProgressBar(30, 210, SURF_W - 60, 18, Math.min(1f, 300f / Math.max(1f, primeMs)), rgba(40, 50, 64), cAccent);

                    // SHA-256 Card
                    sc.fillRect(16, 262, SURF_W - 32, 118, cCard);
                    sc.strokeRect(16, 262, SURF_W - 32, 118, 2, cBorder);
                    sc.drawText(30, 278, 2, cPurple, "256X SHA-256 CRYPTO");
                    sc.drawText(30, 308, 2, cText, "TIME: " + shaMs + " MS  SHA:" + digest.substring(0, 10));
                    sc.drawProgressBar(30, 344, SURF_W - 60, 18, Math.min(1f, 300f / Math.max(1f, shaMs)), rgba(40, 50, 64), cPurple);

                    // Sort Card
                    sc.fillRect(16, 396, SURF_W - 32, 118, cCard);
                    sc.strokeRect(16, 396, SURF_W - 32, 118, 2, cBorder);
                    sc.drawText(30, 412, 2, cAmber, "4096 INT ARRAY SORT");
                    sc.drawText(30, 442, 2, cText, "TIME: " + sortMs + " MS  MIN:" + arr[0]);
                    sc.drawProgressBar(30, 478, SURF_W - 60, 18, Math.min(1f, 150f / Math.max(1f, sortMs)), rgba(40, 50, 64), cAmber);

                    // Heap Gauge
                    sc.fillRect(16, 530, SURF_W - 32, 112, cCard);
                    sc.strokeRect(16, 530, SURF_W - 32, 112, 2, cBorder);
                    sc.drawText(30, 546, 2, cGreen, "DALVIKVM64 HEAP");
                    sc.drawText(30, 576, 2, cText, usedKb + " KB / " + maxKb + " KB");
                    sc.drawProgressBar(30, 610, SURF_W - 60, 18, (float) usedKb / Math.max(1f, (float) maxKb), rgba(40, 50, 64), cGreen);

                    // Interactive Buttons
                    sc.drawButton(16, 680, 320, 96, rgba(36, 130, 72), cGreen, cText, 2, "RUN AGAIN");
                    sc.drawButton(352, 680, 172, 96, rgba(140, 48, 52), rgba(235, 90, 90), cText, 2, "CLOSE");
                    sc.present();
                }

                int[] ev;
                while ((ev = sc.pollEvent()) != null) {
                    if (ev[0] == SEV_KEY_BACK) return;
                    if (ev[0] == SEV_TOUCH_DOWN) {
                        int tx = ev[1], ty = ev[2];
                        if (ty >= 680 && ty <= 776) {
                            if (tx >= 16 && tx <= 336) needRun = true;
                            else if (tx >= 352 && tx <= 524) return;
                        }
                    }
                }
                Thread.sleep(20);
            }
        } finally {
            sc.releaseWindow();
        }
    }

    private static void runGuiSysInfo() throws Exception {
        final int cBg = rgba(13, 17, 23);
        final int cCard = rgba(24, 31, 42);
        final int cBorder = rgba(62, 82, 108);
        final int cAccent = rgba(88, 166, 255);
        final int cGreen = rgba(63, 185, 80);
        final int cPurple = rgba(163, 113, 247);
        final int cAmber = rgba(210, 153, 34);
        final int cText = rgba(235, 240, 245);
        final int cMuted = rgba(145, 160, 178);

        SurfaceCanvas sc = new SurfaceCanvas();
        sc.claimWindow("SYSINFO");
        try {
            boolean dirty = true;
            int refreshes = 0;
            while (!sc.shouldShutdown()) {
                if (dirty) {
                    refreshes++;
                    Map<String, String> props = readGuestProps();
                    Runtime rt = Runtime.getRuntime();
                    long usedKb = (rt.totalMemory() - rt.freeMemory()) / 1024L;
                    long maxKb = rt.maxMemory() / 1024L;
                    File sharedDir = new File("/mnt/shared");
                    String[] sharedFiles = sharedDir.isDirectory() ? sharedDir.list() : null;
                    int sharedCount = (sharedFiles != null) ? sharedFiles.length : 0;
                    String clip = readTextFileShort("/dev/paradox_clipboard", 40);
                    if (clip.isEmpty()) clip = "(EMPTY)";

                    sc.clear(cBg);
                    sc.fillRect(16, 18, SURF_W - 32, 86, cCard);
                    sc.strokeRect(16, 18, SURF_W - 32, 86, 2, cPurple);
                    sc.drawText(30, 32, 2, cPurple, "GUEST DEVICE INSPECTOR");
                    sc.drawText(30, 66, 2, cGreen, "DALVIKVM64 LIVE  |  REFRESH #" + refreshes);

                    // Properties card
                    sc.fillRect(16, 120, SURF_W - 32, 270, cCard);
                    sc.strokeRect(16, 120, SURF_W - 32, 270, 2, cBorder);
                    sc.drawText(30, 134, 2, cAccent, "VIRTUAL ANDROID PROPERTIES");
                    String[] infoRows = new String[] {
                        "MODEL: " + props.getOrDefault("ro.product.model", "PARADOX VM"),
                        "BUILD: " + props.getOrDefault("ro.build.display.id", "PARADOXOS-14-M6"),
                        "SDK: " + props.getOrDefault("ro.build.version.sdk", "34") + "  MILESTONE: " + props.getOrDefault("paradox.vm.milestone", "6"),
                        "ABI: " + props.getOrDefault("ro.product.cpu.abi", System.getProperty("os.arch", "arm64")),
                        "VM: " + System.getProperty("java.vm.name", "DALVIK") + " " + System.getProperty("java.vm.version", "2.1.0"),
                        "NET: " + props.getOrDefault("paradox.vm.net", "HOST_BRIDGE") + "  KBD: " + props.getOrDefault("paradox.vm.keyboard", "ON"),
                        "PID: " + getSelfPid() + "  CPUS: " + rt.availableProcessors()
                    };
                    int iy = 172;
                    for (String row : infoRows) {
                        String trim = row.length() > 38 ? row.substring(0, 38) : row;
                        sc.drawText(30, iy, 1, cText, trim);
                        iy += 28;
                    }

                    // Bridge card (/mnt/shared & /dev/paradox_clipboard)
                    sc.fillRect(16, 408, SURF_W - 32, 136, cCard);
                    sc.strokeRect(16, 408, SURF_W - 32, 136, 2, cBorder);
                    sc.drawText(30, 422, 2, cAmber, "HOST <-> GUEST BRIDGE");
                    sc.drawText(30, 458, 2, cText, "/MNT/SHARED FILES: " + sharedCount);
                    String cDisp = "CLIP: " + (clip.length() > 30 ? clip.substring(0, 30) : clip);
                    sc.drawText(30, 496, 1, cMuted, cDisp);

                    // ART Heap Card
                    sc.fillRect(16, 560, SURF_W - 32, 100, cCard);
                    sc.strokeRect(16, 560, SURF_W - 32, 100, 2, cBorder);
                    sc.drawText(30, 574, 2, cGreen, "ART HEAP: " + usedKb + " / " + maxKb + " KB");
                    sc.drawProgressBar(30, 616, SURF_W - 60, 20, (float) usedKb / Math.max(1f, (float) maxKb), rgba(40, 50, 64), cGreen);

                    sc.drawButton(16, 686, 320, 96, rgba(38, 62, 92), cAccent, cText, 2, "REFRESH");
                    sc.drawButton(352, 686, 172, 96, rgba(140, 48, 52), rgba(235, 90, 90), cText, 2, "CLOSE");
                    sc.present();
                    dirty = false;
                }

                int[] ev;
                while ((ev = sc.pollEvent()) != null) {
                    if (ev[0] == SEV_KEY_BACK) return;
                    if (ev[0] == SEV_TOUCH_DOWN) {
                        int tx = ev[1], ty = ev[2];
                        if (ty >= 686 && ty <= 782) {
                            if (tx >= 16 && tx <= 336) dirty = true;
                            else if (tx >= 352 && tx <= 524) return;
                        }
                    }
                }
                Thread.sleep(20);
            }
        } finally {
            sc.releaseWindow();
        }
    }

    private static void runGuiNotes() throws Exception {
        final int cBg = rgba(13, 17, 23);
        final int cCard = rgba(24, 31, 42);
        final int cBorder = rgba(62, 82, 108);
        final int cAccent = rgba(88, 166, 255);
        final int cGreen = rgba(63, 185, 80);
        final int cAmber = rgba(210, 153, 34);
        final int cText = rgba(235, 240, 245);
        final int cMuted = rgba(145, 160, 178);

        File dataDir = new File("/data/data/com.paradox.guest.notes/files");
        if (!dataDir.exists()) dataDir.mkdirs();
        File notesFile = new File(dataDir, "notes.txt");
        if (!notesFile.exists()) {
            try (BufferedWriter bw = new BufferedWriter(new FileWriter(notesFile, false))) {
                bw.write("Paradox VM Milestone 5 Graphical Sandbox Notes");
                bw.newLine();
            }
        }

        SurfaceCanvas sc = new SurfaceCanvas();
        sc.claimWindow("NOTES");
        try {
            boolean dirty = true;
            int addedCount = 0;
            StringBuilder inputBuf = new StringBuilder();
            while (!sc.shouldShutdown()) {
                if (dirty) {
                    List<String> lines = new ArrayList<>();
                    if (notesFile.isFile()) {
                        try (BufferedReader br = new BufferedReader(new FileReader(notesFile))) {
                            String l;
                            while ((l = br.readLine()) != null) {
                                if (!l.trim().isEmpty()) lines.add(l.trim());
                            }
                        }
                    }

                    sc.clear(cBg);
                    sc.fillRect(16, 18, SURF_W - 32, 86, cCard);
                    sc.strokeRect(16, 18, SURF_W - 32, 86, 2, cAmber);
                    sc.drawText(30, 32, 2, cAmber, "SANDBOX NOTES (/DATA/DATA)");
                    sc.drawText(30, 66, 2, cGreen, "STORED: " + lines.size() + " NOTES | PERSISTENT");

                    sc.fillRect(16, 120, SURF_W - 32, 412, cCard);
                    sc.strokeRect(16, 120, SURF_W - 32, 412, 2, cBorder);
                    if (lines.isEmpty()) {
                        sc.drawText(36, 200, 2, cMuted, "(NO NOTES YET - TYPE OR TAP)");
                    } else {
                        int start = Math.max(0, lines.size() - 8);
                        int ny = 136;
                        for (int i = start; i < lines.size(); i++) {
                            String row = "[" + (i + 1) + "] " + lines.get(i);
                            if (row.length() > 38) row = row.substring(0, 38);
                            sc.fillRect(28, ny - 4, SURF_W - 56, 38, rgba(32, 41, 54));
                            sc.drawText(38, ny + 8, 1, cText, row);
                            ny += 46;
                        }
                    }

                    // Milestone 6 live keyboard compose box
                    sc.fillRect(16, 544, SURF_W - 32, 62, rgba(16, 22, 32));
                    sc.strokeRect(16, 544, SURF_W - 32, 62, 2, inputBuf.length() > 0 ? cGreen : cAccent);
                    String dispIn = inputBuf.length() == 0
                        ? "TYPE VIA HOST KEYBOARD + ENTER..."
                        : ("> " + (inputBuf.length() > 30 ? inputBuf.substring(inputBuf.length() - 30) : inputBuf.toString()) + "_");
                    sc.drawText(28, 567, 1, inputBuf.length() == 0 ? cMuted : cText, dispIn);

                    sc.drawButton(16, 620, 248, 86, rgba(36, 130, 72), cGreen, cText, 2, inputBuf.length() > 0 ? "SAVE TYPED" : "+ ADD NOTE");
                    sc.drawButton(276, 620, 248, 86, rgba(38, 62, 92), cAccent, cText, 2, "+ PASTE CLIP");
                    sc.drawButton(16, 720, 248, 86, rgba(110, 82, 24), cAmber, cText, 2, "CLEAR ALL");
                    sc.drawButton(276, 720, 248, 86, rgba(140, 48, 52), rgba(235, 90, 90), cText, 2, "CLOSE");
                    sc.present();
                    dirty = false;
                }

                int[] ev;
                while ((ev = sc.pollEvent()) != null) {
                    if (ev[0] == SEV_KEY_BACK) return;
                    if (ev[0] == SEV_KEY_CHAR) {
                        int ch = ev[1];
                        if (ch == 8 || ch == 127) {
                            if (inputBuf.length() > 0) {
                                inputBuf.deleteCharAt(inputBuf.length() - 1);
                                dirty = true;
                            }
                        } else if (ch == 10 || ch == 13) {
                            String typed = inputBuf.toString().trim();
                            if (!typed.isEmpty()) {
                                try (BufferedWriter bw = new BufferedWriter(new FileWriter(notesFile, true))) {
                                    bw.write(typed);
                                    bw.newLine();
                                }
                                inputBuf.setLength(0);
                                dirty = true;
                            }
                        } else if (ch >= 32 && ch <= 126 && inputBuf.length() < 96) {
                            inputBuf.append((char) ch);
                            dirty = true;
                        }
                    } else if (ev[0] == SEV_TOUCH_DOWN) {
                        int tx = ev[1], ty = ev[2];
                        if (ty >= 620 && ty <= 706) {
                            if (tx >= 16 && tx <= 264) {
                                String typed = inputBuf.toString().trim();
                                try (BufferedWriter bw = new BufferedWriter(new FileWriter(notesFile, true))) {
                                    if (!typed.isEmpty()) {
                                        bw.write(typed);
                                        inputBuf.setLength(0);
                                    } else {
                                        addedCount++;
                                        bw.write("ART GUI Note #" + addedCount + " (pid=" + getSelfPid() + ")");
                                    }
                                    bw.newLine();
                                }
                                dirty = true;
                            } else if (tx >= 276 && tx <= 524) {
                                String clip = readTextFileShort("/dev/paradox_clipboard", 120);
                                if (clip.isEmpty()) clip = "Clipboard empty";
                                try (BufferedWriter bw = new BufferedWriter(new FileWriter(notesFile, true))) {
                                    bw.write("CLIP: " + clip);
                                    bw.newLine();
                                }
                                dirty = true;
                            }
                        } else if (ty >= 720 && ty <= 806) {
                            if (tx >= 16 && tx <= 264) {
                                try (BufferedWriter bw = new BufferedWriter(new FileWriter(notesFile, false))) {
                                    bw.write("");
                                }
                                inputBuf.setLength(0);
                                dirty = true;
                            } else if (tx >= 276 && tx <= 524) {
                                return;
                            }
                        }
                    }
                }
                Thread.sleep(20);
            }
        } finally {
            sc.releaseWindow();
        }
    }

    // =========================================================================
    // Milestone 6: Interactive Graphical Guest Terminal (--gui term)
    // Executes real guest /bin/sh commands inside ptrace VM + accepts live keyboard!
    // =========================================================================
    private static List<String> execGuestShellLines(String cmd) {
        List<String> out = new ArrayList<>();
        try {
            String sh = new File("/bin/sh").exists() ? "/bin/sh" : "/system/bin/sh";
            ProcessBuilder pb = new ProcessBuilder(sh, "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String l;
                int count = 0;
                while ((l = br.readLine()) != null && count < 28) {
                    out.add(l);
                    count++;
                }
            }
            p.waitFor();
            if (out.isEmpty()) out.add("(exit=" + p.exitValue() + ")");
        } catch (Exception e) {
            out.add("ERR: " + e.getMessage());
        }
        return out;
    }

    private static void runGuiTerm() throws Exception {
        final int cBg = rgba(10, 14, 20);
        final int cCard = rgba(18, 24, 34);
        final int cBorder = rgba(52, 74, 98);
        final int cGreen = rgba(63, 185, 80);
        final int cAccent = rgba(88, 166, 255);
        final int cAmber = rgba(210, 153, 34);
        final int cText = rgba(226, 236, 244);
        final int cMuted = rgba(132, 150, 170);

        List<String> console = new ArrayList<>();
        console.add("PARADOX OS 14 M6 GRAPHICAL TERMINAL");
        console.add("REAL /BIN/SH INSIDE ROOTLESS PTRACE VM");
        console.add("TYPE BELOW OR TAP QUICK COMMANDS:");
        console.add("$ id");
        console.addAll(execGuestShellLines("id"));

        SurfaceCanvas sc = new SurfaceCanvas();
        sc.claimWindow("TERMINAL");
        try {
            StringBuilder cmdBuf = new StringBuilder();
            boolean dirty = true;
            String pendingExec = null;

            while (!sc.shouldShutdown()) {
                if (pendingExec != null) {
                    String toRun = pendingExec;
                    pendingExec = null;
                    console.add("$ " + toRun);
                    List<String> res = execGuestShellLines(toRun);
                    for (String r : res) {
                        String rem = r;
                        while (rem.length() > 41) {
                            console.add(rem.substring(0, 41));
                            rem = rem.substring(41);
                        }
                        console.add(rem);
                    }
                    while (console.size() > 80) console.remove(0);
                    dirty = true;
                }

                if (dirty) {
                    sc.clear(cBg);
                    sc.fillRect(16, 14, SURF_W - 32, 66, cCard);
                    sc.strokeRect(16, 14, SURF_W - 32, 66, 2, cGreen);
                    sc.drawText(28, 24, 2, cGreen, "GUEST TERMINAL (/BIN/SH)");
                    sc.drawText(28, 52, 1, cMuted, "UID=0 VIRTUAL ROOT | PID=" + getSelfPid() + " | KEYBOARD LIVE");

                    // Scrollback output console (18 lines)
                    sc.fillRect(16, 90, SURF_W - 32, 466, rgba(8, 11, 16));
                    sc.strokeRect(16, 90, SURF_W - 32, 466, 2, cBorder);
                    int maxLines = 18;
                    int start = Math.max(0, console.size() - maxLines);
                    int cy = 104;
                    for (int i = start; i < console.size(); i++) {
                        String line = console.get(i);
                        int col = line.startsWith("$ ") ? cGreen : (line.startsWith("ERR:") ? rgba(248, 81, 73) : cText);
                        sc.drawText(26, cy, 1, col, line.length() > 42 ? line.substring(0, 42) : line);
                        cy += 24;
                    }

                    // Live command prompt input bar
                    sc.fillRect(16, 566, SURF_W - 32, 54, rgba(16, 24, 34));
                    sc.strokeRect(16, 566, SURF_W - 32, 54, 2, cAccent);
                    String promptText = "$ " + (cmdBuf.length() > 34 ? cmdBuf.substring(cmdBuf.length() - 34) : cmdBuf.toString()) + "_";
                    sc.drawText(26, 585, 1, cGreen, promptText);

                    // 2 rows of 4 quick-command & control buttons
                    sc.drawButton(16,  634, 122, 64, rgba(28, 42, 60), cAccent, cText, 2, "ID");
                    sc.drawButton(146, 634, 122, 64, rgba(28, 42, 60), cAccent, cText, 2, "UNAME");
                    sc.drawButton(276, 634, 122, 64, rgba(28, 42, 60), cAccent, cText, 2, "SHARED");
                    sc.drawButton(406, 634, 118, 64, rgba(28, 42, 60), cAccent, cText, 2, "NET");

                    sc.drawButton(16,  710, 122, 64, rgba(28, 56, 44), cGreen,  cText, 2, "WM");
                    sc.drawButton(146, 710, 122, 64, rgba(28, 56, 44), cGreen,  cText, 2, "PM");
                    sc.drawButton(276, 710, 122, 64, rgba(102, 74, 24), cAmber, cText, 2, "CLEAR");
                    sc.drawButton(406, 710, 118, 64, rgba(140, 48, 52), rgba(235, 90, 90), cText, 2, "CLOSE");

                    sc.drawText(20, 796, 1, cMuted, "USE DISPLAY KEYBOARD BAR TO TYPE ANY LINUX SHELL CMD");
                    sc.present();
                    dirty = false;
                }

                int[] ev;
                while ((ev = sc.pollEvent()) != null) {
                    if (ev[0] == SEV_KEY_BACK) return;
                    if (ev[0] == SEV_KEY_CHAR) {
                        int ch = ev[1];
                        if (ch == 8 || ch == 127) {
                            if (cmdBuf.length() > 0) {
                                cmdBuf.deleteCharAt(cmdBuf.length() - 1);
                                dirty = true;
                            }
                        } else if (ch == 10 || ch == 13) {
                            String c = cmdBuf.toString().trim();
                            cmdBuf.setLength(0);
                            if ("clear".equals(c)) {
                                console.clear();
                                dirty = true;
                            } else if ("exit".equals(c)) {
                                return;
                            } else if (!c.isEmpty()) {
                                pendingExec = c;
                            }
                        } else if (ch >= 32 && ch <= 126 && cmdBuf.length() < 120) {
                            cmdBuf.append((char) ch);
                            dirty = true;
                        }
                    } else if (ev[0] == SEV_TOUCH_DOWN) {
                        int tx = ev[1], ty = ev[2];
                        if (ty >= 634 && ty <= 698) {
                            if (tx < 142) pendingExec = "id && getprop ro.build.display.id";
                            else if (tx < 272) pendingExec = "uname -a";
                            else if (tx < 402) pendingExec = "ls -la /mnt/shared";
                            else pendingExec = "wm net && cat /etc/resolv.conf";
                        } else if (ty >= 710 && ty <= 774) {
                            if (tx < 142) pendingExec = "wm list";
                            else if (tx < 272) pendingExec = "pm list packages";
                            else if (tx < 402) { console.clear(); dirty = true; }
                            else return;
                        }
                    }
                }
                Thread.sleep(20);
            }
        } finally {
            sc.releaseWindow();
        }
    }

    // =========================================================================
    // Milestone 7: Clean-Room Binary AXML Parser + Real android.app.Activity Host
    // Executes standard Android Activity APKs inside dalvikvm64 via Child-First
    // FrameworkDexLoader (/system/framework/paradox_android_fw.jar) + PathClassLoader
    // and renders live Android View trees directly onto /dev/paradox_surface!
    // =========================================================================
    private static final class ApkManifestInfo {
        String packageName = "";
        String versionName = "";
        final List<String> activities = new ArrayList<>();
        int permissionCount = 0;
    }

    private static int readLe16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static ApkManifestInfo parseBinaryAxmlManifest(byte[] axml) {
        ApkManifestInfo info = new ApkManifestInfo();
        if (axml == null || axml.length < 36) return info;
        if (readLe16(axml, 0) != 0x0003) return info;
        List<String> pool = new ArrayList<>();
        int pos = 8;
        while (pos + 8 <= axml.length) {
            int type = readLe16(axml, pos);
            int hdrSz = readLe16(axml, pos + 2);
            int chunkSz = readLeInt(axml, pos + 4);
            if (chunkSz < 8 || pos + chunkSz > axml.length) break;

            if (type == 0x0001 && pos + 28 <= axml.length) {
                int strCount = readLeInt(axml, pos + 8);
                int flags = readLeInt(axml, pos + 16);
                int strStart = readLeInt(axml, pos + 20);
                boolean isUtf8 = (flags & 0x100) != 0;
                int offsetsBase = pos + hdrSz;
                int dataBase = pos + strStart;
                for (int i = 0; i < strCount && offsetsBase + i * 4 + 4 <= axml.length; i++) {
                    int off = dataBase + readLeInt(axml, offsetsBase + i * 4);
                    if (off < 0 || off + 2 > axml.length) { pool.add(""); continue; }
                    try {
                        if (isUtf8) {
                            int p = off;
                            int cLen = axml[p++] & 0xFF;
                            if ((cLen & 0x80) != 0 && p < axml.length) p++;
                            int bLen = axml[p++] & 0xFF;
                            if ((bLen & 0x80) != 0 && p < axml.length) {
                                bLen = ((bLen & 0x7F) << 8) | (axml[p++] & 0xFF);
                            }
                            int safeLen = Math.max(0, Math.min(bLen, axml.length - p));
                            pool.add(new String(axml, p, safeLen, "UTF-8"));
                        } else {
                            int p = off;
                            int cLen = readLe16(axml, p);
                            p += 2;
                            if ((cLen & 0x8000) != 0 && p + 2 <= axml.length) {
                                cLen = ((cLen & 0x7FFF) << 16) | readLe16(axml, p);
                                p += 2;
                            }
                            int bLen = Math.max(0, Math.min(cLen * 2, axml.length - p));
                            pool.add(new String(axml, p, bLen, "UTF-16LE"));
                        }
                    } catch (Exception e) {
                        pool.add("");
                    }
                }
            } else if (type == 0x0102 && pos + 36 <= axml.length) {
                int elemIdx = readLeInt(axml, pos + 20);
                int attrStart = readLe16(axml, pos + 24);
                int attrSize = readLe16(axml, pos + 26);
                int attrCount = readLe16(axml, pos + 28);
                String elem = (elemIdx >= 0 && elemIdx < pool.size()) ? pool.get(elemIdx) : "";
                int aPos = pos + hdrSz + attrStart;
                if (attrSize <= 0) attrSize = 20;
                for (int i = 0; i < attrCount && aPos + 20 <= pos + chunkSz; i++, aPos += attrSize) {
                    int nIdx = readLeInt(axml, aPos + 4);
                    int rIdx = readLeInt(axml, aPos + 8);
                    int vType = axml[aPos + 15] & 0xFF;
                    int vData = readLeInt(axml, aPos + 16);
                    String aName = (nIdx >= 0 && nIdx < pool.size()) ? pool.get(nIdx) : "";
                    String sVal = null;
                    if (vType == 0x03 && vData >= 0 && vData < pool.size()) sVal = pool.get(vData);
                    else if (rIdx >= 0 && rIdx < pool.size()) sVal = pool.get(rIdx);
                    if (sVal == null) continue;

                    if ("manifest".equals(elem)) {
                        if ("package".equals(aName)) info.packageName = sVal;
                        else if ("versionName".equals(aName)) info.versionName = sVal;
                    } else if ("activity".equals(elem) && "name".equals(aName)) {
                        String full = sVal;
                        if (full.startsWith(".") && !info.packageName.isEmpty()) full = info.packageName + full;
                        else if (!full.contains(".") && !info.packageName.isEmpty()) full = info.packageName + "." + full;
                        if (!info.activities.contains(full)) info.activities.add(full);
                    } else if ("uses-permission".equals(elem) && "name".equals(aName)) {
                        info.permissionCount++;
                    }
                }
            }
            pos += chunkSz;
        }
        return info;
    }

    private static ClassLoader buildGuestApkClassLoader(File apkFile, String[] loaderNameOut) throws Exception {
        String libDirPath = null;
        File parentDir = apkFile.getParentFile();
        if (parentDir != null) {
            File armLib = new File(parentDir, "lib/arm64");
            if (armLib.isDirectory()) libDirPath = armLib.getAbsolutePath();
        }
        File fwJar = new File("/system/framework/paradox_android_fw.jar");
        ClassLoader parentLoader = GuestArtRuntime.class.getClassLoader();

        // Try Child-First Android 14 FrameworkDexLoader first so android.* resolves to our zero-JNI shim!
        if (fwJar.isFile()) {
            try {
                Class<?> fdl = Class.forName("com.paradox.guest.FrameworkDexLoader");
                Constructor<?> fc = fdl.getConstructor(String.class, ClassLoader.class);
                parentLoader = (ClassLoader) fc.newInstance(fwJar.getAbsolutePath(), parentLoader);
            } catch (Throwable ignored) {
                try {
                    parentLoader = new java.net.URLClassLoader(
                        new java.net.URL[] { fwJar.toURI().toURL() }, parentLoader);
                } catch (Throwable ignored2) {
                }
            }
        }

        try {
            Class<?> pcl = Class.forName("dalvik.system.PathClassLoader");
            loaderNameOut[0] = "PathClassLoader+FW";
            if (libDirPath != null) {
                Constructor<?> c3 = pcl.getConstructor(String.class, String.class, ClassLoader.class);
                return (ClassLoader) c3.newInstance(apkFile.getAbsolutePath(), libDirPath, parentLoader);
            }
            Constructor<?> c2 = pcl.getConstructor(String.class, ClassLoader.class);
            return (ClassLoader) c2.newInstance(apkFile.getAbsolutePath(), parentLoader);
        } catch (Throwable t) {
            loaderNameOut[0] = "URLClassLoader+FW";
            return new java.net.URLClassLoader(
                new java.net.URL[] { apkFile.toURI().toURL() }, parentLoader);
        }
    }

    private static int argbToSurfaceRgba(int argb) {
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        return rgba(r, g, b);
    }

    private static Object getFieldVal(Object obj, String fieldName) {
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static void setIntField(Object obj, String fieldName, int val) {
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                f.setInt(obj, val);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Exception e) {
                return;
            }
        }
    }

    private static boolean isInstanceOfNamed(Object obj, String className) {
        if (obj == null) return false;
        Class<?> c = obj.getClass();
        while (c != null) {
            if (className.equals(c.getName())) return true;
            c = c.getSuperclass();
        }
        return false;
    }

    private static boolean isSubclassOfNamed(Class<?> cls, String className) {
        Class<?> c = cls;
        while (c != null) {
            if (className.equals(c.getName())) return true;
            c = c.getSuperclass();
        }
        return false;
    }

    // Recursive Android View tree layout & paint onto zero-copy /dev/paradox_surface (White & Cyan default styling)
    private static int layoutAndDrawView(
        SurfaceCanvas sc, Object view, int x, int y, int w, int maxY,
        List<Object> interactiveViews, Object focusedEdit
    ) {
        if (view == null || y >= maxY) return y;
        Object visObj = getFieldVal(view, "paradoxVisibility");
        if (visObj instanceof Integer && ((Integer) visObj).intValue() == 8) return y; // GONE

        boolean isLinear = isInstanceOfNamed(view, "android.widget.LinearLayout");
        boolean isGroup = isInstanceOfNamed(view, "android.view.ViewGroup");
        boolean isButton = isInstanceOfNamed(view, "android.widget.Button");
        boolean isCheckBox = isInstanceOfNamed(view, "android.widget.CheckBox");
        boolean isEdit = isInstanceOfNamed(view, "android.widget.EditText");
        boolean isText = isInstanceOfNamed(view, "android.widget.TextView");
        boolean isProgress = isInstanceOfNamed(view, "android.widget.ProgressBar");

        final int cCyan = rgba(0, 168, 204);
        final int cCyanDark = rgba(0, 124, 153);
        final int cBorder = rgba(190, 226, 236);
        final int cInk = rgba(15, 30, 40);
        final int cMuted = rgba(100, 126, 140);
        final int cWhite = rgba(255, 255, 255);

        if (isGroup) {
            int orient = 1; // VERTICAL
            if (isLinear) {
                Object o = getFieldVal(view, "paradoxOrientation");
                if (o instanceof Integer) orient = ((Integer) o).intValue();
            }
            @SuppressWarnings("unchecked")
            List<Object> children = (List<Object>) getFieldVal(view, "paradoxChildren");
            if (children == null || children.isEmpty()) return y;

            if (orient == 0) { // HORIZONTAL row
                int n = children.size();
                int gap = 10;
                int cw = Math.max(40, (w - gap * (n - 1)) / n);
                int maxEndY = y;
                for (int i = 0; i < n; i++) {
                    int cx = x + i * (cw + gap);
                    int ey = layoutAndDrawView(sc, children.get(i), cx, y, cw, maxY, interactiveViews, focusedEdit);
                    if (ey > maxEndY) maxEndY = ey;
                }
                return maxEndY + 8;
            } else { // VERTICAL column
                int curY = y;
                for (Object child : children) {
                    curY = layoutAndDrawView(sc, child, x, curY, w, maxY, interactiveViews, focusedEdit);
                }
                return curY;
            }
        }

        if (isCheckBox) {
            int h = 50;
            boolean checked = Boolean.TRUE.equals(getFieldVal(view, "paradoxChecked"));
            String txt = String.valueOf(getFieldVal(view, "paradoxText"));
            sc.fillRect(x, y, w, h, rgba(234, 247, 251));
            sc.strokeRect(x, y, w, h, 2, checked ? cCyan : cBorder);
            sc.fillRect(x + 12, y + 11, 28, 28, checked ? cCyan : cWhite);
            sc.strokeRect(x + 12, y + 11, 28, 28, 2, cCyanDark);
            if (checked) sc.drawText(x + 20, y + 18, 2, cWhite, "X");
            String disp = txt.length() > 36 ? txt.substring(0, 36) : txt;
            sc.drawText(x + 50, y + 20, 1, cInk, disp);
            setIntField(view, "paradoxLeft", x);
            setIntField(view, "paradoxTop", y);
            setIntField(view, "paradoxRight", x + w);
            setIntField(view, "paradoxBottom", y + h);
            interactiveViews.add(view);
            return y + h + 10;
        }

        if (isButton) {
            int h = 66;
            boolean hasBg = Boolean.TRUE.equals(getFieldVal(view, "paradoxHasBgColor"));
            int bg = hasBg ? argbToSurfaceRgba(((Integer) getFieldVal(view, "paradoxBgColor")).intValue()) : cCyan;
            int fg = argbToSurfaceRgba(((Integer) getFieldVal(view, "paradoxTextColor")).intValue());
            String txt = String.valueOf(getFieldVal(view, "paradoxText"));
            sc.drawButton(x, y, w, h, bg, cCyanDark, fg, 2, txt);
            setIntField(view, "paradoxLeft", x);
            setIntField(view, "paradoxTop", y);
            setIntField(view, "paradoxRight", x + w);
            setIntField(view, "paradoxBottom", y + h);
            interactiveViews.add(view);
            return y + h + 10;
        }

        if (isEdit) {
            int h = 62;
            String txt = String.valueOf(getFieldVal(view, "paradoxText"));
            String hint = String.valueOf(getFieldVal(view, "paradoxHint"));
            boolean focused = (view == focusedEdit);
            sc.fillRect(x, y, w, h, cWhite);
            sc.strokeRect(x, y, w, h, focused ? 3 : 2, focused ? cCyan : cBorder);
            String shown;
            int col;
            if (txt == null || txt.isEmpty()) {
                shown = (hint != null && !hint.isEmpty()) ? hint : "TYPE WITH KEYBOARD...";
                col = cMuted;
            } else {
                shown = (txt.length() > 34 ? txt.substring(txt.length() - 34) : txt) + (focused ? "_" : "");
                col = cInk;
            }
            sc.drawText(x + 14, y + 24, 1, col, shown);
            setIntField(view, "paradoxLeft", x);
            setIntField(view, "paradoxTop", y);
            setIntField(view, "paradoxRight", x + w);
            setIntField(view, "paradoxBottom", y + h);
            interactiveViews.add(view);
            return y + h + 10;
        }

        if (isProgress) {
            int h = 24;
            int max = Math.max(1, ((Integer) getFieldVal(view, "paradoxMax")).intValue());
            int prog = ((Integer) getFieldVal(view, "paradoxProgress")).intValue();
            sc.drawProgressBar(x, y, w, h, (float) prog / (float) max, rgba(214, 238, 245), cCyan);
            sc.strokeRect(x, y, w, h, 1, cBorder);
            return y + h + 12;
        }

        if (isText) {
            String txt = String.valueOf(getFieldVal(view, "paradoxText"));
            float tsz = ((Float) getFieldVal(view, "paradoxTextSize")).floatValue();
            int scale = (tsz >= 18f) ? 2 : 1;
            int fg = argbToSurfaceRgba(((Integer) getFieldVal(view, "paradoxTextColor")).intValue());
            boolean hasBg = Boolean.TRUE.equals(getFieldVal(view, "paradoxHasBgColor"));
            int maxChars = Math.max(12, (w - 20) / (6 * scale));
            List<String> lines = new ArrayList<>();
            for (String raw : txt.split("\n")) {
                String rem = raw;
                while (rem.length() > maxChars) {
                    lines.add(rem.substring(0, maxChars));
                    rem = rem.substring(maxChars);
                }
                lines.add(rem);
            }
            int lineH = 7 * scale + 10;
            int boxH = lines.size() * lineH + (hasBg ? 18 : 6);
            if (hasBg) {
                int bg = argbToSurfaceRgba(((Integer) getFieldVal(view, "paradoxBgColor")).intValue());
                sc.fillRect(x, y, w, boxH, bg);
                sc.strokeRect(x, y, w, boxH, 2, cBorder);
            }
            int ty = y + (hasBg ? 10 : 3);
            for (String l : lines) {
                sc.drawText(x + (hasBg ? 12 : 2), ty, scale, fg, l);
                ty += lineH;
            }
            if (getFieldVal(view, "paradoxClickListener") != null) {
                setIntField(view, "paradoxLeft", x);
                setIntField(view, "paradoxTop", y);
                setIntField(view, "paradoxRight", x + w);
                setIntField(view, "paradoxBottom", y + boxH);
                interactiveViews.add(view);
            }
            return y + boxH + 10;
        }

        return y + 12;
    }

    private static void runAndroidActivityWindow(Class<?> actCls, String pkgName, SurfaceCanvas sc) throws Exception {
        ClassLoader cl = actCls.getClassLoader();
        Class<?> bundleCls = cl.loadClass("android.os.Bundle");
        Object act = actCls.getDeclaredConstructor().newInstance();
        actCls.getMethod("paradoxAttach", String.class).invoke(act, pkgName);
        actCls.getMethod("paradoxDispatchCreate", bundleCls).invoke(act, bundleCls.getDeclaredConstructor().newInstance());
        actCls.getMethod("paradoxDispatchStart").invoke(act);
        actCls.getMethod("paradoxDispatchResume").invoke(act);

        String title = String.valueOf(getFieldVal(act, "paradoxTitle"));
        if (title == null || title.isEmpty()) title = actCls.getSimpleName();
        sc.claimWindow(title.length() > 18 ? title.substring(0, 18) : title);

        final int cBgDefault = rgba(245, 250, 252);
        final int cCyan = rgba(0, 168, 204);
        final int cCyanDark = rgba(0, 124, 153);
        final int cWhite = rgba(255, 255, 255);

        try {
            boolean dirty = true;
            Object focusedEdit = null;
            List<Object> interactiveViews = new ArrayList<>();
            long lastToastShown = 0L;

            while (!sc.shouldShutdown()) {
                if (Boolean.TRUE.equals(getFieldVal(act, "paradoxFinished"))) break;

                Object toastTimeObj = getFieldVal(act, "paradoxLastToastTimeMs");
                long toastTime = (toastTimeObj instanceof Long) ? ((Long) toastTimeObj).longValue() : 0L;
                boolean toastActive = (toastTime > 0L && (System.currentTimeMillis() - toastTime) < 2600L);
                if (toastTime != lastToastShown) {
                    lastToastShown = toastTime;
                    dirty = true;
                }

                if (dirty) {
                    Object rootView = getFieldVal(act, "paradoxContentView");
                    int bg = cBgDefault;
                    if (rootView != null && Boolean.TRUE.equals(getFieldVal(rootView, "paradoxHasBgColor"))) {
                        bg = argbToSurfaceRgba(((Integer) getFieldVal(rootView, "paradoxBgColor")).intValue());
                    }
                    sc.clear(bg);

                    // Clean White & Cyan Activity Top App Bar
                    sc.fillRect(0, 0, SURF_W, 64, cCyan);
                    sc.fillRect(0, 62, SURF_W, 2, cCyanDark);
                    String topTitle = String.valueOf(getFieldVal(act, "paradoxTitle"));
                    if (topTitle.length() > 22) topTitle = topTitle.substring(0, 22);
                    sc.drawText(16, 16, 2, cWhite, topTitle);
                    sc.drawText(16, 44, 1, rgba(224, 247, 255), pkgName + "  |  ANDROID ACTIVITY");
                    sc.drawButton(SURF_W - 88, 10, 74, 44, rgba(229, 57, 53), cWhite, cWhite, 2, "X");

                    interactiveViews.clear();
                    if (rootView != null) {
                        layoutAndDrawView(sc, rootView, 16, 80, SURF_W - 32, SURF_H - 64, interactiveViews, focusedEdit);
                        if (focusedEdit == null) {
                            for (Object iv : interactiveViews) {
                                if (isInstanceOfNamed(iv, "android.widget.EditText")) {
                                    focusedEdit = iv;
                                    break;
                                }
                            }
                        }
                    }

                    if (toastActive) {
                        String toastTxt = String.valueOf(getFieldVal(act, "paradoxLastToast"));
                        if (toastTxt.length() > 40) toastTxt = toastTxt.substring(0, 40);
                        sc.fillRect(28, SURF_H - 60, SURF_W - 56, 44, rgba(15, 30, 40));
                        sc.strokeRect(28, SURF_H - 60, SURF_W - 56, 44, 2, cCyan);
                        sc.drawText(42, SURF_H - 44, 1, cWhite, toastTxt);
                    }

                    sc.present();
                    dirty = false;
                }

                int[] ev;
                while ((ev = sc.pollEvent()) != null) {
                    if (ev[0] == SEV_KEY_BACK) return;
                    if (ev[0] == SEV_KEY_CHAR && focusedEdit != null) {
                        try {
                            focusedEdit.getClass().getMethod("paradoxHandleChar", int.class).invoke(focusedEdit, ev[1]);
                            dirty = true;
                        } catch (Exception ignored) {
                        }
                    } else if (ev[0] == SEV_TOUCH_DOWN) {
                        int tx = ev[1], ty = ev[2];
                        if (ty <= 64 && tx >= SURF_W - 92) return; // Top-right X close
                        for (int i = interactiveViews.size() - 1; i >= 0; i--) {
                            Object v = interactiveViews.get(i);
                            int l = ((Integer) getFieldVal(v, "paradoxLeft")).intValue();
                            int t = ((Integer) getFieldVal(v, "paradoxTop")).intValue();
                            int r = ((Integer) getFieldVal(v, "paradoxRight")).intValue();
                            int b = ((Integer) getFieldVal(v, "paradoxBottom")).intValue();
                            if (tx >= l && tx <= r && ty >= t && ty <= b) {
                                if (isInstanceOfNamed(v, "android.widget.EditText")) {
                                    focusedEdit = v;
                                } else {
                                    try {
                                        v.getClass().getMethod("performClick").invoke(v);
                                    } catch (Exception ignored) {
                                    }
                                }
                                dirty = true;
                                break;
                            }
                        }
                    }
                }
                Thread.sleep(25);
            }
        } finally {
            try { actCls.getMethod("paradoxDispatchPause").invoke(act); } catch (Exception ignored) {}
            try { actCls.getMethod("paradoxDispatchDestroy").invoke(act); } catch (Exception ignored) {}
            sc.releaseWindow();
        }
    }

    // =========================================================================
    // Milestone 7: Layer 15 Probe (--activity-probe <apkPath>)
    // Loads com.paradox.demo (standard android.app.Activity compiled against
    // official Android 14 android.jar) via Child-First FrameworkDexLoader,
    // runs onCreate(Bundle), clicks +1 TAP Button via performClick(), and
    // verifies View update + SharedPreferences persistence!
    // =========================================================================
    private static void runActivityProbe(String apkPath) throws Exception {
        File apkFile = new File(apkPath);
        if (!apkFile.isFile()) {
            System.out.println("M7_ACTIVITY_FAIL missing=" + apkPath);
            System.exit(7);
        }
        String[] loaderName = new String[] { "unknown" };
        ClassLoader cl = buildGuestApkClassLoader(apkFile, loaderName);
        Class<?> actCls = cl.loadClass("com.paradox.demo.HelloAndroidActivity");
        boolean isActivity = isSubclassOfNamed(actCls, "android.app.Activity");
        Class<?> bundleCls = actCls.getClassLoader().loadClass("android.os.Bundle");

        Object act = actCls.getDeclaredConstructor().newInstance();
        actCls.getMethod("paradoxAttach", String.class).invoke(act, "com.paradox.demo");
        actCls.getMethod("paradoxDispatchCreate", bundleCls).invoke(act, bundleCls.getDeclaredConstructor().newInstance());

        Method findById = actCls.getMethod("findViewById", int.class);
        Object counterTv = findById.invoke(act, 1001);
        Object incBtn = findById.invoke(act, 2001);
        String before = counterTv != null ? String.valueOf(getFieldVal(counterTv, "paradoxText")) : "";
        boolean clicked = incBtn != null && Boolean.TRUE.equals(incBtn.getClass().getMethod("performClick").invoke(incBtn));
        String after = counterTv != null ? String.valueOf(getFieldVal(counterTv, "paradoxText")) : "";
        String toast = String.valueOf(getFieldVal(act, "paradoxLastToast"));
        File prefFile = new File("/data/data/com.paradox.demo/shared_prefs/demo_prefs.properties");
        boolean prefsOk = prefFile.isFile() && prefFile.length() > 10;

        boolean ok = isActivity && clicked && !before.equals(after) && prefsOk && toast.contains("Count");
        System.out.println((ok ? "M7_ACTIVITY_OK" : "M7_ACTIVITY_FAIL")
            + " loader=" + loaderName[0]
            + " activity=" + isActivity
            + " clicked=" + clicked
            + " counter=" + after.replace(' ', '_')
            + " prefs=" + (prefsOk ? "OK" : "FAIL"));
        if (!ok) System.exit(7);
    }

    // =========================================================================
    // Milestone 6/7: Dynamic External Graphical APK Host (--gui apk <path>)
    // Supports:
    //  1. Interactive Paradox GUI APKs (startParadoxGui(Object) - e.g. com.paradox.paint)
    //  2. Standard Android Activity APKs (extends android.app.Activity - e.g. com.paradox.demo)
    //  3. Executable Java/ART APKs (public static void main(String[]) - e.g. com.paradox.sample)
    //  4. Full APK Launch & Compatibility Inspector for Jetpack/Compose/NDK APKs
    // =========================================================================
    private static void runGuiExternalApk(String apkPath) throws Exception {
        File apkFile = new File(apkPath);
        if (!apkFile.isFile()) {
            System.err.println("GUI APK not found: " + apkPath);
            System.exit(3);
        }

        List<String> discoveredClasses = new ArrayList<>();
        ApkManifestInfo manifest = new ApkManifestInfo();
        int dexCount = 0;
        int totalClasses = 0;
        Set<String> abis = new LinkedHashSet<>();
        try (ZipFile zf = new ZipFile(apkFile)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                String name = ze.getName();
                if ("AndroidManifest.xml".equals(name)) {
                    try (InputStream is = zf.getInputStream(ze)) {
                        manifest = parseBinaryAxmlManifest(readAllBytes(is, 2 * 1024 * 1024));
                    } catch (Throwable ignored) {
                    }
                } else if (name.startsWith("classes") && name.endsWith(".dex")) {
                    dexCount++;
                    try (InputStream is = zf.getInputStream(ze)) {
                        byte[] dex = readAllBytes(is, 16 * 1024 * 1024);
                        if (dex.length >= 108 && dex[0] == 'd' && dex[1] == 'e' && dex[2] == 'x' && dex[3] == '\n') {
                            totalClasses += readLeInt(dex, 96);
                            if (discoveredClasses.size() < 48) {
                                discoveredClasses.addAll(parseDexClasses(dex, 48 - discoveredClasses.size()));
                            }
                        }
                    }
                } else if (name.startsWith("lib/") && name.endsWith(".so")) {
                    String[] parts = name.split("/");
                    if (parts.length >= 3) abis.add(parts[1]);
                }
            }
        }

        String[] loaderNameArr = new String[] { "PathClassLoader" };
        ClassLoader apkLoader = buildGuestApkClassLoader(apkFile, loaderNameArr);
        String loaderName = loaderNameArr[0];

        Method guiMethod = null;
        Class<?> activityClass = null;
        Method mainMethod = null;
        String loadedClassName = "(DEX_PARSED_ONLY)";
        String linkErrorReason = "";

        // Prioritize manifest-declared <activity> classes first!
        List<String> orderedCandidates = new ArrayList<>();
        orderedCandidates.addAll(manifest.activities);
        for (String dc : discoveredClasses) {
            if (!orderedCandidates.contains(dc)) orderedCandidates.add(dc);
        }

        for (String clsName : orderedCandidates) {
            if (clsName.startsWith("android.") || clsName.startsWith("androidx.") || clsName.startsWith("kotlin.")) continue;
            try {
                Class<?> loaded = apkLoader.loadClass(clsName);
                if ("(DEX_PARSED_ONLY)".equals(loadedClassName)) loadedClassName = loaded.getName();
                try {
                    Method gm = loaded.getDeclaredMethod("startParadoxGui", Object.class);
                    if (java.lang.reflect.Modifier.isStatic(gm.getModifiers()) &&
                        java.lang.reflect.Modifier.isPublic(gm.getModifiers())) {
                        guiMethod = gm;
                        loadedClassName = loaded.getName();
                        break;
                    }
                } catch (NoSuchMethodException ignored) {
                }
                if (activityClass == null && isSubclassOfNamed(loaded, "android.app.Activity")) {
                    activityClass = loaded;
                    loadedClassName = loaded.getName();
                    break;
                }
                if (mainMethod == null) {
                    try {
                        Method mm = loaded.getDeclaredMethod("main", String[].class);
                        if (java.lang.reflect.Modifier.isStatic(mm.getModifiers()) &&
                            java.lang.reflect.Modifier.isPublic(mm.getModifiers())) {
                            mainMethod = mm;
                            loadedClassName = loaded.getName();
                        }
                    } catch (NoSuchMethodException ignored) {
                    }
                }
            } catch (Throwable err) {
                if (manifest.activities.contains(clsName) && linkErrorReason.isEmpty()) {
                    String msg = err.getMessage();
                    linkErrorReason = err.getClass().getSimpleName() + (msg != null ? (": " + msg) : "");
                }
            }
        }

        SurfaceCanvas sc = new SurfaceCanvas();
        if (guiMethod != null) {
            guiMethod.invoke(null, sc);
            return;
        }
        if (activityClass != null) {
            String pkg = !manifest.packageName.isEmpty()
                ? manifest.packageName
                : (apkFile.getParentFile() != null ? apkFile.getParentFile().getName() : "com.paradox.apk");
            runAndroidActivityWindow(activityClass, pkg, sc);
            return;
        }

        // Clean White & Cyan APK Graphical Sandbox & Compatibility Window
        final int cBg = rgba(245, 250, 252);
        final int cCard = rgba(255, 255, 255);
        final int cBorder = rgba(190, 226, 236);
        final int cCyan = rgba(0, 168, 204);
        final int cCyanDark = rgba(0, 124, 153);
        final int cMint = rgba(0, 191, 165);
        final int cText = rgba(15, 30, 40);
        final int cMuted = rgba(84, 110, 122);

        String shortTitle = !manifest.packageName.isEmpty()
            ? manifest.packageName
            : (apkFile.getParentFile() != null ? apkFile.getParentFile().getName() : apkFile.getName());
        if (shortTitle.length() > 14) shortTitle = shortTitle.substring(shortTitle.length() - 14);
        sc.claimWindow("APK:" + shortTitle);
        try {
            List<String> execOut = new ArrayList<>();
            boolean needRun = true;
            int runCount = 0;

            while (!sc.shouldShutdown()) {
                if (needRun) {
                    runCount++;
                    execOut.clear();
                    if (mainMethod != null) {
                        PrintStream origOut = System.out;
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        try {
                            System.setOut(new PrintStream(baos, true, "UTF-8"));
                            mainMethod.invoke(null, (Object) new String[] { "--gui-host" });
                        } catch (Throwable t) {
                            execOut.add("EXC: " + t.getMessage());
                        } finally {
                            System.setOut(origOut);
                        }
                        String captured = new String(baos.toByteArray(), "UTF-8");
                        for (String line : captured.split("\n")) {
                            String trimmed = line.trim();
                            if (!trimmed.isEmpty()) execOut.add(trimmed);
                        }
                    } else {
                        execOut.add("APK SANDBOX INSPECTED & VERIFIED");
                        if (!manifest.activities.isEmpty()) {
                            String act0 = manifest.activities.get(0);
                            execOut.add("ACTIVITY: " + (act0.length() > 30 ? act0.substring(act0.length() - 30) : act0));
                        }
                        execOut.add("DEX CLASSES: " + totalClasses + " | PERMS: " + manifest.permissionCount);
                        execOut.add("NATIVE ABIS: " + (abis.isEmpty() ? "DEX-ONLY" : String.join(",", abis)));
                        if (!linkErrorReason.isEmpty()) {
                            execOut.add("REQUIRES FULL ANDROIDX / FRAMEWORK:");
                            String r = linkErrorReason;
                            while (r.length() > 40) { execOut.add(r.substring(0, 40)); r = r.substring(40); }
                            execOut.add(r);
                        } else {
                            execOut.add("NO STANDALONE ANDROID.APP.ACTIVITY");
                        }
                        execOut.add("TIP: STANDARD ANDROID.APP.ACTIVITY APKS");
                        execOut.add("LIKE COM.PARADOX.DEMO RUN LIVE IN VM!");
                    }

                    sc.clear(cBg);
                    sc.fillRect(0, 0, SURF_W, 74, cCyan);
                    sc.drawText(18, 16, 2, rgba(255, 255, 255), "APK SANDBOX LAUNCHER");
                    sc.drawText(18, 48, 1, rgba(224, 247, 255), "LOADER: " + loaderName + " | RUN #" + runCount + " | DEX:" + dexCount);

                    sc.fillRect(16, 90, SURF_W - 32, 144, cCard);
                    sc.strokeRect(16, 90, SURF_W - 32, 144, 2, cBorder);
                    String pkgShow = !manifest.packageName.isEmpty() ? manifest.packageName : shortTitle;
                    sc.drawText(28, 104, 1, cCyanDark, "PKG: " + (pkgShow.length() > 34 ? pkgShow.substring(0, 34) : pkgShow));
                    sc.drawText(28, 132, 1, cText, "SIZE: " + (apkFile.length() / 1024L) + " KB  |  CLASSES: " + totalClasses);
                    sc.drawText(28, 160, 1, cText, "ACTIVITIES: " + manifest.activities.size() + "  |  VER: " + (manifest.versionName.isEmpty() ? "?" : manifest.versionName));
                    sc.drawText(28, 188, 1, cMuted, "PID: " + getSelfPid() + " | DALVIKVM64 ROOTLESS SANDBOX");

                    sc.fillRect(16, 250, SURF_W - 32, 424, cCard);
                    sc.strokeRect(16, 250, SURF_W - 32, 424, 2, cBorder);
                    sc.drawText(28, 266, 2, cCyanDark, "LAUNCH REPORT");
                    int oy = 306;
                    for (int i = 0; i < Math.min(13, execOut.size()); i++) {
                        String row = execOut.get(i);
                        sc.drawText(28, oy, 1, cText, row.length() > 41 ? row.substring(0, 41) : row);
                        oy += 26;
                    }

                    sc.drawButton(16, 692, 318, 92, cMint, cCyanDark, rgba(255, 255, 255), 2, "RE-RUN APK");
                    sc.drawButton(350, 692, 174, 92, rgba(229, 57, 53), rgba(180, 35, 35), rgba(255, 255, 255), 2, "CLOSE");
                    sc.present();
                    needRun = false;
                }

                int[] ev;
                while ((ev = sc.pollEvent()) != null) {
                    if (ev[0] == SEV_KEY_BACK) return;
                    if (ev[0] == SEV_TOUCH_DOWN) {
                        int tx = ev[1], ty = ev[2];
                        if (ty >= 692 && ty <= 784) {
                            if (tx >= 16 && tx <= 334) needRun = true;
                            else if (tx >= 350 && tx <= 524) return;
                        }
                    }
                }
                Thread.sleep(20);
            }
        } finally {
            sc.releaseWindow();
        }
    }

    // =========================================================================
    // Milestone 6: Layer 13 Probe (--paint-probe <apkPath>)
    // Verifies dynamic external APK graphical rendering via PathClassLoader
    // AND SEV_KEY_CHAR=7 keyboard event ring delivery on /dev/paradox_surface!
    // =========================================================================
    private static void runPaintProbe(String apkPath) throws Exception {
        File apkFile = new File(apkPath);
        if (!apkFile.isFile()) {
            System.out.println("PAINT_PROBE_FAIL missing=" + apkPath);
            System.exit(5);
        }

        ClassLoader apkLoader;
        try {
            Class<?> pcl = Class.forName("dalvik.system.PathClassLoader");
            Constructor<?> ctor = pcl.getConstructor(String.class, ClassLoader.class);
            apkLoader = (ClassLoader) ctor.newInstance(apkFile.getAbsolutePath(), GuestArtRuntime.class.getClassLoader());
        } catch (Throwable t) {
            apkLoader = new java.net.URLClassLoader(
                new java.net.URL[] { apkFile.toURI().toURL() },
                GuestArtRuntime.class.getClassLoader()
            );
        }

        SurfaceCanvas sc = new SurfaceCanvas();
        String paintRes;
        boolean keyOk;
        try {
            Class<?> paintCls = apkLoader.loadClass("com.paradox.paint.ParadoxPaintApk");
            Method probe = paintCls.getDeclaredMethod("probeParadoxGui", Object.class);
            paintRes = String.valueOf(probe.invoke(null, sc));

            // Self-verify keyboard event ring slot round-trip (SEV_KEY_CHAR = 7, 'M')
            int wi = sc.map.getInt(32);
            int slot = wi & 15;
            int off = 112 + slot * 16;
            sc.map.putInt(off, SEV_KEY_CHAR);
            sc.map.putInt(off + 4, (int) 'M');
            sc.map.putInt(off + 8, 6);
            sc.map.putInt(off + 12, 0);
            sc.map.putInt(32, wi + 1);
            int[] ev = sc.pollEvent();
            keyOk = (ev != null && ev[0] == SEV_KEY_CHAR && ev[1] == 'M');
        } finally {
            sc.raf.close();
        }

        boolean ok = paintRes.startsWith("EXT_APK_GUI_OK") && keyOk;
        System.out.println((ok ? "M6_EXT_GUI_OK" : "M6_EXT_GUI_FAIL")
            + " " + paintRes + " key_ring=" + (keyOk ? "OK" : "FAIL"));
        if (!ok) System.exit(5);
    }

    // =========================================================================
    // Milestone 6: Layer 14 Probe (--net-probe)
    // Verifies guest /bin/sh exec from ART + /etc/resolv.conf & /etc/hosts +
    // real TCP loopback socket round-trip inside the rootless ptrace VM!
    // =========================================================================
    private static void runNetProbe() throws Exception {
        List<String> shOut = execGuestShellLines("id -u");
        boolean termOk = !shOut.isEmpty() && shOut.get(0).trim().equals("0");

        boolean dnsOk = new File("/etc/resolv.conf").isFile() && new File("/etc/hosts").isFile();

        boolean tcpOk = false;
        int boundPort = 0;
        try (final ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("127.0.0.1", 0));
            boundPort = ss.getLocalPort();
            Thread srv = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (Socket cli = ss.accept()) {
                        InputStream in = cli.getInputStream();
                        OutputStream out = cli.getOutputStream();
                        byte[] buf = new byte[32];
                        int n = in.read(buf);
                        if (n > 0) {
                            out.write(buf, 0, n);
                            out.flush();
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
            srv.start();
            try (Socket c = new Socket()) {
                c.connect(new InetSocketAddress("127.0.0.1", boundPort), 2500);
                c.setSoTimeout(2500);
                c.getOutputStream().write("PARADOX_NET_M6".getBytes("UTF-8"));
                c.getOutputStream().flush();
                byte[] resp = new byte[32];
                int n = c.getInputStream().read(resp);
                if (n > 0) {
                    tcpOk = "PARADOX_NET_M6".equals(new String(resp, 0, n, "UTF-8"));
                }
            }
            srv.join(1500);
        } catch (Exception ignored) {
        }

        boolean ok = termOk && dnsOk && tcpOk;
        System.out.println((ok ? "M6_NET_TERM_OK" : "M6_NET_TERM_FAIL")
            + " term_uid0=" + (termOk ? "OK" : "FAIL")
            + " dns_hosts=" + (dnsOk ? "OK" : "FAIL")
            + " tcp_loopback=" + (tcpOk ? ("OK:" + boundPort) : "FAIL"));
        if (!ok) System.exit(6);
    }

    private static void runGuiSurfaceProbe() throws Exception {
        SurfaceCanvas sc = new SurfaceCanvas();
        int magic = sc.map.getInt(0);
        int w = sc.map.getInt(8);
        int h = sc.map.getInt(12);
        // Write a verified test color to pixel (0,0) in offscreen buffer & read back
        int testColor = rgba(63, 185, 80);
        sc.map.putInt(SURF_PIX_OFF, testColor);
        int readBack = sc.map.getInt(SURF_PIX_OFF);
        boolean pixOk = (magic == SURF_MAGIC && w == SURF_W && h == SURF_H && readBack == testColor);
        sc.raf.close();

        // Verify /mnt/shared host-guest shared folder round-trip
        boolean sharedOk = false;
        try {
            File sf = new File("/mnt/shared/.m5_probe.txt");
            try (FileOutputStream fos = new FileOutputStream(sf)) {
                fos.write("M5_SHARED_OK".getBytes("UTF-8"));
            }
            sharedOk = "M5_SHARED_OK".equals(readTextFileShort(sf.getAbsolutePath(), 32));
            sf.delete();
        } catch (Exception ignored) {
        }

        // Verify /dev/paradox_clipboard read/write round-trip
        boolean clipOk = false;
        try {
            String prev = readTextFileShort("/dev/paradox_clipboard", 256);
            try (FileOutputStream fos = new FileOutputStream("/dev/paradox_clipboard")) {
                fos.write("M5_CLIP_OK".getBytes("UTF-8"));
            }
            clipOk = "M5_CLIP_OK".equals(readTextFileShort("/dev/paradox_clipboard", 32));
            try (FileOutputStream fos = new FileOutputStream("/dev/paradox_clipboard")) {
                fos.write(prev.getBytes("UTF-8"));
            }
        } catch (Exception ignored) {
        }

        System.out.println((pixOk && sharedOk && clipOk ? "GUI_SURFACE_OK" : "GUI_SURFACE_FAIL")
            + " magic=0x" + Integer.toHexString(magic)
            + " dims=" + w + "x" + h
            + " pixel_rw=" + (pixOk ? "OK" : "FAIL")
            + " shared=" + (sharedOk ? "OK" : "FAIL")
            + " clipboard=" + (clipOk ? "OK" : "FAIL"));
        if (!pixOk || !sharedOk || !clipOk) System.exit(4);
    }

    public static void main(String[] args) throws Exception {
        String cmd = (args != null && args.length > 0) ? args[0] : "--selftest";
        Map<String, String> props = readGuestProps();

        if ("--props".equals(cmd)) {
            for (Map.Entry<String, String> e : props.entrySet()) {
                System.out.println("[" + e.getKey() + "]: [" + e.getValue() + "]");
            }
            return;
        }

        if ("--bench".equals(cmd)) {
            runBenchApp();
            return;
        }

        if ("--gui-probe".equals(cmd)) {
            runGuiSurfaceProbe();
            return;
        }

        if ("--paint-probe".equals(cmd)) {
            String apk = (args.length > 1) ? args[1] : "/data/app/com.paradox.paint/base.apk";
            runPaintProbe(apk);
            return;
        }

        if ("--net-probe".equals(cmd)) {
            runNetProbe();
            return;
        }

        if ("--activity-probe".equals(cmd)) {
            String apk = (args.length > 1) ? args[1] : "/data/app/com.paradox.demo/base.apk";
            runActivityProbe(apk);
            return;
        }

        if ("--gui".equals(cmd)) {
            String app = (args.length > 1) ? args[1] : "calc";
            if ("calc".equals(app) || "com.paradox.guest.calc".equals(app)) { runGuiCalc(); return; }
            if ("bench".equals(app) || "com.paradox.guest.bench".equals(app)) { runGuiBench(); return; }
            if ("sysinfo".equals(app) || "com.paradox.guest.sysinfo".equals(app)) { runGuiSysInfo(); return; }
            if ("notes".equals(app) || "com.paradox.guest.notes".equals(app)) { runGuiNotes(); return; }
            if ("term".equals(app) || "com.paradox.guest.term".equals(app)) { runGuiTerm(); return; }
            if ("demo".equals(app) || "com.paradox.demo".equals(app)) {
                runGuiExternalApk("/data/app/com.paradox.demo/base.apk");
                return;
            }
            if ("paint".equals(app) || "com.paradox.paint".equals(app)) {
                runGuiExternalApk("/data/app/com.paradox.paint/base.apk");
                return;
            }
            if ("apk".equals(app) && args.length > 2) {
                runGuiExternalApk(args[2]);
                return;
            }
            System.err.println("Unknown GUI ART app: " + app);
            System.exit(2);
        }

        if ("--app".equals(cmd)) {
            String app = (args.length > 1) ? args[1] : "sysinfo";
            if ("calc".equals(app) || "com.paradox.guest.calc".equals(app)) {
                runCalcApp(args, 2);
                return;
            }
            if ("bench".equals(app) || "com.paradox.guest.bench".equals(app)) {
                runBenchApp();
                return;
            }
            if ("sysinfo".equals(app) || "com.paradox.guest.sysinfo".equals(app)) {
                runSysInfoApp(props);
                return;
            }
            if ("notes".equals(app) || "com.paradox.guest.notes".equals(app)) {
                runNotesApp(args, 2);
                return;
            }
            if ("term".equals(app) || "com.paradox.guest.term".equals(app)) {
                String c = (args.length > 2) ? args[2] : "id && uname -a";
                for (String l : execGuestShellLines(c)) System.out.println(l);
                return;
            }
            System.err.println("Unknown guest ART app: " + app);
            System.exit(2);
        }

        if ("--apk".equals(cmd)) {
            runExternalApk(args, 1);
            return;
        }

        if ("--echo".equals(cmd)) {
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i < args.length; i++) {
                if (i > 1) sb.append(' ');
                sb.append(args[i]);
            }
            System.out.println("ART_ECHO: " + sb.toString() + " (vm=" + System.getProperty("java.vm.name", "ART") + ")");
            return;
        }

        long t0 = System.nanoTime();
        int primes = countPrimes(10000); // 1229 primes <= 10000
        String hash = sha256Hex("paradox-vm-m6-art-" + primes);
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);

        String vmName = System.getProperty("java.vm.name", "unknown");
        String vmVer = System.getProperty("java.vm.version", "0");
        String arch = System.getProperty("os.arch", "unknown");
        String guestModel = props.getOrDefault("ro.product.model", "unknown");
        String milestone = props.getOrDefault("paradox.vm.milestone", "6");
        int cpus = Runtime.getRuntime().availableProcessors();

        System.out.println("ART_DEX_OK");
        System.out.println("vm=" + vmName + " " + vmVer);
        System.out.println("arch=" + arch + " cpus=" + cpus);
        System.out.println("guest_model=" + guestModel + " milestone=" + milestone);
        System.out.println("primes_10k=" + primes + " sha256=" + hash.substring(0, 16) + " elapsed_ms=" + ms);
    }
}
