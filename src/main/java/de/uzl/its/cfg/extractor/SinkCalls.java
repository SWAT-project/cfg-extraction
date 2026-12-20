package de.uzl.its.cfg.extractor;

import de.uzl.its.cfg.sinks.SinkList;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import sootup.core.jimple.common.Immediate;
import sootup.core.jimple.common.constant.MethodHandle;
import sootup.core.jimple.common.expr.AbstractInvokeExpr;
import sootup.core.jimple.common.expr.JDynamicInvokeExpr;
import sootup.core.jimple.common.stmt.Stmt;
import sootup.core.model.SootClass;
import sootup.core.model.SootMethod;
import sootup.core.signatures.MethodSignature;
import sootup.core.types.ClassType;
import sootup.java.core.views.JavaView;

/**
 * Sink calls ({@code --sinks}, de.uzl.its.cfg.sinks.SinkList) in application code.
 *
 * <p>A sink call is a call whose instruction names a listed method with a checkable argument,
 * matched by the bytecode's owner, name and descriptor as SWAT's executor matches it (its
 * SinkTransformer inserts the check before exactly these calls): not the target dispatch or
 * static resolution find. It is a target point: the executor's check may throw there.
 *
 * <p>A lambda or method reference whose implementation is a listed sink ({@code File::new}) is one
 * too: the sink runs wherever the lambda is called, library code included. SWAT's rewrite routes it
 * through a bridge method holding the check (prepared classes have the bridge, so this only fires
 * for classes the extractor sees unprepared: jars, or a failed preparation); the extractor marks
 * the creation, and, since library code may run it, makes every library call a target point
 * ({@code sinkMethodRefs}, as for a callback that reaches an assert).
 *
 * <p>A call naming an owner that is not listed but inherits, implements or is overridden by a
 * listed sink method ({@code PreparedStatement}'s implementation class, a subclass inheriting
 * {@code exec}) is not checked by the executor: {@link #scan} reports it ({@code unlistedSinkOverrides}),
 * and SWAT never answers SAFE then. So is a method reference whose handle names such an owner
 * ({@code st::executeQuery} typed with a driver class that overrides it).
 */
final class SinkCalls {

    private final SinkList sinks;
    private final JavaView view;

    SinkCalls(SinkList sinks, JavaView view) {
        this.sinks = sinks;
        this.view = view;
    }

    SinkList list() {
        return sinks;
    }

    /** The JVM name of a class type ({@code a/b/C$D}). */
    static String jvmName(ClassType type) {
        return type.getFullyQualifiedName().replace('.', '/');
    }

    static String descriptor(MethodSignature sig) {
        return BranchKeys.nameAndDescriptor(sig).substring(sig.getName().length());
    }

    /** The listed method {@code stmt} calls or references (a sink call), or null. */
    String sinkCall(Stmt stmt) {
        if (!stmt.isInvokableStmt()) {
            return null;
        }
        Optional<AbstractInvokeExpr> invoke = stmt.asInvokableStmt().getInvokeExpr();
        if (invoke.isEmpty()) {
            return null;
        }
        if (invoke.get() instanceof JDynamicInvokeExpr indy) {
            return sinkReference(indy);
        }
        MethodSignature sig = invoke.get().getMethodSignature();
        String owner = jvmName(sig.getDeclClassType()), desc = descriptor(sig);
        return sinks.isSinkCall(owner, sig.getName(), desc) ? owner + "." + sig.getName() + desc : null;
    }

    boolean isSinkStmt(Stmt stmt) {
        return sinkCall(stmt) != null;
    }

    /** The listed method a lambda or method reference created by {@code indy} runs, or null. */
    String sinkReference(JDynamicInvokeExpr indy) {
        for (MethodSignature sig : implementations(indy)) {
            String owner = jvmName(sig.getDeclClassType()), desc = descriptor(sig);
            if (sinks.isSinkCall(owner, sig.getName(), desc)) {
                return owner + "." + sig.getName() + desc;
            }
        }
        return null;
    }

    /**
     * The methods the handles of a LambdaMetafactory {@code indy} name (the implementation of the
     * lambda or method reference); none for another bootstrap method.
     */
    static List<MethodSignature> implementations(JDynamicInvokeExpr indy) {
        List<MethodSignature> result = new ArrayList<>();
        if (!indy.getBootstrapMethodSignature().getDeclClassType().getFullyQualifiedName()
                .equals("java.lang.invoke.LambdaMetafactory")) {
            return result;
        }
        for (Immediate arg : indy.getBootstrapArgs()) {
            if (arg instanceof MethodHandle handle && handle.isMethodRef()
                    && handle.getReferenceSignature() instanceof MethodSignature sig) {
                result.add(sig);
            }
        }
        return result;
    }

