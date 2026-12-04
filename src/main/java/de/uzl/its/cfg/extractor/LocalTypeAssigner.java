package de.uzl.its.cfg.extractor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sootup.core.graph.MutableBlockControlFlowGraph;
import sootup.core.interceptor.BodyInterceptor;
import sootup.core.jimple.common.Local;
import sootup.core.model.Body;
import sootup.core.types.Type;
import sootup.core.views.View;
import sootup.interceptors.typeresolving.TypeResolver;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;

/**
 * Gives the locals of a body the types SootUp's type inference finds for them, and changes nothing
 * else.
 *
 * <p>SootUp's bytecode frontend types a local by the first value stored in its slot. javac reuses
 * the slot of a variable whose scope has ended, so after the {@code LocalSplitter} the later
 * variables of a slot still carry the first one's type: a {@code double[]} in an earlier
 * {@code int[]}'s slot is typed {@code int[]}, an object in an earlier {@code int}'s slot
 * {@code int}. Several analyses read local types (the array kinds and library-call effects of
 * DataflowFacts, the receiver types of ReceiverTypeResolver, the division guards of
 * SwatGuardClassifier), and a wrong type there hides a write, a call target or a branch (see
 * swat-benchmarks {@code *-reused-slot}).
 *
 * <p>SootUp's {@code TypeAssigner} fixes the types, but its TypeResolver also inserts cast
 * statements where its typing needs one (a local only ever assigned {@code null} and then
 * dereferenced as {@code A} becomes {@code #l0 = (A) a}). The graph must contain exactly the
 * statements of the bytecode SWAT's executor runs, so this runs the TypeResolver on a copy of the
 * body and moves only the types of the body's own locals back. The types are valid without the
 * casts: the TypeResolver's typing makes every local a supertype of the values assigned to it, and
 * inserts casts only where a local is used as a narrower type, which the bytecode verifier has
 * already established for the uses in the real body.
 *
 * <p>Runs after the {@code LocalSplitter}, which separates the variables of a slot first. If the
 * TypeResolver fails on a body, the frontend's types stay.
 */
public final class LocalTypeAssigner implements BodyInterceptor {

    private static final Logger logger = LoggerFactory.getLogger(LocalTypeAssigner.class);

    @Override
    public void interceptBody(Body.BodyBuilder builder, View view) {
        Body.BodyBuilder copy = Body.builder(new MutableBlockControlFlowGraph(builder.getControlFlowGraph()))
                .setLocals(new LinkedHashSet<>(builder.getLocals()))
                .setMethodSignature(builder.getMethodSignature());
        try {
            if (!new TypeResolver(view).resolve(copy)) {
                return; // no assignments: nothing to type
            }
        } catch (RuntimeException e) {
            logger.warn("Type inference failed for {}, keeping the frontend's local types: {}",
                    builder.getMethodSignature(), e.toString());
            return;
        }
        Map<String, Type> inferred = new HashMap<>();
        for (Local local : copy.getLocals()) {
            inferred.put(local.getName(), local.getType());
        }
        // The copy's extra locals (the temporaries of inserted casts) have names of their own and
        // are not in the body, so they are left behind with their casts.
        for (Local local : new ArrayList<>(builder.getLocals())) {
            Type type = inferred.get(local.getName());
            if (type != null && !type.equals(local.getType())) {
                builder.replaceLocal(local, local.withType(type));
            }
        }
    }
}
