package de.uzl.its.cfg;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.objectweb.asm.Opcodes;
import sootup.core.IdentifierFactory;
import sootup.core.frontend.SootClassSource;
import sootup.core.inputlocation.AnalysisInputLocation;
import sootup.core.model.ClassModifier;
import sootup.core.model.Position;
import sootup.core.model.SootClass;
import sootup.core.model.SootField;
import sootup.core.model.SootMethod;
import sootup.core.signatures.FieldSignature;
import sootup.core.signatures.FieldSubSignature;
import sootup.core.signatures.MethodSignature;
import sootup.core.signatures.MethodSubSignature;
import sootup.core.typehierarchy.TypeHierarchy;
import sootup.core.typehierarchy.ViewTypeHierarchy;
import sootup.core.types.ClassType;
import sootup.core.types.Type;
import sootup.core.views.View;
import sootup.java.bytecode.frontend.inputlocation.JrtFileSystemAnalysisInputLocation;
import sootup.java.core.JavaSootClass;
import sootup.java.core.JavaSootClassSource;
import sootup.java.core.signatures.ModuleSignature;
import sootup.java.core.views.JavaView;

/**
 * The extractor's view: the classpath entries, then the JDK, as a plain {@link JavaView}, but
 * without converting the whole JDK.
 *
 * <p>SootUp 3.0.1's {@link ViewTypeHierarchy} is built from {@code view.getClasses()}, which reads
 * every class of every input location in full (method code included) and keeps it: for the JDK
 * about 27,000 classes, 2-3 s and over 1 GB of heap before the first graph node, on every task.
 * The hierarchy needs only each class's type, superclass, interfaces and whether it is an
 * interface. This view gives its hierarchy exactly the classes {@code getClasses()} would, in the
 * same order, but the JDK's as header-only stand-ins (JdkHeaders: read with ASM's ClassReader, which
 * parses no method, and kept in a file per JDK), so the hierarchy is the same graph. A JDK class is converted only when the
 * analysis asks for it ({@link #getClass}), as any class is on a cache miss.
 *
 * <p>The extractor's own passes over "all classes" want the application classes only; they use
 * {@link #classpathClasses}, which never touches the JDK. {@link #getClasses()} itself is left as it
 * is (correct, just slow), for any code that still wants every class.
 */
public final class ExtractorView extends JavaView {

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(ExtractorView.class);

    private final JrtFileSystemAnalysisInputLocation jdk;
    private List<JavaSootClass> classpathClasses;
    private TypeHierarchy hierarchy;

    /** {@code classpath} in classpath order, then {@code jdk}, as Main always built the view. */
    public ExtractorView(List<AnalysisInputLocation> classpath, JrtFileSystemAnalysisInputLocation jdk) {
        super(concat(classpath, jdk));
        this.jdk = jdk;
    }

    private static List<AnalysisInputLocation> concat(List<AnalysisInputLocation> classpath, AnalysisInputLocation jdk) {
        List<AnalysisInputLocation> all = new ArrayList<>(classpath);
        all.add(jdk);
        return all;
    }

    /**
     * The classes of the classpath entries (not the JDK), resolved, exactly as {@link #getClasses()}
     * lists them before its JDK part (a class defined twice is listed twice, as the first
     * definition). Every application class is among them.
     */
    public synchronized Stream<JavaSootClass> classpathClasses() {
        if (classpathClasses == null) {
            List<JavaSootClass> classes = new ArrayList<>();
            for (AnalysisInputLocation location : inputLocations) {
                if (location == jdk) {
                    continue;
                }
                List<? extends SootClassSource> sources;
                try (Stream<? extends SootClassSource> s = location.getClassSources(this)) {
                    sources = s.toList();
                }
                for (SootClassSource source : sources) {
                    classes.add(buildClassFrom((JavaSootClassSource) source));
                }
            }
            classpathClasses = Collections.unmodifiableList(classes);
        }
        return classpathClasses.stream();
    }

    /**
     * The classes of {@code view} that are not the JDK's: {@link #classpathClasses} for this view,
     * every class for any other (a test's view); either way enough for an {@code isApplicationClass}
     * filter.
     */
    public static Stream<? extends SootClass> classpathClasses(JavaView view) {
        return view instanceof ExtractorView v ? v.classpathClasses() : view.getClasses();
    }

    private Map<ClassType, Boolean> applicationByType;

    /**
     * Whether {@code type} is an application class, as
     * {@code getClass(type).map(SootClass::isApplicationClass).orElse(false)}, but without converting
     * a JDK class: the classpath entries come before the JDK, so a type's first definition is on the
     * classpath if it is anywhere but the JDK, and the JDK's classes are library classes.
     */
    public synchronized boolean isApplicationClass(ClassType type) {
        if (applicationByType == null) {
            Map<ClassType, Boolean> map = new HashMap<>();
            classpathClasses().forEach(c -> map.putIfAbsent(c.getType(), c.isApplicationClass()));
            applicationByType = map;
        }
        return applicationByType.getOrDefault(type, false);
    }

    /** {@link #isApplicationClass(ClassType)} for this view, the plain lookup for any other. */
    public static boolean isApplicationClass(JavaView view, ClassType type) {
        return view instanceof ExtractorView v ? v.isApplicationClass(type)
                : view.getClass(type).map(SootClass::isApplicationClass).orElse(false);
    }

    @Override
    public synchronized TypeHierarchy getTypeHierarchy() {
        if (hierarchy == null) {
            hierarchy = new ViewTypeHierarchy(new HierarchyScan());
        }
        return hierarchy;
    }

    /**
     * What the hierarchy's scan sees: this view, except that {@code getClasses()} lists the JDK's
     * classes as header-only stand-ins (a classpath class of the same name stays itself, as
     * {@code buildClassFrom} would return it). Every other question goes to the view.
     */
    private final class HierarchyScan implements View {

