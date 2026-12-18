package de.uzl.its.cfg.extractor

import de.uzl.its.cfg.staticcheck.ExceptionFreedomCheckSpec
import com.google.gson.Gson
import spock.lang.Shared
import spock.lang.Specification

import javax.tools.ToolProvider
import java.nio.file.Files
import java.nio.file.Path

/**
 * The callback rule restricted to the objects the program may create (InstantiatedTypes). In
 * each program an application override that asserts ({@code toString}, {@code run}) is a callback
 * candidate; whether it counts ("fires": {@code callbacksReachingAssert}, every library call site
 * an assertion point) depends on whether library code can get hold of an instance. The programs
 * where it must fire are the traps: an object created where a naive analysis would not look, or
 * a way to create one the analysis cannot follow (it must give up: open).
 */
class CallbackRtaSpec extends Specification {

    /** {@code Never.toString} asserts, but no Never is ever created. */
    static final String UNRELATED = '''
import org.sosy_lab.sv_benchmarks.Verifier;
public class Main {
  static class Never { public String toString() { assert false; return "n"; } }
  static class Plain { public String toString() { return "p"; } }
  public static void main(String[] args) {
    int v = Verifier.nondetInt();
    Object o = new Plain();
    String s = String.valueOf(o);
    if (v == 3) System.out.println(s);
  }
}
'''

    static String program(String decls, String body) {
        """
import java.util.*;
import java.util.function.*;
import org.sosy_lab.sv_benchmarks.Verifier;
public class Main {
  static class Item { public String toString() { assert false; return "i"; } }
${decls}
  public static void main(String[] args) throws Exception {
    int v = Verifier.nondetInt();
${body}
  }
}
"""
    }

    static final Map<String, String> FIRES = [
            'created in main'               : program('', 'Object o = new Item(); String.valueOf(o);'),
            'created in the entry class\'s initializer': program('static Object ITEM = new Item();',
                    'String.valueOf(ITEM);'),
            'created by a constructor reference run by the library': program('',
                    'Supplier<Object> s = Item::new; String.valueOf(Optional.empty().orElseGet(s));'),
            'an enum constant reached by a class literal': program(
                    'enum E { A { public String toString() { assert false; return "a"; } } }',
                    'String.valueOf(EnumSet.allOf(E.class));'),
            'created inside another callback': program(
                    'static class Maker { public String toString() { return String.valueOf(new Item()); } }',
                    'String.valueOf((Object) new Maker());'),
            'a shutdown hook'               : program(
                    'static class Hook extends Thread { public void run() { assert false; } }',
                    'Runtime.getRuntime().addShutdownHook(new Hook());'),
            'named by a string constant'    : program('', 'String n = "Main$Item"; String.valueOf(n);'),
            'created by the factory of Verifier.nondetObject': program(
                    'static class F implements org.sosy_lab.sv_benchmarks.ObjectFactory<Object> { public Object createObject() { return new Item(); } }',
                    'String.valueOf(Verifier.nondetObject(Object.class, new F()));'),
            'a lambda of an application interface with a default method': program(
                    'interface Fn extends Runnable { default void run() { assert false; } void go(); }',
                    'Fn f = () -> {}; new Thread(f).start();'),
    ]

    static final Map<String, String> OPEN = [
            'Class.forName of a computed name': program('', 'Class.forName("Main$" + v).getName();'),
            'Constructor.newInstance'       : program('', 'Object.class.getConstructor().newInstance();'),
            'readObject'                    : program('', 'new java.io.ObjectInputStream(System.in).readObject();'),
            'ServiceLoader'                 : program('', 'ServiceLoader.load(Runnable.class).iterator();'),
            'a native application method'   : program('static native int nat();', 'if (v == 2) nat();'),
            'System.setProperty'            : program('', 'System.setProperty("a", "b");'),
            'java.util.logging'             : program('', 'java.util.logging.Logger.getLogger("x");'),
            'Class.getSuperclass'           : program('', 'String.valueOf(Main.class.getSuperclass());'),
            // The code that runs is not the named owner's: Res.getBundle runs ResourceBundle.getBundle
            'a static of an open class called through an application subclass': program(
                    'static class Res extends ListResourceBundle { protected Object[][] getContents() { return new Object[0][]; } }',
                    'Res.getBundle("Main$" + v);'),
            'a method of an open class called through an application subclass': program(
                    'static class B extends java.beans.Beans { }',
                    'B.instantiate(null, "x" + v);'),
            'a JDK subclass of an open class': program('',
                    'new PropertyResourceBundle(new java.io.StringReader("a=b")).getString("a");'),
    ]

