package de.uzl.its.cfg.staticcheck;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.Interpreter;

/**
 * A frame of {@link ExceptionFreedomCheck}'s analysis that refines int ranges by branches and
 * widens them where values keep growing.
 *
 * <ul>
 *   <li><b>Branches:</b> ASM calls {@link #initJumpTarget} once for each successor of a jump,
 *       before it merges this frame into the successor's. For an int comparison whose operand was
 *       loaded from a local ({@link AbsValue#fromLocal}) and not written since (see {@link
 *       #execute}), the local's range is restricted to the values that take that edge: after
 *       {@code if (i < n)}, {@code i <= hi(n) - 1} where the jump is taken, {@code i >= lo(n)}
 *       where it is not. Both edges start from the locals as the comparison left them.
 *   <li><b>Widening:</b> after a frame has changed {@link #WIDEN_AFTER} times, a bound that grows
 *       moves out to the next of the method's constants (thresholds, {@link
 *       FactInterpreter#thresholds}), or to the end of the int range. So a loop counter bounded by a
 *       constant stays bounded by it, and the analysis ends.
 * </ul>
 */
final class RangeFrame extends Frame<AbsValue> implements Opcodes {

    static final int WIDEN_AFTER = 3;

    /** How often a merge changed this frame. */
    private int changes;
    /** The conditional int jump this frame last executed, its operands, and the locals after it. */
    private int jumpOpcode = -1;
    private AbsValue left, right;
    private AbsValue[] unrefined;

    RangeFrame(int numLocals, int maxStack) {
        super(numLocals, maxStack);
    }

    RangeFrame(Frame<? extends AbsValue> frame) {
        super(frame);
    }

    @Override
    public Frame<AbsValue> init(Frame<? extends AbsValue> frame) {
        jumpOpcode = -1;
        unrefined = null;
        return super.init(frame);
    }

    private AbsValue top(int depth) {
        return getStack(getStackSize() - 1 - depth);
    }

    @Override
    public void execute(AbstractInsnNode insn, Interpreter<AbsValue> interpreter) throws AnalyzerException {
        int op = insn.getOpcode();
        jumpOpcode = -1;
        unrefined = null;
        AbsValue l = null, r = null;
        if (op >= IFEQ && op <= IFLE) {
            l = top(0);
            r = AbsValue.constant(1, 0);
        } else if (op >= IF_ICMPEQ && op <= IF_ICMPLE) {
            l = top(1);
            r = top(0);
        }
        super.execute(insn, interpreter);
        if (l != null) {
            jumpOpcode = op;
            left = l;
            right = r;
            unrefined = new AbsValue[getLocals()];
            for (int i = 0; i < unrefined.length; i++) unrefined[i] = getLocal(i);
        }
        // A written local: values on the stack loaded from it are no longer its value
        int written = -1, width = 1;
        if (insn instanceof VarInsnNode v && op >= ISTORE && op <= ASTORE) {
            written = v.var;
            width = op == LSTORE || op == DSTORE ? 2 : 1;
        } else if (insn instanceof IincInsnNode inc) {
            written = inc.var;
        }
        if (written >= 0) {
            for (int i = 0; i < getStackSize(); i++) {
                AbsValue s = getStack(i);
                if (s.fromLocal >= written && s.fromLocal < written + width) setStack(i, s.withFromLocal(-1));
            }
        }
    }

    @Override
    public void initJumpTarget(int opcode, LabelNode target) {
        if (opcode != jumpOpcode || unrefined == null) return;
        for (int i = 0; i < unrefined.length; i++) setLocal(i, unrefined[i]);
        // The relation that holds on this edge: the jump's condition where it is taken
        int rel = target != null ? asCompare(opcode) : negate(opcode);
        refine(left, right, rel);
        refine(right, left, mirror(rel));
    }

