package de.uzl.its.cfg.staticcheck;

import java.util.List;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.Interpreter;

/**
 * Computes {@link AbsValue}s for one method, using the facts the check has collected so far for
 * fields, parameters and the results of calls.
 */
final class FactInterpreter extends Interpreter<AbsValue> implements Opcodes {

    /** Facts about the rest of the program, as far as they are known. */
    interface Facts {
        AbsValue field(FieldInsnNode insn);

        /** The value of parameter number {@code index} (not counting the receiver) of the method. */
        AbsValue parameter(Program.Method method, int index, Type type);

        AbsValue callResult(MethodInsnNode insn, List<? extends AbsValue> args);
    }

    private final Facts facts;
    private final Program.Method method;
    private final int[] localToParameter;
    /** The method's int constants, each also one less and one more: where RangeFrame widens to. */
    private final long[] thresholds;

    FactInterpreter(Facts facts, Program.Method method) {
        super(ASM9);
        this.facts = facts;
        this.method = method;
        Type[] params = Type.getArgumentTypes(method.node.desc);
        int locals = method.isStatic() ? 0 : 1;
        for (Type t : params) locals += t.getSize();
        localToParameter = new int[locals];
        java.util.Arrays.fill(localToParameter, -1);
        int local = method.isStatic() ? 0 : 1;
        for (int i = 0; i < params.length; i++) {
            localToParameter[local] = i;
            local += params[i].getSize();
        }
        java.util.TreeSet<Long> t = new java.util.TreeSet<>(List.of(-1L, 0L, 1L));
        for (AbstractInsnNode n : method.node.instructions) {
            Long c = null;
            int op = n.getOpcode();
            if (op >= ICONST_M1 && op <= ICONST_5) c = (long) (op - ICONST_0);
            else if (op == BIPUSH || op == SIPUSH) c = (long) ((IntInsnNode) n).operand;
            else if (n instanceof LdcInsnNode ldc && ldc.cst instanceof Integer i) c = (long) i;
            if (c != null) {
                t.add(c - 1);
                t.add(c);
                t.add(c + 1);
            }
        }
        thresholds = t.stream().mapToLong(Long::longValue).toArray();
    }

    long[] thresholds() {
        return thresholds;
    }

    static AbsValue ofType(Type type) {
        if (type == null) return AbsValue.UNKNOWN1;
        switch (type.getSort()) {
            case Type.VOID:
                return null;
            case Type.LONG:
            case Type.DOUBLE:
                return AbsValue.PRIM2;
            case Type.OBJECT:
            case Type.ARRAY:
                return AbsValue.ref(type.getInternalName());
            case Type.METHOD:
                return AbsValue.UNKNOWN1;
            default:
                return AbsValue.PRIM1;
        }
    }

    @Override
    public AbsValue newValue(Type type) {
        return ofType(type);
    }

    @Override
    public AbsValue newParameterValue(boolean isInstanceMethod, int local, Type type) {
        if (isInstanceMethod && local == 0) return AbsValue.nonNull(type.getInternalName()).withThis();
        int index = local < localToParameter.length ? localToParameter[local] : -1;
        if (index < 0) return ofType(type);
        return facts.parameter(method, index, type);
    }

    @Override
    public AbsValue newEmptyValue(int local) {
        return AbsValue.UNKNOWN1;
    }

    @Override
    public AbsValue newExceptionValue(TryCatchBlockNode tryCatch, Frame<AbsValue> handlerFrame, Type exceptionType) {
        return AbsValue.caught(exceptionType.getInternalName(), method.node.tryCatchBlocks.indexOf(tryCatch));
    }

