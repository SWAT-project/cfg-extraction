package de.uzl.its.cfg.extractor

import de.uzl.its.cfg.staticcheck.ExceptionFreedomCheckSpec
import com.google.gson.Gson
import spock.lang.Shared
import spock.lang.Specification

import javax.tools.ToolProvider
import java.nio.file.Files
import java.nio.file.Path

/**
 * Sink calls as target points ({@code --sinks}, SinkCalls): the raw call, a static initializer
 * and a callback that call a sink, a method reference to one, and a call or method reference naming
 * an unlisted owner.
 * Without {@code --sinks} the graph has none of it.
 */
class SinkTargetsSpec extends Specification {

    static String program(String decls, String body) {
        """
import java.io.*;
import java.util.*;
import java.util.function.*;
import org.sosy_lab.sv_benchmarks.Verifier;
public class Main {
${decls}
  public static void main(String[] args) throws Exception {
    String s = Verifier.nondetString();
    int v = Verifier.nondetInt();
${body}
  }
}
"""
    }

    static final String RAW = program('', 'if (v == 3) { new File("/srv/" + s); }')
    static final String CLINIT = program('static class Init { static File F = new File(String.valueOf(System.nanoTime())); static void go() { } }',
            'if (v == 3) { Init.go(); }')
    static final String CALLBACK = program('static class Item { public String toString() { new File(String.valueOf(System.nanoTime())); return "i"; } }',
            'Object o = new Item(); if (v == 3) { String.valueOf(o); }')
    static final String METHOD_REF = program('', 'Function<String, File> f = File::new; if (v == 3) { Optional.of(s).map(f); }')
    static final String UNLISTED = program('static class Db { void query(String q) { } }\n  static class LoggingDb extends Db { }',
            'if (v == 3) { new LoggingDb().query(s); }')
    static final String TASK_LIST = 'Main$Db.query(Ljava/lang/String;)V sql 0\n'
    /** Method references to the listed Db.query: through a subclass that overrides it (its handle
     *  names the unlisted FastDb), and through one that inherits it (javac names Db). */
    static final String UNLISTED_REF = program('static class Db { void query(String q) { } }\n'
            + '  static class FastDb extends Db { void query(String q) { } }\n  static class LoggingDb extends Db { }',
            'Consumer<String> f = new FastDb()::query; if (v == 3) { f.accept(s); }')
    static final String INHERITED_REF = UNLISTED_REF.replace('new FastDb()::query', 'new LoggingDb()::query')
    /** The program's own asserts (main, a static initializer, a callback): targets of valid-assert, not sink points. */
    static final String ASSERTS = program('static class Init { static { if (System.nanoTime() == 1) throw new AssertionError(); } static void go() { } }\n'
            + '  static class Item { public String toString() { if (System.nanoTime() == 1) throw new AssertionError(); return "i"; } }',
            'if (v == 3) { throw new AssertionError(); } if (v == 4) { Init.go(); } String.valueOf(new Item()); new File("/srv/" + s);')
    /** SWAT's sink oracle, as class preparation adds it (its check before the sink call). */
    static final String ORACLE = '''
package de.uzl.its.sinkcheck;
public class SinkChecks {
  public static void path(String s, String canary, String id) {
    if (s.contains("..")) { throw new AssertionError("SWAT sink violation: " + id); }
  }
}
'''
    static final String CHECKED = program('', 'if (v == 3) { de.uzl.its.sinkcheck.SinkChecks.path("/srv/" + s, "PWN", "x"); new File("/srv/" + s); }')

    @Shared
    Path work

    @Shared
    Map<String, Map> graphs = [:]

    Map extract(String name, String source, List<String> options = [], Map<String, String> extra = [:]) {
        Path src = work.resolve(name).resolve('src'), out = work.resolve(name).resolve('classes')
        Files.createDirectories(src)
        Files.createDirectories(out)
        Files.writeString(src.resolve('Verifier.java'), ExceptionFreedomCheckSpec.VERIFIER)
        Files.writeString(src.resolve('ObjectFactory.java'), ExceptionFreedomCheckSpec.FACTORY)
        Files.writeString(src.resolve('Main.java'), source)
        List<String> files = [src.resolve('Verifier.java'), src.resolve('ObjectFactory.java'), src.resolve('Main.java')]*.toString()
        extra.each { file, text ->
            Files.writeString(src.resolve(file), text)
            files << src.resolve(file).toString()
        }
        assert ToolProvider.getSystemJavaCompiler().run(null, null, null,
                (['--release', '11', '-g', '-nowarn', '-d', out.toString()] + files) as String[]) == 0
        Path dir = work.resolve(name).resolve('out')
        de.uzl.its.cfg.Main.main(([out.toString(), dir.toString(), 'Main', 'main', 'inter'] + options) as String[])
        new Gson().fromJson(Files.readString(dir.resolve('Main_main_interprocedural.json')), Map)
    }

