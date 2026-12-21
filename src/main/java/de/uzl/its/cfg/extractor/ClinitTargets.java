package de.uzl.its.cfg.extractor;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import sootup.core.jimple.common.Immediate;
import sootup.core.jimple.common.Value;
import sootup.core.jimple.common.constant.ClassConstant;
import sootup.core.jimple.common.expr.AbstractInvokeExpr;
import sootup.core.jimple.common.expr.JDynamicInvokeExpr;
import sootup.core.jimple.common.expr.JNewExpr;
import sootup.core.jimple.common.expr.JSpecialInvokeExpr;
import sootup.core.jimple.common.expr.JStaticInvokeExpr;
import sootup.core.jimple.common.ref.JStaticFieldRef;
import sootup.core.jimple.common.stmt.Stmt;
import sootup.core.model.SootClass;
import sootup.core.model.SootMethod;
import sootup.core.signatures.MethodSignature;
import sootup.core.typehierarchy.TypeHierarchy;
import sootup.core.types.ClassType;
import sootup.java.core.JavaIdentifierFactory;
import sootup.java.core.views.JavaView;

/**
 * Which statements may run a static initializer that can reach an assertion point.
 *
 * <p>A {@code <clinit>} is never called explicitly: the JVM runs it when a class is first used.
 * So it is not in the graph, and an assert inside it would be unreachable, and every path to the
 * statement that triggers it pruned (with {@code --sinks}, a sink call counts as an assertion point
 * here too, see SinkCalls; {@link #forSinks} answers for the sink targets alone). SWAT masks the initializer's own branches in its walk, so
 * the graph need not describe them; it only has to keep the paths to a trigger interesting. That
 * is what {@link #triggersTarget} answers: a statement that may initialize a class whose
 * initializer (or one of its supertypes') may reach an assert is itself an assertion point.
 *
 * <p>Which use of a class comes first is only known at run time, so every trigger counts. The
 * analysis over-approximates in other ways too, which only costs pruning: calls are followed to
 * every application override, initializers of classes touched on the way are included, and an
 * {@code invokedynamic} other than a lambda or string concatenation, or a reflective call, counts
 * as reaching an assert. Calls into library code are not followed (the same assumption the graph
 * makes everywhere else). {@link #mayReachTarget} answers the same for any method, for
 * {@link CallbackTargets}.
 */
final class ClinitTargets {

    private final JavaView view;
    private final TypeHierarchy hierarchy;
    /** The class whose initializer has run before the analysed entry method starts. */
    private final ClassType entryClass;
    private final Map<ClassType, Boolean> initReachesTarget = new HashMap<>();
    /**
     * Statements that are target points besides an AssertionError allocation (and a user
     * {@code @Target}): sink calls with {@code --sinks} (SinkCalls); none by default.
     */
    private final java.util.function.Predicate<Stmt> isTarget;
    /**
     * The classes in which an AssertionError allocation is a target point: every class (asserts,
     * valid-assert), or only SWAT's sink oracle ({@link #forSinks}). A user {@code @Target} counts
     * only in the first case.
     */
    private final java.util.function.Predicate<ClassType> assertsIn;
    private final boolean userTargets;

    ClinitTargets(JavaView view, ClassType entryClass) {
        this(view, entryClass, stmt -> false);
    }

    ClinitTargets(JavaView view, ClassType entryClass, java.util.function.Predicate<Stmt> isTarget) {
        this(view, entryClass, isTarget, type -> true, true);
    }

    private ClinitTargets(JavaView view, ClassType entryClass, java.util.function.Predicate<Stmt> isTarget,
            java.util.function.Predicate<ClassType> assertsIn, boolean userTargets) {
        this.view = view;
        this.hierarchy = view.getTypeHierarchy();
        this.entryClass = entryClass;
        this.isTarget = isTarget;
        this.assertsIn = assertsIn;
        this.userTargets = userTargets;
    }

