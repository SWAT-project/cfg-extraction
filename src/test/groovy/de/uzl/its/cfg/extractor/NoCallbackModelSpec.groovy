package de.uzl.its.cfg.extractor

import de.uzl.its.cfg.staticcheck.ExceptionFreedomCheckSpec
import com.google.gson.Gson
import spock.lang.Shared
import spock.lang.Specification

import javax.tools.ToolProvider
import java.nio.file.Files
import java.nio.file.Path

/**
 * The built-in no-callback model (NoCallbackModel). In these programs an application callback
 * reaches an assert ({@code Item.toString}), so every library call site that may call back is an
 * assertion point; the ones the model clears are not. A call cleared wrongly would let SWAT prune
 * the paths to a callback that reaches an assert (a false SAFE); the "kept" cases are the traps.
 *
 * <p>Also N2: creating a lambda initializes its functional interface's superinterfaces with
 * default methods, so the {@code invokedynamic} is a static-initializer trigger (ClinitTargets).
 */
class NoCallbackModelSpec extends Specification {

    static final String MAIN = '''
import java.util.*;
import java.util.function.*;
import org.sosy_lab.sv_benchmarks.Verifier;

public class Main {
  static class Item {
    public String toString() { assert false; return "i"; }
  }
  static class AppEx extends RuntimeException {
    AppEx(String m) { super(m); }
  }
  static class Helper {
    static int k() { assert false; return 1; }
  }
  interface Base { int K = Helper.k(); default int d() { return 1; } }
  interface Fn extends Base { int apply(int x); }
  interface Plain { int apply(int x); }

  static Object obj() { return new Item(); }
  static String str() { return "s"; }

  public static void main(String[] args) throws Exception {
    int v = Verifier.nondetInt();
    StringBuilder sb = new StringBuilder();
    sb.append("lit");
    sb.append(v);
    String s = str();
    Object so = s;
    sb.append(so);
    Object o = obj();
    sb.append(o);
    boolean c1 = "abc".contains("b");
    boolean c2 = s.contains(sb);
    String vo = String.valueOf(o);
    String vs = String.valueOf(so);
    IllegalArgumentException e = new IllegalArgumentException("m");
    AppEx ae = new AppEx("m");
    System.out.println("x");
    System.out.println(so);
    System.out.println(o);
    Map<Object, Object> map = new HashMap<>();
    map.get(o);
    boolean eq = Objects.equals(o, s);
    Object[] arr = { o };
    Arrays.sort(arr);
    byte[] bs = "a".getBytes("UTF-8");
    Integer ig = Integer.getInteger("p");
    Runnable r = () -> sb.append("y");
    Objects.requireNonNull(o);
    Class<?> k = o.getClass();
    boolean se = s.equals(o);
    Fn fn = x -> x + 1;
    Plain plain = x -> x + 2;
    if (v == 3) throw new AssertionError("m");
  }
}
'''

    /** The same calls on System.out, in a program that may replace it. */
    static final String SETOUT = '''
import org.sosy_lab.sv_benchmarks.Verifier;

public class Main {
  static class Item {
    public String toString() { assert false; return "i"; }
  }
  static Object item = new Item(); // created, so library code may call it back (InstantiatedTypes)
  static void never() { System.setOut(System.err); }
  public static void main(String[] args) {
    int v = Verifier.nondetInt();
    System.out.println("x");
    if (v == 3) never();
  }
}
'''

    /** String concatenation by invokedynamic (javac 9 and later). */
    static final String CONCAT = '''
import org.sosy_lab.sv_benchmarks.Verifier;

public class Main {
  static class Item {
    public String toString() { assert false; return "i"; }
  }
  static Object obj() { return new Item(); }
  static String str() { return "s"; }
  public static void main(String[] args) {
    int v = Verifier.nondetInt();
    String s = str();
    Object o = obj();
    String values = "a" + s + v;
    String objects = "b" + o;
  }
}
'''

    /**
     * Method references run by library code: running {@code Foo.m} or {@code new Bar()} first
     * initializes Foo or Bar, whose static initializers reach an assert. The lambda creation names
     * neither class as a trigger, so the targets themselves count as callbacks that reach it.
     */
    static final String METHODREF = '''
import java.util.Optional;
import java.util.stream.IntStream;
import org.sosy_lab.sv_benchmarks.Verifier;

public class Main {
  static class Helper {
    static int k() { assert false; return 1; }
  }
  static class Foo {
    static int K = Helper.k();
    static int m(int x) { return x; }
  }
  static class Bar {
    static int K = Helper.k();
  }
  public static void main(String[] args) {
    int v = Verifier.nondetInt();
    if (v == 3) IntStream.of(1).map(Foo::m).sum();
    if (v == 4) Optional.empty().orElseGet(Bar::new);
  }
}
'''

    @Shared
    Path work

    @Shared
    Map<String, Map> graphs = [:]