        @Override
        public Stream<? extends SootClass> getClasses() {
            long start = System.nanoTime();
            List<JavaSootClass> classpath = classpathClasses().toList();
            long classpathDone = System.nanoTime();
            Set<ClassType> onClasspath = new HashSet<>();
            for (JavaSootClass c : classpath) {
                onClasspath.add(c.getType());
            }
            List<SootClass> all = new ArrayList<>(classpath);
            List<String> modules = jdk.discoverModules().stream().map(ModuleSignature::getModuleName).toList();
            IdentifierFactory factory = getIdentifierFactory();
            for (List<JdkHeaders.Header> headers : JdkHeaders.of(modules).values()) {
                for (JdkHeaders.Header header : headers) {
                    ClassType type = factory.getClassType(header.name());
                    if (onClasspath.contains(type)) {
                        all.add(ExtractorView.this.getClass(type).orElseThrow());
                    } else {
                        all.add(new HeaderClass(type, header, factory));
                    }
                }
            }
            LOGGER.info("Type hierarchy: {} classpath classes in {} ms, {} JDK class headers in {} ms", classpath.size(),
                    (classpathDone - start) / 1_000_000, all.size() - classpath.size(), (System.nanoTime() - classpathDone) / 1_000_000);
            return all.stream();
        }

        @Override
        public Optional<? extends SootClass> getClass(ClassType type) {
            return ExtractorView.this.getClass(type);
        }

        @Override
        public Optional<? extends SootField> getField(FieldSignature signature) {
            return ExtractorView.this.getField(signature);
        }

        @Override
        public Optional<? extends SootMethod> getMethod(MethodSignature signature) {
            return ExtractorView.this.getMethod(signature);
        }

        @Override
        public TypeHierarchy getTypeHierarchy() {
            return ExtractorView.this.getTypeHierarchy();
        }

        @Override
        public IdentifierFactory getIdentifierFactory() {
            return ExtractorView.this.getIdentifierFactory();
        }
    }

    /**
     * A JDK class as far as ViewTypeHierarchy's scan reads it: type, superclass, interfaces,
     * whether it is an interface (the same values AsmClassSource gives: interfaces as a HashSet of
     * the class file's list, no superclass for java.lang.Object). Nothing else is asked of it.
     */
    private static final class HeaderClass implements SootClass {
        final ClassType type;
        private final boolean isInterface;
        private final Optional<ClassType> superclass;
        private final Set<ClassType> interfaces;

        HeaderClass(ClassType type, JdkHeaders.Header header, IdentifierFactory factory) {
            this.type = type;
            this.isInterface = (header.access() & Opcodes.ACC_INTERFACE) != 0;
            String superName = header.superName();
            this.superclass = superName == null ? Optional.empty()
                    : Optional.of(factory.getClassType(superName.replace('/', '.')));
            List<ClassType> list = new ArrayList<>();
            for (String i : header.interfaces()) {
                list.add(factory.getClassType(i.replace('/', '.')));
            }
            this.interfaces = new HashSet<>(list);
        }

        @Override
        public ClassType getType() {
            return type;
        }

        @Override
        public boolean isInterface() {
            return isInterface;
        }

        @Override
        public Optional<? extends ClassType> getSuperclass() {
            return superclass;
        }

        @Override
        public Set<? extends ClassType> getInterfaces() {
            return interfaces;
        }

        @Override
        public boolean hasSuperclass() {
            return superclass.isPresent();
        }

        @Override
        public String getName() {
            return type.getFullyQualifiedName();
        }

        private static UnsupportedOperationException headerOnly() {
            return new UnsupportedOperationException("a header-only JDK class for the type hierarchy");
        }

        @Override public SootClassSource getClassSource() { throw headerOnly(); }
        @Override public Set<? extends SootField> getFields() { throw headerOnly(); }
        @Override public Set<? extends SootMethod> getMethods() { throw headerOnly(); }
        @Override public Optional<? extends SootMethod> getMethod(MethodSubSignature s) { throw headerOnly(); }
        @Override public Optional<? extends SootField> getField(FieldSubSignature s) { throw headerOnly(); }
        @Override public Optional<? extends SootField> getField(String name) { throw headerOnly(); }
        @Override public Optional<? extends SootMethod> getMethod(String name, Iterable<? extends Type> params) { throw headerOnly(); }
        @Override public Set<? extends SootMethod> getMethodsByName(String name) { throw headerOnly(); }
        @Override public Set<ClassModifier> getModifiers() { throw headerOnly(); }
        @Override public Optional<? extends ClassType> getOuterClass() { throw headerOnly(); }
        @Override public boolean isEnum() { throw headerOnly(); }
        @Override public boolean isSuper() { throw headerOnly(); }
        @Override public boolean isConcrete() { throw headerOnly(); }
        @Override public boolean isPublic() { throw headerOnly(); }
        @Override public boolean isApplicationClass() { return false; }
        @Override public boolean isLibraryClass() { return true; }
        @Override public boolean isPrivate() { throw headerOnly(); }
        @Override public boolean isProtected() { throw headerOnly(); }
        @Override public boolean isAbstract() { throw headerOnly(); }
        @Override public boolean isFinal() { throw headerOnly(); }
        @Override public boolean isStatic() { throw headerOnly(); }
        @Override public boolean isAnnotation() { throw headerOnly(); }
        @Override public boolean isInnerClass() { throw headerOnly(); }
        @Override public boolean hasOuterClass() { throw headerOnly(); }
        @Override public Position getPosition() { throw headerOnly(); }
        @Override public String print() { throw headerOnly(); }
    }
}
