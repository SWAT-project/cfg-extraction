package de.uzl.its.cfg.extractor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sootup.core.jimple.common.Local;
import sootup.core.jimple.common.Value;
import sootup.core.jimple.common.constant.Constant;
import sootup.core.jimple.common.constant.NullConstant;
import sootup.core.jimple.common.expr.AbstractBinopExpr;
import sootup.core.jimple.common.expr.AbstractInstanceInvokeExpr;
import sootup.core.jimple.common.expr.AbstractInvokeExpr;
import sootup.core.jimple.common.expr.AbstractUnopExpr;
import sootup.core.jimple.common.expr.JCastExpr;
import sootup.core.jimple.common.expr.JDynamicInvokeExpr;
import sootup.core.jimple.common.expr.JInstanceOfExpr;
import sootup.core.jimple.common.expr.JNewArrayExpr;
import sootup.core.jimple.common.expr.JNewExpr;
import sootup.core.jimple.common.expr.JNewMultiArrayExpr;
import sootup.core.jimple.common.expr.JSpecialInvokeExpr;
import sootup.core.jimple.common.ref.JArrayRef;
import sootup.core.jimple.common.ref.JFieldRef;
import sootup.core.jimple.common.ref.JParameterRef;
import sootup.core.jimple.common.ref.JStaticFieldRef;
import sootup.core.jimple.common.ref.JThisRef;
import sootup.core.jimple.common.stmt.AbstractDefinitionStmt;
import sootup.core.jimple.common.stmt.Stmt;
import sootup.core.model.Body;
import sootup.core.model.SootMethod;
import sootup.core.signatures.MethodSignature;
import sootup.core.types.ArrayType;
import sootup.core.types.ClassType;
import sootup.core.types.NullType;
import sootup.core.types.PrimitiveType;
import sootup.core.types.Type;

/**
 * Library calls that cannot call back into the application (see {@link CallbackTargets}): built in,
 * always on (also for SV-COMP), and never reported as an assumption, so every rule must hold for
 * any program the extractor's closed world admits.
 *
 * <p>Only the library call sites count: when a callback may reach an assert, every library call
 * site that may call back becomes an assertion point (InterProceduralCFGExtractor). A call this
 * model clears runs only JDK code. The rules:
 *
 * <ul>
 *   <li><b>R0</b>: the SV-COMP Verifier, SWAT's helpers except the exits, hand-written facts
 *       ({@code nocallback}, {@code pure}), and the pure calls of DataflowFacts (Math, String and
 *       the boxes with arguments that cannot be application objects); minus EXCLUDE.
 *   <li><b>R1</b>, final value owners: String, StringBuilder, StringBuffer, the boxes, Math,
 *       StrictMath, every declared parameter a value type ({@link #VALUE_TYPES}, a primitive or a
 *       one-dimensional primitive array). These classes are final, so the receiver is exactly that
 *       class, and they call nothing an argument of those types could override.
 *   <li><b>R1'</b>, actual arguments: methods whose only use of an {@code Object} or
 *       {@code CharSequence} argument is its {@code toString()}, {@code length()}/{@code charAt()}
 *       or an {@code instanceof} (String.valueOf(Object), StringBuilder.append(Object), ...), and
 *       string concatenation: cleared if every such argument is null or provably a String, a box,
 *       a StringBuilder or a StringBuffer. "Provably" is read from the definitions of the
 *       argument in the caller's body and the types the bytecode verifier guarantees for them
 *       (constants, declared parameter, field and return types, casts, {@code new}), not from
 *       the inferred local types, which keep the frontend's guess where inference fails.
 *   <li><b>R2</b>, no call on the argument at all: {@code equals(Object)} of String and the boxes
 *       (an {@code instanceof}), Objects.requireNonNull/isNull/nonNull/checkIndex,
 *       System.identityHashCode/arraycopy/nanoTime/currentTimeMillis/lineSeparator, and
 *       {@code getClass()} (final in Object) on any receiver.
 *   <li><b>R3</b>, lambda creation ({@code LambdaMetafactory}): linking runs only JDK code and
 *       the captured values are not called. Creating the lambda object initializes its interface
 *       and superinterfaces with default methods, which may run application code; that is a
 *       static initializer, covered by ClinitTargets (the indy is a trigger), not a callback.
 *   <li><b>R4</b>, printing on System.out/err: {@code PrintStream.print/println/write/flush}
 *       with value arguments (or R1' for {@code print(Object)}), if every definition of the
 *       receiver is {@code System.out} or {@code System.err} and nothing on the classpath can
 *       replace them ({@link #mayReplacePrintStreams}). The JVM's own streams write to a file
 *       descriptor and run no application code; any other PrintStream may wrap application code
 *       (an OutputStream, a channel, a Deflater).
 *   <li><b>R5</b>, JDK throwables: {@code <init>()}, {@code (String)}, {@code (String,Throwable)}
 *       and the primitive and R1' {@code Object} constructors of a fixed list, only on an object
 *       just created with {@code new} (not {@code super(...)} from an application constructor,
 *       which dispatches {@code fillInStackTrace} to the application class).
 * </ul>
 *
 * <p>EXCLUDE: lookups by name and global hooks, which R0 would otherwise clear: a charset named
 * by a string (a CharsetProvider found through ServiceLoader may be an application class) and
 * system properties ({@code Integer.getInteger} and the like ask the SecurityManager, which may
 * be an application class).
 *
 * <p>Deliberately not here: collections and maps (hashCode/equals/compareTo of the elements),
 * Objects.equals/hash/toString, Arrays.sort/equals/toString/hashCode of objects, and
 * {@code toString()} conversions of anything but the final value types (a library collection
 * holding application elements, an application subclass of a library class whose inherited
 * {@code toString()} calls back). Per-signature callback sets ("only toString") are unsound for
 * the same reason.
 */
