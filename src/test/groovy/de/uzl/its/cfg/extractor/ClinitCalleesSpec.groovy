package de.uzl.its.cfg.extractor

import de.uzl.its.cfg.staticcheck.ExceptionFreedomCheckSpec
import com.google.gson.Gson
import spock.lang.Shared
import spock.lang.Specification

import javax.tools.ToolProvider
import java.nio.file.Files
import java.nio.file.Path

/**
 * The calls ClinitTargets follows when it asks whether a static initializer may reach an assert
 * (possibleCallees). Static and special calls run what the JVM resolves from the named class, not
 * an override in a subtype: a constructor's {@code super()} ({@code Object.<init>()}) used to run
 * the no-argument constructor of every application class, and since a walked constructor counts
 * its class's initializer, any initializer that created an object reached every other class's
 * initializer. In plexus-utils (Vul4J 42) that made the 26 reads of {@code Os.OS_NAME} and the
 * calls into Os assertion points, through {@code SelectorUtils} and {@code Java7Detector}.
 *
 * <p>The traps: exact resolution must still find an assert behind {@code super.m()} declared in a
 * grandparent, an inherited static called through a subclass, {@code I.super.d()} and the created
 * class's own constructor.
 */
class ClinitCalleesSpec extends Specification {

    static final String MAIN = '''
import org.sosy_lab.sv_benchmarks.Verifier;

public class Main {
  static class Helper {
    static int k() { assert false; return 1; }
  }
  // Never used: its constructor is reached only by a wrong super() resolution
  static class Unrelated {
    static int K = Helper.k();
    Unrelated() { }
  }
  static class Box {
    Box() { super(); }
  }
  // Its initializer creates a Box: Box() calls Object.<init>(), nothing else
  static class Os {
    static final String NAME = name();
    static String name() { return new Box().toString(); }
    static boolean is(String s) { return NAME.equals(s); }
  }

  // super.m() names B (javac), declared in A
  static class A { void m() { assert false; } }
  static class B extends A { }
  static class C extends B { void run() { super.m(); } }
  static class Init1 { static { new C().run(); } static void touch() { } }

  // An inherited static called through the subclass: invokestatic S2.s
  static class S1 { static void s() { assert false; } }
  static class S2 extends S1 { }
  static class Init2 { static { S2.s(); } static void touch() { } }

  // An interface default method through I.super.d()
  interface D { default void d() { assert false; } }
  static class E implements D { void run() { D.super.d(); } }
  static class Init3 { static { new E().run(); } static void touch() { } }

  // The created class's own constructor
  static class F { F() { assert false; } }
  static class Init4 { static { new F(); } static void touch() { } }

  public static void main(String[] args) {
    int v = Verifier.nondetInt();
    if (v == 0 && Os.is("x")) v++;
    if (v == 1) Init1.touch();
    if (v == 2) Init2.touch();
    if (v == 3) Init3.touch();
    if (v == 4) Init4.touch();
    if (v == 5) assert false;
  }
}
'''

    @Shared
    Path work

    @Shared
    Map graph

    def setupSpec() {
        work = Files.createTempDirectory('clinit-callees-spec')
        Path src = work.resolve('src'), out = work.resolve('classes')
        Files.createDirectories(src)
        Files.createDirectories(out)
        Files.writeString(src.resolve('Verifier.java'), ExceptionFreedomCheckSpec.VERIFIER)
        Files.writeString(src.resolve('ObjectFactory.java'), ExceptionFreedomCheckSpec.FACTORY)
        Files.writeString(src.resolve('Main.java'), MAIN)
        assert ToolProvider.getSystemJavaCompiler().run(null, null, null, '--release', '8', '-g', '-nowarn',
                '-d', out.toString(), src.resolve('Verifier.java').toString(),
                src.resolve('ObjectFactory.java').toString(), src.resolve('Main.java').toString()) == 0
        Path dir = work.resolve('out')
        de.uzl.its.cfg.Main.main([out.toString(), dir.toString(), 'Main', 'main', 'inter', '--no-callback-targets'] as String[])
        graph = new Gson().fromJson(Files.readString(dir.resolve('Main_main_interprocedural.json')), Map)
    }

    def cleanupSpec() {
        work?.toFile()?.deleteDir()
    }

    /** Whether the one node whose statement contains {@code fragment} is an assertion point. */
    boolean point(String fragment) {
        def found = graph.nodes.findAll { it.statement.contains(fragment) }
        assert found.size() == 1: "${fragment}: ${found*.statement}"
        found[0].id in graph.metadata.assertionPointIds
    }

    def "a super() call runs one constructor: Os's initializer reaches no assert"() {
        expect:
        !point('<Main$Os: boolean is(java.lang.String)>')
    }

    def "still found through #what"() {
        expect:
        point(call)

        where:
        what                                  | call
        'super.m() declared in a grandparent' | '<Main$Init1: void touch()>'
        'an inherited static'                 | '<Main$Init2: void touch()>'
        'an interface default (I.super.d())'  | '<Main$Init3: void touch()>'
        'the created class\'s constructor'    | '<Main$Init4: void touch()>'
    }

    def "the program's own assert is an assertion point"() {
        expect:
        graph.metadata.assertionPointIds.any { id -> graph.nodes.find { it.id == id }.statement.contains('AssertionError') }
    }
}
