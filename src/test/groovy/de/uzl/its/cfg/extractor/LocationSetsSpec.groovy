package de.uzl.its.cfg.extractor

import de.uzl.its.cfg.model.CFGNode
import de.uzl.its.cfg.model.ControlFlowGraph
import spock.lang.Specification

import java.util.function.UnaryOperator

/**
 * Shared location sets (LocationSets, dataflowFacts version 2): every list must stand for exactly
 * the locations of the list it replaces (order means nothing), and large sets added to many lists,
 * and what such sets share, must be written once.
 */
class LocationSetsSpec extends Specification {

    static List<String> fields(String prefix, int n) {
        (0..<n).collect { "f:${prefix}.f${it}:int".toString() }
    }

    /** The distinct locations of the concatenation (how DataflowFacts builds lists). */
    static List<String> union(List<String>... parts) {
        new ArrayList<>(new LinkedHashSet<>(parts.toList().flatten() as List<String>))
    }

    static ControlFlowGraph graph(List<List<List<String>>> pairs) {
        def g = new ControlFlowGraph('<Main: void main(java.lang.String[])>', 'Main', ControlFlowGraph.AnalysisType.INTER_PROCEDURAL)
        pairs.eachWithIndex { pair, i ->
            def n = new CFGNode("m1_node_$i", '', '', i)
            n.setDataflow([pair])
            g.addNode(n)
        }
        g
    }

    static Map<String, List<String>> share(ControlFlowGraph g, List<List<String>> sets,
            UnaryOperator<String> fields = UnaryOperator.identity()) {
        LocationSets.share(g, sets.collect { new LinkedHashSet<>(it) }, fields)
    }

    static Set<String> expanded(List<String> tokens, Map<String, List<String>> sets) {
        def e = LocationSets.expand(tokens, sets)
        assert e.size() == e.toSet().size()
        e.toSet()
    }

    /** The number of locations written, references included. */
    static int written(ControlFlowGraph g, Map<String, List<String>> sets) {
        g.nodes.sum { n -> n.dataflow.sum { p -> p[0].size() + p[1].size() } } + (sets.values()*.size().sum() ?: 0)
    }

    def "a callback set at several call sites is written once, and every list stands for its locations"() {
        given:
        def callbacks = ['*'] + fields('A', 30)
        def heap = ['g:lib', 'a:int', 'a:ref']
        def lists = [
                union(heap, callbacks, ['l:r1']),
                union(heap, callbacks, ['l:r2', 'l:b']),
                union(['l:b'], callbacks),
                union(callbacks),
                ['l:x', 'f:A.f3:int'],  // small: stays as it is
        ]
        def g = graph(lists.collect { [it, it] })

        when:
        def sets = share(g, [callbacks])

        then:
        sets == [s0: callbacks]
        g.nodes*.dataflow*.get(0)*.get(0) == [heap + ['l:r1', '@s0'], heap + ['l:r2', 'l:b', '@s0'],
                                               ['l:b', '@s0'], ['@s0'], ['l:x', 'f:A.f3:int']]
        [g.nodes, lists].transpose().every { n, l ->
            expanded(n.dataflow[0][0], sets) == l.toSet() && expanded(n.dataflow[0][1], sets) == l.toSet()
        }
    }

    def "a list holding a set's locations in any order refers to it"() {
        given:
        def callbacks = fields('A', 30)
        def list = union(['l:y', 'f:A.f5:int'], callbacks.reverse())
        def g = graph([[list, []]])

        when:
        def sets = share(g, [callbacks])

        then:
        g.nodes[0].dataflow[0][0] == ['l:y', '@s0']
        expanded(g.nodes[0].dataflow[0][0], sets) == list.toSet()
    }

    def "a list lacking one location of a set keeps its locations"() {
        given:
        def callbacks = fields('A', 30)
        def list = callbacks.subList(1, 30)
        def g = graph([[list, []]])

        when:
        def sets = share(g, [callbacks])

        then:
        sets.isEmpty()
        g.nodes[0].dataflow[0][0] == list
    }

    def "sets with the same locations in different orders are one set"() {
        given:
        def a = fields('A', 20)
        def g = graph([[union(a, ['l:x']), []], [union(a.reverse(), ['l:y']), []]])

        when:
        def sets = share(g, [a, a.reverse()])

        then:
        sets.size() == 1
        g.nodes*.dataflow*.get(0)*.get(0) == [['l:x', '@s0'], ['l:y', '@s0']]
    }

