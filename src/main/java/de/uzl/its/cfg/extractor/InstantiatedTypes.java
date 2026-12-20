package de.uzl.its.cfg.extractor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sootup.core.jimple.common.Immediate;
import sootup.core.jimple.common.Value;
import sootup.core.jimple.common.constant.ClassConstant;
import sootup.core.jimple.common.constant.MethodHandle;
import sootup.core.jimple.common.constant.StringConstant;
import sootup.core.jimple.common.expr.AbstractInvokeExpr;
import sootup.core.jimple.common.expr.JDynamicInvokeExpr;
import sootup.core.jimple.common.expr.JNewExpr;
import sootup.core.jimple.common.expr.JSpecialInvokeExpr;
import sootup.core.jimple.common.expr.JStaticInvokeExpr;
import sootup.core.jimple.common.stmt.Stmt;
import sootup.core.model.SootClass;
import sootup.core.model.SootMethod;
import sootup.core.signatures.MethodSignature;
import sootup.core.types.ClassType;
import sootup.java.core.JavaIdentifierFactory;
import sootup.java.core.JavaSootClass;
import sootup.java.core.JavaSootMethod;
import sootup.java.core.views.JavaView;

/**
 * Which application objects library code can hold, for the callback rule (CallbackTargets): a
 * rapid type analysis (RTA) from the program's entry.
 *
 * <p>Library code can call back only into objects it is given (or creates by name, by reflection,
 * by deserialization). If the program never creates an instance of a class, library code cannot
 * call that class's overrides, so a callback there that would reach an assert does not count. The
 * analysis collects the application classes the program may instantiate ({@code I}) and the
 * methods it may run ({@code R}) from the roots, to a fixed point:
 *
 * <ul>
 *   <li>Roots: the entry, which must be {@code static void main(String[])} (nothing ran before it
 *       but the entry class's initializer, also a root), plus {@code --callback-rta-roots}; any
 *       other entry (a test method, an HTTP handler, a window inside main) is not analysed, as
 *       application code may have run before it and left objects in library state. A root must
 *       be static and take only primitives, Strings, boxes and arrays of them (its arguments come
 *       from outside: SWAT's driver builds them), and not be a JUnit or TestNG test.
 *   <li>Instantiated: {@code new T}; a reachable constructor of T ({@code T::new} run by the
 *       library); a class literal, {@code Class.forName("T")}, a string constant naming T, and every
 *       application class named in a non-class resource on the classpath (META-INF/services, a
 *       properties file: library code may instantiate it by name), their initializers reachable
 *       too; the functional interface of a lambda created (its default methods).
 *   <li>Reachable: static and special calls to the method they resolve to (or one it inherits);
 *       virtual and interface calls to every method with that sub-signature declared in an
 *       instantiated class or an application supertype of one; the initializers a reachable
 *       statement may trigger, and those of a class whose static method or constructor is
 *       reachable; lambda and method-reference targets; and every callback candidate
 *       (CallbackTargets.candidates) declared in an instantiated class or an application
 *       supertype of one (library code may call any of them).
 * </ul>
 *
 * <p>Gives up ({@link State#OPEN}: every candidate counts, as without the analysis) when a
 * reachable method may create application objects in a way the closure above does not see:
 * reflection (other than {@code forName} of a constant), method handles, {@code Unsafe},
 * class loaders, an {@code invokedynamic} other than a lambda or string concatenation, a native
 * application method, (de)serialization, and the JDK services that instantiate classes named in
 * properties or configuration ({@link #OPEN_PACKAGES}, {@link #OPEN_CLASSES}: ServiceLoader, java.beans, java.util.logging,
 * JAXP, URL handlers, javax.script, JNDI, RMI, JMX, ResourceBundle, JDBC's DriverManager,
 * Security providers, AWT and Swing), setting system properties, and any call into a class that
 * is not JDK and not application code (missing from the view, or classpath library code under
 * the instrumentation scope): third-party libraries instantiate classes by name; and an
 * application class with a supertype missing from the view (code we cannot see). A call is
 * checked by the library code it may run, not only by the owner it names
 * ({@link #libraryCodeOwners}): {@code Res.getBundle(n)} with {@code Res extends
 * ListResourceBundle} runs {@code ResourceBundle.getBundle}, and every subclass of an open class
 * is open.
 *
 * <p>Assumed, as everywhere in the extractor: the JVM is started without arguments that name an
 * application class (system properties such as {@code java.util.logging.config.class},
 * {@code java.security.manager}, {@code -javaagent}); SV-COMP and SWAT's harness start it so.
 */