    def setupSpec() {
        work = Files.createTempDirectory('sink-targets-spec')
        Path taskList = work.resolve('task-sinks.txt')
        Files.writeString(taskList, TASK_LIST)
        graphs.raw = extract('raw', RAW, ['--sinks', 'default'])
        graphs.rawOff = extract('raw-off', RAW)
        graphs.clinit = extract('clinit', CLINIT, ['--sinks', 'default'])
        graphs.clinitOff = extract('clinit-off', CLINIT)
        graphs.callback = extract('callback', CALLBACK, ['--sinks', 'default'])
        graphs.callbackOff = extract('callback-off', CALLBACK)
        graphs.methodRef = extract('method-ref', METHOD_REF, ['--sinks', 'default'])
        graphs.unlisted = extract('unlisted', UNLISTED, ['--sinks', taskList.toString()])
        graphs.asserts = extract('asserts', ASSERTS, ['--sinks', 'default'])
        graphs.checked = extract('checked', CHECKED, ['--sinks', 'default'], ['SinkChecks.java': ORACLE])
        graphs.unlistedRef = extract('unlisted-ref', UNLISTED_REF, ['--sinks', taskList.toString()])
        graphs.inheritedRef = extract('inherited-ref', INHERITED_REF, ['--sinks', taskList.toString()])
        graphs.listed = extract('listed', UNLISTED.replace('new LoggingDb().query(s)', 'new Db().query(s)'),
                ['--sinks', taskList.toString()])
    }

    def cleanupSpec() {
        work?.toFile()?.deleteDir()
    }

    static List<Map> nodes(Map graph, Closure<Boolean> filter) {
        graph.nodes.findAll(filter)
    }

    def "a raw sink call is a sink point and an assertion point"() {
        given:
        List<Map> calls = nodes(graphs.raw) { it.statement.contains('java.io.File: void <init>(java.lang.String)') }

        expect:
        calls.size() == 1
        graphs.raw.metadata.sinkPointIds == [calls[0].id]
        graphs.raw.metadata.assertionPointIds.contains(calls[0].id)
        graphs.raw.metadata.sinks.source == 'default'
        graphs.raw.metadata.unlistedSinkOverrides == []
    }

    def "without --sinks there is no sink metadata and no such target"() {
        expect:
        graphs.rawOff.metadata.keySet().intersect(['sinks', 'sinkPointIds', 'unlistedSinkOverrides', 'sinkMethodRefs']).isEmpty()
        graphs.rawOff.metadata.assertionPointIds == []
        graphs.raw.nodes == graphs.rawOff.nodes
        graphs.raw.edges == graphs.rawOff.edges
    }

    def "a static initializer calling a sink makes its trigger a target point"() {
        given:
        List<Map> triggers = nodes(graphs.clinit) { it.statement.contains('Main$Init: void go()') }

        expect:
        triggers.size() == 1
        graphs.clinit.metadata.assertionPointIds.contains(triggers[0].id)
        !graphs.clinitOff.metadata.assertionPointIds.contains(triggers[0].id)
    }

    def "a callback calling a sink makes every library call a target point"() {
        expect:
        graphs.callback.metadata.callbacksReachingAssert.any { it.contains('Main$Item: java.lang.String toString()') }
        graphs.callbackOff.metadata.callbacksReachingAssert == null
    }