    /**
     * The same analysis for the sink targets alone ({@code sinkPointIds}, SWAT's no-injection
     * property): a sink call, or an AssertionError allocation in SWAT's sink oracle (the check
     * before a sink call, in prepared classes); the program's own asserts are not targets there.
     */
    static ClinitTargets forSinks(JavaView view, ClassType entryClass, java.util.function.Predicate<Stmt> isSinkStmt) {
        return new ClinitTargets(view, entryClass, isSinkStmt,
                type -> SinkCalls.jvmName(type).equals(de.uzl.its.cfg.sinks.SinkList.ORACLE_CLASS), false);
    }

    /** Whether {@code stmt} may run a static initializer that can reach an assertion point. */
    boolean triggersTarget(Stmt stmt) {
        return triggeredClasses(stmt).stream().anyMatch(this::initMayReachTarget);
    }

    /**
     * The classes {@code stmt} may initialize: by {@code new}, a static call or a static field,
     * and by creating a lambda or method reference ({@code LambdaMetafactory}): the new object's
     * class implements the functional interface (and the marker interfaces of
     * {@code altMetafactory}), and initializing it initializes those of its superinterfaces that
     * declare a default method (JVMS 5.5). {@link #initMayReachTarget} takes every supertype of
     * an interface, a superset of those.
     */
    static Set<ClassType> triggeredClasses(Stmt stmt) {
        Set<ClassType> classes = new LinkedHashSet<>();
        for (Value value : stmt.getUsesAndDefs()) {
            if (value instanceof JNewExpr) {
                classes.add(((JNewExpr) value).getType());
            } else if (value instanceof JStaticFieldRef) {
                classes.add(((JStaticFieldRef) value).getFieldSignature().getDeclClassType());
            }
        }
        if (stmt.isInvokableStmt()) {
            stmt.asInvokableStmt().getInvokeExpr().ifPresent(invoke -> {
                if (invoke instanceof JStaticInvokeExpr) {
                    classes.add(invoke.getMethodSignature().getDeclClassType());
                } else if (invoke instanceof JDynamicInvokeExpr indy && indy.getBootstrapMethodSignature()
                        .getDeclClassType().getFullyQualifiedName().equals("java.lang.invoke.LambdaMetafactory")) {
                    if (indy.getMethodSignature().getType() instanceof ClassType functional) {
                        classes.add(functional);
                    }
                    for (Immediate arg : indy.getBootstrapArgs()) {
                        if (arg instanceof ClassConstant marker && marker.isRefType()) {
                            String name = marker.getValue();
                            classes.add(JavaIdentifierFactory.getInstance().getClassType(
                                    name.substring(1, name.length() - 1).replace('/', '.')));
                        }
                    }
                }
            });
        }
        return classes;
    }

    /** Initializing {@code type} also initializes its superclasses (and may its interfaces). */
    private boolean initMayReachTarget(ClassType type) {
        if (!isApplicationClass(type) || type.equals(entryClass)) {
            return false;
        }
        return Stream.concat(Stream.of(type), supertypes(type))
                .filter(t -> !t.equals(entryClass))
                .anyMatch(this::clinitMayReachTarget);
    }

    private boolean clinitMayReachTarget(ClassType type) {
        Boolean cached = initReachesTarget.get(type);
        if (cached != null) {
            return cached;
        }
        // Cycles between initializers end here: a class already being analysed adds nothing new.
        initReachesTarget.put(type, false);
        boolean result = reachesTarget(type);
        initReachesTarget.put(type, result);
        return result;
    }

    /** A worklist over the methods {@code type}'s initializer may run, transitively. */
    private boolean reachesTarget(ClassType type) {
        Optional<SootMethod> clinit = view.getClass(type).flatMap(c -> c.getMethodsByName("<clinit>").stream()
                .map(m -> (SootMethod) m).findFirst());
        return clinit.isPresent() && reachesTargetFrom(clinit.get(), type);
    }

