package de.uzl.its.cfg.loops

import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.MethodNode
import spock.lang.Specification

class LoopSummariesTest extends Specification {

    /**
     * static void m(int n, int v) { int x = 0, s = 0; while (x < n) { <body> } }
     * x is slot 2, s is slot 3; the body ends with the back edge. With {@code after}, the method
     * returns an int and {@code after} is the code after the loop.
     */
    private static MethodNode loop(int exitOpcode, Closure body, Closure after = null) {
        MethodNode mn = new MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "m", after == null ? "(II)V" : "(II)I", null, null)
        Label head = new Label()
        Label end = new Label()
        mn.visitCode()
        mn.visitInsn(Opcodes.ICONST_0)
        mn.visitVarInsn(Opcodes.ISTORE, 2)
        mn.visitInsn(Opcodes.ICONST_0)
        mn.visitVarInsn(Opcodes.ISTORE, 3)
        mn.visitLabel(head)
        mn.visitVarInsn(Opcodes.ILOAD, 2)
        mn.visitVarInsn(Opcodes.ILOAD, 0)
        mn.visitJumpInsn(exitOpcode, end)
        body(mn)
        mn.visitJumpInsn(Opcodes.GOTO, head)
        mn.visitLabel(end)
        if (after == null) {
            mn.visitInsn(Opcodes.RETURN)
        } else {
            after(mn)
        }
        mn.visitMaxs(3, 4)
        mn.visitEnd()
        return mn
    }

    def "a counting loop with a constant step gets closed forms"() {
        when:
        def plans = LoopSummaries.analyze(loop(Opcodes.IF_ICMPGE) { mn ->
            mn.visitIincInsn(2, 1)
            mn.visitIincInsn(3, 3)
        })

        then: "the head's branch gets the closed forms, the back edge marks the loop's iterations"
        plans.byJump().size() == 2
        (plans.byJump().get(1) as LoopSummaries.BackEdge).loop() == plans.byJump().get(0)
        def plan = plans.byJump().get(0) as LoopSummaries.CountingLoop
        plan.i() == 2
        plan.step() == 1
        plan.bound() == 0
        plan.steps() == [2: 1, 3: 3]
        plan.exitOnJump()
        plan.pure()
    }

    def "a non-strict bound (while x <= n) is an inclusive counting loop"() {
        when:
        def plan = LoopSummaries.analyze(loop(Opcodes.IF_ICMPGT) { mn -> mn.visitIincInsn(2, 1) })
                .byJump().get(0) as LoopSummaries.CountingLoop

        then:
        plan.inclusive()
        plan.step() == 1
    }

    def "a body with a call keeps closed forms for its locals, but is impure"() {
        when:
        def plan = LoopSummaries.analyze(loop(Opcodes.IF_ICMPGE) { mn ->
            mn.visitIincInsn(2, 1)
            mn.visitVarInsn(Opcodes.ILOAD, 2)
            mn.visitMethodInsn(Opcodes.INVOKESTATIC, "X", "f", "(I)V", false)
            mn.visitIincInsn(3, 2)
        }).byJump().get(0) as LoopSummaries.CountingLoop

        then:
        plan.steps() == [2: 1, 3: 2]
        !plan.pure()
    }

    def "a local set from a call's result has no closed form"() {
        expect:
        LoopSummaries.analyze(loop(Opcodes.IF_ICMPGE) { mn ->
            mn.visitIincInsn(2, 1)
            mn.visitMethodInsn(Opcodes.INVOKESTATIC, "X", "g", "()I", false)
            mn.visitVarInsn(Opcodes.ISTORE, 3)
        }).byJump().isEmpty()
    }

    def "x = x + c and x = c in the body are understood"() {
        when:
        def plan = LoopSummaries.analyze(loop(Opcodes.IF_ICMPGE) { mn ->
            mn.visitVarInsn(Opcodes.ILOAD, 3)
            mn.visitIntInsn(Opcodes.BIPUSH, 7)
            mn.visitInsn(Opcodes.IADD)
            mn.visitVarInsn(Opcodes.ISTORE, 3)
            mn.visitInsn(Opcodes.ICONST_1)
            mn.visitVarInsn(Opcodes.ISTORE, 1)
            mn.visitIincInsn(2, 1)
        }).byJump().get(0) as LoopSummaries.CountingLoop

        then:
        plan.steps() == [2: 1, 3: 7]
        plan.constants() == [1: 1]
    }

    def "a counting loop whose closed form #what is summarized"() {
        expect: "int count(int n) { int s = 0; for (int x = 0; x < n; x++) s += 4; return s; } and the like"
        LoopSummaries.analyze(loop(Opcodes.IF_ICMPGE, { mn ->
            mn.visitIincInsn(2, 1)
            mn.visitIincInsn(3, 4)
        }, after)).byJump().get(0) instanceof LoopSummaries.CountingLoop

        where:
        what                            | after
        "is returned"                   | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 3); mn.visitInsn(Opcodes.IRETURN) }
        "is passed to application code" | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 3); mn.visitMethodInsn(Opcodes.INVOKESTATIC, "X", "g", "(I)I", false); mn.visitInsn(Opcodes.IRETURN) }
    }

    def "a counting loop whose closed form is assumed is not summarized"() {
        expect:
        LoopSummaries.analyze(loop(Opcodes.IF_ICMPGE, { mn ->
            mn.visitIincInsn(2, 1)
            mn.visitIincInsn(3, 4)
        }, { mn ->
            mn.visitVarInsn(Opcodes.ILOAD, 3)
            mn.visitMethodInsn(Opcodes.INVOKESTATIC, "org/sosy_lab/sv_benchmarks/Verifier", "assume", "(Z)V", false)
            mn.visitInsn(Opcodes.ICONST_0)
            mn.visitInsn(Opcodes.IRETURN)
        })).byJump().isEmpty()
    }

    def "no closed form for #what"() {
        expect:
        LoopSummaries.analyze(loop(exit, body)).byJump().isEmpty()

        where:
        what                         | exit                 | body
        "a step of two"              | Opcodes.IF_ICMPGE    | { mn -> mn.visitIincInsn(2, 2) }
        "a body that changes bound"  | Opcodes.IF_ICMPGE    | { mn -> mn.visitIincInsn(2, 1); mn.visitIincInsn(0, 1) }
        "a body with a division"     | Opcodes.IF_ICMPGE    | { mn -> mn.visitIincInsn(2, 1); mn.visitVarInsn(Opcodes.ILOAD, 3); mn.visitInsn(Opcodes.ICONST_2); mn.visitInsn(Opcodes.IDIV); mn.visitVarInsn(Opcodes.ISTORE, 3) }
        "s = s + x (not a constant)" | Opcodes.IF_ICMPGE    | { mn -> mn.visitIincInsn(2, 1); mn.visitVarInsn(Opcodes.ILOAD, 3); mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitInsn(Opcodes.IADD); mn.visitVarInsn(Opcodes.ISTORE, 3) }
    }

    /**
     * static int f(int i, int v) { int c = 0; <diamond on i < v>; <use of c> }, c in slot 2; by
     * default the use is {@code return c == 0 ? 0 : 1} (only a comparison).
     */
    private static MethodNode diamond(Closure sides, Closure use = null) {
        MethodNode mn = new MethodNode(Opcodes.ASM9, Opcodes.ACC_STATIC, "f", "(II)I", null, null)
        mn.visitCode()
        mn.visitInsn(Opcodes.ICONST_0)
        mn.visitVarInsn(Opcodes.ISTORE, 2)
        mn.visitVarInsn(Opcodes.ILOAD, 0)
        mn.visitVarInsn(Opcodes.ILOAD, 1)
        sides(mn)
        if (use == null) {
            Label nonZero = new Label()
            mn.visitVarInsn(Opcodes.ILOAD, 2)
            mn.visitJumpInsn(Opcodes.IFNE, nonZero)
            mn.visitInsn(Opcodes.ICONST_0)
            mn.visitInsn(Opcodes.IRETURN)
            mn.visitLabel(nonZero)
            mn.visitInsn(Opcodes.ICONST_1)
            mn.visitInsn(Opcodes.IRETURN)
        } else {
            use(mn)
        }
        mn.visitMaxs(4, 4)
        mn.visitEnd()
        return mn
    }

    def "no diamond if the merged value reaches #what"() {
        given:
        Label join = new Label()

        expect:
        LoopSummaries.analyze(diamond({ mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, join)
            mn.visitIincInsn(2, 1)
            mn.visitLabel(join)
        }, use)).byJump().isEmpty()

        where:
        what                                | use
        "Verifier.assume"                   | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitMethodInsn(Opcodes.INVOKESTATIC, "org/sosy_lab/sv_benchmarks/Verifier", "assume", "(Z)V", false); mn.visitInsn(Opcodes.ICONST_0); mn.visitInsn(Opcodes.IRETURN) }
        "SWAT's Verifier.assume"            | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitMethodInsn(Opcodes.INVOKESTATIC, "de/uzl/its/swat/instrument/svcomp/Verifier", "assume", "(Z)V", false); mn.visitInsn(Opcodes.ICONST_0); mn.visitInsn(Opcodes.IRETURN) }
        "a library call"                    | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false); mn.visitInsn(Opcodes.POP); mn.visitInsn(Opcodes.ICONST_0); mn.visitInsn(Opcodes.IRETURN) }
        "a library call through arithmetic" | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitInsn(Opcodes.ICONST_1); mn.visitInsn(Opcodes.IADD); mn.visitVarInsn(Opcodes.ISTORE, 0); mn.visitVarInsn(Opcodes.ILOAD, 0); mn.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Math", "abs", "(I)I", false); mn.visitInsn(Opcodes.IRETURN) }
        "a library call through an application call" | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitMethodInsn(Opcodes.INVOKESTATIC, "X", "g", "(I)I", false); mn.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Math", "abs", "(I)I", false); mn.visitInsn(Opcodes.IRETURN) }
        "a multi-dimensional allocation"    | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitInsn(Opcodes.ICONST_2); mn.visitMultiANewArrayInsn("[[I", 2); mn.visitInsn(Opcodes.POP); mn.visitInsn(Opcodes.ICONST_0); mn.visitInsn(Opcodes.IRETURN) }
    }

    /**
     * Where the executor keeps a merged value symbolic, or pins it with branches the explorer can
     * flip; a call that drops it later, in another method, undoes the summary at run time (SWAT's
     * Merger).
     */
    def "a diamond whose merged value reaches #what"() {
        given:
        Label join = new Label()

        expect:
        LoopSummaries.analyze(diamond({ mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, join)
            mn.visitIincInsn(2, 1)
            mn.visitLabel(join)
        }, use)).byJump().size() == 1

        where:
        what                    | use
        "a return"              | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitInsn(Opcodes.IRETURN) }
        "an application call"   | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitMethodInsn(Opcodes.INVOKESTATIC, "X", "g", "(I)V", false); mn.visitInsn(Opcodes.ICONST_0); mn.visitInsn(Opcodes.IRETURN) }
        "a static field store"  | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitFieldInsn(Opcodes.PUTSTATIC, "X", "f", "I"); mn.visitInsn(Opcodes.ICONST_0); mn.visitInsn(Opcodes.IRETURN) }
        "an array size and index" | { mn -> mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT); mn.visitVarInsn(Opcodes.ILOAD, 2); mn.visitInsn(Opcodes.ICONST_0); mn.visitInsn(Opcodes.IASTORE); mn.visitInsn(Opcodes.ICONST_0); mn.visitInsn(Opcodes.IRETURN) }
    }

    def "if (i < v) c++ is a diamond"() {
        given:
        Label join = new Label()

        when:
        def plans = LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, join)
            mn.visitIincInsn(2, 1)
            mn.visitLabel(join)
        })

        then:
        def d = plans.byJump().get(0) as LoopSummaries.Diamond
        d.fallThrough() == [new LoopSummaries.Op(Opcodes.IINC, 2, 1)]
        d.jump() == []
        d.stackDelta() == 0
        d.scratch().isEmpty()
        plans.joins().size() == 1
        plans.joins().values().first() == d.join()
    }

    def "a conditional expression is a diamond that leaves a value"() {
        given:
        Label otherwise = new Label()
        Label join = new Label()

        when:
        def plans = LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, otherwise)
            mn.visitVarInsn(Opcodes.ILOAD, 2)
            mn.visitInsn(Opcodes.ICONST_2)
            mn.visitInsn(Opcodes.IADD)
            mn.visitJumpInsn(Opcodes.GOTO, join)
            mn.visitLabel(otherwise)
            mn.visitVarInsn(Opcodes.ILOAD, 2)
            mn.visitLabel(join)
            mn.visitVarInsn(Opcodes.ISTORE, 2)
        })

        then:
        def d = plans.byJump().get(0) as LoopSummaries.Diamond
        d.stackDelta() == 1
        d.jump() == [new LoopSummaries.Op(Opcodes.ILOAD, 2, 0)]
    }

    def "a side with a call is no diamond"() {
        given:
        Label join = new Label()

        expect:
        LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, join)
            mn.visitMethodInsn(Opcodes.INVOKESTATIC, "X", "f", "()V", false)
            mn.visitIincInsn(2, 1)
            mn.visitLabel(join)
        }).byJump().isEmpty()
    }

    def "a side that something else jumps into is no diamond"() {
        given:
        Label join = new Label()
        Label middle = new Label()

        expect:
        LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, join)
            mn.visitIincInsn(2, 1)
            mn.visitLabel(middle)
            mn.visitIincInsn(2, 1)
            mn.visitLabel(join)
            mn.visitVarInsn(Opcodes.ILOAD, 0)
            mn.visitJumpInsn(Opcodes.IFNE, middle)
        }).byJump().keySet() == [] as Set
    }

    /**
     * if (i < v) { if (i % 2 == 0) c++; else d++; }, as javac compiles it: the inner if-else
     * meets at the outer if's end. c is slot 2, d slot 3.
     */
    def "an if inside a side is a nested diamond, and division by a constant is allowed"() {
        given:
        Label end = new Label()
        Label otherwise = new Label()

        when:
        def plans = LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, end)
            mn.visitVarInsn(Opcodes.ILOAD, 0)
            mn.visitInsn(Opcodes.ICONST_2)
            mn.visitInsn(Opcodes.IREM)
            mn.visitJumpInsn(Opcodes.IFNE, otherwise)
            mn.visitIincInsn(2, 1)
            mn.visitJumpInsn(Opcodes.GOTO, end)
            mn.visitLabel(otherwise)
            mn.visitIincInsn(3, 1)
            mn.visitLabel(end)
        })

        then: "the outer if's fall-through side ends in the nested diamond"
        def outer = plans.byJump().get(0) as LoopSummaries.Diamond
        outer.jump() == []
        outer.fallThrough().size() == 4
        outer.fallThrough()[2].opcode() == Opcodes.IREM
        def nested = outer.fallThrough()[3].nested()
        nested != null
        nested.fallThrough() == [new LoopSummaries.Op(Opcodes.IINC, 2, 1)]
        nested.jump() == [new LoopSummaries.Op(Opcodes.IINC, 3, 1)]

        and: "the inner if is a diamond of its own, sharing the outer one's join"
        def inner = plans.byJump().get(1) as LoopSummaries.Diamond
        inner.join() == outer.join()
        plans.joins().size() == 1
    }

    /**
     * if (i < v && i % 2 == 0) c++; else d++; as javac compiles it: both ifs jump to the else
     * side. c is slot 2, d slot 3.
     */
    def "a condition with && is a chain of nested diamonds"() {
        given:
        Label otherwise = new Label()
        Label end = new Label()

        when:
        def plans = LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, otherwise)
            mn.visitVarInsn(Opcodes.ILOAD, 0)
            mn.visitInsn(Opcodes.ICONST_2)
            mn.visitInsn(Opcodes.IREM)
            mn.visitJumpInsn(Opcodes.IFNE, otherwise)
            mn.visitIincInsn(2, 1)
            mn.visitJumpInsn(Opcodes.GOTO, end)
            mn.visitLabel(otherwise)
            mn.visitIincInsn(3, 1)
            mn.visitLabel(end)
        })

        then: "the first if jumps to the else side; its fall-through side ends in the second if"
        def first = plans.byJump().get(0) as LoopSummaries.Diamond
        first.jump() == [new LoopSummaries.Op(Opcodes.IINC, 3, 1)]
        first.fallThrough().size() == 4
        def nested = first.fallThrough()[3].nested()
        nested.fallThrough() == [new LoopSummaries.Op(Opcodes.IINC, 2, 1)]
        nested.jump() == [new LoopSummaries.Op(Opcodes.IINC, 3, 1)]

        and: "the second if is a diamond of its own, sharing the first one's join"
        def second = plans.byJump().get(1) as LoopSummaries.Diamond
        second.fallThrough() == nested.fallThrough()
        second.jump() == nested.jump()
        second.join() == first.join()
        plans.joins().size() == 1
    }

    /**
     * if (i < v || i % 2 == 0) c++; else d++; as javac compiles it: the first if jumps to the then
     * side, the second to the else side, and falls through to the then side.
     */
    def "a condition with || is a chain of nested diamonds"() {
        given:
        Label then = new Label()
        Label otherwise = new Label()
        Label end = new Label()

        when:
        def plans = LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPLT, then)
            mn.visitVarInsn(Opcodes.ILOAD, 0)
            mn.visitInsn(Opcodes.ICONST_2)
            mn.visitInsn(Opcodes.IREM)
            mn.visitJumpInsn(Opcodes.IFNE, otherwise)
            mn.visitLabel(then)
            mn.visitIincInsn(2, 1)
            mn.visitJumpInsn(Opcodes.GOTO, end)
            mn.visitLabel(otherwise)
            mn.visitIincInsn(3, 1)
            mn.visitLabel(end)
        })

        then: "the first if jumps to the then side"
        def first = plans.byJump().get(0) as LoopSummaries.Diamond
        first.jump() == [new LoopSummaries.Op(Opcodes.IINC, 2, 1)]
        def nested = first.fallThrough()[3].nested()
        nested.fallThrough() == [new LoopSummaries.Op(Opcodes.IINC, 2, 1)]
        nested.jump() == [new LoopSummaries.Op(Opcodes.IINC, 3, 1)]

        and:
        def second = plans.byJump().get(1) as LoopSummaries.Diamond
        second.join() == first.join()
    }

    /** if (i < v && i > 0 && i % 2 == 0) c++; with no else side: every if jumps to the end. */
    def "a chain of three conditions with && nests twice"() {
        given:
        Label end = new Label()

        when:
        def plans = LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, end)
            mn.visitVarInsn(Opcodes.ILOAD, 0)
            mn.visitJumpInsn(Opcodes.IFLE, end)
            mn.visitVarInsn(Opcodes.ILOAD, 0)
            mn.visitInsn(Opcodes.ICONST_2)
            mn.visitInsn(Opcodes.IREM)
            mn.visitJumpInsn(Opcodes.IFNE, end)
            mn.visitIincInsn(2, 1)
            mn.visitLabel(end)
        })

        then:
        plans.byJump().keySet() == [0, 1, 2] as Set
        def first = plans.byJump().get(0) as LoopSummaries.Diamond
        first.jump() == []
        def second = first.fallThrough()[1].nested()
        second.jump() == []
        def third = second.fallThrough()[3].nested()
        third.fallThrough() == [new LoopSummaries.Op(Opcodes.IINC, 2, 1)]
        plans.byJump().values().collect { (it as LoopSummaries.Diamond).join() }.toSet().size() == 1
    }

    def "a shared side that something else also jumps into is no compound diamond"() {
        given:
        Label otherwise = new Label()
        Label end = new Label()

        expect:
        LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, otherwise)
            mn.visitVarInsn(Opcodes.ILOAD, 0)
            mn.visitJumpInsn(Opcodes.IFLE, otherwise)
            mn.visitIincInsn(2, 1)
            mn.visitJumpInsn(Opcodes.GOTO, end)
            mn.visitLabel(otherwise)
            mn.visitIincInsn(3, 1)
            mn.visitLabel(end)
            mn.visitVarInsn(Opcodes.ILOAD, 1)
            mn.visitJumpInsn(Opcodes.IFNE, otherwise)
        }).byJump().isEmpty()
    }

    def "a then side of || that something else also jumps into is no compound diamond"() {
        given:
        Label then = new Label()
        Label otherwise = new Label()
        Label end = new Label()

        expect:
        LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPLT, then)
            mn.visitVarInsn(Opcodes.ILOAD, 0)
            mn.visitJumpInsn(Opcodes.IFNE, otherwise)
            mn.visitLabel(then)
            mn.visitIincInsn(2, 1)
            mn.visitJumpInsn(Opcodes.GOTO, end)
            mn.visitLabel(otherwise)
            mn.visitIincInsn(3, 1)
            mn.visitLabel(end)
            mn.visitVarInsn(Opcodes.ILOAD, 1)
            mn.visitJumpInsn(Opcodes.IFNE, then)
        }).byJump().isEmpty()
    }

    def "a local that only one side assigns is a scratch local, a local both sides keep is none"() {
        given:
        Label join = new Label()

        when: "if (i < v) { int t = i % 2; c += t; }, t in slot 3"
        def plans = LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, join)
            mn.visitVarInsn(Opcodes.ILOAD, 0)
            mn.visitInsn(Opcodes.ICONST_2)
            mn.visitInsn(Opcodes.IREM)
            mn.visitVarInsn(Opcodes.ISTORE, 3)
            mn.visitVarInsn(Opcodes.ILOAD, 2)
            mn.visitVarInsn(Opcodes.ILOAD, 3)
            mn.visitInsn(Opcodes.IADD)
            mn.visitVarInsn(Opcodes.ISTORE, 2)
            mn.visitLabel(join)
        })

        then:
        def d = plans.byJump().get(0) as LoopSummaries.Diamond
        d.scratch() == [3] as Set
    }

    def "division by a variable is no diamond"() {
        given:
        Label join = new Label()

        expect:
        LoopSummaries.analyze(diamond { mn ->
            mn.visitJumpInsn(Opcodes.IF_ICMPGE, join)
            mn.visitVarInsn(Opcodes.ILOAD, 2)
            mn.visitVarInsn(Opcodes.ILOAD, 1)
            mn.visitInsn(Opcodes.IDIV)
            mn.visitVarInsn(Opcodes.ISTORE, 2)
            mn.visitLabel(join)
        }).byJump().isEmpty()
    }
}