    def "a method reference to a sink is a target point, and so is every library call"() {
        given:
        List<Map> refs = nodes(graphs.methodRef) { it.statement.contains('dynamicinvoke') && it.statement.contains('File') }
        List<Map> map = nodes(graphs.methodRef) { it.statement.contains('java.util.Optional map(') }

        expect:
        refs.size() == 1
        graphs.methodRef.metadata.sinkPointIds.contains(refs[0].id)
        graphs.methodRef.metadata.sinkMethodRefs.size() == 1
        graphs.methodRef.metadata.sinkMethodRefs[0].endsWith('java/io/File.<init>(Ljava/lang/String;)V')
        map.size() == 1
        graphs.methodRef.metadata.assertionPointIds.contains(map[0].id)
    }

    def "a call naming an unlisted owner that inherits a listed sink is reported, not a target"() {
        expect:
        graphs.unlisted.metadata.sinkPointIds == []
        graphs.unlisted.metadata.unlistedSinkOverrides.size() == 1
        graphs.unlisted.metadata.unlistedSinkOverrides[0].endsWith('Main$LoggingDb.query(Ljava/lang/String;)V -> Main$Db.query(Ljava/lang/String;)V')
        graphs.listed.metadata.sinkPointIds.size() == 1
        graphs.listed.metadata.unlistedSinkOverrides == []
    }

    def "a method reference naming an unlisted owner that overrides a listed sink is reported"() {
        expect: "FastDb::query: the executor builds no bridge for it"
        graphs.unlistedRef.metadata.sinkMethodRefs == null
        graphs.unlistedRef.metadata.unlistedSinkOverrides.size() == 1
        graphs.unlistedRef.metadata.unlistedSinkOverrides[0].endsWith(
                'method reference Main$FastDb.query(Ljava/lang/String;)V -> Main$Db.query(Ljava/lang/String;)V')

        and: "LoggingDb::query names Db.query: a sink method reference, checked through the bridge"
        graphs.inheritedRef.metadata.sinkMethodRefs.size() == 1
        graphs.inheritedRef.metadata.sinkMethodRefs[0].endsWith('Main$Db.query(Ljava/lang/String;)V')
        graphs.inheritedRef.metadata.unlistedSinkOverrides == []
    }

    def "sink points: a static initializer and a callback that reach a sink"() {
        given:
        List<Map> triggers = nodes(graphs.clinit) { it.statement.contains('Main$Init: void go()') }
        List<Map> valueOf = nodes(graphs.callback) { it.statement.contains('java.lang.String valueOf(java.lang.Object)') }

        expect:
        graphs.clinit.metadata.sinkPointIds.contains(triggers[0].id)
        graphs.callback.metadata.callbacksReachingSink.any { it.contains('Main$Item: java.lang.String toString()') }
        valueOf.size() == 1
        graphs.callback.metadata.sinkPointIds.contains(valueOf[0].id)
    }

    def "the program's own asserts are assertion points, not sink points"() {
        given:
        List<Map> file = nodes(graphs.asserts) { it.statement.contains('java.io.File: void <init>(java.lang.String)') }
        List<Map> trigger = nodes(graphs.asserts) { it.statement.contains('Main$Init: void go()') }
        List<Map> valueOf = nodes(graphs.asserts) { it.statement.contains('java.lang.String valueOf(java.lang.Object)') }
        // main's own (Item.toString runs as a callback only, the graph does not expand it)
        List<Map> errors = nodes(graphs.asserts) { it.statement.contains('new java.lang.AssertionError') }

        expect:
        file.size() == 1 && trigger.size() == 1 && valueOf.size() == 1 && errors.size() == 1
        graphs.asserts.metadata.sinkPointIds == [file[0].id]
        graphs.asserts.metadata.assertionPointIds.containsAll([file[0].id, trigger[0].id, valueOf[0].id] + errors*.id)
        graphs.asserts.metadata.callbacksReachingAssert.any { it.contains('Main$Item: java.lang.String toString()') }
        graphs.asserts.metadata.callbacksReachingSink == null
    }

    def "the sink oracle's AssertionError is a sink point"() {
        given:
        List<Map> error = nodes(graphs.checked) { it.statement.contains('new java.lang.AssertionError') }
        List<Map> file = nodes(graphs.checked) { it.statement.contains('java.io.File: void <init>(java.lang.String)') }

        expect:
        error.size() == 1
        error[0].metadata.contains('de.uzl.its.sinkcheck.SinkChecks')
        file.size() == 1
        graphs.checked.metadata.sinkPointIds as Set == [error[0].id, file[0].id] as Set
    }
}