    def "a larger set refers to a smaller one it holds, and a list may refer to two sets"() {
        given:
        def callbacks = fields('A', 20)
        def clinit = union(fields('B', 10), callbacks)
        def other = fields('C', 20)
        def lists = [union(clinit, ['l:a']), union(callbacks, other), union(['l:c'], callbacks)]
        def g = graph(lists.collect { [it, []] })

        when:
        def sets = share(g, [callbacks, clinit, other])

        then: 'clinit is the largest candidate, then callbacks, then other'
        g.nodes[0].dataflow[0][0] == ['l:a', '@s0']
        g.nodes[1].dataflow[0][0] == ['@s1', '@s2']
        g.nodes[2].dataflow[0][0] == ['l:c', '@s1']
        sets.s0 == fields('B', 10) + ['@s1']
        sets.s1 == callbacks
        sets.s2 == other
        [g.nodes, lists].transpose().every { n, l -> expanded(n.dataflow[0][0], sets) == l.toSet() }
    }

    def "walks that share most of their locations in different orders share them through a set of their own"() {
        given: 'three walks: a core of 40 locations in different orders, and 5 of their own each'
        def rnd = new Random(7)
        def core = fields('K', 40)
        def walks = ['X', 'Y', 'Z'].collect { w ->
            def c = new ArrayList<>(core)
            Collections.shuffle(c, rnd)
            union(c.subList(0, 20), fields(w, 5), c.subList(20, 40))
        }
        def lists = walks.collect { union(it, ['l:r']) }
        def g = graph(lists.collect { [it, []] })

        when:
        def sets = share(g, walks)

        then: 'each walk is its own locations and a reference to the core, written once'
        sets.size() == 4
        sets.findAll { k, v -> v.size() == 6 }.size() == 3
        def core_ = sets.find { k, v -> v.size() == 40 }
        core_.value.toSet() == core.toSet()
        sets.findAll { k, v -> v.size() == 6 }.every { k, v -> v.last() == '@' + core_.key }
        written(g, sets) == 3 * 2 + 3 * 6 + 40
        [g.nodes, lists].transpose().every { n, l -> expanded(n.dataflow[0][0], sets) == l.toSet() }
    }

    def "candidates are resolved like the nodes' field locations, and only global locations are shared"() {
        given: 'the facts were resolved (FieldLocations): the fields of L are library state'
        UnaryOperator<String> resolve = { String l -> l.startsWith('f:L.') ? 'g:lib' : l } as UnaryOperator<String>
        def raw = fields('L', 5) + fields('A', 20)
        def resolved = FieldLocations.map(raw, resolve)
        def locals = (0..<20).collect { "l:v$it".toString() }
        def g = graph([[union(resolved, ['l:r']), []], [union(locals, ['l:r']), []]])

        when:
        def sets = share(g, [raw, locals], resolve)

        then:
        resolved == ['g:lib'] + fields('A', 20)
        sets == [s0: resolved]
        g.nodes[0].dataflow[0][0] == ['l:r', '@s0']
        g.nodes[1].dataflow[0][0] == union(locals, ['l:r'])
    }

    def "random lists built from sets stand for their locations"() {
        given:
        def rnd = new Random(seed)
        def pool = fields('A', 60) + fields('B', 60) + ['*', 'g:lib', 'g:input', 'a:int']
        def candidates = (0..<6).collect {
            def c = new ArrayList<>(pool)
            Collections.shuffle(c, rnd)
            c.subList(0, 16 + rnd.nextInt(60))
        }
        // a few candidates made of others, as walks that include the callbacks
        candidates << union(fields('D', 5), candidates[0], fields('E', 3))
        candidates << union(candidates[1], candidates[2])
        def lists = (0..<40).collect {
            def parts = []
            (1 + rnd.nextInt(4)).times {
                parts << (rnd.nextBoolean() ? candidates[rnd.nextInt(candidates.size())]
                        : (0..<rnd.nextInt(5)).collect { "l:x${rnd.nextInt(8)}".toString() })
            }
            def l = union(*parts)
            Collections.shuffle(l, rnd)
            l
        }
        def g = graph(lists.collect { [it, it.reverse()] })
        def before = g.nodes.sum { n -> n.dataflow.sum { p -> p[0].size() + p[1].size() } }

        when:
        def sets = share(g, candidates)

        then:
        [g.nodes, lists].transpose().every { n, l ->
            expanded(n.dataflow[0][0], sets) == l.toSet() && expanded(n.dataflow[0][1], sets) == l.toSet()
        }
        sets.every { name, tokens -> !expanded(['@' + name], sets).isEmpty() }
        written(g, sets) <= before + sets.size()  // a set used once costs its reference

        where:
        seed << (1..25)
    }
}