    /**
     * A static method or a constructor initializes its class when it is run (JVMS 5.5). A call
     * names the class (a trigger, see {@link #triggeredClasses}); a method reference
     * ({@code Foo::m}, {@code Foo::new}) does not: the class is initialized only when the lambda
     * object runs it, which may be library code (a callback) or a {@code <clinit>} (the worklist
     * of {@link #reachesTargetFrom}). Direct calls are counted twice, which costs nothing.
     */
    private static boolean initializesItsClass(SootMethod method) {
        return method.isStatic() || method.getName().equals("<init>");
    }

    /** Whether running {@code method} may reach an assertion point, through calls and initializers. */
    boolean mayReachTarget(SootMethod method) {
        return reachesTargetFrom(method, null);
    }

    /** A worklist over the methods {@code start} may run, transitively; {@code self} is the class being initialized, if any. */
    private boolean reachesTargetFrom(SootMethod start, ClassType self) {
        Deque<SootMethod> work = new ArrayDeque<>();
        Set<MethodSignature> seen = new HashSet<>();
        work.add(start);
        seen.add(start.getSignature());
        while (!work.isEmpty()) {
            SootMethod method = work.poll();
            if (userTargets && isUserTarget(method)) {
                return true; // a hand-written @Target (user facts): its entry is an assertion point
            }
            if (initializesItsClass(method) && !method.getDeclaringClassType().equals(self)
                    && initMayReachTarget(method.getDeclaringClassType())) {
                return true;
            }
            if (!method.hasBody()) {
                continue;
            }
            for (Stmt stmt : method.getBody().getControlFlowGraph().getStmts()) {
                if ((isAssertionAllocation(stmt) && assertsIn.test(method.getDeclaringClassType())) || isTarget.test(stmt)) {
                    return true;
                }
                for (ClassType touched : triggeredClasses(stmt)) {
                    if (!touched.equals(self) && initMayReachTarget(touched)) {
                        return true;
                    }
                }
                if (!stmt.isInvokableStmt()) {
                    continue;
                }
                Optional<AbstractInvokeExpr> invoke = stmt.asInvokableStmt().getInvokeExpr();
                if (invoke.isEmpty()) {
                    continue;
                }
                if (invoke.get() instanceof JDynamicInvokeExpr indy) {
                    Optional<Set<SootMethod>> targets = CallbackTargets.lambdaTargets(indy, view);
                    if (targets.isEmpty()) {
                        return true; // an invokedynamic we cannot see through
                    }
                    for (SootMethod target : targets.get()) {
                        if (seen.add(target.getSignature())) {
                            work.add(target);
                        }
                    }
                    continue;
                }
                if (InterProceduralCFGExtractor.isReflectiveCall(invoke.get())) {
                    return true;
                }
                for (SootMethod callee : possibleCallees(invoke.get())) {
                    if (seen.add(callee.getSignature())) {
                        work.add(callee);
                    }
                }
            }
        }
        return false;
    }

    /**
     * The static initializers initializing {@code type} may run: its own and those of its
     * application supertypes, except {@code entryClass}'s, which has run before main.
     */
    java.util.List<SootMethod> initializers(ClassType type, ClassType entryClass) {
        java.util.List<SootMethod> result = new java.util.ArrayList<>();
        if (!isApplicationClass(type)) {
            return result;
        }
        Stream.concat(Stream.of(type), supertypes(type))
                .filter(t -> !t.equals(entryClass))
                .forEach(t -> view.getClass(t).flatMap(c -> c.getMethodsByName("<clinit>").stream()
                        .map(m -> (SootMethod) m).findFirst()).ifPresent(result::add));
        return result;
    }

    /** A method a hand-written fact makes a target (user facts, {@code @Target}). */
    static boolean isUserTarget(SootMethod method) {
        de.uzl.its.cfg.facts.UserFacts facts = de.uzl.its.cfg.facts.UserFacts.current();
        return facts.enabled() && facts.target(method.getDeclaringClassType().getFullyQualifiedName().replace('.', '/'),
                method.getName(), IntraProceduralCFGExtractor.jvmDescriptor(method)) != null;
    }

