package de.uzl.its.cfg.extractor;

import de.uzl.its.cfg.model.CFGNode;
import de.uzl.its.cfg.model.ControlFlowGraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sootup.core.model.SootClass;
import sootup.core.model.SootField;
import sootup.core.types.ClassType;
import sootup.java.core.views.JavaView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Gives each field location of a graph the class that declares the field.
 *
 * <p>DataflowFacts names a field by the class in the instruction, {@code f:<class>.<name>:<type>}.
 * That class is the static type of the expression javac compiled (the owner of the field
 * reference), not necessarily the class declaring the field: {@code a3.x} with {@code A3 extends A1}
 * and {@code x} declared in {@code A1} refers to {@code A3.x}, while {@code A1}'s constructor writes
 * {@code A1.x}. Both are the same field. This resolves each reference the way the JVM does (JVMS
 * §5.4.3.2: the class itself, then its superinterfaces, then its superclass) and names the field by
 * the declaring class. Fields of different classes are then different locations, even with the same
 * name and type, and a field hidden by a subclass's field of the same name is a location of its own.
 *
 * <p>Two references to the same field must end up at the same location. If some reference to a
 * name and type cannot be resolved (a class missing from the view), its field could be any field
 * of that name and type, so all of them fall back to the coarse location {@code f:<name>:<type>}.
 *
 * <p>A field declared in a classpath library class (SWAT's instrumentation scope, see
 * ApplicationScope) is library state, {@code g:lib}.
 *
 * <p>Runs on the finished graph, when all references are known: the facts of statements, phantom
 * guards and switch cases, and the effects of static initializers and callbacks on the nodes.
 */
final class FieldLocations {

    private static final Logger logger = LoggerFactory.getLogger(FieldLocations.class);

    private final JavaView view;

    private FieldLocations(JavaView view) {
        this.view = view;
    }

    /** The location DataflowFacts gives a reference to field {@code name} of {@code owner}. */
    static String reference(ClassType owner, String name, String type) {
        return "f:" + owner.getFullyQualifiedName() + "." + name + ":" + type;
    }

    /**
     * Rewrites the field references in the facts of {@code graph} to the fields' locations, and
     * returns the rewriting (a location it does not know stays as it is).
     */
    static java.util.function.UnaryOperator<String> resolve(ControlFlowGraph graph, JavaView view) {
        return new FieldLocations(view).rewrite(graph);
    }

    private java.util.function.UnaryOperator<String> rewrite(ControlFlowGraph graph) {
        Set<String> references = new LinkedHashSet<>();
        for (CFGNode node : graph.getNodes()) {
            forEachLocation(node, location -> {
                if (location.startsWith("f:")) {
                    references.add(location);
                }
                return location;
            });
        }

        Map<String, String> declared = new HashMap<>();
        Set<String> coarse = new HashSet<>(); // name:type with an unresolved reference
        for (String reference : references) {
            Reference ref = Reference.parse(reference);
            Optional<ClassType> declaring = declaringClass(ref.owner(), ref.name(), ref.type());
            if (declaring.isPresent() && isClasspathLibrary(declaring.get())) {
                declared.put(reference, DataflowFacts.LIB);
            } else if (declaring.isPresent()) {
                declared.put(reference, "f:" + declaring.get().getFullyQualifiedName() + "." + ref.name()
                        + ":" + ref.type());
            } else {
                coarse.add(ref.name() + ":" + ref.type());
                logger.info("Field reference {} not resolved; all fields {} share one location",
                        reference, ref.name() + ":" + ref.type());
            }
        }
        // A coarse name:type that may be a library field is library state as a whole
        Set<String> library = new HashSet<>();
        for (String reference : references) {
            Reference ref = Reference.parse(reference);
            if (DataflowFacts.LIB.equals(declared.get(reference))) {
                library.add(ref.name() + ":" + ref.type());
            }
        }
        Map<String, String> location = new HashMap<>();
        for (String reference : references) {
            Reference ref = Reference.parse(reference);
            String key = ref.name() + ":" + ref.type();
            location.put(reference, !coarse.contains(key) ? declared.get(reference)
                    : library.contains(key) ? DataflowFacts.LIB : "f:" + key);
        }

        java.util.function.UnaryOperator<String> rewriting = l -> location.getOrDefault(l, l);
        for (CFGNode node : graph.getNodes()) {
            forEachLocation(node, rewriting);
        }
        return rewriting;
    }