public final class NoCallbackModel {

    private static final Logger logger = LoggerFactory.getLogger(NoCallbackModel.class);

    /** Final library classes whose instances cannot be application objects. */
    private static final Set<String> VALUE_TYPES = Set.of("java.lang.String", "java.lang.Integer",
            "java.lang.Long", "java.lang.Short", "java.lang.Byte", "java.lang.Character", "java.lang.Boolean",
            "java.lang.Float", "java.lang.Double", "java.lang.StringBuilder", "java.lang.StringBuffer");

    /** R1: final classes whose methods call nothing a value-typed argument could override. */
    private static final Set<String> FINAL_VALUE_OWNERS = Set.of("java.lang.String", "java.lang.StringBuilder",
            "java.lang.StringBuffer", "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte",
            "java.lang.Character", "java.lang.Boolean", "java.lang.Float", "java.lang.Double", "java.lang.Math",
            "java.lang.StrictMath");

    /** Lookups by name and global hooks (owner.name, or owner.name+desc). */
    private static final Set<String> EXCLUDE = Set.of(
            "java.lang.String.getBytes(Ljava/lang/String;)[B",
            "java.lang.String.<init>([BLjava/lang/String;)V",
            "java.lang.String.<init>([BIILjava/lang/String;)V",
            "java.lang.Integer.getInteger", "java.lang.Long.getLong", "java.lang.Boolean.getBoolean",
            "java.lang.Character.getName", "java.lang.Character.codePointOf");

    /** R1': methods that only convert their reference arguments with toString(), length()/charAt(). */
    private static final Set<String> ACTUAL_ARGUMENT_METHODS = new HashSet<>();

    /** R2: methods that call nothing on their arguments (owner.name+desc). */
    private static final Set<String> NO_CALL_ON_ARGUMENTS = new HashSet<>();