final class InstantiatedTypes {

    private static final Logger logger = LoggerFactory.getLogger(InstantiatedTypes.class);

    enum State {
        /** The analysis ran to its fixed point: only candidates in {@link Result#reachable} count. */
        CLOSED,
        /** The analysis gave up: every candidate counts. */
        OPEN,
        /** The entry is not one the analysis applies to: every candidate counts. */
        NOT_APPLIED
    }

    /**
     * The analysis result. {@code nameInstantiated}: constructors and initializers of classes
     * library code may instantiate by name (resources, string constants): callbacks too, though
     * no library method declares them.
     */
    record Result(State state, String reason, Set<ClassType> instantiated, Set<SootMethod> reachable,
            Set<SootMethod> nameInstantiated) {

        /** Whether {@code candidate} may be called back (always, unless the analysis is closed). */
        boolean keeps(SootMethod candidate) {
            return state != State.CLOSED || reachable.contains(candidate);
        }

        Map<String, Object> metadata() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", state.name().toLowerCase());
            if (reason != null) {
                m.put("reason", reason);
            }
            if (state == State.CLOSED) {
                m.put("instantiated", instantiated.size());
                m.put("reachableMethods", reachable.size());
            }
            return m;
        }
    }

    /**
     * Packages (dotted prefixes) whose methods may instantiate application classes by name, by
     * reflection or by deserialization, or run application code we cannot see: a reachable call
     * to one makes the analysis open.
     */
    static final List<String> OPEN_PACKAGES = List.of(
            "java.lang.reflect.", "java.lang.invoke.", "java.lang.instrument.", "java.lang.management.",
            "sun.", "jdk.", "com.sun.", "java.beans.", "java.util.logging.", "java.util.prefs.", "javax.xml.",
            "org.xml.", "org.w3c.", "javax.script.", "javax.naming.", "java.rmi.", "javax.rmi.", "javax.management.",
            "javax.sql.", "javax.security.auth.", "java.awt.", "javax.swing.", "javax.sound.", "javax.imageio.",
            "javax.print.", "javax.accessibility.", "javax.tools.", "javax.annotation.processing.");

    /** Owners (dotted; their nested classes too) whose calls open the analysis, like {@link #OPEN_PACKAGES}. */
    static final Set<String> OPEN_CLASSES = Set.of(
            "java.lang.ClassLoader", "java.lang.Module", "java.lang.ModuleLayer", "java.security.SecureClassLoader",
            "java.net.URLClassLoader", "java.io.ObjectInputStream", "java.io.ObjectInput", "java.io.ObjectOutputStream",
            "java.io.ObjectOutput", "java.util.ServiceLoader", "java.util.ResourceBundle", "java.net.URL",
            "java.net.URLConnection", "java.net.JarURLConnection", "java.net.HttpURLConnection",
            "java.net.URLStreamHandler", "java.net.ContentHandler", "java.sql.DriverManager",
            "java.security.Security", "java.security.Policy", "java.security.Provider", "java.lang.System$LoggerFinder",
            "java.util.spi.ToolProvider");

    /** Single methods of otherwise harmless owners that open the analysis (owner.name). */
    static final Set<String> OPEN_METHODS = Set.of(
            "java.lang.System.setProperty", "java.lang.System.setProperties", "java.lang.System.getProperties",
            "java.lang.System.load", "java.lang.System.loadLibrary", "java.lang.System.getLogger",
            "java.lang.Runtime.load", "java.lang.Runtime.loadLibrary", "java.net.URI.toURL");

    /**
     * Methods of {@code java.lang.Class} that neither create objects nor hand out other classes
     * (a Class object reached through {@code getSuperclass} or {@code getDeclaredClasses} could
     * be initialized or instantiated by library code); every other Class method opens.
     */
    static final Set<String> HARMLESS_CLASS_METHODS = Set.of("getName", "getSimpleName", "getCanonicalName",
            "getTypeName", "getPackageName", "isInstance", "cast", "isArray", "isInterface", "isPrimitive",
            "isEnum", "isRecord", "isAnnotation", "isSynthetic", "isHidden", "isAssignableFrom",
            "desiredAssertionStatus", "hashCode", "equals", "toString", "getModifiers", "getResource",
            "getResourceAsStream", "isAnonymousClass", "isLocalClass", "isMemberClass", "descriptorString",
            "toGenericString");

    private static final Set<String> TEST_ANNOTATION_PREFIXES = Set.of("org.junit.", "junit.", "org.testng.");

    private final JavaView view;
    private final ClinitTargets clinit;
    private final Set<String> namedInResources;

    private final Set<ClassType> instantiated = new LinkedHashSet<>();
    /** Instantiated classes and their application supertypes: whose methods library code may call. */
    private final Set<ClassType> live = new LinkedHashSet<>();
    private final Set<SootMethod> reachable = new LinkedHashSet<>();
    private final Set<SootMethod> nameInstantiated = new LinkedHashSet<>();
    private final Deque<SootMethod> work = new ArrayDeque<>();
    /** Sub-signatures of the virtual and interface calls seen so far. */
    private final Set<String> virtualSubSignatures = new HashSet<>();
    private final Map<ClassType, List<SootMethod>> candidatesByClass = new HashMap<>();
    private final Set<ClassType> initialized = new HashSet<>();
    private final Set<ClassType> checkedSupertypes = new HashSet<>();
    private String openReason;

    private InstantiatedTypes(JavaView view, ClinitTargets clinit, Collection<SootMethod> candidates,
            Set<String> namedInResources) {
        this.view = view;
        this.clinit = clinit;
        this.namedInResources = namedInResources;
        for (SootMethod c : candidates) {
            candidatesByClass.computeIfAbsent(c.getDeclaringClassType(), k -> new ArrayList<>()).add(c);
        }
    }

    /**
     * Runs the analysis from {@code entry} and {@code roots}; {@code candidates} are the callback
     * candidates (CallbackTargets.candidates), {@code namedInResources} what
     * {@link #namesInResources} found on the classpath.
     */
    static Result analyse(JavaView view, ClinitTargets clinit, SootMethod entry, List<SootMethod> roots,
            Collection<SootMethod> candidates, Set<String> namedInResources) {
        if (!isMain(entry) && roots.isEmpty()) {
            return new Result(State.NOT_APPLIED, "entry " + entry.getSignature() + " is not static main(String[]) "
                    + "and no --callback-rta-roots", Set.of(), Set.of(), Set.of());
        }
        InstantiatedTypes rta = new InstantiatedTypes(view, clinit, candidates, namedInResources);
        List<SootMethod> all = new ArrayList<>();
        all.add(entry);
        all.addAll(roots);
        for (SootMethod root : all) {
            String test = testAnnotation(root);
            if (test != null) {
                return new Result(State.OPEN, "root " + root.getSignature() + " is a test (" + test + ")",
                        Set.of(), Set.of(), Set.of());
            }
            if (!isMain(root) && !takesOnlyValues(root)) {
                // Its receiver or arguments come from outside (SWAT's driver builds them): any class
                return new Result(State.OPEN, "root " + root.getSignature() + " is not static or takes objects",
                        Set.of(), Set.of(), Set.of());
            }
        }
        return rta.run(all);
    }

    private Result run(List<SootMethod> roots) {
        // Classes the library may instantiate by name: everything named in a resource
        de.uzl.its.cfg.ExtractorView.classpathClasses(view).filter(SootClass::isApplicationClass).forEach(c -> {
            String name = c.getType().getFullyQualifiedName();
            if (namedInResources.contains(name) || namedInResources.contains(name.replace('$', '.'))) {
                instantiateByName(c.getType(), "named in a classpath resource");
            }
        });
        roots.forEach(this::reach);
        while (!work.isEmpty() && openReason == null) {
            process(work.poll());
        }
        if (openReason != null) {
            return new Result(State.OPEN, openReason, Set.of(), Set.of(), Set.of());
        }
        return new Result(State.CLOSED, null, instantiated, reachable, nameInstantiated);
    }

    private void open(String reason) {
        if (openReason == null) {
            openReason = reason;
        }
    }

    private void reach(SootMethod method) {
        if (reachable.add(method)) {
            work.add(method);
        }
    }

    private void process(SootMethod method) {
        ClassType owner = method.getDeclaringClassType();
        if (method.isNative()) {
            open("native application method " + method.getSignature());
            return;
        }
        if (method.isStatic() || method.getName().equals("<init>")) {
            initialize(owner);
        }
        if (method.getName().equals("<init>")) {
            instantiate(owner); // also T::new run by library code
        }
        if (!method.hasBody()) {
            return;
        }
        for (Stmt stmt : method.getBody().getControlFlowGraph().getStmts()) {
            // SWAT's helpers get names as strings (Witness.recordValue(.., "Main", ..)) and never load them
            boolean helper = stmt.isInvokableStmt() && stmt.asInvokableStmt().getInvokeExpr()
                    .map(i -> !clinit.isApplicationClass(i.getMethodSignature().getDeclClassType())
                            && DataflowFacts.modelledNoCallback(i)).orElse(false);
            for (Value value : stmt.getUsesAndDefs()) {
                if (!(helper && value instanceof StringConstant)) {
                    use(value, method, stmt);
                }
            }
            for (ClassType triggered : ClinitTargets.triggeredClasses(stmt)) {
                initialize(triggered);
            }
            if (!stmt.isInvokableStmt()) {
                continue;
            }
            Optional<AbstractInvokeExpr> invoke = stmt.asInvokableStmt().getInvokeExpr();
            if (invoke.isPresent()) {
                if (!helper) {
                    invoke.get().getArgs().forEach(arg -> use(arg, method, stmt));
                }
                call(invoke.get(), method, stmt);
            }
            if (openReason != null) {
                return;
            }
        }
    }

    private void use(Value value, SootMethod method, Stmt stmt) {
        if (value instanceof JNewExpr newExpr) {
            instantiate(newExpr.getType());
        } else if (value instanceof ClassConstant constant) {
            classOfConstant(constant).ifPresent(t -> instantiateByName(t, null));
        } else if (value instanceof StringConstant string) {
            String s = string.getValue();
            // A name the library may load (a property value, a factory name): a class it may instantiate
            if (looksLikeClassName(s)) {
                for (String name : List.of(s.replace('/', '.'), s)) {
                    ClassType t = JavaIdentifierFactory.getInstance().getClassType(name);
                    if (clinit.isApplicationClass(t)) {
                        instantiateByName(t, "named by a string constant in " + method.getSignature());
                    }
                }
            }
        }
    }

    private void call(AbstractInvokeExpr invoke, SootMethod caller, Stmt stmt) {
        if (invoke instanceof JDynamicInvokeExpr indy) {
            Optional<Set<SootMethod>> targets = CallbackTargets.lambdaTargets(indy, view);
            if (targets.isEmpty()) {
                open("invokedynamic " + indy.getBootstrapMethodSignature() + " in " + caller.getSignature());
                return;
            }
            targets.get().forEach(this::reach);
            // The lambda object implements the functional interface (and markers): its default methods
            if (indy.getMethodSignature().getType() instanceof ClassType functional) {
                makeLive(functional);
            }
            for (Immediate arg : indy.getBootstrapArgs()) {
                if (arg instanceof ClassConstant marker) {
                    classOfConstant(marker).ifPresent(this::makeLive);
                }
                if (arg instanceof MethodHandle handle && handle.isMethodRef()
                        && (handle.getKind() == MethodHandle.Kind.REF_INVOKE_VIRTUAL
                                || handle.getKind() == MethodHandle.Kind.REF_INVOKE_INTERFACE)
                        && handle.getReferenceSignature() instanceof MethodSignature sig) {
                    virtualCall(sig.getSubSignature().toString()); // Foo::m dispatches on its receiver
                }
            }
            return;
        }
        MethodSignature sig = invoke.getMethodSignature();
        String owner = sig.getDeclClassType().getFullyQualifiedName();
        String name = sig.getName();
        if (!clinit.isApplicationClass(sig.getDeclClassType()) && DataflowFacts.modelledNoCallback(invoke)) {
            // SWAT's helpers, hand-written library facts: run no application code. (The SV-COMP
            // Verifier is application code and followed: nondetObject calls the factory.)
            return;
        }
        if (owner.equals("java.lang.Class") && name.equals("forName") && !invoke.getArgs().isEmpty()
                && invoke.getArg(0) instanceof StringConstant constant) {
            ClassType t = JavaIdentifierFactory.getInstance().getClassType(constant.getValue());
            if (clinit.isApplicationClass(t)) {
                instantiateByName(t, null);
            }
            return;
        }
        String reason = InterProceduralCFGExtractor.isReflectiveCall(invoke) ? "reflective call" : null;
        // The code that runs need not be the named owner's: Res.getBundle (Res extends
        // ListResourceBundle) runs ResourceBundle.getBundle
        for (ClassType t : reason == null ? libraryCodeOwners(sig) : List.<ClassType>of()) {
            String inherited = t.equals(sig.getDeclClassType()) ? "" : " (inherited from " + t + ")";
            String why = openingCall(t.getFullyQualifiedName(), name);
            if (why == null && view.getClass(t).isEmpty()) {
                why = "call into a class missing from the classpath";
            } else if (why == null && isClasspathLibrary(t)) {
                why = "call into classpath library code";
            }
            if (why != null) {
                reason = why + inherited;
                break;
            }
        }
        if (reason != null) {
            open(reason + ": " + sig + " in " + caller.getSignature() + " (" + stmt + ")");
            return;
        }
        checkSupertypes(sig.getDeclClassType());
        if (invoke instanceof JStaticInvokeExpr || invoke instanceof JSpecialInvokeExpr) {
            // The method the call resolves to, or one it inherits (a superset)
            Stream.concat(Stream.of(sig.getDeclClassType()), supertypes(sig.getDeclClassType()))
                    .filter(clinit::isApplicationClass)
                    .forEach(t -> view.getClass(t).flatMap(c -> c.getMethod(sig.getSubSignature())).ifPresent(this::reach));
        } else {
            virtualCall(sig.getSubSignature().toString());
        }
    }

    /**
     * The classes whose code a call to {@code sig} may run, each to be checked against the open
     * lists, the named owner first. The superclass chain from the owner: an application class
     * declaring the method ends it (the code that runs is application code, analysed itself;
     * overrides are application code too); from the first library (or missing) class on, every
     * class to {@code Object} (the method that runs, and a subclass of an open class is open: its
     * methods may use the inherited ones). If no class on the chain declares the method, the
     * library interfaces of the owner that do (a default method may run). Not every interface: the
     * JDK's classes implement interfaces of open packages ({@code Class} a
     * {@code java.lang.invoke.TypeDescriptor}).
     */
    private List<ClassType> libraryCodeOwners(MethodSignature sig) {
        ClassType named = sig.getDeclClassType();
        String sub = sig.getSubSignature().toString();
        Set<ClassType> result = new LinkedHashSet<>(List.of(named));
        boolean library = false;
        boolean declared = false;
        Set<ClassType> seen = new HashSet<>();
        for (ClassType t = named; t != null && seen.add(t); ) {
            Optional<JavaSootClass> c = view.getClass(t);
            library |= c.isEmpty() || isLibrary(t);
            if (library) {
                result.add(t);
            }
            if (c.isEmpty()) {
                return new ArrayList<>(result);
            }
            if (declares(c.get(), sub)) {
                if (!library) {
                    return List.of(named);
                }
                declared = true;
            }
            t = c.get().getSuperclass().orElse(null);
        }
        if (!declared) {
            for (ClassType t : supertypes(named).toList()) {
                if (isLibrary(t) && view.getClass(t).map(c -> c.isInterface() && declares(c, sub)).orElse(false)) {
                    result.add(t);
                }
            }
        }
        return new ArrayList<>(result);
    }

    private static boolean declares(JavaSootClass c, String subSignature) {
        return c.getMethods().stream().anyMatch(m -> m.getSubSignature().toString().equals(subSignature));
    }

    private boolean isLibrary(ClassType t) {
        return !clinit.isApplicationClass(t) || isClasspathLibrary(t);
    }

    /** Why a call to {@code owner.name} opens the analysis, or null. */
    static String openingCall(String owner, String name) {
        if (owner.equals("java.lang.Class")) {
            return HARMLESS_CLASS_METHODS.contains(name) ? null : "Class." + name;
        }
        if (OPEN_METHODS.contains(owner + "." + name)) {
            return "library service";
        }
        for (String prefix : OPEN_PACKAGES) {
            if (owner.startsWith(prefix)) {
                return "library service";
            }
        }
        int nested = owner.indexOf('$');
        if (OPEN_CLASSES.contains(nested < 0 ? owner : owner.substring(0, nested))) {
            return "library service";
        }
        return null;
    }

    private void virtualCall(String subSignature) {
        if (!virtualSubSignatures.add(subSignature)) {
            return;
        }
        for (ClassType t : new ArrayList<>(live)) {
            view.getClass(t).ifPresent(c -> c.getMethods().stream()
                    .filter(m -> !m.isStatic() && m.getSubSignature().toString().equals(subSignature))
                    .forEach(this::reach));
        }
    }

    private void instantiate(ClassType type) {
        checkSupertypes(type);
        if (!clinit.isApplicationClass(type) || !instantiated.add(type)) {
            return;
        }
        makeLive(type);
    }

    /** {@code type} may be instantiated by library code from its name or Class object. */
    private void instantiateByName(ClassType type, String why) {
        initialize(type);
        instantiate(type);
        if (why != null) {
            view.getClass(type).ifPresent(c -> c.getMethods().stream()
                    .filter(m -> m.getName().equals("<init>"))
                    .forEach(m -> {
                        nameInstantiated.add(m);
                        reach(m);
                    }));
            nameInstantiated.addAll(initializers(type));
        }
    }

    /** {@code type} and its application supertypes: their callbacks and virtual methods may run. */
    private void makeLive(ClassType type) {
        checkSupertypes(type);
        Stream.concat(Stream.of(type), supertypes(type)).filter(clinit::isApplicationClass).forEach(t -> {
            if (!live.add(t)) {
                return;
            }
            candidatesByClass.getOrDefault(t, List.of()).forEach(this::reach);
            view.getClass(t).ifPresent(c -> c.getMethods().stream()
                    .filter(m -> !m.isStatic() && virtualSubSignatures.contains(m.getSubSignature().toString()))
                    .forEach(this::reach));
        });
    }

    private void initialize(ClassType type) {
        if (clinit.isApplicationClass(type) && initialized.add(type)) {
            checkSupertypes(type);
            initializers(type).forEach(this::reach);
        }
    }

    /** The static initializers initializing {@code type} may run: its own and its application supertypes'. */
    private List<SootMethod> initializers(ClassType type) {
        List<SootMethod> result = new ArrayList<>();
        Stream.concat(Stream.of(type), supertypes(type)).filter(clinit::isApplicationClass)
                .forEach(t -> view.getClass(t).flatMap(c -> c.getMethodsByName("<clinit>").stream()
                        .map(m -> (SootMethod) m).findFirst()).ifPresent(result::add));
        return result;
    }

    /**
     * An application class with a supertype missing from the view inherits code we cannot see
     * (its constructors call one, a virtual call may run one): open.
     */
    private void checkSupertypes(ClassType type) {
        if (!clinit.isApplicationClass(type) || !checkedSupertypes.add(type)) {
            return;
        }
        Deque<ClassType> todo = new ArrayDeque<>(List.of(type));
        Set<ClassType> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            ClassType t = todo.poll();
            if (!seen.add(t)) {
                continue;
            }
            Optional<JavaSootClass> c = view.getClass(t);
            if (c.isEmpty()) {
                open("supertype " + t + " of " + type + " is missing from the classpath");
                return;
            }
            c.get().getSuperclass().ifPresent(todo::add);
            todo.addAll(c.get().getInterfaces());
        }
    }

    private Stream<ClassType> supertypes(ClassType type) {
        Set<ClassType> result = new LinkedHashSet<>();
        try {
            view.getTypeHierarchy().superClassesOf(type).forEach(result::add);
            view.getTypeHierarchy().implementedInterfacesOf(type).forEach(result::add);
        } catch (RuntimeException e) {
            // a supertype missing from the view: its code is never called (a call to it opens)
        }
        return new ArrayList<>(result).stream();
    }

    private static boolean isClasspathLibrary(ClassType type) {
        de.uzl.its.cfg.ApplicationScope.Result scope = de.uzl.its.cfg.ApplicationScope.current();
        return scope != null && scope.isClasspathLibrary(type.getFullyQualifiedName());
    }

    private static Optional<ClassType> classOfConstant(ClassConstant constant) {
        String v = constant.getValue();
        int dims = 0;
        while (dims < v.length() && v.charAt(dims) == '[') {
            dims++;
        }
        v = v.substring(dims);
        if (v.startsWith("L") && v.endsWith(";")) {
            v = v.substring(1, v.length() - 1);
        } else if (dims > 0) {
            return Optional.empty(); // an array of a primitive type
        }
        return Optional.of(JavaIdentifierFactory.getInstance().getClassType(v.replace('/', '.')));
    }

    private static boolean looksLikeClassName(String s) {
        if (s.isEmpty() || s.length() > 512) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isJavaIdentifierPart(c) && c != '.' && c != '/') {
                return false;
            }
        }
        return Character.isJavaIdentifierStart(s.charAt(0));
    }

    static boolean isMain(SootMethod m) {
        return m.isStatic() && m.getName().equals("main")
                && IntraProceduralCFGExtractor.jvmDescriptor(m).equals("([Ljava/lang/String;)V");
    }

    private static final Set<String> VALUE_PARAMETERS = Set.of("java.lang.String", "java.lang.Integer",
            "java.lang.Long", "java.lang.Short", "java.lang.Byte", "java.lang.Character", "java.lang.Boolean",
            "java.lang.Float", "java.lang.Double");

    /** A static method whose parameters are primitives, Strings, boxes or arrays of them. */
    private static boolean takesOnlyValues(SootMethod m) {
        if (!m.isStatic()) {
            return false;
        }
        for (sootup.core.types.Type t : m.getParameterTypes()) {
            sootup.core.types.Type base = t instanceof sootup.core.types.ArrayType a ? a.getBaseType() : t;
            if (!(base instanceof sootup.core.types.PrimitiveType)
                    && !(base instanceof ClassType c && VALUE_PARAMETERS.contains(c.getFullyQualifiedName()))) {
                return false;
            }
        }
        return true;
    }

    /** The test annotation on {@code root} or a method of its class (a test class), or null. */
    private static String testAnnotation(SootMethod root) {
        if (!(root instanceof JavaSootMethod)) {
            return null;
        }
        for (var a : ((JavaSootMethod) root).getAnnotations()) {
            String n = a.getAnnotation().getFullyQualifiedName();
            if (TEST_ANNOTATION_PREFIXES.stream().anyMatch(n::startsWith)) {
                return n;
            }
        }
        return null;
    }

    /**
     * Every name that a non-class resource on {@code classpath} (also inside archives, nested
     * ones too) may give a class: each run of identifier characters, dots and slashes, split at
     * the dots and slashes, and every contiguous sequence of its parts joined with dots
     * ({@code Lcom/x/Foo;} gives {@code com.x.Foo} among others). Read as ISO-8859-1, which keeps
     * the ASCII of UTF-8. Null if the classpath cannot be read (then every application class
     * counts as named).
     */
    static Set<String> namesInResources(List<Path> classpath) {
        Set<String> names = new HashSet<>();
        for (Path entry : classpath) {
            try {
                if (Files.isDirectory(entry)) {
                    try (Stream<Path> files = Files.walk(entry)) {
                        for (Path file : (Iterable<Path>) files::iterator) {
                            if (!Files.isRegularFile(file)) {
                                continue;
                            }
                            String n = file.getFileName().toString();
                            if (n.endsWith(".jar") || n.endsWith(".zip")) {
                                scanArchive(file, names);
                            } else if (!n.endsWith(".class")) {
                                addNames(Files.readAllBytes(file), names);
                            }
                        }
                    }
                } else if (Files.isRegularFile(entry)) {
                    scanArchive(entry, names);
                }
            } catch (IOException | RuntimeException e) {
                logger.warn("Could not scan {} for class names in resources: {}", entry, e.toString());
                return null;
            }
        }
        return names;
    }

    private static void scanArchive(Path archive, Set<String> names) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.isDirectory() || e.getName().endsWith(".class")) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(e)) {
                    byte[] bytes = in.readAllBytes();
                    if (e.getName().endsWith(".jar") || e.getName().endsWith(".zip")) {
                        scanNested(bytes, names);
                    } else {
                        addNames(bytes, names);
                    }
                }
            }
        }
    }

    private static void scanNested(byte[] jar, Set<String> names) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(jar))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                if (e.isDirectory() || e.getName().endsWith(".class")) {
                    continue;
                }
                byte[] bytes = in.readAllBytes();
                if (e.getName().endsWith(".jar") || e.getName().endsWith(".zip")) {
                    scanNested(bytes, names);
                } else {
                    addNames(bytes, names);
                }
            }
        }
    }

    static void addNames(byte[] bytes, Set<String> names) {
        String text = new String(bytes, StandardCharsets.ISO_8859_1);
        int i = 0;
        while (i < text.length()) {
            if (!isNameChar(text.charAt(i))) {
                i++;
                continue;
            }
            int start = i;
            while (i < text.length() && isNameChar(text.charAt(i))) {
                i++;
            }
            String[] parts = text.substring(start, i).split("[./]+");
            for (int a = 0; a < parts.length; a++) {
                StringBuilder sb = new StringBuilder();
                for (int b = a; b < parts.length && b < a + 64; b++) {
                    if (parts[b].isEmpty()) {
                        break;
                    }
                    if (b > a) {
                        sb.append('.');
                    }
                    sb.append(parts[b]);
                    names.add(sb.toString());
                }
            }
        }
    }

    private static boolean isNameChar(char c) {
        return c < 128 && (Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '.' || c == '/');
    }
}