    /** Restricts the local {@code x} was loaded from to the values with {@code x rel y}. */
    private void refine(AbsValue x, AbsValue y, int rel) {
        if (x.fromLocal < 0 || x.fromLocal >= getLocals() || !x.isInt() || !y.isInt()) return;
        AbsValue local = getLocal(x.fromLocal);
        if (!local.isInt()) return;
        AbsValue refined;
        switch (rel) {
            case IF_ICMPLT: refined = local.restrict(AbsValue.INT_MIN, y.hi - 1); break;
            case IF_ICMPLE: refined = local.restrict(AbsValue.INT_MIN, y.hi); break;
            case IF_ICMPGT: refined = local.restrict(y.lo + 1, AbsValue.INT_MAX); break;
            case IF_ICMPGE: refined = local.restrict(y.lo, AbsValue.INT_MAX); break;
            case IF_ICMPEQ: refined = local.restrict(y.lo, y.hi); break;
            case IF_ICMPNE:
                if (y.constant == null) return;
                if (local.lo == y.constant) refined = local.restrict(y.constant + 1, AbsValue.INT_MAX);
                else if (local.hi == y.constant) refined = local.restrict(AbsValue.INT_MIN, y.constant - 1);
                else return;
                break;
            default:
                return;
        }
        setLocal(x.fromLocal, refined);
    }

    /** The comparison of two operands as an IF_ICMPxx opcode, for IFxx (against 0) too. */
    private static int asCompare(int opcode) {
        return opcode >= IFEQ && opcode <= IFLE ? opcode - IFEQ + IF_ICMPEQ : opcode;
    }

    /** The comparison that holds where the jump is not taken. */
    private static int negate(int opcode) {
        switch (asCompare(opcode)) {
            case IF_ICMPEQ: return IF_ICMPNE;
            case IF_ICMPNE: return IF_ICMPEQ;
            case IF_ICMPLT: return IF_ICMPGE;
            case IF_ICMPGE: return IF_ICMPLT;
            case IF_ICMPGT: return IF_ICMPLE;
            default: return IF_ICMPGT; // IF_ICMPLE
        }
    }

    /** a rel b as b rel' a. */
    private static int mirror(int opcode) {
        switch (asCompare(opcode)) {
            case IF_ICMPLT: return IF_ICMPGT;
            case IF_ICMPGT: return IF_ICMPLT;
            case IF_ICMPLE: return IF_ICMPGE;
            case IF_ICMPGE: return IF_ICMPLE;
            default: return asCompare(opcode); // EQ, NE
        }
    }

    @Override
    public boolean merge(Frame<? extends AbsValue> frame, Interpreter<AbsValue> interpreter) throws AnalyzerException {
        int locals = getLocals(), stack = getStackSize();
        AbsValue[] before = new AbsValue[locals + stack];
        for (int i = 0; i < locals; i++) before[i] = getLocal(i);
        for (int i = 0; i < stack; i++) before[locals + i] = getStack(i);
        boolean changed = super.merge(frame, interpreter);
        if (changed && ++changes > WIDEN_AFTER && interpreter instanceof FactInterpreter fi) {
            long[] thresholds = fi.thresholds();
            for (int i = 0; i < locals; i++) {
                AbsValue w = AbsValue.widen(before[i], getLocal(i), thresholds);
                if (w != getLocal(i)) setLocal(i, w);
            }
            for (int i = 0; i < stack; i++) {
                AbsValue w = AbsValue.widen(before[locals + i], getStack(i), thresholds);
                if (w != getStack(i)) setStack(i, w);
            }
        }
        return changed;
    }

    /** The analyzer that uses these frames. */
    static final class RangeAnalyzer extends Analyzer<AbsValue> {
        RangeAnalyzer(FactInterpreter interpreter) {
            super(interpreter);
        }

        @Override
        protected Frame<AbsValue> newFrame(int numLocals, int numStack) {
            return new RangeFrame(numLocals, numStack);
        }

        @Override
        protected Frame<AbsValue> newFrame(Frame<? extends AbsValue> frame) {
            return new RangeFrame(frame);
        }
    }

    static Frame<AbsValue>[] analyze(FactInterpreter interpreter, String owner, MethodNode method) throws AnalyzerException {
        return new RangeAnalyzer(interpreter).analyze(owner, method);
    }
}
