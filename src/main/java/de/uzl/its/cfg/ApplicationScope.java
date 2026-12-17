package de.uzl.its.cfg;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Which classes on the classpath the extractor treats as application code: SWAT's instrumentation
 * scope ({@code --instrumented-include}, {@code --instrumented-exclude}), plus the classes it has
 * to keep expanding for the graph to stay sound. The rest of the classpath becomes library code,
 * like the JDK: a call into it is a leaf.
 *
 * <p>The walk pairs the graph with the executor's trace, which has branches only in instrumented
 * classes, so the graph should expand exactly those (a class expanded but not instrumented, or the
 * reverse, desyncs the walk). But the graph's model of library code rests on what holds for the
 * JDK, which an arbitrary classpath class need not satisfy. A class outside the scope stays
 * application (is <em>pulled in</em>, expanded as before this option existed, and may desync,
 * which is sound) if
 *
 * <ul>
 *   <li>it is a carve-out, modelled by name ({@link #CARVE_OUTS}): SV-COMP's harness, SWAT's
 *       annotations, SWAT's sink checks;
 *   <li>it is a <em>hazard</em>, something library code may not do: it names
 *       {@code java/lang/AssertionError} (an assert; library code reaches no target), makes a
 *       reflective call or an {@code invokedynamic} other than a lambda or string concatenation
 *       (the extractor marks those incomplete when it sees them), or has a {@code @Target} method
 *       (user facts);
 *   <li>it names a class that is application (a CONSTANT_Class entry: a supertype, {@code new},
 *       a cast, a field or method owner, a method handle; transitively): library code knows no
 *       application code and calls it only through overrides of library methods and lambdas;
 *   <li>it is the entry class.
 * </ul>
 *
 * <p>Library classes that may start threads or register code to run later (the methods SWAT's
 * {@code SAGraph.is_async_entry} matches; change both together) are listed in
 * {@link Result#asyncLibraryClasses}: code they run is outside main's call tree, and the graph
 * cannot show it, so a consumer must not use the graph (SWAT rejects it, as for such a call in the
 * graph).
 *
 * <p>Fields declared in classpath library classes and their static initializers are library
 * state ({@code g:lib}, see DataflowFacts and FieldLocations). The JDK is unchanged.
 */
public final class ApplicationScope {

    private static final Logger logger = LoggerFactory.getLogger(ApplicationScope.class);

    /** Packages that stay application whatever the scope (modelled by name). */
    static final List<String> CARVE_OUTS = List.of("org/sosy_lab/sv_benchmarks/", "de/uzl/its/swat/annotations/",
            "de/uzl/its/sinkcheck/");

    /** SAGraph.ASYNC_ENTRY_METHODS (change both together). */
    private static final Set<String> ASYNC_ENTRY_METHODS = Set.of("addShutdownHook", "setUncaughtExceptionHandler",
            "setDefaultUncaughtExceptionHandler", "execute", "submit", "invokeAll", "invokeAny", "schedule",
            "scheduleAtFixedRate", "scheduleWithFixedDelay", "invokeLater", "invokeAndWait", "startVirtualThread");

    private static final String TARGET_ANNOTATION = "Lde/uzl/its/swat/annotations/Target;";

    private final String[] include;
    private final String[] exclude;

    /** The instrumentation scope as SWAT's executor reads it (slash-separated prefixes). */
    public ApplicationScope(String[] include, String[] exclude) {
        this.include = include.clone();
        this.exclude = exclude.clone();
    }

    /**
     * A list option's value split like the executor's {@code Config.readList}: {@code split(":")},
     * so {@code ""} is {@code [""]}; null (option not given) is empty.
     */
    public static String[] parseList(String value) {
        return value == null ? new String[0] : value.split(":");
    }

    /**
     * Whether SWAT's executor instruments the class: {@code Util.shouldInstrument}, ported. The
     * longest matching prefix wins ({@code startsWith}, no package boundary), a tie goes to the
     * exclude list, and without includes every class no exclude matches is instrumented. Leaves out
     * its special cases (SWAT's own Verifier and UtilInstrumented), which are never on the
     * classpath.
     */
    public boolean instrumented(String internalName) {
        String name = internalName.replace('.', '/');
        int longestInclude = include.length > 0 ? longestPrefix(include, name) : -1;
        int longestExclude = exclude.length > 0 ? longestPrefix(exclude, name) : -1;
        return include.length > 0 ? longestInclude > longestExclude : longestExclude == -1;
    }

    private static int longestPrefix(String[] prefixes, String name) {
        return Arrays.stream(prefixes).filter(name::startsWith).mapToInt(String::length).max().orElse(-1);
    }

    static boolean carvedOut(String internalName) {
        return CARVE_OUTS.stream().anyMatch(internalName::startsWith);
    }

    public List<String> include() {
        return List.of(include);
    }

    public List<String> exclude() {
        return List.of(exclude);
    }

    /** What one class file says about the class (see {@link #scan}). */
    record ClassInfo(String name, Set<String> references, String hazard, boolean async) {
    }

    /** The extractor's application set and what it took to get it. */
    public static final class Result {
        private final ApplicationScope scope;
        private final Set<String> classpathClasses;
        private final Set<String> application;
        /** Out-of-scope classes in the application set, with why (not the carve-outs). */
        private final Map<String, String> pulledIn;
        private final List<String> asyncLibraryClasses;

        Result(ApplicationScope scope, Set<String> classpathClasses, Set<String> application,
                Map<String, String> pulledIn, List<String> asyncLibraryClasses) {
            this.scope = scope;
            this.classpathClasses = classpathClasses;
            this.application = application;
            this.pulledIn = pulledIn;
            this.asyncLibraryClasses = asyncLibraryClasses;
        }

        /** Whether the class (internal or binary name) is application code in the graph. */
        public boolean isApplication(String name) {
            return application.contains(name.replace('.', '/'));
        }

        /** Whether the class is on the classpath but library code in the graph (not the JDK). */
        public boolean isClasspathLibrary(String name) {
            String internal = name.replace('.', '/');
            return classpathClasses.contains(internal) && !application.contains(internal);
        }

        public Map<String, String> pulledIn() {
            return pulledIn;
        }

        public List<String> asyncLibraryClasses() {
            return asyncLibraryClasses;
        }

        /** The graph's metadata {@code scope}. */
        public Map<String, Object> metadata() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("include", scope.include());
            m.put("exclude", scope.exclude());
            m.put("application", application.size());
            m.put("library", classpathClasses.size() - application.size());
            m.put("pulledInCount", pulledIn.size());
            m.put("pulledIn", pulledIn.entrySet().stream().limit(50).map(e -> e.getKey() + ": " + e.getValue()).toList());
            m.put("asyncLibraryClasses", asyncLibraryClasses);
            return m;
        }
    }

    /** The scope of the current extraction, or null if none was given (whole classpath). */
    private static Result current;

    public static Result current() {
        return current;
    }

    public static void install(Result result) {
        current = result;
    }

    /**
     * Scans every class on the classpath (directories and archives; the first definition of a
     * name wins, as on the JVM) and computes the application set (see the class comment).
     *
     * @param entryClass the entry class, binary or internal name
     */
    public Result resolve(List<Path> classpath, String entryClass) throws IOException {
        Map<String, ClassInfo> classes = new LinkedHashMap<>();
        for (Path entry : classpath) {
            scanEntry(entry, classes);
        }
        Map<String, List<String>> referrers = new HashMap<>();
        for (ClassInfo info : classes.values()) {
            for (String ref : info.references()) {
                if (!ref.equals(info.name())) {
                    referrers.computeIfAbsent(ref, k -> new ArrayList<>()).add(info.name());
                }
            }
        }

        Set<String> application = new LinkedHashSet<>();
        Map<String, String> pulledIn = new LinkedHashMap<>();
        Deque<String> work = new ArrayDeque<>();
        String entry = entryClass.replace('.', '/');
        for (ClassInfo info : classes.values()) {
            String reason = null;
            if (instrumented(info.name())) {
                application.add(info.name());
                work.add(info.name());
                continue;
            }
            if (carvedOut(info.name())) {
                application.add(info.name());
                work.add(info.name());
                continue;
            }
            if (info.hazard() != null) {
                reason = info.hazard();
            } else if (info.name().equals(entry)) {
                reason = "entry class";
                logger.warn("The entry class {} is outside the instrumentation scope", entry);
            }
            if (reason != null) {
                application.add(info.name());
                pulledIn.put(info.name(), reason);
                work.add(info.name());
            }
        }
        // Closure: a class naming an application class is application
        while (!work.isEmpty()) {
            String cls = work.poll();
            for (String referrer : referrers.getOrDefault(cls, List.of())) {
                if (application.add(referrer)) {
                    pulledIn.put(referrer, "references " + cls);
                    work.add(referrer);
                }
            }
        }
        List<String> async = new ArrayList<>(new TreeSet<>(classes.values().stream()
                .filter(info -> info.async() && !application.contains(info.name())).map(ClassInfo::name).toList()));
        logger.info("Scope: {} classpath classes, {} application ({} pulled in), {} library, {} library classes may run code asynchronously",
                classes.size(), application.size(), pulledIn.size(), classes.size() - application.size(), async.size());
        return new Result(this, classes.keySet(), application, pulledIn, async);
    }

    private static void scanEntry(Path entry, Map<String, ClassInfo> classes) throws IOException {
        if (Files.isDirectory(entry)) {
            List<Path> files;
            try (Stream<Path> walk = Files.walk(entry)) {
                files = walk.filter(p -> p.getFileName().toString().endsWith(".class") && Files.isRegularFile(p))
                        .sorted().toList();
            }
            for (Path file : files) {
                String relative = entry.relativize(file).toString().replace(java.io.File.separatorChar, '/');
                if (!skipped(relative)) {
                    add(Files.readAllBytes(file), classes);
                }
            }
        } else if (Files.isRegularFile(entry)) {
            try (ZipFile zip = new ZipFile(entry.toFile())) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry e = entries.nextElement();
                    if (e.getName().endsWith(".class") && !skipped(e.getName())) {
                        try (InputStream in = zip.getInputStream(e)) {
                            add(in.readAllBytes(), classes);
                        }
                    }
                }
            }
        }
    }

    /** module-info and multi-release variants, which SootUp does not load as classes either. */
    private static boolean skipped(String path) {
        return path.endsWith("module-info.class") || path.startsWith("META-INF/");
    }

    private static void add(byte[] bytes, Map<String, ClassInfo> classes) {
        ClassInfo info;
        try {
            info = scan(bytes);
        } catch (RuntimeException e) {
            return; // not a class file ASM can read; SootUp will not load it either
        }
        classes.putIfAbsent(info.name(), info);
    }

    /** The classes {@code bytes} names, and whether it is a hazard or may run code asynchronously. */
    static ClassInfo scan(byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        Set<String> references = new LinkedHashSet<>();
        char[] buffer = new char[reader.getMaxStringLength()];
        for (int i = 1; i < reader.getItemCount(); i++) {
            int offset = reader.getItem(i);
            if (offset > 0 && reader.readByte(offset - 1) == 7) { // CONSTANT_Class
                String name = reader.readUTF8(offset, buffer);
                if (name != null) {
                    references.add(elementClass(name));
                }
            }
        }
        String[] hazard = {references.contains("java/lang/AssertionError") ? "names java/lang/AssertionError" : null};
        boolean[] async = {false};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        if (desc.equals(TARGET_ANNOTATION) && hazard[0] == null) {
                            hazard[0] = "@Target " + name;
                        }
                        return null;
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean itf) {
                        if (hazard[0] == null && isReflectiveCall(owner, mName)) {
                            hazard[0] = "reflective call " + owner + "." + mName;
                        }
                        async[0] |= isAsyncEntry(owner, mName, mDesc);
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String iName, String iDesc, Handle bootstrap, Object... args) {
                        String owner = bootstrap.getOwner();
                        if (hazard[0] == null && !owner.equals("java/lang/invoke/LambdaMetafactory")
                                && !owner.equals("java/lang/invoke/StringConcatFactory")) {
                            hazard[0] = "invokedynamic " + owner + "." + bootstrap.getName();
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        return new ClassInfo(reader.getClassName(), references, hazard[0], async[0]);
    }

    /** {@code [[Lp/C;} to {@code p/C}; other names unchanged (primitive arrays name no class). */
    private static String elementClass(String name) {
        if (!name.startsWith("[")) {
            return name;
        }
        String element = name.substring(name.lastIndexOf('[') + 1);
        return element.startsWith("L") && element.endsWith(";") ? element.substring(1, element.length() - 1) : element;
    }

    /** InterProceduralCFGExtractor.isReflectiveCall, on internal names (change both together). */
    static boolean isReflectiveCall(String owner, String name) {
        return switch (owner) {
            case "java/lang/reflect/Method" -> name.equals("invoke");
            case "java/lang/reflect/Constructor" -> name.equals("newInstance");
            case "java/lang/Class" -> name.equals("newInstance") || name.equals("forName");
            case "java/lang/invoke/MethodHandle" -> name.startsWith("invoke");
            default -> false;
        };
    }

    /** SAGraph.is_async_entry, on bytecode names (change both together). */
    static boolean isAsyncEntry(String owner, String name, String desc) {
        if (ASYNC_ENTRY_METHODS.contains(name) || name.endsWith("Async")) {
            return true;
        }
        if (name.equals("start")) {
            return desc.equals("()V") || owner.startsWith("java/lang/Thread");
        }
        return owner.equals("java/lang/ref/Cleaner") && name.equals("register");
    }
}
