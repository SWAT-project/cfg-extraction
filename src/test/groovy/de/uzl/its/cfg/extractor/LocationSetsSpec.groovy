package de.uzl.its.cfg.extractor

import de.uzl.its.cfg.model.CFGNode
import de.uzl.its.cfg.model.ControlFlowGraph
import spock.lang.Specification

import java.util.function.UnaryOperator

/**
 * Shared location sets (LocationSets, dataflowFacts version 2): every list must expand to exactly
 * the list it replaces, and large sets added to many lists must be written once.
 */
class LocationSetsSpec extends Specification {

    static List<String> fields(String prefix, int n) {
        (0..<n).collect { "f:${prefix}.f${it}:int".toString() }
    }

    /** The distinct locations of the concatenation, first occurrence kept (how DataflowFacts builds lists). */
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

    static List<String> expanded(List<String> tokens, Map<String, List<String>> sets) {
        LocationSets.expand(tokens, sets)
    }

    def "a callback set at several call sites is written once, and every list expands to itself"() {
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
        sets.keySet() == ['s0'] as Set
        sets.s0 == callbacks
        g.nodes*.dataflow*.get(0)*.get(0) == [heap + ['@s0', 'l:r1'], heap + ['@s0', 'l:r2', 'l:b'],
                                               ['l:b', '@s0'], ['@s0'], ['l:x', 'f:A.f3:int']]
        [g.nodes, lists].transpose().every { n, l -> expanded(n.dataflow[0][0], sets) == l && expanded(n.dataflow[0][1], sets) == l }
    }

    def "locations of the set already in the list come before the reference"() {
        given:
        def callbacks = fields('A', 30)
        def list = union(['f:A.f0:int', 'f:A.f5:int', 'l:y'], callbacks)
        def g = graph([[list, []]])

        when:
        def sets = share(g, [callbacks])

        then:
        g.nodes[0].dataflow[0][0] == ['f:A.f0:int', 'f:A.f5:int', 'l:y', '@s0']
        expanded(g.nodes[0].dataflow[0][0], sets) == list
    }

    def "a list holding the set's locations in another order keeps them"() {
        given:
        def callbacks = fields('A', 30)
        def list = callbacks.reverse()
        def g = graph([[list, []]])

        when:
        def sets = share(g, [callbacks])

        then:
        sets.isEmpty()
        g.nodes[0].dataflow[0][0] == list
    }

    def "a larger set refers to a smaller one it contains, and a list may refer to two sets"() {
        given:
        def callbacks = fields('A', 20)
        def clinit = union(fields('B', 10), callbacks)
        def other = fields('C', 20)
        def lists = [union(clinit, ['l:a']), union(callbacks, other), union(['l:c'], callbacks)]
        def g = graph(lists.collect { [it, []] })

        when:
        def sets = share(g, [callbacks, clinit, other])

        then: 'clinit is the largest candidate, then callbacks, then other'
        g.nodes[0].dataflow[0][0] == ['@s0', 'l:a']
        g.nodes[1].dataflow[0][0] == ['@s1', '@s2']
        g.nodes[2].dataflow[0][0] == ['l:c', '@s1']
        sets.s0 == fields('B', 10) + ['@s1']
        sets.s1 == callbacks
        sets.s2 == other
        [g.nodes, lists].transpose().every { n, l -> expanded(n.dataflow[0][0], sets) == l }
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
        g.nodes[0].dataflow[0][0] == ['@s0', 'l:r']
        g.nodes[1].dataflow[0][0] == union(locals, ['l:r'])
    }

    def "random lists built from sets expand to themselves"() {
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
            union(*parts)
        }
        def g = graph(lists.collect { [it, it.reverse()] })

        when:
        def sets = share(g, candidates)

        then:
        [g.nodes, lists].transpose().every { n, l ->
            expanded(n.dataflow[0][0], sets) == l && expanded(n.dataflow[0][1], sets) == l.reverse()
        }
        sets.every { name, tokens -> !expanded(['@' + name], sets).isEmpty() }
        sets.isEmpty() || g.nodes.any { n -> n.dataflow[0][0].any { it.startsWith('@') } }

        where:
        seed << (1..25)
    }
}