    @Override
    public AbsValue newOperation(AbstractInsnNode insn) throws AnalyzerException {
        switch (insn.getOpcode()) {
            case ACONST_NULL:
                return AbsValue.NULL;
            case ICONST_M1: case ICONST_0: case ICONST_1: case ICONST_2: case ICONST_3: case ICONST_4: case ICONST_5:
                return AbsValue.constant(1, insn.getOpcode() - ICONST_0);
            case LCONST_0: case LCONST_1:
                return AbsValue.constant(2, insn.getOpcode() - LCONST_0);
            case FCONST_0: case FCONST_1: case FCONST_2:
                return AbsValue.PRIM1;
            case DCONST_0: case DCONST_1:
                return AbsValue.PRIM2;
            case BIPUSH: case SIPUSH:
                return AbsValue.constant(1, ((IntInsnNode) insn).operand);
            case LDC: {
                Object c = ((LdcInsnNode) insn).cst;
                if (c instanceof Integer) return AbsValue.constant(1, (Integer) c);
                if (c instanceof Long) return AbsValue.constant(2, (Long) c);
                if (c instanceof Float) return AbsValue.PRIM1;
                if (c instanceof Double) return AbsValue.PRIM2;
                if (c instanceof String) return AbsValue.exact("java/lang/String");
                if (c instanceof Type) {
                    int sort = ((Type) c).getSort();
                    if (sort == Type.METHOD) return AbsValue.exact("java/lang/invoke/MethodType");
                    return AbsValue.exact("java/lang/Class");
                }
                if (c instanceof Handle) return AbsValue.nonNull("java/lang/invoke/MethodHandle");
                return AbsValue.UNKNOWN1;
            }
            case JSR:
                return AbsValue.UNKNOWN1;
            case GETSTATIC:
                return facts.field((FieldInsnNode) insn);
            case NEW:
                return AbsValue.exact(((TypeInsnNode) insn).desc);
            default:
                throw new AnalyzerException(insn, "Unexpected opcode");
        }
    }

    @Override
    public AbsValue copyOperation(AbstractInsnNode insn, AbsValue value) {
        int op = insn.getOpcode();
        if (op == ILOAD) {
            return value.withFromLocal(((VarInsnNode) insn).var); // RangeFrame refines the local by comparisons
        }
        if (op >= ISTORE && op <= ASTORE) {
            return value.withFromLocal(-1); // a local holds no provenance
        }
        return value;
    }

    // --- int ranges ------------------------------------------------------------------------------
    // Computed in long: a result outside the int range may have wrapped around, so it is unknown.

    private static long lo(AbsValue v) {
        return v.isInt() ? v.lo : AbsValue.INT_MIN;
    }

    private static long hi(AbsValue v) {
        return v.isInt() ? v.hi : AbsValue.INT_MAX;
    }

    /** The int range [lo, hi] of an exact result, or the full range if it may have overflowed. */
    private static AbsValue exact(long lo, long hi) {
        if (lo < AbsValue.INT_MIN || hi > AbsValue.INT_MAX) return AbsValue.PRIM1;
        return AbsValue.range(lo, hi);
    }

    private static long maxAbs(AbsValue v) {
        return Math.max(Math.abs(lo(v)), Math.abs(hi(v)));
    }

    /** The range of a value converted to a narrower type, which keeps it if it fits. */
    private static AbsValue narrowed(AbsValue v, long min, long max) {
        return lo(v) >= min && hi(v) <= max ? AbsValue.range(lo(v), hi(v)) : AbsValue.range(min, max);
    }

    private static AbsValue intBinary(int op, AbsValue a, AbsValue b) {
        long al = lo(a), ah = hi(a), bl = lo(b), bh = hi(b);
        switch (op) {
            case IADD:
                return exact(al + bl, ah + bh);
            case ISUB:
                return exact(al - bh, ah - bl);
            case IMUL: {
                long p1 = al * bl, p2 = al * bh, p3 = ah * bl, p4 = ah * bh;
                return exact(Math.min(Math.min(p1, p2), Math.min(p3, p4)), Math.max(Math.max(p1, p2), Math.max(p3, p4)));
            }
            case IAND:
                // x & m with m >= 0 lies in [0, m], whatever x is
                if (al >= 0 && bl >= 0) return AbsValue.range(0, Math.min(ah, bh));
                if (al >= 0) return AbsValue.range(0, ah);
                if (bl >= 0) return AbsValue.range(0, bh);
                return AbsValue.PRIM1;
            case IOR: case IXOR: {
                if (al < 0 || bl < 0) return AbsValue.PRIM1;
                long m = Math.max(ah, bh);
                return AbsValue.range(0, m == 0 ? 0 : (Long.highestOneBit(m) << 1) - 1);
            }
            case ISHL:
                if (b.constant != null) {
                    int k = (int) (b.constant & 31);
                    return exact(al << k, ah << k);
                }
                return AbsValue.PRIM1;
            case ISHR:
                if (b.constant != null) {
                    int k = (int) (b.constant & 31);
                    return AbsValue.range(al >> k, ah >> k);
                }
                return AbsValue.range(Math.min(al, 0), Math.max(ah, -1));
            case IUSHR:
                if (al >= 0) {
                    if (b.constant != null) {
                        int k = (int) (b.constant & 31);
                        return AbsValue.range(al >>> k, ah >>> k);
                    }
                    return AbsValue.range(0, ah);
                }
                if (b.constant != null && (b.constant & 31) != 0) {
                    return AbsValue.range(0, 0xFFFFFFFFL >>> (int) (b.constant & 31));
                }
                return AbsValue.PRIM1;
            case IDIV: {
                // |a / b| <= |a| (b != 0, or it throws); Integer.MIN_VALUE / -1 wraps to itself
                if (al >= 0 && bl > 0) return AbsValue.range(0, ah);
                long m = maxAbs(a);
                return exact(-m, Math.min(m, AbsValue.INT_MAX));
            }
            case IREM: {
                // a % b has the sign of a, |a % b| <= |a| and |a % b| < |b| (b != 0, or it throws)
                long m = Math.max(maxAbs(b) - 1, 0);
                if (al >= 0) return AbsValue.range(0, Math.min(ah, m));
                if (ah <= 0) return AbsValue.range(Math.max(al, -m), 0);
                return AbsValue.range(-Math.min(m, -al), Math.min(m, ah));
            }
            default:
                return AbsValue.PRIM1;
        }
    }