    @Shared
    Path work

    @Shared
    Map<String, Map> graphs = [:]

    @Shared
    Map<String, String> logs = [:]

    Map extract(String name, String source, List<String> options = [], String entry = 'main',
            Map<String, String> resources = [:], List<String> deleteAfter = [], Map<String, String> extraSources = [:]) {
        Path src = work.resolve(name).resolve('src'), out = work.resolve(name).resolve('classes')
        Files.createDirectories(src)
        Files.createDirectories(out)
        Files.writeString(src.resolve('Verifier.java'), ExceptionFreedomCheckSpec.VERIFIER)
        Files.writeString(src.resolve('ObjectFactory.java'), ExceptionFreedomCheckSpec.FACTORY)
        Files.writeString(src.resolve('Main.java'), source)
        List<String> files = [src.resolve('Verifier.java'), src.resolve('ObjectFactory.java'), src.resolve('Main.java')]*.toString()
        extraSources.each { file, text ->
            Files.writeString(src.resolve(file), text)
            files << src.resolve(file).toString()
        }
        assert ToolProvider.getSystemJavaCompiler().run(null, null, null,
                (['--release', '11', '-g', '-nowarn', '-d', out.toString()] + files) as String[]) == 0
        deleteAfter.each { Files.delete(out.resolve(it)) }
        resources.each { path, text ->
            Files.createDirectories(out.resolve(path).parent)
            Files.writeString(out.resolve(path), text)
        }
        Path dir = work.resolve(name).resolve('out')
        de.uzl.its.cfg.Main.main(([out.toString(), dir.toString(), 'Main', entry, 'inter'] + options) as String[])
        String method = entry.contains('(') ? entry.substring(0, entry.indexOf('(')) : entry
        new Gson().fromJson(Files.readString(dir.resolve("Main_${method}_interprocedural.json")), Map)
    }

    def setupSpec() {
        work = Files.createTempDirectory('callback-rta-spec')
        graphs.unrelated = extract('unrelated', UNRELATED)
        graphs.unrelatedOff = extract('unrelated-off', UNRELATED, ['--no-callback-rta'])
        FIRES.eachWithIndex { what, source, i -> graphs['fires' + i] = extract('fires' + i, source) }
        OPEN.eachWithIndex { what, source, i -> graphs['open' + i] = extract('open' + i, source) }
        graphs.resource = extract('resource', UNRELATED, [], 'main',
                ['META-INF/services/java.lang.Runnable': '# a provider\nMain$Never\n'])
        graphs.config = extract('config', UNRELATED, [], 'main', ['app.properties': 'handler=Main.Never'])
        graphs.notMain = extract('not-main', UNRELATED.replace('public static void main(String[] args)',
                'public static void main(String[] args) { run(); }\n  static void run()'), [], 'run')
        graphs.roots = extract('roots', UNRELATED.replace('public static void main(String[] args)',
                'public static void main(String[] args) { run(); }\n  static void run()'),
                ['--callback-rta-roots', 'Main.main'], 'run')
        graphs.rootsItem = extract('roots-item', UNRELATED.replace('public static void main(String[] args) {',
                'public static void main(String[] args) { String.valueOf(new Never()); run(); }\n  static void run() {'),
                ['--callback-rta-roots', 'Main.main([Ljava/lang/String;)V'], 'run')
        graphs.rootsObject = extract('roots-object', UNRELATED.replace('public static void main(String[] args)',
                'public static void main(String[] args) { run(args); }\n  static void run(Object a)'),
                ['--callback-rta-roots', 'Main.main'], 'run')
        // An application class extending a class missing from the classpath (gap (a))
        String missing = '''
import org.sosy_lab.sv_benchmarks.Verifier;
public class Main {
  static class Ext extends Lib { public int foo() { assert false; return 1; } }
  public static void main(String[] args) {
    int v = Verifier.nondetInt();
    Lib l = new Ext();
    if (v == 3) l.bar();
  }
}
'''
        String lib = 'public class Lib { public int foo() { return 0; } public void bar() { foo(); } }'
        graphs.missing = extract('missing', missing, ['--no-callback-rta'], 'main', [:], ['Lib.class'], ['Lib.java': lib])
        graphs.missingRta = extract('missing-rta', missing, [], 'main', [:], ['Lib.class'], ['Lib.java': lib])
        // A method reference Base::m run by the library on a Sub that overrides m
        String virtualRef = '''
import java.util.*;
import org.sosy_lab.sv_benchmarks.Verifier;
public class Main {
  static class Base { void m() { } }
  static class Sub extends Base { void m() { assert false; } }
  public static void main(String[] args) {
    int v = Verifier.nondetInt();
    List<Base> list = new ArrayList<>();
    list.add(new Sub());
    if (v == 3) list.forEach(Base::m);
  }
}
'''
        graphs.virtualRef = extract('virtual-ref', virtualRef, ['--no-callback-rta'])
        graphs.virtualRefRta = extract('virtual-ref-rta', virtualRef)
    }

