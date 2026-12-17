package de.uzl.its.cfg

import com.google.gson.Gson
import spock.lang.Shared
import spock.lang.Specification

import javax.tools.ToolProvider
import java.nio.file.Files
import java.nio.file.Path

/** The command line of the extractor: options and the entry method. */
class MainSpec extends Specification {

    static final String DRIVE = '''
public class Drive {
  static void drive(int x) { if (x == 1) System.out.println("int"); }
  static void drive(String s) { if (s.length() == 2) System.out.println("string"); }
  static void drive(String[] a) { if (a.length == 3) System.out.println("array"); }
}
'''

    @Shared
    Path work

    @Shared
    Path classes

    def setupSpec() {
        work = Files.createTempDirectory('main-spec')
        Path src = work.resolve('src')
        classes = work.resolve('classes')
        Files.createDirectories(src)
        Files.createDirectories(classes)
        Files.writeString(src.resolve('Drive.java'), DRIVE)
        assert ToolProvider.getSystemJavaCompiler().run(null, null, null, '--release', '8', '-g', '-nowarn',
                '-d', classes.toString(), src.resolve('Drive.java').toString()) == 0
    }

    def cleanupSpec() {
        work?.toFile()?.deleteDir()
    }

    def "options come anywhere, flags and values apart from the positional arguments"() {
        when:
        def o = Main.parseOptions(['--no-site-facts', 'cp', '--annotate-loop-facts', 'a:b', 'out', 'Main',
                                   '--annotate-loop-facts=c', 'main', '--user-facts', 'inter'] as String[])

        then:
        o.positional() == ['cp', 'out', 'Main', 'main', 'inter']
        o.has('--no-site-facts')
        o.has('--user-facts')
        !o.has('--no-loop-facts')
        o.value('--annotate-loop-facts') == 'c' // the last one counts
    }

    def "an unknown option is ignored, a value option without a value is an error"() {
        expect:
        Main.parseOptions(['cp', '--whatever', 'out'] as String[]).positional() == ['cp', 'out']

        when:
        Main.parseOptions(['cp', 'out', '--annotate-loop-facts'] as String[])

        then:
        thrown(IllegalArgumentException)
    }

    Map extract(String entry) {
        Path out = work.resolve('out-' + entry.replaceAll(/[^A-Za-z0-9]/, '_'))
        Main.main([classes.toString(), out.toString(), 'Drive', entry, 'inter', '--no-loop-facts'] as String[])
        new Gson().fromJson(Files.readString(out.resolve('Drive_drive_interprocedural.json')), Map)
    }

    def "name(desc) selects the overload; the file is named by the method name"() {
        expect:
        extract('drive(Ljava/lang/String;)V').methodSignature == '<Drive: void drive(java.lang.String)>'
        extract('drive([Ljava/lang/String;)V').methodSignature == '<Drive: void drive(java.lang.String[])>'
        extract('drive(I)V').methodSignature == '<Drive: void drive(int)>'
    }

    def "a plain name selects a method of that name, as before"() {
        expect:
        extract('drive').methodSignature.startsWith('<Drive: void drive(')
    }
}