    @Override
    public AbsValue unaryOperation(AbstractInsnNode insn, AbsValue value) throws AnalyzerException {
        switch (insn.getOpcode()) {
            case INEG:
                return exact(-hi(value), -lo(value));
            case IINC: {
                int incr = ((IincInsnNode) insn).incr;
                return exact(lo(value) + incr, hi(value) + incr);
            }
            case L2I:
                return value.constant != null ? AbsValue.constant(1, (int) (long) value.constant) : AbsValue.PRIM1;
            case I2L:
                return value.constant != null ? AbsValue.constant(2, value.constant) : AbsValue.PRIM2;
            case I2B:
                return value.constant != null ? AbsValue.constant(1, (byte) (long) value.constant) : narrowed(value, Byte.MIN_VALUE, Byte.MAX_VALUE);
            case I2C:
                return value.constant != null ? AbsValue.constant(1, (char) (long) value.constant) : narrowed(value, Character.MIN_VALUE, Character.MAX_VALUE);
            case I2S:
                return value.constant != null ? AbsValue.constant(1, (short) (long) value.constant) : narrowed(value, Short.MIN_VALUE, Short.MAX_VALUE);
            case LNEG:
                return value.constant != null ? AbsValue.constant(2, -value.constant) : AbsValue.PRIM2;
            case FNEG: case I2F: case L2F: case D2F: case F2I: case D2I:
                return AbsValue.PRIM1;
            case DNEG: case I2D: case L2D: case F2D: case F2L: case D2L:
                return AbsValue.PRIM2;
            case IFEQ: case IFNE: case IFLT: case IFGE: case IFGT: case IFLE:
            case TABLESWITCH: case LOOKUPSWITCH:
            case IRETURN: case LRETURN: case FRETURN: case DRETURN: case ARETURN:
            case PUTSTATIC: case ATHROW: case MONITORENTER: case MONITOREXIT: case IFNULL: case IFNONNULL:
                return null;
            case GETFIELD:
                return facts.field((FieldInsnNode) insn);
            case NEWARRAY: {
                String desc = "[" + primitiveDescriptor(((IntInsnNode) insn).operand);
                return AbsValue.array(desc, nonNegative(value), minLength(value), value.lengthOf);
            }
            case ANEWARRAY: {
                String elem = ((TypeInsnNode) insn).desc;
                String desc = "[" + (elem.startsWith("[") ? elem : "L" + elem + ";");
                return AbsValue.array(desc, nonNegative(value), minLength(value), value.lengthOf);
            }
            case ARRAYLENGTH: {
                AbsValue len = value.length != null ? AbsValue.constant(1, value.length)
                        : AbsValue.range(value.kind == AbsValue.Kind.NONNULL ? value.minLength : 0, AbsValue.INT_MAX);
                return value.lengthOf != null ? len.withLengthOf(value.lengthOf) : len;
            }
            case CHECKCAST:
                return value;
            case INSTANCEOF:
                return AbsValue.range(0, 1);
            default:
                throw new AnalyzerException(insn, "Unexpected opcode");
        }
    }

    /** The least length of an array created with this count (one that is created: not negative). */
    private static int minLength(AbsValue count) {
        return (int) Math.max(0, lo(count));
    }

    private static Integer nonNegative(AbsValue count) {
        if (count.constant == null || count.constant < 0 || count.constant > Integer.MAX_VALUE) return null;
        return (int) (long) count.constant;
    }