    /** R5: JDK throwables whose constructors call nothing the application can override. */
    private static final Set<String> THROWABLES = Set.of("java.lang.Throwable", "java.lang.Exception",
            "java.lang.RuntimeException", "java.lang.Error", "java.lang.IllegalArgumentException",
            "java.lang.IllegalStateException", "java.lang.NullPointerException", "java.lang.ArithmeticException",
            "java.lang.IndexOutOfBoundsException", "java.lang.ArrayIndexOutOfBoundsException",
            "java.lang.StringIndexOutOfBoundsException", "java.lang.UnsupportedOperationException",
            "java.lang.NumberFormatException", "java.lang.ClassCastException", "java.lang.AssertionError");

    /** R5: their constructors (not {@code (Throwable)}, which calls the cause's toString()). */
    private static final Set<String> THROWABLE_CONSTRUCTORS = Set.of("()V", "(Ljava/lang/String;)V",
            "(Ljava/lang/String;Ljava/lang/Throwable;)V", "(I)V", "(J)V", "(Z)V", "(C)V", "(F)V", "(D)V",
            "(Ljava/lang/Object;)V");

    /** R4: the PrintStream methods. */
    private static final Set<String> PRINT_METHODS = Set.of("print", "println", "write", "flush");

    static {
        for (String sb : List.of("java.lang.StringBuilder", "java.lang.StringBuffer")) {
            String self = "L" + sb.replace('.', '/') + ";";
            ACTUAL_ARGUMENT_METHODS.add(sb + ".append(Ljava/lang/Object;)" + self);
            ACTUAL_ARGUMENT_METHODS.add(sb + ".append(Ljava/lang/CharSequence;)" + self);
            ACTUAL_ARGUMENT_METHODS.add(sb + ".append(Ljava/lang/CharSequence;II)" + self);
            ACTUAL_ARGUMENT_METHODS.add(sb + ".insert(ILjava/lang/Object;)" + self);
            ACTUAL_ARGUMENT_METHODS.add(sb + ".insert(ILjava/lang/CharSequence;)" + self);
            ACTUAL_ARGUMENT_METHODS.add(sb + ".insert(ILjava/lang/CharSequence;II)" + self);
            ACTUAL_ARGUMENT_METHODS.add(sb + ".<init>(Ljava/lang/CharSequence;)V");
        }
        ACTUAL_ARGUMENT_METHODS.add("java.lang.String.valueOf(Ljava/lang/Object;)Ljava/lang/String;");
        ACTUAL_ARGUMENT_METHODS.add("java.lang.String.contains(Ljava/lang/CharSequence;)Z");
        ACTUAL_ARGUMENT_METHODS.add("java.lang.String.contentEquals(Ljava/lang/CharSequence;)Z");
        ACTUAL_ARGUMENT_METHODS.add(
                "java.lang.String.replace(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Ljava/lang/String;");

        for (String box : List.of("String", "Integer", "Long", "Short", "Byte", "Character", "Boolean", "Float",
                "Double")) {
            NO_CALL_ON_ARGUMENTS.add("java.lang." + box + ".equals(Ljava/lang/Object;)Z");
        }
        for (String m : List.of("requireNonNull(Ljava/lang/Object;)Ljava/lang/Object;",
                "requireNonNull(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;",
                "requireNonNullElse(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                "isNull(Ljava/lang/Object;)Z", "nonNull(Ljava/lang/Object;)Z", "checkIndex(II)I", "checkIndex(JJ)J",
                "checkFromToIndex(III)I", "checkFromIndexSize(III)I")) {
            NO_CALL_ON_ARGUMENTS.add("java.util.Objects." + m);
        }
        for (String m : List.of("identityHashCode(Ljava/lang/Object;)I",
                "arraycopy(Ljava/lang/Object;ILjava/lang/Object;II)V", "nanoTime()J", "currentTimeMillis()J",
                "lineSeparator()Ljava/lang/String;")) {
            NO_CALL_ON_ARGUMENTS.add("java.lang.System." + m);
        }
    }

    /** Whether the program may replace System.out/err (see {@link #mayReplacePrintStreams}). */
    private final boolean printStreamsMayBeReplaced;

