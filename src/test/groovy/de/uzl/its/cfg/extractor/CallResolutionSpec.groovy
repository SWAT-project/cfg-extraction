package de.uzl.its.cfg.extractor

import com.google.gson.Gson
import spock.lang.Shared
import spock.lang.Specification

import javax.tools.ToolProvider
import java.nio.file.Files
import java.nio.file.Path

/**
 * Static and special calls resolved like the JVM (ReceiverTypeResolver.resolveNamed). javac names
 * the class a call is written against: an inherited static called unqualified or through a
 * subclass, and {@code super.m()} naming the direct superclass, do not name the declaring class,
 * and the view finds a method only there. Such calls were library leaves, hiding the callee (Vul4J
 * 44: {@code invokestatic PercentCodec.containsCharacter}, declared in {@code Codec}). The
 * swat-benchmarks tasks {@code sa-soundness/inherited-static}, {@code super-grandparent} and
 * {@code super-default} are the end-to-end versions.
 */
class CallResolutionSpec extends Specification {

    static final String VERIFIER = '''
package org.sosy_lab.sv_benchmarks;
public final class Verifier {
  public static int nondetInt() { return new java.util.Random().nextInt(); }
}
'''

    static final String MAIN = '''
import org.sosy_lab.sv_benchmarks.Verifier;

public class Main {
  interface J { default boolean dj(char c) { if (c == 'j') return true; return false; } }
  interface I extends J { default boolean di(char c) { if (c == 'i') return true; return false; } }

  static class A implements I {
    static int g;
    static boolean sm(char c) { if (c == 'x') return true; return false; }
    boolean m(char c) { if (c == 'y') return true; return false; }
    static void fail() { assert false; }
    static void setG(int v) { g = v; }
  }
  static class B extends A { }
  static class C extends B {
    boolean all(char c) { return sm(c) | B.sm(c) | super.m(c) | this.m(c); }
  }
  static class E extends A { boolean e(char c) { return super.di(c); } }
  static class F extends E { boolean f(char c) { return super.m(c); } }
  static class K implements I { boolean k(char c) { return I.super.dj(c); } }
  static class T extends Thread { boolean t() { return interrupted(); } }

  static class Mid extends GoneBase implements I { }
  static class Lost extends Mid { boolean l(char c) { return super.di(c); } }

  public static void main(String[] args) {
    int val = Verifier.nondetInt();
    char c = (char) val;
    boolean r = new C().all(c) | new E().e(c) | new F().f(c) | new K().k(c) | new T().t();
    r |= Lost.ls(c) | new Lost().l(c) | Shrunk.sub();
    if (val == 42) C.fail();
    B.setG(val);
    assert A.g != 7 || r;
  }
}

class GoneBase { static boolean ls(char c) { return c == 'g'; } public boolean di(char c) { return false; } }
class Shrunk { static boolean sub() { return true; } }
'''

    @Shared
    Path work

    @Shared
    Map graph

    @Shared
    Map<String, Map> ids

    def setupSpec() {
        work = Files.createTempDirectory('call-resolution-spec')
        Path src = work.resolve('src'), src2 = work.resolve('src2'), out = work.resolve('classes')
        Files.createDirectories(src)
        Files.createDirectories(src2)
        Files.createDirectories(out)
        Files.writeString(src.resolve('Verifier.java'), VERIFIER)
        Files.writeString(src.resolve('Main.java'), MAIN)
        def javac = ToolProvider.getSystemJavaCompiler()
        assert javac.run(null, null, null, '--release', '8', '-g', '-nowarn', '-d', out.toString(),
                src.resolve('Verifier.java').toString(), src.resolve('Main.java').toString()) == 0
        // An inconsistent classpath: Shrunk no longer declares the method Main calls.
        Files.writeString(src2.resolve('Shrunk.java'), 'class Shrunk { }\n')
        assert javac.run(null, null, null, '--release', '8', '-g', '-nowarn', '-d', out.toString(),
                src2.resolve('Shrunk.java').toString()) == 0
        // A library class the view does not have.
        Files.delete(out.resolve('GoneBase.class'))
        Path graphs = work.resolve('out')
        de.uzl.its.cfg.Main.main([out.toString(), graphs.toString(), 'Main', 'main', 'inter'] as String[])
        graph = new Gson().fromJson(Files.readString(graphs.resolve('Main_main_interprocedural.json')), Map)
        ids = graph.nodes.collectEntries { [it.id, it] }
    }