    static String primitiveDescriptor(int operand) {
        switch (operand) {
            case T_BOOLEAN: return "Z";
            case T_CHAR: return "C";
            case T_BYTE: return "B";
            case T_SHORT: return "S";
            case T_INT: return "I";
            case T_FLOAT: return "F";
            case T_DOUBLE: return "D";
            case T_LONG: return "J";
            default: return "?";
        }
    }

    @Override
    public AbsValue binaryOperation(AbstractInsnNode insn, AbsValue v1, AbsValue v2) throws AnalyzerException {
        int op = insn.getOpcode();
        switch (op) {
            case BALOAD:
                return AbsValue.range(Byte.MIN_VALUE, Byte.MAX_VALUE);
            case CALOAD:
                return AbsValue.range(Character.MIN_VALUE, Character.MAX_VALUE);
            case SALOAD:
                return AbsValue.range(Short.MIN_VALUE, Short.MAX_VALUE);
            case IALOAD: case FALOAD:
                return AbsValue.PRIM1;
            case LALOAD: case DALOAD:
                return AbsValue.PRIM2;
            case AALOAD: {
                String t = v1.staticType;
                if (t != null && t.startsWith("[")) return AbsValue.ref(Type.getType(t.substring(1)).getInternalName());
                return AbsValue.ref(null);
            }
            case IADD: case ISUB: case IMUL: case ISHL: case ISHR: case IUSHR: case IAND: case IOR: case IXOR:
            case IDIV: case IREM:
                if ((op == IDIV || op == IREM) && (v2.constant == null || v2.constant == 0 || v1.constant == null)) {
                    return intBinary(op, v1, v2);
                }
                if (op == IDIV || op == IREM) {
                    int a = (int) (long) v1.constant, b = (int) (long) v2.constant;
                    return AbsValue.constant(1, op == IDIV ? a / b : a % b);
                }
                if (v1.constant != null && v2.constant != null) {
                    int a = (int) (long) v1.constant, b = (int) (long) v2.constant;
                    switch (op) {
                        case IADD: return AbsValue.constant(1, a + b);
                        case ISUB: return AbsValue.constant(1, a - b);
                        case IMUL: return AbsValue.constant(1, a * b);
                        case ISHL: return AbsValue.constant(1, a << b);
                        case ISHR: return AbsValue.constant(1, a >> b);
                        case IUSHR: return AbsValue.constant(1, a >>> b);
                        case IAND: return AbsValue.constant(1, a & b);
                        case IOR: return AbsValue.constant(1, a | b);
                        default: return AbsValue.constant(1, a ^ b);
                    }
                }
                return intBinary(op, v1, v2);
            case LCMP: case FCMPL: case FCMPG: case DCMPL: case DCMPG:
                return AbsValue.range(-1, 1);
            case FADD: case FSUB: case FMUL: case FDIV: case FREM:
                return AbsValue.PRIM1;
            case LADD: case LSUB: case LMUL: case LDIV: case LREM: case LSHL: case LSHR: case LUSHR:
            case LAND: case LOR: case LXOR: case DADD: case DSUB: case DMUL: case DDIV: case DREM:
                return AbsValue.PRIM2;
            case IF_ICMPEQ: case IF_ICMPNE: case IF_ICMPLT: case IF_ICMPGE: case IF_ICMPGT: case IF_ICMPLE:
            case IF_ACMPEQ: case IF_ACMPNE: case PUTFIELD:
                return null;
            default:
                throw new AnalyzerException(insn, "Unexpected opcode");
        }
    }

    @Override
    public AbsValue ternaryOperation(AbstractInsnNode insn, AbsValue v1, AbsValue v2, AbsValue v3) {
        return null;
    }

    @Override
    public AbsValue naryOperation(AbstractInsnNode insn, List<? extends AbsValue> values) {
        int op = insn.getOpcode();
        if (op == MULTIANEWARRAY) {
            String desc = ((MultiANewArrayInsnNode) insn).desc;
            return AbsValue.array(desc, nonNegative(values.get(0)), values.get(0).lengthOf);
        }
        if (op == INVOKEDYNAMIC) {
            InvokeDynamicInsnNode indy = (InvokeDynamicInsnNode) insn;
            if (ExceptionFreedomCheck.isStringConcat(indy)) return AbsValue.exact("java/lang/String");
            return ofType(Type.getReturnType(indy.desc));
        }
        return facts.callResult((MethodInsnNode) insn, values);
    }

    @Override
    public void returnOperation(AbstractInsnNode insn, AbsValue value, AbsValue expected) {}

    @Override
    public AbsValue merge(AbsValue a, AbsValue b) {
        return AbsValue.join(a, b);
    }
}
