package de.uzl.its.cfg.sinks

import spock.lang.Specification

/** The sink list's parser and the checks it gives a call (shared by the extractor and SWAT's executor). */
class SinkListSpec extends Specification {

    def "the default list parses and has command, path and SQL sinks"() {
        when:
        SinkList list = SinkList.load('default')

        then:
        list.canary() == 'PWN'
        list.sinks()*.kind().toSet() == [SinkList.Kind.COMMAND, SinkList.Kind.PATH, SinkList.Kind.SQL].toSet()
        list.digest() == SinkList.parse(SinkList.DEFAULT_TEXT, 'x').digest()
    }

    def "checks are typed by the argument: String, String[] and List"() {
        given:
        SinkList list = SinkList.load('default')

        expect:
        list.checks(owner, name, desc).collect { "${it.index()}:${it.method()}${it.desc()}" } == expected

        where:
        owner                      | name             | desc                                                   || expected
        'java/lang/Runtime'        | 'exec'           | '(Ljava/lang/String;)Ljava/lang/Process;'              || ['0:command(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V']
        'java/lang/Runtime'        | 'exec'           | '([Ljava/lang/String;[Ljava/lang/String;)Ljava/lang/Process;' || ['0:commandArray([Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V']
        'java/lang/ProcessBuilder' | '<init>'         | '(Ljava/util/List;)V'                                  || ['0:commandList(Ljava/util/List;Ljava/lang/String;Ljava/lang/String;)V']
        'java/io/File'             | '<init>'         | '(Ljava/io/File;Ljava/lang/String;)V'                  || ['1:path(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V']
        'java/io/RandomAccessFile' | '<init>'         | '(Ljava/lang/String;Ljava/lang/String;)V'              || ['0:path(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V']
        'java/nio/file/Paths'      | 'get'            | '(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;' || ['0:path(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V', '1:pathArray([Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V']
        'java/nio/file/Path'       | 'resolve'        | '(Ljava/nio/file/Path;)Ljava/nio/file/Path;'           || []
        'java/sql/Connection'      | 'prepareStatement' | '(Ljava/lang/String;I)Ljava/sql/PreparedStatement;'  || ['0:sql(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V']
        'java/io/File'             | 'exists'         | '()Z'                                                  || []
        'java/lang/String'         | 'valueOf'        | '(Ljava/lang/Object;)Ljava/lang/String;'               || []
    }

    def "an exact descriptor, a canary and comments"() {
        when:
        SinkList list = SinkList.parse('''
# a task's own sink
@canary EVIL   # the canary
app/Db.query(Ljava/lang/String;I)V  sql 0   # only this overload
''', 'task.txt')

        then:
        list.canary() == 'EVIL'
        list.isSinkCall('app/Db', 'query', '(Ljava/lang/String;I)V')
        !list.isSinkCall('app/Db', 'query', '(Ljava/lang/String;)V')
        !list.isSinkCall('app/Sub', 'query', '(Ljava/lang/String;I)V')
        list.sameMethod('query', '(Ljava/lang/String;I)V')*.owner() == ['app/Db']
    }

    def "@default adds the default list, and the digest covers it"() {
        when:
        SinkList list = SinkList.parse('@default\napp/Db.query(Ljava/lang/String;)V sql 0\n', 'task.txt')

        then:
        list.isSinkCall('app/Db', 'query', '(Ljava/lang/String;)V')
        list.isSinkCall('java/io/File', '<init>', '(Ljava/lang/String;)V')
        list.digest() != SinkList.parse('app/Db.query(Ljava/lang/String;)V sql 0\n', 'task.txt').digest()
    }

    def "a malformed line is an error naming the line"() {
        when:
        SinkList.parse("# ok\n" + line, 'bad.txt')

        then:
        IllegalArgumentException e = thrown()
        e.message.startsWith('bad.txt:2: ')

        where:
        line << ['java/io/File.<init>(Ljava/lang/String;)V path',
                 'java.io.File.<init>(Ljava/lang/String;)V path 0',
                 'java/io/File.<init>(Ljava/lang/String)V path 0',
                 'java/io/File.<init>(Ljava/lang/String;)V xss 0',
                 'java/io/File.<init>(Ljava/lang/String;)V path a',
                 'java/io/File(Ljava/lang/String;)V path 0',
                 '@canary',
                 '@canary A B']
    }
}
