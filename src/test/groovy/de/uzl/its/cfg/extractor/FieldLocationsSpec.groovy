package de.uzl.its.cfg.extractor

import de.uzl.its.cfg.staticcheck.ExceptionFreedomCheckSpec
import com.google.gson.Gson
import spock.lang.Shared
import spock.lang.Specification

import javax.tools.ToolProvider
import java.nio.file.Files
import java.nio.file.Path

/**
 * Field locations by declaring class (FieldLocations). javac names a field reference by the static
 * type of the expression, so the same field is referenced through different classes; the location
 * must be the class declaring it. The swat-benchmarks tasks {@code field-*} are the end-to-end
 * versions.
 */
class FieldLocationsSpec extends Specification {

    static final String MAIN = '''
import org.sosy_lab.sv_benchmarks.Verifier;

public class Main {
  static class A1 { int x; A1() { x = 1; } }
  static class A2 extends A1 { }
  static class A3 extends A2 { }

  static class Base { int h; }
  static class Hiding extends Base { int h; }

  static class C { int n; }
  static class D { int n; }

  static class SBase { static int s; }
  static class SSub extends SBase { }

  interface Consts { int[] K = new int[1]; }
  static class Impl implements Consts { }

  public static void main(String[] args) {
    int val = Verifier.nondetInt();
    A3 a3 = new A3();
    int ix = a3.x;

    Hiding hd = new Hiding();
    hd.h = val;
    int ih = ((Base) hd).h;

    C c = new C(); D d = new D();
    c.n = val;
    int in = d.n;

    SSub.s = val;
    int is = SBase.s;

    int[] k = Impl.K;

    Gone.g = val;
    int ig = Here.g;

    assert ix + ih + in + is + k.length + ig != val;
  }
}

class Gone { static int g; }
class Here { static int g; }
'''

    @Shared
    Path work

    @Shared
    Map graph

    def setupSpec() {
        work = Files.createTempDirectory('field-locations-spec')
        Path src = work.resolve('src'), out = work.resolve('classes')
        Files.createDirectories(src)
        Files.createDirectories(out)
        Files.writeString(src.resolve('Verifier.java'), ExceptionFreedomCheckSpec.VERIFIER)
        Files.writeString(src.resolve('ObjectFactory.java'), ExceptionFreedomCheckSpec.FACTORY)
        Files.writeString(src.resolve('Main.java'), MAIN)
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                '--release', '8', '-g', '-nowarn', '-d', out.toString(),
                src.resolve('Verifier.java').toString(), src.resolve('ObjectFactory.java').toString(),
                src.resolve('Main.java').toString())
        assert rc == 0
        // A class the view does not have: references to it cannot be resolved.
        Files.delete(out.resolve('Gone.class'))
        Path graphs = work.resolve('out')
        de.uzl.its.cfg.Main.main([out.toString(), graphs.toString(), 'Main', 'main', 'inter'] as String[])
        graph = new Gson().fromJson(Files.readString(graphs.resolve('Main_main_interprocedural.json')), Map)
    }

    def cleanupSpec() {
        work?.toFile()?.deleteDir()
    }

    Set<String> writes(Map node) {
        (node.dataflow ?: []).collectMany { it[0] } as Set<String>
    }

    Set<String> reads(Map node) {
        (node.dataflow ?: []).collectMany { it[1] } as Set<String>
    }

    Map node(String statement) {
        def found = graph.nodes.findAll { it.statement.contains(statement) }
        assert found.size() == 1: "${statement}: ${found*.statement}"
        found[0]
    }

    def "a field inherited from a superclass is named by the declaring class"() {
        expect:
        writes(node('this.<Main$A1: int x> = 1')) == ['f:Main$A1.x:int'] as Set
        reads(node('<Main$A3: int x>')).contains('f:Main$A1.x:int')
    }

    def "a hidden field and the field hiding it are separate locations"() {
        expect:
        writes(node('<Main$Hiding: int h> = val')) == ['f:Main$Hiding.h:int'] as Set
        reads(node('<Main$Base: int h>')).contains('f:Main$Base.h:int')
    }

    def "fields of unrelated classes with the same name and type are separate locations"() {
        expect:
        writes(node('<Main$C: int n> = val')) == ['f:Main$C.n:int'] as Set
        reads(node('<Main$D: int n>')).contains('f:Main$D.n:int')
    }

    def "a static field referenced through a subclass is named by the declaring class"() {
        expect:
        writes(node('<Main$SSub: int s> = val')) == ['f:Main$SBase.s:int'] as Set
        reads(node('= <Main$SBase: int s>')).contains('f:Main$SBase.s:int')
    }

    def "an interface field referenced through an implementing class is named by the interface"() {
        expect:
        reads(node('<Main$Impl: int[] K>')).contains('f:Main$Consts.K:int[]')
    }

    def "an unresolved reference makes all fields of its name and type share one location"() {
        expect:
        writes(node('<Gone: int g> = val')) == ['f:g:int'] as Set
        reads(node('<Here: int g>')).contains('f:g:int')
    }

    def "every field location is resolved or coarse"() {
        expect:
        def locations = graph.nodes.collectMany { n ->
            (n.dataflow ?: []).collectMany { it[0] + it[1] } + (n.control ?: [])
        }.findAll { it.startsWith('f:') } as Set
        locations.every { it ==~ /f:[^.:]+:.+/ || it ==~ /f:[^:]+\.[^.:]+:.+/ }
        !locations.contains('f:Main$A3.x:int')
        !locations.contains('f:Main$SSub.s:int')
    }
}