    /**
     * @param printStreamsMayBeReplaced whether anything on the classpath may call
     *     {@code System.setOut/setErr} (rule R4 is off then); true when unknown
     */
    public NoCallbackModel(boolean printStreamsMayBeReplaced) {
        this.printStreamsMayBeReplaced = printStreamsMayBeReplaced;
    }

    /** Whether the library call {@code invoke} in {@code stmt} of {@code caller} cannot call back. */
    public boolean cannotCallBack(AbstractInvokeExpr invoke, Stmt stmt, SootMethod caller) {
        if (DataflowFacts.modelledNoCallback(invoke)) {
            return true; // R0: the Verifier, SWAT's helpers, hand-written facts
        }
        MethodSignature sig = invoke.getMethodSignature();
        String owner = sig.getDeclClassType().getFullyQualifiedName();
        String name = sig.getName();
        String desc = DataflowFacts.descriptorOf(sig);
        String method = owner + "." + name + desc;
        if (EXCLUDE.contains(method) || EXCLUDE.contains(owner + "." + name)) {
            return false;
        }
        Body body = caller != null && caller.hasBody() ? caller.getBody() : null;
        if (invoke instanceof JDynamicInvokeExpr indy) {
            // Before isPure, which takes string concatenation by the inferred local types
            String bootstrap = indy.getBootstrapMethodSignature().getDeclClassType().getFullyQualifiedName();
            if (bootstrap.equals("java.lang.invoke.LambdaMetafactory")) {
                return true; // R3
            }
            // R1': string concatenation converts each operand with String.valueOf
            return bootstrap.equals("java.lang.invoke.StringConcatFactory") && body != null
                    && invoke.getArgs().stream().allMatch(a -> isPrimitiveOrValue(a, body));
        }
        if (DataflowFacts.isPure(invoke)) {
            return true; // R0
        }
        if (FINAL_VALUE_OWNERS.contains(owner) && sig.getParameterTypes().stream().allMatch(NoCallbackModel::isValueParameter)) {
            return true; // R1
        }
        if (ACTUAL_ARGUMENT_METHODS.contains(method)) {
            return body != null && argumentsAreValues(invoke, body, false); // R1'
        }
        if (NO_CALL_ON_ARGUMENTS.contains(method)) {
            return true; // R2
        }
        if (name.equals("getClass") && desc.equals("()Ljava/lang/Class;") && invoke instanceof AbstractInstanceInvokeExpr) {
            return true; // R2: final in Object
        }
        if (owner.equals("java.io.PrintStream") && PRINT_METHODS.contains(name)) {
            return printsOnSystemStream(invoke, body); // R4
        }
        if (THROWABLES.contains(owner) && name.equals("<init>") && THROWABLE_CONSTRUCTORS.contains(desc)) {
            return body != null && invoke instanceof JSpecialInvokeExpr special
                    && definedOnlyByNew(special.getBase(), body)
                    && argumentsAreValues(invoke, body, true); // R5
        }
        return false;
    }

    /** R4: a print on the JVM's own System.out or System.err. */
    private boolean printsOnSystemStream(AbstractInvokeExpr invoke, Body body) {
        if (printStreamsMayBeReplaced || body == null || !(invoke instanceof AbstractInstanceInvokeExpr instance)
                || invoke instanceof JSpecialInvokeExpr) {
            return false;
        }
        Local receiver = instance.getBase();
        return argumentsAreValues(invoke, body, false) && definedOnly(receiver, body, new HashSet<>(),
                rhs -> rhs instanceof JStaticFieldRef field
                        && field.getFieldSignature().getDeclClassType().getFullyQualifiedName().equals("java.lang.System")
                        && (field.getFieldSignature().getName().equals("out")
                                || field.getFieldSignature().getName().equals("err")));
    }

