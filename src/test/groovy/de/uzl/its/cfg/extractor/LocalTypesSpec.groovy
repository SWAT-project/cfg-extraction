package de.uzl.its.cfg.extractor

import de.uzl.its.cfg.staticcheck.ExceptionFreedomCheckSpec
import com.google.gson.Gson
import spock.lang.Shared
import spock.lang.Specification

import javax.tools.ToolProvider
import java.nio.file.Files
import java.nio.file.Path

/**
 * Local types in reused slots (LocalTypeAssigner). SootUp's frontend types a slot's local by the
 * first value stored in it, and javac reuses the slot of a variable whose scope has ended, so a
 * later variable of the slot carried the first one's type. Each method below puts a variable into
 * such a slot; the swat-benchmarks tasks {@code *-reused-slot} are the end-to-end versions.
 */
class LocalTypesSpec extends Specification {

    static final String MAIN = '''
import org.sosy_lab.sv_benchmarks.Verifier;

public class Main {
  interface Shape { int area(); }
  static class Circle implements Shape { public int area() { return 1; } }
  static class Square implements Shape { public int area() { return 2; } }
  static class Box { int i; }

  static void libraryArray(int val) {
    { int scratch = val + 1; System.out.println(scratch); }
    int[] marks = new int[1];
    java.util.Arrays.fill(marks, 1);
  }

  static int read(double[] p) { return (int) p[0]; }

  static void arrayKind(int val) {
    { int[] scratch = new int[1]; scratch[0] = val; System.out.println(scratch[0]); }
    double[] d = new double[1];
    d[0] = 1.0;
    read(d);
  }

  static void receiver(int val) {
    { int scratch = val + 1; System.out.println(scratch); }
    Shape sh = new Circle();
    Shape r;
    if (val == 3) r = sh; else r = new Square();
    r.area();
  }

  static int divisor(int val) {
    { float scratch = val + 0.5f; System.out.println(scratch); }
    int y = val + 7;
    return 100 / y;
  }

  static void nullLocal() {
    Box b = null;
    try { b.i = 0; } catch (NullPointerException e) { System.out.println("npe"); }
  }

  public static void main(String[] args) {
    int val = Verifier.nondetInt();
    libraryArray(val);
    arrayKind(val);
    receiver(val);
    divisor(val);
    nullLocal();
    assert val != 5;
  }
}
'''

    @Shared
    Path work

    @Shared
    Map graph

    def setupSpec() {
        work = Files.createTempDirectory('local-types-spec')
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
        Path graphs = work.resolve('out')
        de.uzl.its.cfg.Main.main([out.toString(), graphs.toString(), 'Main', 'main', 'inter'] as String[])
        graph = new Gson().fromJson(Files.readString(graphs.resolve('Main_main_interprocedural.json')), Map)
    }

    def cleanupSpec() {
        work?.toFile()?.deleteDir()
    }

    List<Map> nodesOf(String method) {
        graph.nodes.findAll { it.metadata?.contains("Main: ${method}") } as List<Map>
    }

    Set<String> writes(Map node) {
        (node.dataflow ?: []).collectMany { it[0] } as Set<String>
    }

    def "an array in an int's slot keeps the array writes of a library call"() {
        when:
        def fill = nodesOf('void libraryArray(int)').find { it.statement.contains('fill(int[],int)') }

        then:
        fill != null
        writes(fill).contains('a:int')
    }

    def "a double[] in an int[]'s slot writes double array elements"() {
        when:
        def store = nodesOf('void arrayKind(int)').find { it.statement.contains('[0] = 1.0') }

        then:
        store != null
        writes(store) == ['a:double'] as Set
    }

    def "a copy from an object in an int's slot is a definition of the receiver"() {
        when:
        def ids = graph.nodes.collectEntries { [it.id, it] }
        def call = nodesOf('void receiver(int)').find { it.statement.contains('area()') }
        def targets = graph.edges.findAll { it.type == 'CALL' && it.source == call.id }
                .collect { ids[it.target].metadata } as Set

        then:
        targets.any { it.contains('Circle: int area()') }
        targets.any { it.contains('Square: int area()') }
    }

    def "an int divisor in a float's slot gets a division guard"() {
        expect:
        nodesOf('int divisor(int)').any { it.statement.startsWith('guard[ArithmeticException]') }
    }

    def "the type inference adds no statements, not even the casts it needs"() {
        expect:
        // SootUp's TypeAssigner would add `#l0 = (Main$Box) b` for the field store on a local that
        // is only ever null.
        nodesOf('void nullLocal()').every { !it.statement.contains('#l') }
        !graph.nodes.any { it.statement ==~ /.*= \(.*\) b(#\d+)?$/ }
    }
}
