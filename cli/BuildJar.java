import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InnerClassNode;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Assembles the custom android.jar entirely in memory: read the base SDK jar + the device's
 * dex2jar'd boot jars, overlay only the hidden-API namespaces, prune dangling classes, strip method
 * bodies to stubs, and write the output jar — without ever materialising a class file on disk.
 *
 * <p>Why in-memory: the old pipeline extracted classes to a work directory, which silently loses
 * classes whose names differ only in case (e.g. {@code android.media.AudioAttributes} vs
 * {@code android.media.Audioattributes} — both real classes in framework.jar) on a case-INSENSITIVE
 * filesystem (macOS APFS, Windows NTFS by default). A ZIP keeps both entries because they are just
 * distinct byte-string keys, so assembling straight from source zips to the output zip preserves
 * every class on every platform. It also drops the per-file copy that made the old PowerShell merge
 * slow.
 *
 * <p>The overlay is filtered by NAMESPACE, not by source jar: hidden {@code android.*} API lives in
 * APEX modules (framework-wifi, framework-bluetooth, ...) as much as in framework.jar, while the
 * JDK-shadowing ART runtime (java/*, sun/*, jdk/*, libcore/*) and repackaged libraries
 * (com.android.okhttp, com.android.org.bouncycastle, org.apache.xml*, gov.nist, ...) ship from an
 * APEX too and must stay out or the toolchain rejects the jar (issue #100). We keep android.* +
 * com.android.internal.* + dalvik.* on top of the full base SDK jar; the base already provides the
 * curated java.*, javax.*, org.*, dalvik.* public stubs.
 *
 * <p>Usage: {@code BuildJar --base <jar> --out <jar> [--keep-bodies] [--keep-dangling] <overlay-jar>...}
 * Overlay jars are applied in argument order (last writer wins). Exit 1 on a real regression (a
 * public supertype missing from the assembled set) — pruning refuses to run so it can never mask it.
 */
public final class BuildJar {

    // Overlaid from the device boot jars on top of the base SDK jar. Everything else stays out.
    private static final String[] OVERLAY_NS = { "android/", "com/android/internal/", "dalvik/" };

    public static void main(String[] args) throws IOException {
        String base = null, out = null;
        boolean keepBodies = false, keepDangling = false;
        List<String> overlays = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--base":          base = args[++i]; break;
                case "--out":           out = args[++i]; break;
                case "--keep-bodies":   keepBodies = true; break;
                case "--keep-dangling": keepDangling = true; break;
                default:                overlays.add(args[i]);
            }
        }
        if (base == null || out == null) {
            System.err.println("usage: BuildJar --base <jar> --out <jar> [--keep-bodies] [--keep-dangling] <overlay-jar>...");
            System.exit(2);
            return;
        }

        // Case-sensitive keys => two case-variant classes are two entries; nothing is ever collapsed.
        LinkedHashMap<String, byte[]> entries = new LinkedHashMap<>();
        readInto(base, entries, null);                       // base: everything except META-INF
        for (String ov : overlays) readInto(ov, entries, OVERLAY_NS); // overlay: allowlisted namespaces only

        // Prune (default): drop classes whose supertype chain is not resolvable, so the jar's graph
        // is closed like the stock android.jar. Abort instead if a PUBLIC supertype is truly missing.
        if (!keepDangling) {
            Map<String, ClassNode> nodes = new HashMap<>();
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                if (!e.getKey().endsWith(".class")) continue;
                try (InputStream in = new ByteArrayInputStream(e.getValue())) {
                    ClassNode cn = ClosureVerify.read(in);
                    nodes.put(cn.name, cn);
                }
            }
            List<String> hard = ClosureVerify.hardMissing(nodes);
            if (!hard.isEmpty()) {
                System.err.println("[build] ABORT — public supertype(s) missing; a real regression, not pruning:");
                for (String s : hard) System.err.println("[build]   " + s);
                System.exit(1);
                return;
            }
            Set<String> remove = ClosureVerify.soakDangling(nodes);   // internal names
            for (String name : remove) entries.remove(name + ".class");
            System.err.println("[build] pruned " + remove.size() + " dangling class(es) (supertype graph closed)");
        }

        // Stubify (default): replace method bodies with `throw new RuntimeException("Stub!")` so
        // Gradle's MockableJarTransform accepts the jar (issue #46). javac only reads signatures.
        if (!keepBodies) {
            int n = 0;
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                if (!e.getKey().endsWith(".class")) continue;
                try { e.setValue(Stubifier.stubify(e.getValue())); n++; }
                catch (Throwable t) { System.err.println("[build] keep-as-is (unstubbable): " + e.getKey()); }
            }
            System.err.println("[build] stubbed " + n + " class(es)");
        } else {
            System.err.println("[build] --keep-bodies: real method bodies kept; Gradle lint/unit tests will FAIL on this jar");
        }

        // Declare every nested class a class references in its own InnerClasses attribute (JVMS 4.7.6).
        // d8/dex2jar only emit entries for a class's OWN nested classes, so e.g. View's reference to
        // Drawable$Callback is a bare "$" name. javac/kotlinc resolve by file path and don't care,
        // but IntelliJ's class reader needs the entry to know "$" is a nesting separator — without
        // it it looks for a top-level class literally named "Drawable$Callback" and reports
        // MISSING_DEPENDENCY_SUPERCLASS on every framework class (issue #100).
        int fixed = fixInnerClassReferences(entries);
        System.err.println("[build] declared nested-class references in " + fixed + " class(es)");

        int classes = 0;
        try (ZipOutputStream zos = new ZipOutputStream(
                new BufferedOutputStream(Files.newOutputStream(Paths.get(out))))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                ZipEntry ze = new ZipEntry(e.getKey());
                ze.setTime(0L);   // deterministic, matches the SDK jar's fixed timestamps
                zos.putNextEntry(ze);
                zos.write(e.getValue());
                zos.closeEntry();
                if (e.getKey().endsWith(".class")) classes++;
            }
        }
        System.err.println("[build] wrote " + out + " (" + entries.size() + " entries, " + classes + " classes)");
    }

    /**
     * Makes every class's InnerClasses attribute list each nested class it references (supertypes,
     * descriptors, signatures, annotations, code), as javac does, using the nested class's own
     * InnerClasses entry as the source of truth for its outer class / simple name / flags. Also drops
     * entries that point at classes absent from the jar (left behind by pruning). Returns the number
     * of classes rewritten.
     */
    static int fixInnerClassReferences(Map<String, byte[]> entries) throws IOException {
        Set<String> present = new HashSet<>();
        for (String k : entries.keySet()) if (k.endsWith(".class")) present.add(k.substring(0, k.length() - 6));

        // Pass 1: each nested class's authoritative declaration (the entry describing itself).
        Map<String, InnerClassNode> decl = new HashMap<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!e.getKey().endsWith(".class")) continue;
            ClassNode cn = new ClassNode();
            new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            for (InnerClassNode ic : cn.innerClasses) {
                if (ic.name.equals(cn.name) && ic.outerName != null && ic.innerName != null) decl.put(cn.name, ic);
            }
        }

        // Pass 2: add what's referenced but undeclared; drop what's declared but gone.
        int rewritten = 0;
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!e.getKey().endsWith(".class")) continue;
            byte[] bytes = e.getValue();
            final Set<String> refs = new TreeSet<>();
            new ClassReader(bytes).accept(new ClassRemapper(new ClassWriter(0), new Remapper() {
                @Override public String map(String internalName) {
                    if (internalName != null && internalName.indexOf('$') > 0 && decl.containsKey(internalName)) refs.add(internalName);
                    return internalName;
                }
            }), 0);

            ClassNode cn = new ClassNode();
            new ClassReader(bytes).accept(cn, 0);
            boolean changed = false;
            for (Iterator<InnerClassNode> it = cn.innerClasses.iterator(); it.hasNext(); ) {
                InnerClassNode ic = it.next();
                if (!present.contains(ic.name) || (ic.outerName != null && !present.contains(ic.outerName))) {
                    it.remove(); changed = true;
                }
            }
            Set<String> have = new HashSet<>();
            for (InnerClassNode ic : cn.innerClasses) have.add(ic.name);
            for (String r : refs) changed |= declareNested(cn, r, decl, have, present);
            if (changed) {
                ClassWriter cw = new ClassWriter(0);
                cn.accept(cw);
                e.setValue(cw.toByteArray());
                rewritten++;
            }
        }
        return rewritten;
    }

    /**
     * Gate for {@link #fixInnerClassReferences}: lists classes that still reference a nested class
     * (supertype, descriptor, signature, annotation, code) their InnerClasses attribute doesn't declare,
     * or declare nested classes that are absent from the jar. Empty means the jar is IDE-safe.
     * Each result is {@code "<class> -> <nested class>"}.
     */
    static List<String> undeclaredNestedRefs(Map<String, byte[]> entries) throws IOException {
        Set<String> present = new HashSet<>();
        for (String k : entries.keySet()) if (k.endsWith(".class")) present.add(k.substring(0, k.length() - 6));
        Map<String, InnerClassNode> decl = new HashMap<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!e.getKey().endsWith(".class")) continue;
            ClassNode cn = new ClassNode();
            new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            for (InnerClassNode ic : cn.innerClasses) {
                if (ic.name.equals(cn.name) && ic.outerName != null && ic.innerName != null) decl.put(cn.name, ic);
            }
        }
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (!e.getKey().endsWith(".class")) continue;
            final Set<String> refs = new TreeSet<>();
            new ClassReader(e.getValue()).accept(new ClassRemapper(new ClassWriter(0), new Remapper() {
                @Override public String map(String internalName) {
                    if (internalName != null && internalName.indexOf('$') > 0 && decl.containsKey(internalName)) refs.add(internalName);
                    return internalName;
                }
            }), 0);
            ClassNode cn = new ClassNode();
            new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            Set<String> have = new HashSet<>();
            for (InnerClassNode ic : cn.innerClasses) {
                have.add(ic.name);
                if (!present.contains(ic.name)) problems.add(cn.name + " declares missing " + ic.name);
            }
            for (String r : refs) if (!have.contains(r) && present.contains(r)) problems.add(cn.name + " -> " + r);
        }
        return problems;
    }

    /** Adds {@code name}'s InnerClasses entry (outer chain first, like javac). */
    private static boolean declareNested(ClassNode cn, String name, Map<String, InnerClassNode> decl,
                                         Set<String> have, Set<String> present) {
        if (have.contains(name) || !present.contains(name)) return false;
        InnerClassNode d = decl.get(name);
        if (d == null) return false;
        boolean changed = false;
        if (d.outerName != null && decl.containsKey(d.outerName)) changed |= declareNested(cn, d.outerName, decl, have, present);
        if (d.outerName != null && !present.contains(d.outerName)) return changed;
        cn.innerClasses.add(new InnerClassNode(d.name, d.outerName, d.innerName, d.access));
        have.add(name);
        return true;
    }

    /** Copies entries from {@code jar} into {@code map} (last writer wins), skipping META-INF and,
     *  when {@code nsFilter} is non-null, anything outside those path prefixes. */
    private static void readInto(String jar, Map<String, byte[]> map, String[] nsFilter) throws IOException {
        try (ZipFile z = new ZipFile(jar)) {
            Enumeration<? extends ZipEntry> e = z.entries();
            while (e.hasMoreElements()) {
                ZipEntry en = e.nextElement();
                if (en.isDirectory()) continue;
                String name = en.getName();
                if (name.startsWith("META-INF/")) continue;
                if (nsFilter != null) {
                    boolean ok = false;
                    for (String p : nsFilter) if (name.startsWith(p)) { ok = true; break; }
                    if (!ok) continue;
                }
                try (InputStream in = z.getInputStream(en)) {
                    map.put(name, in.readAllBytes());
                }
            }
        }
    }

    private BuildJar() {}
}
