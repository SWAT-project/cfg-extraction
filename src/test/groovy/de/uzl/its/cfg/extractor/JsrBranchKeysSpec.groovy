package de.uzl.its.cfg.extractor

import com.google.gson.Gson
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import spock.lang.Shared
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path

/**
 * Branch keys of methods with JSR/RET subroutines (class files before version 51, e.g. javamelody
 * in Vul4J 50). SootUp inlines subroutines (its AsmMethodSource is a JSRInlinerAdapter), and so
 * does SWAT's executor before instrumenting (its JSR rewrite step), so BranchKeys reads the class
 * file through the same inliner: a subroutine called from two sites has two copies of its branches
 * on its lines. Read without inlining, the line had one, the kinds differed and the line got no
 * keys at all.
 */
class JsrBranchKeysSpec extends Specification {

    @Shared
    Path work

    @Shared
    Map graph

    /**
     * A version 49 Main whose main(String[]) calls one subroutine from two sites:
     * <pre>
     * 10: n = args.length
     * 11: if (n > 2) jsr SUB else
     * 12:            jsr SUB
     * 13: return
     * 20: SUB: astore r; if (n != 7)
     * 21:        n++
     *      ret r
     * </pre>
     */
    static byte[] jsrMain() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_5, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, 'Main', null, 'java/lang/Object', null)
        cw.visitSource('Main.java', null)
        def init = cw.visitMethod(Opcodes.ACC_PUBLIC, '<init>', '()V', null, null)
        init.visitCode()
        init.visitVarInsn(Opcodes.ALOAD, 0)
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, 'java/lang/Object', '<init>', '()V', false)
        init.visitInsn(Opcodes.RETURN)
        init.visitMaxs(0, 0)
        init.visitEnd()

        def mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, 'main', '([Ljava/lang/String;)V', null, null)
        mv.visitCode()
        Label sub = new Label(), other = new Label(), end = new Label(), skip = new Label()
        line(mv, 10)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitInsn(Opcodes.ARRAYLENGTH)
        mv.visitVarInsn(Opcodes.ISTORE, 1)
        line(mv, 11)
        mv.visitVarInsn(Opcodes.ILOAD, 1)
        mv.visitInsn(Opcodes.ICONST_2)
        mv.visitJumpInsn(Opcodes.IF_ICMPLE, other)
        mv.visitJumpInsn(Opcodes.JSR, sub)
        mv.visitJumpInsn(Opcodes.GOTO, end)
        mv.visitLabel(other)
        line(mv, 12)
        mv.visitJumpInsn(Opcodes.JSR, sub)
        mv.visitLabel(end)
        line(mv, 13)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitLabel(sub)
        line(mv, 20)
        mv.visitVarInsn(Opcodes.ASTORE, 2)
        mv.visitVarInsn(Opcodes.ILOAD, 1)
        mv.visitIntInsn(Opcodes.BIPUSH, 7)
        mv.visitJumpInsn(Opcodes.IF_ICMPNE, skip)
        line(mv, 21)
        mv.visitIincInsn(1, 1)
        mv.visitLabel(skip)
        mv.visitVarInsn(Opcodes.RET, 2)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        cw.visitEnd()
        cw.toByteArray()
    }

    static void line(def mv, int n) {
        Label l = new Label()
        mv.visitLabel(l)
        mv.visitLineNumber(n, l)
    }

    def setupSpec() {
        work = Files.createTempDirectory('jsr-branch-keys-spec')
        Path classes = work.resolve('classes')
        Files.createDirectories(classes)
        Files.write(classes.resolve('Main.class'), jsrMain())
        Path graphs = work.resolve('out')
        de.uzl.its.cfg.Main.main([classes.toString(), graphs.toString(), 'Main', 'main', 'inter', '--no-loop-facts'] as String[])
        graph = new Gson().fromJson(Files.readString(graphs.resolve('Main_main_interprocedural.json')), Map)
    }

    def cleanupSpec() {
        work?.toFile()?.deleteDir()
    }

    List<Map> ifsOn(int line) {
        graph.nodes.findAll { it.stmtType == 'JIfStmt' && (it.lineNumber as int) == line } as List<Map>
    }

    def "both inlined copies of the subroutine's branch are keyed"() {
        when:
        def copies = ifsOn(20)

        then:
        copies.size() == 2
        // Two copies with the same signature: keyed by line and kind, not by ordinal.
        copies*.key == ['Main.main([Ljava/lang/String;)V|20|if|*'] * 2
    }

    def "a branch outside the subroutine keeps its exact key"() {
        expect:
        ifsOn(11)*.key == ['Main.main([Ljava/lang/String;)V|11|if|0']
    }
}