    def cleanupSpec() {
        work?.toFile()?.deleteDir()
    }

    Map call(String invoke) {
        def found = graph.nodes.findAll { it.statement.contains(invoke) }
        assert found.size() == 1: "${invoke}: ${found*.statement}"
        found[0]
    }

    /** The methods the call node's CALL edges enter. */
    Set<String> callees(Map node) {
        graph.edges.findAll { it.type == 'CALL' && it.source == node.id }
                .collect { (ids[it.target].metadata as String) - 'method: ' } as Set
    }

    boolean incomplete(Map node) {
        node.isIncomplete as boolean
    }

    def "an inherited static called unqualified or through a subclass enters the declaring class"() {
        expect:
        callees(call('staticinvoke <Main$C: boolean sm(char)>')) == ['<Main$A: boolean sm(char)>'] as Set
        callees(call('staticinvoke <Main$B: boolean sm(char)>')) == ['<Main$A: boolean sm(char)>'] as Set
    }

    def "super.m() names the direct superclass; the method is declared further up"() {
        expect:
        callees(call('specialinvoke this.<Main$B: boolean m(char)>')) == ['<Main$A: boolean m(char)>'] as Set
        callees(call('specialinvoke this.<Main$E: boolean m(char)>')) == ['<Main$A: boolean m(char)>'] as Set
    }

    def "super.di() resolves to an interface default method, I.super.dj() to one of a superinterface"() {
        expect:
        callees(call('specialinvoke this.<Main$A: boolean di(char)>')) == ['<Main$I: boolean di(char)>'] as Set
        callees(call('specialinvoke this.<Main$I: boolean dj(char)>')) == ['<Main$J: boolean dj(char)>'] as Set
    }

    def "a virtual call is dispatched as before"() {
        expect:
        callees(call('virtualinvoke this.<Main$C: boolean m(char)>')) == ['<Main$A: boolean m(char)>'] as Set
    }

    def "an inherited JDK static stays a library leaf"() {
        when:
        def node = call('staticinvoke <Main$T: boolean interrupted()>')

        then:
        callees(node).isEmpty()
        !incomplete(node)
    }

    def "an assert behind an inherited static is an assertion point reached through the call"() {
        when:
        def fail = call('staticinvoke <Main$C: void fail()>')
        def entry = graph.edges.find { it.type == 'CALL' && it.source == fail.id }.target
        def reachable = [entry] as Set, todo = [entry]
        while (todo) {
            def id = todo.pop()
            graph.edges.findAll { it.source == id && it.type != 'RETURN' }.each { if (reachable.add(it.target)) todo << it.target }
        }

        then:
        callees(fail) == ['<Main$A: void fail()>'] as Set
        graph.metadata.assertionPointIds.any { it in reachable && ids[it].metadata.contains('<Main$A: void fail()>') }
    }

    def "the inherited callee's effects are application facts"() {
        when:
        def setG = call('staticinvoke <Main$B: void setG(int)>')
        def store = graph.nodes.find { it.metadata.contains('<Main$A: void setG(int)>') && it.statement.contains('<Main$A: int g> = ') }

        then:
        callees(setG) == ['<Main$A: void setG(int)>'] as Set
        !(setG.dataflow ?: []).any { 'g:lib' in it[0] }
        (store.dataflow ?: []).any { 'f:Main$A.g:int' in it[0] }
    }

    def "a static whose superclass chain leaves the view stays a library leaf"() {
        when:
        def node = call('staticinvoke <Main$Lost: boolean ls(char)>')

        then:
        callees(node).isEmpty()
        !incomplete(node)
    }

    def "a super call whose chain leaves the view, with an application default method above, is incomplete"() {
        when:
        def node = call('specialinvoke this.<Main$Mid: boolean di(char)>')

        then:
        callees(node).isEmpty()
        incomplete(node)
        node.id in graph.metadata.assertionPointIds
    }

    def "a static the whole chain lacks (inconsistent classpath) is incomplete"() {
        when:
        def node = call('staticinvoke <Shrunk: boolean sub()>')

        then:
        callees(node).isEmpty()
        incomplete(node)
    }

    def "the graph counts the calls resolved through a supertype"() {
        expect:
        // sm twice, B.m, A.di, E.m, I.dj, fail, setG, and Thread.interrupted (a library leaf)
        graph.metadata.callsResolvedThroughSupertype == 9
    }
}