    /**
     * A field of a classpath class that is library code under SWAT's instrumentation scope
     * (ApplicationScope) is library state, {@code g:lib}: library calls change it without saying
     * so (they write {@code g:lib}), and its initializer is library code too. JDK fields keep
     * their own locations, as without a scope.
     */
    private static boolean isClasspathLibrary(ClassType declaring) {
        de.uzl.its.cfg.ApplicationScope.Result scope = de.uzl.its.cfg.ApplicationScope.current();
        return scope != null && scope.isClasspathLibrary(declaring.getFullyQualifiedName());
    }

    /**
     * The class declaring field {@code name} of type {@code type} that a reference through {@code
     * owner} resolves to, or empty if that is not known.
     */
    private Optional<ClassType> declaringClass(String owner, String name, String type) {
        try {
            return lookup(view.getIdentifierFactory().getClassType(owner), name, type, new HashSet<>());
        } catch (MissingClass e) {
            return Optional.empty();
        }
    }

    /**
     * JVMS §5.4.3.2 field lookup: empty if neither {@code type} nor its supertypes declare the field,
     * MissingClass if one of them is not in the view.
     */
    private Optional<ClassType> lookup(ClassType type, String name, String fieldType, Set<ClassType> seen) {
        if (!seen.add(type)) {
            return Optional.empty(); // an interface reached twice: already searched
        }
        SootClass cls = view.getClass(type).orElseThrow(MissingClass::new);
        for (SootField field : cls.getFields()) {
            if (field.getName().equals(name) && field.getType().toString().equals(fieldType)) {
                return Optional.of(type);
            }
        }
        for (ClassType itf : cls.getInterfaces()) {
            Optional<ClassType> found = lookup(itf, name, fieldType, seen);
            if (found.isPresent()) {
                return found;
            }
        }
        Optional<? extends ClassType> superclass = cls.getSuperclass();
        return superclass.isPresent() ? lookup(superclass.get(), name, fieldType, seen) : Optional.empty();
    }

    private static final class MissingClass extends RuntimeException {
        MissingClass() {
            super(null, null, false, false);
        }
    }

    /** Replaces every location in the facts of {@code node} by {@code f(location)}. */
    private static void forEachLocation(CFGNode node, java.util.function.UnaryOperator<String> f) {
        if (node.getDataflow() != null) {
            List<List<List<String>>> dataflow = new ArrayList<>();
            for (List<List<String>> pair : node.getDataflow()) {
                dataflow.add(List.of(map(pair.get(0), f), map(pair.get(1), f)));
            }
            node.setDataflow(dataflow);
        }
        if (node.getControl() != null) {
            node.setControl(map(node.getControl(), f));
        }
        if (node.getCall() != null) {
            Map<String, Object> call = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : node.getCall().entrySet()) {
                call.put(e.getKey(), mapValue(e.getValue(), f));
            }
            node.setCall(call);
        }
    }

    private static Object mapValue(Object value, java.util.function.UnaryOperator<String> f) {
        if (value instanceof String s) {
            return f.apply(s);
        }
        if (value instanceof List<?> list) {
            List<Object> mapped = new ArrayList<>();
            for (Object o : list) {
                mapped.add(mapValue(o, f));
            }
            return mapped;
        }
        return value;
    }

    /** The locations rewritten by {@code f}, without repeats (the first occurrence kept). */
    static List<String> map(List<String> locations, java.util.function.UnaryOperator<String> f) {
        return List.copyOf(new LinkedHashSet<>(locations.stream().map(f).toList()));
    }

    /** A field reference {@code f:<owner>.<name>:<type>} (names contain neither '.' nor ':'). */
    private record Reference(String owner, String name, String type) {
        static Reference parse(String location) {
            int colon = location.indexOf(':', 2);
            String qualified = location.substring(2, colon);
            int dot = qualified.lastIndexOf('.');
            return new Reference(qualified.substring(0, dot), qualified.substring(dot + 1),
                    location.substring(colon + 1));
        }
    }
}
