package de.uzl.its.cfg.extractor;

import de.uzl.its.cfg.model.CFGNode;
import de.uzl.its.cfg.model.ControlFlowGraph;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Writes each large location set of a graph's data-flow facts once (dataflowFacts version 2).
 *
 * <p>A library call that may call back writes and reads everything a callback may write and read
 * (DataflowFacts.callbackEffects), which on a large classpath is tens of thousands of locations, and
 * each such call site repeated them: graphs of hundreds of megabytes. Now a list of locations (a
 * side of a {@code dataflow} pair) may contain references {@code @<name>} to the graph's metadata
 * {@code locationSets}, a map from name to such a list (which may refer to other sets in turn, never
 * to itself). A list stands for a set of locations, its {@linkplain #expand expansion}: its own
 * locations and those of the sets it refers to. Order means nothing (no reader of the facts uses it,
 * and version 1's order was only the order DataflowFacts happened to add them in); the expansion of
 * every list holds exactly the locations of the list of version 1.
 *
 * <p>The candidates are the sets DataflowFacts computed once and added to many lists (the effects
 * of callbacks, of unresolved calls' targets, of static initializers), with field locations
 * resolved as on the nodes (FieldLocations). A list refers to the candidates it contains (largest
 * first, each adding at least MIN_SIZE locations). The candidates referred to overlap heavily (the
 * walks that include the callbacks hold most of the callbacks' locations): their definitions are
 * factored by intersection (see {@link #factor}). Small lists and sets stay as they are.
 */
final class LocationSets {

    /** Marks a reference to a set: {@code @<name>}. No location starts with it. */
    static final String REF = "@";

    /** Lists and sets smaller than this stay as they are. */
    static final int MIN_SIZE = 16;

    /** The candidate sets, distinct as sets, largest first (ties in a fixed order). */
    private final List<List<String>> candidates;
    private final List<Set<String>> candidateSets = new ArrayList<>();
    /** The candidates referred to, by index, in the order they were first used, with their names. */
    private final Map<Integer, String> names = new LinkedHashMap<>();
    private final Map<List<String>, List<String>> encoded = new HashMap<>();

    private LocationSets(Collection<? extends Collection<String>> sets) {
        // Two candidates with the same locations are one set: keep the one first in a fixed order
        Map<Set<String>, List<String>> distinct = new LinkedHashMap<>();
        for (Collection<String> set : sets) {
            List<String> list = List.copyOf(new LinkedHashSet<>(set));
            if (list.size() >= MIN_SIZE && list.stream().allMatch(LocationSets::shareable)) {
                distinct.merge(new HashSet<>(list), list, (a, b) -> compare(a, b) <= 0 ? a : b);
            }
        }
        candidates = new ArrayList<>(distinct.values());
        candidates.sort(Comparator.<List<String>>comparingInt(List::size).reversed().thenComparing(LocationSets::compare));
        for (List<String> c : candidates) {
            candidateSets.add(new HashSet<>(c));
        }
    }

    /**
     * Rewrites the dataflow lists of {@code graph} to refer to the sets of {@code sets} (field
     * references not yet resolved: {@code fields} resolves them as on the nodes) where a list holds
     * all of a set, and returns the sets referred to, by name, for metadata {@code locationSets}.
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
        Map<String, List<String>> definitions = shared.factor();
        assert shared.allExpand(definitions);
        return definitions;
    }

    /**
     * The expansion of {@code tokens}: its locations and, for each reference {@code @<name>}, the
     * expansion of {@code sets.get(name)}. A set of locations; listed here in the order they first
     * occur.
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

    /**
     * {@code list} (distinct locations) as tokens with the same expansion: the candidates it holds,
     * largest first, each one that adds at least MIN_SIZE locations not yet covered; then the
     * locations no candidate covers, in the list's order, before the references.
     */
    private List<String> encode(List<String> list) {
        if (list.size() < MIN_SIZE) {
            return list;
        }
        List<String> cached = encoded.get(list);
        if (cached != null) {
            return cached;
        }
        Set<String> members = null;
        Set<String> covered = new HashSet<>();
        List<Integer> chosen = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            List<String> c = candidates.get(i);
            if (c.size() > list.size() || c.size() - countIn(c, covered) < MIN_SIZE) {
                continue;
            }
            if (members == null) {
                members = new HashSet<>(list);
            }
            if (!members.contains(c.get(0)) || !members.contains(c.get(c.size() - 1))
                    || !members.containsAll(candidateSets.get(i))) {
                continue;
            }
            chosen.add(i);
            covered.addAll(c);
        }
        List<String> tokens = list;
        if (!chosen.isEmpty()) {
            tokens = new ArrayList<>();
            for (String l : list) {
                if (!covered.contains(l)) {
                    tokens.add(l);
                }
            }
            for (int i : chosen) {
                tokens.add(REF + names.computeIfAbsent(i, k -> "s" + names.size()));
            }
            tokens = List.copyOf(tokens);
        }
        encoded.put(list, tokens);
        return tokens;
    }

    private static int countIn(List<String> c, Set<String> covered) {
        if (covered.isEmpty()) {
            return 0;
        }
        int n = 0;
        for (String l : c) {
            if (covered.contains(l)) {
                n++;
            }
        }
        return n;
    }

    /** A set while factoring: its locations as bits (by location index) and in a fixed order. */
    private static final class Cluster {
        final long[] bits;
        final int size;
        final List<String> order;
        String name;
        Cluster parent;

        Cluster(long[] bits, List<String> order) {
            this.bits = bits;
            this.order = order;
            int n = 0;
            for (long b : bits) {
                n += Long.bitCount(b);
            }
            this.size = n;
        }

        boolean contains(int index) {
            return index / 64 < bits.length && (bits[index / 64] & (1L << (index % 64))) != 0;
        }
    }

    /**
     * The definitions of the sets referred to. They overlap heavily, so they are factored: of the
     * sets without a parent yet (at first, those referred to), the two that share the most
     * locations (at least MIN_SIZE) get their intersection as parent, a set of its own, or one of
     * the two if it holds the other. Until no two share enough. A set is then defined as a
     * reference to its parent plus the locations the parent lacks.
     */
    private Map<String, List<String>> factor() {
        Map<String, Integer> index = new HashMap<>();
        List<String> universe = new ArrayList<>();
        for (int i : names.keySet()) {
            for (String l : candidates.get(i)) {
                if (index.putIfAbsent(l, universe.size()) == null) {
                    universe.add(l);
                }
            }
        }
        List<Cluster> all = new ArrayList<>();
        for (Map.Entry<Integer, String> e : names.entrySet()) {
            List<String> c = candidates.get(e.getKey());
            long[] bits = new long[(universe.size() + 63) / 64];
            for (String l : c) {
                int k = index.get(l);
                bits[k / 64] |= 1L << (k % 64);
            }
            Cluster cluster = new Cluster(bits, c);
            cluster.name = e.getValue();
            all.add(cluster);
        }
        List<Cluster> pool = new ArrayList<>(all);
        Map<Cluster, Map<Cluster, Integer>> shared = new HashMap<>();
        for (int a = 0; a < pool.size(); a++) {
            for (int b = a + 1; b < pool.size(); b++) {
                record(shared, pool.get(a), pool.get(b));
            }
        }
        int counter = names.size();
        while (pool.size() > 1) {
            Cluster bestA = null;
            Cluster bestB = null;
            int best = MIN_SIZE - 1;
            for (int a = 0; a < pool.size(); a++) {
                for (int b = a + 1; b < pool.size(); b++) {
                    int n = shared.get(pool.get(a)).get(pool.get(b));
                    if (n > best) {
                        best = n;
                        bestA = pool.get(a);
                        bestB = pool.get(b);
                    }
                }
            }
            if (bestA == null) {
                break;
            }
            Cluster a = bestA;
            Cluster b = bestB;
            if (best == a.size) {
                b.parent = a; // a is part of b
                pool.remove(b);
            } else if (best == b.size) {
                a.parent = b;
                pool.remove(a);
            } else {
                long[] bits = new long[a.bits.length];
                for (int k = 0; k < bits.length; k++) {
                    bits[k] = a.bits[k] & b.bits[k];
                }
                List<String> order = new ArrayList<>();
                for (String l : a.order) {
                    if (b.contains(index.get(l))) {
                        order.add(l);
                    }
                }
                Cluster c = new Cluster(bits, List.copyOf(order));
                c.name = "s" + counter++;
                a.parent = c;
                b.parent = c;
                pool.remove(a);
                pool.remove(b);
                for (Cluster other : pool) {
                    record(shared, c, other);
                }
                pool.add(c);
                all.add(c);
            }
        }
        Map<String, List<String>> definitions = new LinkedHashMap<>();
        for (Cluster c : all) {
            List<String> tokens = new ArrayList<>();
            for (String l : c.order) {
                if (c.parent == null || !c.parent.contains(index.get(l))) {
                    tokens.add(l);
                }
            }
            if (c.parent != null) {
                tokens.add(REF + c.parent.name);
            }
            definitions.put(c.name, List.copyOf(tokens));
        }
        return definitions;
    }

    private static void record(Map<Cluster, Map<Cluster, Integer>> shared, Cluster a, Cluster b) {
        int n = 0;
        for (int k = 0; k < Math.min(a.bits.length, b.bits.length); k++) {
            n += Long.bitCount(a.bits[k] & b.bits[k]);
        }
        shared.computeIfAbsent(a, x -> new HashMap<>()).put(b, n);
        shared.computeIfAbsent(b, x -> new HashMap<>()).put(a, n);
    }

    private boolean allExpand(Map<String, List<String>> definitions) {
        for (Map.Entry<List<String>, List<String>> e : encoded.entrySet()) {
            List<String> expansion = expand(e.getValue(), definitions);
            if (expansion.size() != e.getKey().size() || !new HashSet<>(expansion).equals(new HashSet<>(e.getKey()))) {
                throw new AssertionError("location sets change a list: " + e.getValue());
            }
        }
        for (Map.Entry<Integer, String> e : names.entrySet()) {
            if (!new HashSet<>(expand(List.of(REF + e.getValue()), definitions)).equals(candidateSets.get(e.getKey()))) {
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
