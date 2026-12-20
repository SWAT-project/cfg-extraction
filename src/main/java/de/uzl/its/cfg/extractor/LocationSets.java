package de.uzl.its.cfg.extractor;

import de.uzl.its.cfg.model.CFGNode;
import de.uzl.its.cfg.model.ControlFlowGraph;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Writes each large location set of a graph's data-flow facts once (dataflowFacts version 2).
 *
 * <p>A library call that may call back writes and reads everything a callback may write and read
 * (DataflowFacts.callbackEffects), which on a large classpath is tens of thousands of locations, and
 * each such call site repeated them: graphs of hundreds of megabytes. Now a list of locations (a
 * side of a {@code dataflow} pair) may contain references {@code @<name>} to the graph's metadata
 * {@code locationSets}, a map from name to such a list (which may refer to other sets in turn, never
 * to itself). A list stands for its {@linkplain #expand expansion}: its locations in order with each
 * reference replaced by its set's expansion, every location kept at its first occurrence only. Since
 * every list of version 1 had no repeats, this is how DataflowFacts built them (adding sets to a
 * LinkedHashSet), and the expansion of every list is exactly the list of version 1.
 *
 * <p>The candidates are the sets DataflowFacts computed once and added to many lists (the effects
 * of callbacks, of unresolved calls' targets, of static initializers), with field locations
 * resolved as on the nodes (FieldLocations). A list refers to a candidate where its expansion stays
 * the same: the candidate's locations not already in the list before the reference must follow in
 * the candidate's order (see {@link #split}). Small lists and sets stay as they are.
 */
final class LocationSets {

    /** Marks a reference to a set: {@code @<name>}. No location starts with it. */
    static final String REF = "@";

    /** Lists and sets smaller than this stay as they are. */
    static final int MIN_SIZE = 16;

    /** The candidate sets, largest first (ties in a fixed order), and each one's index by location. */
    private final List<List<String>> candidates;
    private final List<Map<String, Integer>> ranks = new ArrayList<>();
    /** Names of the candidates referred to, by candidate index, in the order they were first used. */
    private final Map<Integer, String> names = new LinkedHashMap<>();
    private final Map<List<String>, List<String>> encoded = new HashMap<>();

    private LocationSets(Collection<? extends Collection<String>> sets) {
        LinkedHashSet<List<String>> distinct = new LinkedHashSet<>();
        for (Collection<String> set : sets) {
            List<String> list = List.copyOf(new LinkedHashSet<>(set));
            if (list.size() >= MIN_SIZE && list.stream().allMatch(LocationSets::shareable)) {
                distinct.add(list);
            }
        }
        candidates = new ArrayList<>(distinct);
        candidates.sort(Comparator.<List<String>>comparingInt(List::size).reversed().thenComparing(LocationSets::compare));
        for (List<String> c : candidates) {
            Map<String, Integer> rank = new HashMap<>(c.size() * 2);
            for (int i = 0; i < c.size(); i++) {
                rank.put(c.get(i), i);
            }
            ranks.add(rank);
        }
    }

    /**
     * Rewrites the dataflow lists of {@code graph} to refer to the sets of {@code sets} (field
     * references not yet resolved: {@code fields} resolves them as on the nodes) where that keeps
     * their expansions, and returns the sets referred to, by name, for metadata {@code locationSets}.
     */
    static Map<String, List<String>> share(ControlFlowGraph graph, Collection<? extends Collection<String>> sets,
            UnaryOperator<String> fields) {
        List<List<String>> resolved = new ArrayList<>();
        for (Collection<String> set : sets) {
            resolved.add(FieldLocations.map(List.copyOf(set), fields));
        }
        LocationSets shared = new LocationSets(resolved);
        if (shared.candidates.isEmpty()) {
            return Map.of();
        }
        for (CFGNode node : graph.getNodes()) {
            if (node.getDataflow() == null) {
                continue;
            }
            List<List<List<String>>> dataflow = new ArrayList<>();
            for (List<List<String>> pair : node.getDataflow()) {
                dataflow.add(List.of(shared.encode(pair.get(0)), shared.encode(pair.get(1))));
            }
            node.setDataflow(dataflow);
        }
        // The definitions, which may refer to smaller sets and so name more of them
        Map<String, List<String>> definitions = new LinkedHashMap<>();
        Deque<Integer> work = new ArrayDeque<>(shared.names.keySet());
        while (!work.isEmpty()) {
            int i = work.poll();
            int before = shared.names.size();
            List<String> tokens = shared.encode(shared.candidates.get(i), i + 1);
            List<Integer> added = new ArrayList<>(shared.names.keySet()).subList(before, shared.names.size());
            work.addAll(added);
            definitions.put(shared.names.get(i), tokens);
        }
        assert shared.allExpand(graph, definitions);
        return definitions;
    }

    /**
     * The expansion of {@code tokens}: the locations in order, each reference {@code @<name>}
     * replaced by the expansion of {@code sets.get(name)}, each location kept at its first
     * occurrence only.
     */
    static List<String> expand(List<String> tokens, Map<String, List<String>> sets) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        expandInto(tokens, sets, out, 0);
        return List.copyOf(out);
    }

    private static void expandInto(List<String> tokens, Map<String, List<String>> sets, LinkedHashSet<String> out,
            int depth) {
        if (depth > sets.size()) {
            throw new IllegalArgumentException("location sets refer to each other in a cycle");
        }
        for (String t : tokens) {
            if (t.startsWith(REF)) {
                List<String> set = sets.get(t.substring(REF.length()));
                if (set == null) {
                    throw new IllegalArgumentException("no location set " + t);
                }
                expandInto(set, sets, out, depth + 1);
            } else {
                out.add(t);
            }
        }
    }

    private List<String> encode(List<String> list) {
        if (list.size() < MIN_SIZE) {
            return list;
        }
        List<String> cached = encoded.get(list);
        if (cached == null) {
            cached = List.copyOf(encode(list, 0));
            encoded.put(list, cached);
        }
        return cached;
    }

    /**
     * {@code list} (distinct locations) as tokens whose expansion is {@code list}, referring to the
     * candidates from index {@code first} on. Greedy: the candidate that covers the most locations,
     * then the same for the locations before and after it.
     */
    private List<String> encode(List<String> list, int first) {
        if (list.size() < MIN_SIZE) {
            return list;
        }
        Map<String, Integer> position = null;
        int best = -1;
        int bestStart = 0;
        int bestEnd = 0;
        for (int i = first; i < candidates.size(); i++) {
            List<String> c = candidates.get(i);
            if (c.size() > list.size() || (bestEnd - bestStart) >= c.size()) {
                continue; // cannot cover more than the best one so far
            }
            if (position == null) {
                position = new HashMap<>(list.size() * 2);
                for (int j = 0; j < list.size(); j++) {
                    position.put(list.get(j), j);
                }
            }
            if (!position.containsKey(c.get(0)) || !position.containsKey(c.get(c.size() - 1))) {
                continue;
            }
            int[] block = split(list, position, i);
            if (block != null && block[1] - block[0] > bestEnd - bestStart) {
                best = i;
                bestStart = block[0];
                bestEnd = block[1];
            }
        }
        if (best < 0) {
            return list;
        }
        List<String> tokens = new ArrayList<>(encode(list.subList(0, bestStart), first));
        tokens.add(REF + names.computeIfAbsent(best, k -> "s" + names.size()));
        tokens.addAll(encode(list.subList(bestEnd, list.size()), first));
        return tokens;
    }

    /**
     * Where candidate {@code i} can stand in {@code list}: the block {@code [start, end)} of the
     * list it replaces, or null. The expansion of {@code list[0:start] @c list[end:]} is the list
     * iff every location of c is in the list, and those at or after {@code start} fill the block in
     * c's order (the rest come before it). The block taken is the longest one ending at c's last
     * location in the list; it must cover at least half of c, and at least MIN_SIZE locations.
     */
    private int[] split(List<String> list, Map<String, Integer> position, int i) {
        List<String> c = candidates.get(i);
        Map<String, Integer> rank = ranks.get(i);
        int last = -1;
        for (String l : c) {
            Integer p = position.get(l);
            if (p == null) {
                return null;
            }
            last = Math.max(last, p);
        }
        int start = last;
        int r = rank.get(list.get(last));
        while (start > 0) {
            Integer q = rank.get(list.get(start - 1));
            if (q == null || q >= r) {
                break;
            }
            r = q;
            start--;
        }
        int covered = last + 1 - start;
        return covered >= MIN_SIZE && 2 * covered >= c.size() ? new int[] {start, last + 1} : null;
    }

    private boolean allExpand(ControlFlowGraph graph, Map<String, List<String>> definitions) {
        for (Map.Entry<List<String>, List<String>> e : encoded.entrySet()) {
            if (!expand(e.getValue(), definitions).equals(e.getKey())) {
                throw new AssertionError("location sets change a list: " + e.getValue());
            }
        }
        for (Map.Entry<Integer, String> e : names.entrySet()) {
            if (!expand(List.of(REF + e.getValue()), definitions).equals(candidates.get(e.getKey()))) {
                throw new AssertionError("location set " + e.getValue() + " changed");
            }
        }
        return true;
    }

    /** A global location (possibly {@link DataflowFacts#ANY}), no reference. */
    private static boolean shareable(String location) {
        return !location.startsWith(REF) && DataflowFacts.isGlobal(location);
    }

    private static int compare(List<String> a, List<String> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            int c = a.get(i).compareTo(b.get(i));
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.size(), b.size());
    }
}