    /**
     * Every argument is of a value parameter type, or (for a reference parameter) null or provably
     * a value object; with {@code causeAllowed} a {@code Throwable} parameter too (a throwable's
     * constructor only stores its cause).
     */
    private static boolean argumentsAreValues(AbstractInvokeExpr invoke, Body body, boolean causeAllowed) {
        List<Type> params = invoke.getMethodSignature().getParameterTypes();
        for (int i = 0; i < params.size(); i++) {
            if (causeAllowed && params.get(i) instanceof ClassType c && c.getFullyQualifiedName().equals("java.lang.Throwable")) {
                continue;
            }
            if (!isValueParameter(params.get(i)) && !isValueObject(invoke.getArg(i), body)) {
                return false;
            }
        }
        return true;
    }

    /** A declared parameter type no application object can have (see VALUE_TYPES). */
    private static boolean isValueParameter(Type type) {
        return type instanceof PrimitiveType
                || type instanceof ClassType classType && VALUE_TYPES.contains(classType.getFullyQualifiedName())
                || type instanceof ArrayType array && array.getDimension() == 1
                        && array.getBaseType() instanceof PrimitiveType;
    }

    private static boolean isPrimitiveOrValue(Value value, Body body) {
        Set<Type> types = guaranteedTypes(value, body, new HashSet<>());
        return types != null && types.stream().allMatch(t -> t instanceof PrimitiveType || t instanceof NullType
                || t instanceof ClassType c && VALUE_TYPES.contains(c.getFullyQualifiedName()));
    }

    /** Null, or a String, a box, a StringBuilder or a StringBuffer, by every definition. */
    private static boolean isValueObject(Value value, Body body) {
        Set<Type> types = guaranteedTypes(value, body, new HashSet<>());
        return types != null && types.stream().allMatch(t -> t instanceof NullType
                || t instanceof ClassType c && VALUE_TYPES.contains(c.getFullyQualifiedName()));
    }

    /**
     * The types {@code value} may have by the bytecode verifier's guarantees: a constant's own
     * type, the declared type of a parameter, field, call result or array element, the type of a
     * cast or a {@code new}, and for a local the union over all its definitions in the body; null
     * if some definition gives no such guarantee. A primitive result stands for any primitive.
     */
    private static Set<Type> guaranteedTypes(Value value, Body body, Set<Local> visited) {
        Set<Type> types = new LinkedHashSet<>();
        if (value instanceof Local local) {
            if (!visited.add(local)) {
                return types; // a copy cycle adds no other value
            }
            boolean defined = false;
            for (Stmt stmt : body.getStmts()) {
                if (stmt instanceof AbstractDefinitionStmt def && def.getLeftOp().equals(local)) {
                    defined = true;
                    Set<Type> of = guaranteedTypes(def.getRightOp(), body, visited);
                    if (of == null) {
                        return null;
                    }
                    types.addAll(of);
                }
            }
            return defined ? types : null;
        }
        if (value instanceof NullConstant) {
            types.add(NullType.getInstance());
        } else if (value instanceof Constant constant) {
            types.add(constant.getType());
        } else if (value instanceof AbstractInvokeExpr invoke) {
            types.add(invoke.getMethodSignature().getType());
        } else if (value instanceof JNewExpr || value instanceof JNewArrayExpr || value instanceof JNewMultiArrayExpr
                || value instanceof JCastExpr || value instanceof JThisRef) {
            types.add(value.getType());
        } else if (value instanceof JFieldRef field) {
            types.add(field.getFieldSignature().getType());
        } else if (value instanceof JParameterRef parameter) {
            types.add(parameter.getType());
        } else if (value instanceof JArrayRef element) {
            Set<Type> arrays = guaranteedTypes(element.getBase(), body, visited);
            if (arrays == null || arrays.isEmpty()) {
                return null; // empty: the base was visited before, its element types are not known here
            }
            for (Type array : arrays) {
                if (array instanceof ArrayType arrayType) {
                    types.add(arrayType.getElementType());
                } else if (!(array instanceof NullType)) {
                    return null;
                }
            }
        } else if (value instanceof AbstractBinopExpr || value instanceof AbstractUnopExpr
                || value instanceof JInstanceOfExpr) {
            types.add(PrimitiveType.getInt()); // arithmetic, comparisons, lengths: never an object
        } else {
            return null; // a caught exception, or anything else
        }
        return types;
    }