    def cleanupSpec() {
        work?.toFile()?.deleteDir()
    }

    static boolean fires(Map graph) {
        graph.metadata.callbacksReachingAssert != null
    }

    def "closed: a callback into a class never created does not count"() {
        expect:
        !fires(graphs.unrelated)
        graphs.unrelated.metadata.callbackRta.state == 'closed'
        graphs.unrelated.metadata.callbacksDroppedByRta.any { it.contains('Main$Never: java.lang.String toString()') }
        // and the assertion points are the assert alone
        graphs.unrelated.metadata.assertionPointIds.every { id ->
            graphs.unrelated.nodes.find { it.id == id }.statement.contains('AssertionError') }
    }

    def "off: every candidate counts"() {
        expect:
        fires(graphs.unrelatedOff)
        graphs.unrelatedOff.metadata.callbackRta == null
    }

    def "fires: #what"() {
        expect:
        fires(graphs['fires' + i])
        graphs['fires' + i].metadata.callbackRta.state == 'closed'

        where:
        what << FIRES.keySet().toList()
        i << (0..<FIRES.size()).toList()
    }

    def "open: #what"() {
        expect:
        fires(graphs['open' + i])
        graphs['open' + i].metadata.callbackRta.state == 'open'

        where:
        what << OPEN.keySet().toList()
        i << (0..<OPEN.size()).toList()
    }

    def "a class named in a classpath resource counts as created (#name)"() {
        expect:
        fires(graphs[name])
        graphs[name].metadata.callbackRta.state == 'closed'

        where:
        name << ['resource', 'config']
    }

    def "not applied to an entry other than main, unless given roots"() {
        expect:
        fires(graphs.notMain)
        graphs.notMain.metadata.callbackRta.state == 'not_applied'
        !fires(graphs.roots)
        graphs.roots.metadata.callbackRta.state == 'closed'
        fires(graphs.rootsItem)
        graphs.rootsItem.metadata.callbackRta.state == 'closed'
        // a root whose arguments come from outside may be given any object
        fires(graphs.rootsObject)
        graphs.rootsObject.metadata.callbackRta.state == 'open'
    }

    def "a supertype missing from the classpath: all methods are candidates, and the analysis opens"() {
        expect:
        graphs.missing.metadata.callbacksReachingAssert.any { it.contains('Main$Ext: int foo()') }
        fires(graphs.missingRta)
        graphs.missingRta.metadata.callbackRta.state == 'open'
    }

    def "a method reference to an instance method may run the overrides"() {
        expect:
        graphs.virtualRef.metadata.callbacksReachingAssert.any { it.contains('Main$Sub: void m()') }
        fires(graphs.virtualRefRta)
    }

    def "cleared library call sites are flagged noCallback"() {
        expect:
        graphs.unrelatedOff.nodes.any { it.noCallback == true && it.statement.contains('println') }
        graphs.unrelatedOff.nodes.findAll { it.noCallback }.every { !(it.id in graphs.unrelatedOff.metadata.assertionPointIds) }
    }
}
