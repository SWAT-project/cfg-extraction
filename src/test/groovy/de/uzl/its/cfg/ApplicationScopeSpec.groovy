package de.uzl.its.cfg

import com.google.gson.Gson
import spock.lang.Shared
import spock.lang.Specification

import javax.tools.ToolProvider
import java.nio.file.Files
import java.nio.file.Path

/**
 * The extractor's application set under SWAT's instrumentation scope (ApplicationScope,
 * {@code --instrumented-include/--instrumented-exclude}): the executor's prefix rule, the classes
 * the graph keeps expanding (carve-outs, hazards, the reference closure), the library classes that
 * may run code asynchronously, and what the graph makes of classpath library code (leaf calls,
 * callbacks, fields and initializers as library state). The swat-benchmarks tasks
 * {@code sa-soundness/scope-*} are the end-to-end versions, once SWAT passes the scope.
 */
class ApplicationScopeSpec extends Specification {

    static final Map<String, String> SOURCES = [
            'org/sosy_lab/sv_benchmarks/Verifier.java': '''
package org.sosy_lab.sv_benchmarks;
public final class Verifier {
  public static int nondetInt() { return new java.util.Random().nextInt(); }
}
''',
            'app2/Hook.java'                          : '''
package app2;
public class Hook {
  public static int input;
  public static void check() { if (input == 5) assert false; }
}
''',
            'lib/Plain.java'                          : '''
package lib;
public class Plain {
  public static int count;
  public static void bump(int k) { count += k; }
}
''',
            'lib/Ext.java'                            : 'package lib; public class Ext extends app2.Hook { }',
            'lib/L1.java'                             : 'package lib; public class L1 { public static void go() { app2.Hook.check(); } }',
            'lib/L2.java'                             : 'package lib; public class L2 { public static void go() { L1.go(); } }',
            'lib/Asserting.java'                      : 'package lib; public class Asserting { public static void fail(int x) { assert x != 9; } }',
            'lib/Reflect.java'                        : '''
package lib;
public class Reflect {
  public static Object make(Class<?> c) throws Exception { return c.newInstance(); }
}
''',
            'lib/Spawner.java'                        : 'package lib; public class Spawner { public static void spawn(Runnable r) { new Thread(r).start(); } }',
            'lib/Base.java'                           : '''
package lib;
public class Base {
  public void hook() { }
  public static void runHook(Base b) { b.hook(); }
}
''',
            'lib/Init.java'                           : 'package lib; public class Init { public static int X; static { X = Plain.count + 1; } }',
            'lib/Thing.java'                          : 'package lib; public class Thing { public Thing(int k) { Plain.bump(k); } }',
            'Main.java'                               : '''
import org.sosy_lab.sv_benchmarks.Verifier;

public class Main {
  static int input;
  static class Mine extends lib.Base {
    public void hook() { if (input == 3) assert false; }
  }
  public static void main(String[] args) throws Exception {
    int v = Verifier.nondetInt();
    input = v;
    lib.Plain.bump(v);
    int c = lib.Plain.count;
    int x = lib.Init.X;
    lib.L2.go();
    lib.Asserting.fail(v);
    lib.Base.runHook(new Mine());
    lib.Thing t = new lib.Thing(2);
    if (c == 7) v++;
  }
}
''']

    /** The executor's scope for these classes: lib/ and the harness are not instrumented. */
    static final String EXCLUDE = 'lib:org/sosy_lab'

    @Shared
    Path work

    @Shared
    Path classes

    @Shared
    Map<String, Map> graphs = [:]

    def setupSpec() {
        work = Files.createTempDirectory('application-scope-spec')
        Path src = work.resolve('src')
        classes = work.resolve('classes')
        Files.createDirectories(classes)
        List<String> files = []
        SOURCES.each { name, text ->
            Path file = src.resolve(name)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
            files << file.toString()
        }
        assert ToolProvider.getSystemJavaCompiler().run(null, null, null,
                (['--release', '8', '-g', '-nowarn', '-d', classes.toString()] + files) as String[]) == 0
        graphs.none = extract('none')
        graphs.scope = extract('scope', '--instrumented-exclude', EXCLUDE)
        graphs.all = extract('all', '--instrumented-include', '')
    }

    def cleanupSpec() {
        ApplicationScope.install(null)
        work?.toFile()?.deleteDir()
    }

    Map extract(String name, String... options) {
        Path out = work.resolve(name)
        de.uzl.its.cfg.Main.main(([classes.toString(), out.toString(), 'Main', 'main', 'inter'] + options.toList()) as String[])
        new Gson().fromJson(Files.readString(out.resolve('Main_main_interprocedural.json')), Map)
    }