    /** R5: the receiver of a constructor call is an object just created (not {@code this}). */
    private static boolean definedOnlyByNew(Local base, Body body) {
        return definedOnly(base, body, new HashSet<>(), rhs -> rhs instanceof JNewExpr);
    }

    /** Every definition of {@code local}, following copies between locals, satisfies {@code ok}. */
    private static boolean definedOnly(Local local, Body body, Set<Local> visited,
            java.util.function.Predicate<Value> ok) {
        if (!visited.add(local)) {
            return true;
        }
        boolean defined = false;
        for (Stmt stmt : body.getStmts()) {
            if (stmt instanceof AbstractDefinitionStmt def && def.getLeftOp().equals(local)) {
                defined = true;
                Value rhs = def.getRightOp();
                if (rhs instanceof Local copy ? !definedOnly(copy, body, visited, ok) : !ok.test(rhs)) {
                    return false;
                }
            }
        }
        return defined;
    }

    /**
     * Whether anything on the classpath may call {@code System.setOut} or {@code System.setErr}:
     * whether a class file (also in an archive, or an archive nested in one) contains either
     * name. The names are in the constant pool of every class that calls the methods, refers to
     * them by a method handle, or names them as a string (reflection by a literal name). Names
     * computed at run time are not found, and neither are calls in the JDK, which makes none on
     * its own. True if the classpath cannot be read.
     */
    public static boolean mayReplacePrintStreams(List<Path> classpath) {
        byte[][] needles = {"setOut".getBytes(StandardCharsets.US_ASCII), "setErr".getBytes(StandardCharsets.US_ASCII)};
        for (Path entry : classpath) {
            try {
                if (Files.isDirectory(entry)) {
                    try (Stream<Path> files = Files.walk(entry)) {
                        for (Path file : (Iterable<Path>) files::iterator) {
                            String n = file.getFileName().toString();
                            if (Files.isRegularFile(file) && (n.endsWith(".class") && contains(Files.readAllBytes(file), needles)
                                    || (n.endsWith(".jar") || n.endsWith(".zip")) && archiveMentions(file, needles))) {
                                logger.info("{} may replace System.out/err", file);
                                return true;
                            }
                        }
                    }
                } else if (Files.isRegularFile(entry) && archiveMentions(entry, needles)) {
                    logger.info("{} may replace System.out/err", entry);
                    return true;
                }
            } catch (IOException | RuntimeException e) {
                logger.warn("Could not scan {} for System.setOut/setErr: {}", entry, e.toString());
                return true;
            }
        }
        return false;
    }

    private static boolean archiveMentions(Path archive, byte[][] needles) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.getName().endsWith(".class") || e.getName().endsWith(".jar")) {
                    try (InputStream in = zip.getInputStream(e)) {
                        byte[] bytes = in.readAllBytes();
                        if (e.getName().endsWith(".class") ? contains(bytes, needles) : nestedMentions(bytes, needles)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean nestedMentions(byte[] jar, byte[][] needles) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(jar))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) {
                if (e.getName().endsWith(".class") ? contains(in.readAllBytes(), needles)
                        : e.getName().endsWith(".jar") && nestedMentions(in.readAllBytes(), needles)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean contains(byte[] haystack, byte[][] needles) {
        for (byte[] needle : needles) {
            outer:
            for (int i = 0; i + needle.length <= haystack.length; i++) {
                for (int j = 0; j < needle.length; j++) {
                    if (haystack[i + j] != needle[j]) {
                        continue outer;
                    }
                }
                return true;
            }
        }
        return false;
    }
}