    /**
     * The listed sink a call naming an unlisted owner may run instead: a listed method with the same
     * name and descriptor in a supertype of the named owner (inherited, or implemented) or in a
     * subtype (an override dispatch may reach); null if none. Constructors are never inherited.
     */
    String unlistedOverride(Stmt stmt) {
        if (!stmt.isInvokableStmt()) {
            return null;
        }
        Optional<AbstractInvokeExpr> invoke = stmt.asInvokableStmt().getInvokeExpr();
        if (invoke.isEmpty() || invoke.get() instanceof JDynamicInvokeExpr) {
            return null;
        }
        return unlistedOverride(invoke.get().getMethodSignature());
    }

    /**
     * The same for the method a call instruction or a method handle names ({@code sig}): the
     * executor matches both by that owner (SinkTransformer: a bridge only for a listed handle).
     */
    String unlistedOverride(MethodSignature sig) {
        if (sig.getName().equals("<init>") || sig.getName().equals("<clinit>")) {
            return null;
        }
        String owner = jvmName(sig.getDeclClassType()), desc = descriptor(sig);
        if (sinks.isSinkCall(owner, sig.getName(), desc)) {
            return null;
        }
        List<SinkList.Sink> candidates = sinks.sameMethod(sig.getName(), desc);
        if (candidates.isEmpty()) {
            return null;
        }
        Set<String> supertypes = supertypes(sig.getDeclClassType());
        for (SinkList.Sink s : candidates) {
            if (s.owner().equals(owner)) {
                continue;
            }
            if (supertypes.contains(s.owner())
                    || supertypes(view.getIdentifierFactory().getClassType(s.owner().replace('/', '.'))).contains(owner)) {
                return s.method();
            }
        }
        return null;
    }

    /** The JVM names of every supertype of {@code type} (classes and interfaces, transitively). */
    private Set<String> supertypes(ClassType type) {
        Set<String> result = new LinkedHashSet<>();
        List<ClassType> work = new ArrayList<>(List.of(type));
        Set<ClassType> seen = new java.util.HashSet<>();
        while (!work.isEmpty()) {
            ClassType t = work.remove(work.size() - 1);
            if (!seen.add(t)) {
                continue;
            }
            Optional<? extends SootClass> c = view.getClass(t);
            if (c.isEmpty()) {
                continue;
            }
            c.get().getSuperclass().ifPresent(s -> {
                result.add(jvmName(s));
                work.add(s);
            });
            for (ClassType i : c.get().getInterfaces()) {
                result.add(jvmName(i));
                work.add(i);
            }
        }
        return result;
    }

    /**
     * Every application method's sink method references ({@code method: listed sink}) and calls
     * that may run a listed sink under another owner ({@code method line n: call -> listed sink}),
     * over the whole application (static initializers and callbacks included, which the graph does
     * not expand).
     */
    record Scan(List<String> methodRefs, List<String> unlistedOverrides) {
    }

    Scan scan() {
        List<String> refs = new ArrayList<>();
        List<String> overrides = new ArrayList<>();
        de.uzl.its.cfg.ExtractorView.classpathClasses(view).filter(SootClass::isApplicationClass)
                .sorted(java.util.Comparator.comparing(c -> c.getType().getFullyQualifiedName()))
                .forEach(c -> {
                    for (SootMethod m : c.getMethods()) {
                        if (!m.hasBody()) {
                            continue;
                        }
                        for (Stmt stmt : m.getBody().getControlFlowGraph().getStmts()) {
                            String where = m.getSignature() + " line " + PhantomGuardEmitter.lineNumberOf(stmt);
                            if (stmt.isInvokableStmt() && stmt.asInvokableStmt().getInvokeExpr()
                                    .filter(i -> i instanceof JDynamicInvokeExpr).isPresent()) {
                                JDynamicInvokeExpr indy = (JDynamicInvokeExpr) stmt.asInvokableStmt().getInvokeExpr().get();
                                String ref = sinkReference(indy);
                                if (ref != null) {
                                    refs.add(where + ": " + ref);
                                }
                                // A method reference whose handle names an unlisted owner that
                                // inherits, implements or overrides a sink (st::executeQuery on a
                                // driver class): the executor builds no bridge for it
                                for (MethodSignature sig : implementations(indy)) {
                                    String listed = unlistedOverride(sig);
                                    if (listed != null) {
                                        overrides.add(where + ": method reference " + jvmName(sig.getDeclClassType())
                                                + "." + sig.getName() + descriptor(sig) + " -> " + listed);
                                    }
                                }
                                continue;
                            }
                            String listed = unlistedOverride(stmt);
                            if (listed != null) {
                                MethodSignature sig = stmt.asInvokableStmt().getInvokeExpr().get().getMethodSignature();
                                overrides.add(where + ": " + jvmName(sig.getDeclClassType()) + "." + sig.getName()
                                        + descriptor(sig) + " -> " + listed);
                            }
                        }
                    }
                });
        return new Scan(refs, overrides);
    }
}