    def "the executor's prefix rule: #include / #exclude on #name"() {
        expect:
        new ApplicationScope(include as String[], exclude as String[]).instrumented(name) == instrumented

        where:
        include                   | exclude                     | name                            || instrumented
        []                        | []                          | 'a/B'                           || true
        []                        | ['java']                    | 'java/util/List'                || false
        []                        | ['java']                    | 'javax/xml/X'                   || false // no package boundary
        []                        | ['java']                    | 'javafoo/Z'                     || false
        ['org/apache/commons/io'] | ['org/apache']              | 'org/apache/commons/io/IOUtils' || true  // longest wins
        ['org/apache/commons/io'] | ['org/apache']              | 'org/apache/commons/lang/X'     || false
        ['org/apache']            | ['org/apache']              | 'org/apache/X'                  || false // a tie goes to exclude
        ['a']                     | []                          | 'b/C'                           || false // includes given: only those
        ['']                      | ['lib']                     | 'lib/X'                         || false
        ['']                      | ['lib']                     | 'app/X'                         || true
        []                        | ['a/B']                     | 'a/B$Inner'                     || false
        []                        | ['a/B']                     | 'a.B'                           || false // binary names too
    }

    def "list options split like the executor's Config.readList"() {
        expect:
        ApplicationScope.parseList(null) == [] as String[]
        ApplicationScope.parseList('') == [''] as String[]
        ApplicationScope.parseList('a/b:c') == ['a/b', 'c'] as String[]
    }

    def "the application set: scope, carve-outs, hazards and the reference closure"() {
        when:
        def result = new ApplicationScope([] as String[], ApplicationScope.parseList(EXCLUDE))
                .resolve([classes], 'Main')

        then: 'instrumented classes and the harness (carve-out) are application'
        result.isApplication('Main')
        result.isApplication('Main$Mine')
        result.isApplication('app2/Hook')
        result.isApplication('org.sosy_lab.sv_benchmarks.Verifier')
        !result.pulledIn().containsKey('org/sosy_lab/sv_benchmarks/Verifier')

        and: 'out-of-scope classes the graph must keep are pulled in'
        result.pulledIn()['lib/Ext'] == 'references app2/Hook'
        result.pulledIn()['lib/L1'] == 'references app2/Hook'
        result.pulledIn()['lib/L2'] == 'references lib/L1'
        result.pulledIn()['lib/Asserting'] == 'names java/lang/AssertionError'
        result.pulledIn()['lib/Reflect'] == 'reflective call java/lang/Class.newInstance'

        and: 'the rest is classpath library code'
        ['lib/Plain', 'lib/Spawner', 'lib/Base', 'lib/Init', 'lib/Thing'].every { result.isClasspathLibrary(it) }
        !result.isClasspathLibrary('java/lang/String')
        result.asyncLibraryClasses() == ['lib/Spawner']
    }

    def "without the options there is no scope"() {
        expect:
        graphs.none.metadata.scope == null
        callTargets(graphs.none, 'lib.Plain: void bump')
    }

    def "a call into classpath library code is a leaf, and may call back"() {
        expect:
        !callTargets(graphs.scope, 'lib.Plain: void bump')
        callTargets(graphs.scope, 'lib.L2: void go')
        callTargets(graphs.scope, 'lib.Asserting: void fail')
        graphs.scope.metadata.callbacksReachingAssert.any { it.contains('<Main$Mine: void hook()>') }
        point(graphs.scope, 'lib.Plain: void bump')
        graphs.scope.metadata.libraryAsyncEntries == ['lib/Spawner']
        graphs.scope.metadata.scope.library == 5
    }

    def "fields and static initializers of classpath library classes are library state"() {
        expect:
        reads(graphs.scope, '<lib.Plain: int count>').contains('g:lib')
        !reads(graphs.none, '<lib.Plain: int count>').contains('g:lib')
        writes(graphs.scope, '<lib.Init: int X>').contains('g:lib') // its initializer
        point(graphs.scope, '<lib.Init: int X>') // an initializer may call back, like a call
    }

    def "a classpath library constructor with value arguments may call back"() {
        expect:
        point(graphs.scope, '<lib.Thing: void <init>(int)>')
    }

    def "a scope that instruments everything gives the graph of no scope"() {
        expect:
        graphs.all.metadata.scope.library == 0
        normalized(graphs.all) == normalized(graphs.none)
    }

    static List<Map> nodes(Map graph, String fragment) {
        def found = graph.nodes.findAll { it.statement.contains(fragment) }
        assert !found.isEmpty(): fragment
        found
    }

    static boolean callTargets(Map graph, String fragment) {
        def ids = nodes(graph, fragment)*.id as Set
        graph.edges.any { it.type == 'CALL' && it.source in ids }
    }

    static boolean point(Map graph, String fragment) {
        nodes(graph, fragment).any { it.id in graph.metadata.assertionPointIds }
    }

    static Set<String> reads(Map graph, String fragment) {
        nodes(graph, fragment).collectMany { n -> (n.dataflow ?: []).collectMany { it[1] } } as Set
    }

    static Set<String> writes(Map graph, String fragment) {
        nodes(graph, fragment).collectMany { n -> (n.dataflow ?: []).collectMany { it[0] } } as Set
    }

    static Map normalized(Map graph) {
        def gson = new Gson()
        def metadata = graph.metadata.findAll { k, v -> k != 'scope' }.collectEntries { k, v ->
            [k, v instanceof List ? v.collect { gson.toJson(it) }.sort() : v]
        }
        [nodes   : graph.nodes.collect { gson.toJson(it) }.sort(),
         edges   : graph.edges.collect { gson.toJson(it) }.sort(),
         metadata: metadata]
    }
}