    private static boolean isAssertionAllocation(Stmt stmt) {
        return stmt.getUsesAndDefs().stream().anyMatch(value -> value instanceof JNewExpr
                && ((JNewExpr) value).getType().getFullyQualifiedName().equals("java.lang.AssertionError"));
    }

    /**
     * Every application method a call naming {@code sig} may run: the declaration it resolves to
     * in the named class or its superclasses, and every override in an application subtype -- also
     * when the named class is a library class (an application subclass of java.io.PrintWriter).
     */
    Set<SootMethod> possibleCallees(MethodSignature sig) {
        return possibleCallees(sig, false, false);
    }

    /**
     * Every application method {@code invoke} may run. Static and special calls have no dynamic
     * dispatch: they run what the JVM resolves from the class the bytecode names (as
     * ReceiverTypeResolver.resolveNamed), never an override in a subtype. Above all, a
     * constructor's {@code super(...)} call ({@code Object.<init>()}) runs that one constructor,
     * not the no-argument constructor of every application class, which would make their static
     * initializers count as reachable (ClinitTargets counts the class of every constructor it
     * walks). Where the resolution is not certain (the chain leaves the view, no class of it
     * declares the method, an interface default method), every override counts, as for a virtual
     * call.
     */
    Set<SootMethod> possibleCallees(AbstractInvokeExpr invoke) {
        return possibleCallees(invoke.getMethodSignature(), invoke instanceof JStaticInvokeExpr,
                invoke instanceof JSpecialInvokeExpr);
    }

    private Set<SootMethod> possibleCallees(MethodSignature sig, boolean isStatic, boolean isSpecial) {
        if (hierarchy instanceof sootup.core.typehierarchy.MutableTypeHierarchy mutable
                && mutable.getModificationCount() != calleesModificationCount) {
            // A type added to the hierarchy since (resolved on demand) may add a subtype
            calleesBySignature.clear();
            staticCallees.clear();
            specialCallees.clear();
            calleesModificationCount = mutable.getModificationCount();
        }
        java.util.Map<MethodSignature, Set<SootMethod>> cache = isStatic ? staticCallees
                : isSpecial ? specialCallees : calleesBySignature;
        Set<SootMethod> cached = cache.get(sig);
        if (cached == null) {
            Optional<Set<SootMethod>> exact = isStatic || isSpecial ? resolveNamed(sig, isStatic) : Optional.empty();
            cached = java.util.Collections.unmodifiableSet(exact.orElseGet(() -> computePossibleCallees(sig)));
            cache.put(sig, cached);
        }
        return cached;
    }