    Map compile(String name, String source, String release = '8') {
        Path src = work.resolve(name).resolve('src'), out = work.resolve(name).resolve('classes')
        Files.createDirectories(src)
        Files.createDirectories(out)
        Files.writeString(src.resolve('Verifier.java'), ExceptionFreedomCheckSpec.VERIFIER)
        Files.writeString(src.resolve('ObjectFactory.java'), ExceptionFreedomCheckSpec.FACTORY)
        Files.writeString(src.resolve('Main.java'), source)
        assert ToolProvider.getSystemJavaCompiler().run(null, null, null, '--release', release, '-g', '-nowarn',
                '-d', out.toString(), src.resolve('Verifier.java').toString(),
                src.resolve('ObjectFactory.java').toString(), src.resolve('Main.java').toString()) == 0
        Path dir = work.resolve(name).resolve('out')
        de.uzl.its.cfg.Main.main([out.toString(), dir.toString(), 'Main', 'main', 'inter'] as String[])
        new Gson().fromJson(Files.readString(dir.resolve('Main_main_interprocedural.json')), Map)
    }

    def setupSpec() {
        work = Files.createTempDirectory('no-callback-spec')
        graphs.main = compile('main', MAIN)
        graphs.setout = compile('setout', SETOUT)
        graphs.concat = compile('concat', CONCAT, '11')
        graphs.methodref = compile('methodref', METHODREF)
    }

    def cleanupSpec() {
        work?.toFile()?.deleteDir()
    }

    /** Whether the one node whose statement contains {@code fragment} is an assertion point. */
    static boolean point(Map graph, String fragment) {
        def found = graph.nodes.findAll { it.statement.contains(fragment) }
        assert found.size() == 1: "${fragment}: ${found*.statement}"
        found[0].id in graph.metadata.assertionPointIds
    }

    def "the rule fires: a callback reaches an assert"() {
        expect:
        graphs.main.metadata.callbacksReachingAssert.any { it.contains('Main$Item: java.lang.String toString()') }
        graphs.main.metadata.libraryCallSites.cannotCallBack > 0
    }

    def "cleared: #what"() {
        expect:
        !point(graphs.main, fragment)

        where:
        what                                     | fragment
        'append(String) (R1)'                    | 'append(java.lang.String)>("lit")'
        'append(int) (R1)'                       | 'append(int)>(v)'
        'append(Object) of a String (R1\')'      | 'append(java.lang.Object)>(so)'
        'contains of a literal (R1\')'           | 'contains(java.lang.CharSequence)>("b")'
        'contains of a StringBuilder (R1\')'     | 'contains(java.lang.CharSequence)>(sb)'
        'valueOf(Object) of a String (R1\')'     | 'valueOf(java.lang.Object)>(so)'
        'a JDK exception (R5)'                   | '<java.lang.IllegalArgumentException: void <init>(java.lang.String)>'
        'AssertionError(Object) of a String'     | '<java.lang.AssertionError: void <init>(java.lang.Object)>'
        'println(String) on System.out (R4)'     | 'println(java.lang.String)>("x")'
        'println(Object) of a String (R4, R1\')' | 'println(java.lang.Object)>(so)'
        'a capturing lambda (R3)'                | 'dynamicinvoke "run"'
        'a lambda of a plain interface (R3)'     | 'dynamicinvoke "apply" <Main$Plain'
        'requireNonNull (R2)'                    | 'requireNonNull(java.lang.Object)>(o)'
        'getClass (R2)'                          | 'getClass()>()'
        'String.equals (R2)'                     | 'equals(java.lang.Object)>(o)'
    }

    def "kept: #what"() {
        expect:
        point(graphs.main, fragment)

        where:
        what                                         | fragment
        'append(Object) of an application object'    | 'append(java.lang.Object)>(o)'
        'valueOf(Object) of an application object'   | 'valueOf(java.lang.Object)>(o)'
        'println(Object) of an application object'   | 'println(java.lang.Object)>(o)'
        'super(m) from an application exception'     | '<java.lang.RuntimeException: void <init>(java.lang.String)>'
        'HashMap.get'                                | 'java.lang.Object get(java.lang.Object)>(o)'
        'Objects.equals'                             | '<java.util.Objects: boolean equals'
        'Arrays.sort(Object[])'                      | '<java.util.Arrays: void sort'
        'a charset by name'                          | 'getBytes(java.lang.String)>'
        'a system property'                          | 'getInteger(java.lang.String)>'
    }

    def "a lambda of an interface whose superinterface's initializer reaches an assert is a trigger (N2)"() {
        expect:
        point(graphs.main, 'dynamicinvoke "apply" <Main$Fn')
    }

    def "println on System.out is kept when anything may replace System.out"() {
        expect:
        point(graphs.setout, 'println(java.lang.String)>("x")')
    }

    def "string concatenation: cleared for values (R1'), the conversion of an application object kept"() {
        expect:
        graphs.concat.metadata.callbacksReachingAssert.any { it.contains('Main$Item: java.lang.String toString()') }
        !point(graphs.concat, 'dynamicinvoke "makeConcatWithConstants" <java.lang.String (java.lang.String,int)>')
        // javac converts an operand that is not a String with String.valueOf before the concatenation
        !point(graphs.concat, 'dynamicinvoke "makeConcatWithConstants" <java.lang.String (java.lang.String)>')
        point(graphs.concat, 'valueOf(java.lang.Object)>(o)')
    }

    def "a method reference run by library code initializes its class"() {
        expect:
        graphs.methodref.metadata.callbacksReachingAssert.any { it.contains('<Main$Foo: int m(int)>') }
        graphs.methodref.metadata.callbacksReachingAssert.any { it.contains('<Main$Bar: void <init>()>') }
        point(graphs.methodref, 'map(java.util.function.IntUnaryOperator)')
        point(graphs.methodref, 'orElseGet(java.util.function.Supplier)')
    }
}