    /**
     * The application method a static or special call runs, if the JVM's resolution is certain
     * here: a constructor of the named class; else the first class of the named class's
     * superclass chain that declares the sub-signature (invokespecial skips static methods). Empty
     * set: what runs is library code. Empty optional: not certain (see possibleCallees).
     */
    private Optional<Set<SootMethod>> resolveNamed(MethodSignature sig, boolean isStatic) {
        ClassType type = sig.getDeclClassType();
        if (sig.getName().equals("<init>")) {
            Optional<? extends SootClass> named = view.getClass(type);
            if (named.isEmpty()) {
                return Optional.of(Set.of()); // a library class outside the view: library code
            }
            Optional<? extends SootMethod> ctor = named.get().getMethod(sig.getSubSignature());
            if (ctor.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(isApplicationClass(type) ? Set.of(ctor.get()) : Set.of());
        }
        Set<ClassType> seen = new HashSet<>();
        while (type != null && seen.add(type)) {
            Optional<? extends SootClass> c = view.getClass(type);
            if (c.isEmpty()) {
                return Optional.empty(); // the chain leaves the view
            }
            Optional<? extends SootMethod> found = c.get().getMethod(sig.getSubSignature())
                    .filter(m -> isStatic || !m.isStatic());
            if (found.isPresent()) {
                if (found.get().isStatic() != isStatic || found.get().isAbstract()) {
                    return Optional.empty(); // a linkage error at run time: leave it to the general rule
                }
                return Optional.of(isApplicationClass(type) ? Set.of(found.get()) : Set.of());
            }
            type = c.get().getSuperclass().orElse(null);
        }
        return Optional.empty(); // no class declares it: an interface default method (invokespecial)
    }

    /** possibleCallees by signature (and call kind): it asks the hierarchy for every subtype, which is slow for JDK types. */
    private final java.util.Map<MethodSignature, Set<SootMethod>> calleesBySignature = new java.util.HashMap<>();
    private final java.util.Map<MethodSignature, Set<SootMethod>> staticCallees = new java.util.HashMap<>();
    private final java.util.Map<MethodSignature, Set<SootMethod>> specialCallees = new java.util.HashMap<>();
    private long calleesModificationCount = -1;

    private Set<SootMethod> computePossibleCallees(MethodSignature sig) {
        ClassType declared = sig.getDeclClassType();
        Set<SootMethod> callees = new LinkedHashSet<>();
        Stream.concat(Stream.of(declared), Stream.concat(supertypes(declared), subtypes(declared)))
                .filter(this::isApplicationClass)
                .forEach(t -> view.getClass(t)
                        .flatMap(c -> c.getMethod(sig.getSubSignature()))
                        .ifPresent(callees::add));
        return callees;
    }

    private Stream<ClassType> subtypes(ClassType type) {
        try {
            return hierarchy.subtypesOf(type).collect(Collectors.toList()).stream();
        } catch (RuntimeException e) {
            return Stream.empty(); // a type the hierarchy does not know has no subtypes we analyse
        }
    }

    private Stream<ClassType> supertypes(ClassType type) {
        Set<ClassType> result = new LinkedHashSet<>();
        try {
            hierarchy.superClassesOf(type).forEach(result::add);
            hierarchy.implementedInterfacesOf(type).forEach(result::add);
        } catch (RuntimeException e) {
            // A supertype missing from the view: nothing more to find there.
        }
        return result.stream().filter(this::isApplicationClass).collect(Collectors.toList()).stream();
    }

    /**
     * Whether initializing {@code type} may run the static initializer of a classpath class that is
     * library code under SWAT's instrumentation scope (ApplicationScope): the class itself or one of
     * its supertypes. That initializer is not followed here (library code reaches no assert and
     * knows no application code, ApplicationScope), but it may call back into the application and
     * change library state, like a library call. Always false without a scope (the JDK's
     * initializers are assumed to do neither).
     */
    boolean initializesClasspathLibrary(ClassType type) {
        de.uzl.its.cfg.ApplicationScope.Result scope = de.uzl.its.cfg.ApplicationScope.current();
        if (scope == null) {
            return false;
        }
        if (scope.isClasspathLibrary(type.getFullyQualifiedName())) {
            return true;
        }
        try {
            return Stream.concat(hierarchy.superClassesOf(type), hierarchy.implementedInterfacesOf(type))
                    .anyMatch(t -> scope.isClasspathLibrary(t.getFullyQualifiedName()));
        } catch (RuntimeException e) {
            return false; // not in the view: not on the classpath
        }
    }

    /** Whether {@code stmt} may initialize a class whose initialization runs classpath library code. */
    boolean triggersClasspathLibrary(Stmt stmt) {
        return de.uzl.its.cfg.ApplicationScope.current() != null
                && triggeredClasses(stmt).stream().anyMatch(this::initializesClasspathLibrary);
    }

    boolean isApplicationClass(ClassType type) {
        return de.uzl.its.cfg.ExtractorView.isApplicationClass(view, type);
    }
}
