package de.uzl.its.cfg.extractor;

import de.uzl.its.cfg.model.CFGEdge;
import de.uzl.its.cfg.model.CFGNode;
import de.uzl.its.cfg.model.ControlFlowGraph;
import de.uzl.its.cfg.model.CFGEdge.EdgeType;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sootup.core.jimple.common.expr.AbstractInvokeExpr;
import sootup.core.jimple.common.expr.JDynamicInvokeExpr;
import sootup.core.jimple.common.expr.JSpecialInvokeExpr;
import sootup.core.jimple.common.expr.JStaticInvokeExpr;
import sootup.core.jimple.common.stmt.Stmt;
import sootup.core.model.Body;
import sootup.core.model.SootMethod;
import sootup.core.signatures.MethodSignature;
import sootup.core.types.ClassType;
import sootup.java.core.views.JavaView;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Extracts inter-procedural control flow graphs by connecting method calls.
 *
 * This extractor:
 * 1. Starts from an entry point method
 * 2. Extracts intra-procedural CFG for each method
 * 3. Identifies method call sites
 * 4. Adds CALL edges to callee entry points
 * 5. Adds RETURN edges from callee exits to return sites
 *
 * The result is a single CFG containing multiple methods connected by
 * CALL and RETURN edges.
 */
public class InterProceduralCFGExtractor implements CFGExtractor {

    private static final Logger logger = LoggerFactory.getLogger(InterProceduralCFGExtractor.class);

    private final IntraProceduralCFGExtractor intraExtractor;
    private final ReceiverTypeResolver receiverTypeResolver;
    // private final CallGraph callGraph;
    private final JavaView view;
    private final Set<MethodSignature> processedMethods;
    private final Map<MethodSignature, String> methodEntryNodes;
    private final Map<MethodSignature, Set<String>> methodExitNodes;
    /** The {@code uncaught[T]} node of each exception type that can leave each method. */
    private final Map<MethodSignature, Map<ClassType, String>> methodEscapeNodes;
    /** Per method: the uncaught[?...] node of each pseudo exception type leaving it. */
    private final Map<MethodSignature, Map<String, String>> methodPseudoEscapeNodes = new HashMap<>();
    private PseudoExceptions pseudo;
    /** Every expanded call site, for wiring EXCEPTIONAL_RETURN edges once all methods are in. */
    private final List<ExpandedCall> expandedCalls;
    private final List<String> assertionPointIds;
    private final Set<String> methodPrefixBlacklist;
    private ClinitTargets clinitTargets;
    /** Data-flow facts for SWAT's relevance analysis (see DataflowFacts). */
    private DataflowFacts dataflowFacts;
    /** Library call sites (not expanded), and whether they may call back into an assert (see CallbackTargets). */
    private final List<String> libraryCallSiteIds = new ArrayList<>();
    /** Static and special calls whose target the named class only inherits (see ReceiverTypeResolver.resolveNamed). */
    private int callsResolvedThroughSupertype = 0;
    private boolean callbackTargets = true;
    /** Library calls that cannot call back (see NoCallbackModel); R4 off unless told otherwise. */
    private NoCallbackModel noCallbackModel = new NoCallbackModel(true);
    /** Library call sites NoCallbackModel cleared (their nodes get noCallback). */
    private final List<String> libraryCallSitesWithoutCallback = new ArrayList<>();
    /** Whether to restrict the callbacks to the objects the program may create (InstantiatedTypes). */
    private boolean callbackRta = false;
    /** Further roots of that analysis besides the entry (--callback-rta-roots). */
    private List<SootMethod> callbackRtaRoots = List.of();
    /** Names in the classpath's non-class resources (InstantiatedTypes.namesInResources), null if unknown. */
    private Set<String> namesInResources = null;
    /** The sinks ({@code --sinks}, see SinkCalls), or null. */
    private de.uzl.its.cfg.sinks.SinkList sinkList = null;
    private SinkCalls sinkCalls = null;
    /**
     * The target points of the sinks alone (SWAT's no-injection property): the sink calls (see
     * SinkCalls), the oracle's AssertionError allocations (prepared classes), the triggers of static
     * initializers and, if a callback may reach a sink, every library call that may call back
     * (sinkClinitTargets), and incomplete nodes. assertionPointIds has them all too.
     */
    private final Set<String> sinkPointIds = new LinkedHashSet<>();
    /** ClinitTargets for the sink targets alone (ClinitTargets.forSinks), with --sinks. */
    private ClinitTargets sinkClinitTargets;

    /** Sink calls become target points (see SinkCalls); null for none (the default). */
    public void setSinks(de.uzl.its.cfg.sinks.SinkList sinks) {
        this.sinkList = sinks;
    }

    /** See InstantiatedTypes.namesInResources. */
    public static Set<String> namesInResources(List<java.nio.file.Path> classpath) {
        return InstantiatedTypes.namesInResources(classpath);
    }

    /**
     * Restricts the callback rule to the objects the program may create (InstantiatedTypes),
     * from the entry and {@code roots}; {@code namesInResources} null if the classpath could not
     * be scanned (every application class then counts as named).
     */
    public void setCallbackRta(boolean on, List<SootMethod> roots, Set<String> namesInResources) {
        this.callbackRta = on;
        this.callbackRtaRoots = roots;
        this.namesInResources = namesInResources;
    }

    /** Whether to count library calls as assertion points when a callback may reach an assert. */
    public void setCallbackTargets(boolean callbackTargets) {
        this.callbackTargets = callbackTargets;
    }

    /** Which library calls cannot call back (see NoCallbackModel). */
    public void setNoCallbackModel(NoCallbackModel noCallbackModel) {
        this.noCallbackModel = noCallbackModel;
    }

    private de.uzl.its.cfg.staticcheck.SiteFacts siteFacts;

    /** Which sites cannot raise a RuntimeException (see RaiseSites); null for no facts. */
    public void setSiteFacts(de.uzl.its.cfg.staticcheck.SiteFacts siteFacts) {
        this.siteFacts = siteFacts;
        intraExtractor.setSiteFacts(siteFacts);
    }

    public InterProceduralCFGExtractor(JavaView view, List<SootMethod> entryPoints) {
        this.receiverTypeResolver = new ReceiverTypeResolver(view);
        this.intraExtractor = new IntraProceduralCFGExtractor(receiverTypeResolver);
        this.view = view;
        this.processedMethods = new HashSet<>();
        this.methodEntryNodes = new HashMap<>();
        this.methodExitNodes = new HashMap<>();
        this.methodEscapeNodes = new HashMap<>();
        this.expandedCalls = new ArrayList<>();
        this.assertionPointIds = new ArrayList<>();
        this.methodPrefixBlacklist = new HashSet<>();

        // Configure default blacklist (methods to not expand even if available)
        // These methods will have statement nodes but no CALL/RETURN edges
        this.methodPrefixBlacklist.add("<org.sosy_lab.sv_benchmarks.Verifier:");
        this.methodPrefixBlacklist.add("<java.lang.");
        this.methodPrefixBlacklist.add("<java.util.");

        // Build call graph using Class Hierarchy Analysis
        // logger.info("Building call graph with {} entry points", entryPoints.size());
        // CallGraphAlgorithm cga = new ClassHierarchyAnalysisAlgorithm(view);

        // Convert SootMethods to MethodSignatures
        List<MethodSignature> entryPointSigs = new ArrayList<>();
        for (SootMethod m : entryPoints) {
            entryPointSigs.add(m.getSignature());
        }

        // this.callGraph = cga.initialize(entryPointSigs);
        // logger.info("Call graph built successfully");
    }

    /**
     * The target points for SV-COMP's no-runtime-exception property, where a RuntimeException may
     * arise or leave a method: every statement that may raise one itself (cannotRaise false, see
     * RaiseSites), and every uncaught[T] node of a RuntimeException type T, where a phantom guard's
     * failure (or a throw) leaves its method. Over-approximated: an exception a caller catches
     * still counts. A library call that may call back into the application is itself such a
     * statement unless the pre-check rules out both a callback and an exception, so callbacks need
     * no extra points; incomplete nodes count as target points for every property (SAGraph).
     */
    private static List<String> runtimeExceptionPoints(ControlFlowGraph cfg) {
        List<String> points = new ArrayList<>();
        for (CFGNode node : cfg.getNodes()) {
            if (Boolean.FALSE.equals(node.getCannotRaise())
                    || (node.getExceptionTypeChain() != null && node.getExceptionTypeChain().contains("java.lang.RuntimeException"))) {
                points.add(node.getId());
            }
        }
        return points;
    }

    @Override
    public ControlFlowGraph extractCFG(SootMethod method, JavaView view) {
        logger.info("Extracting inter-procedural CFG starting from: {}", method.getSignature());

        ControlFlowGraph combinedCFG = new ControlFlowGraph(
                method.getSignature().toString(),
                method.getDeclaringClassType().getClassName(),
                ControlFlowGraph.AnalysisType.INTER_PROCEDURAL);

        sinkCalls = sinkList == null ? null : new SinkCalls(sinkList, view);
        clinitTargets = sinkCalls == null ? new ClinitTargets(view, method.getDeclaringClassType())
                : new ClinitTargets(view, method.getDeclaringClassType(), sinkCalls::isSinkStmt);
        sinkClinitTargets = sinkCalls == null ? null
                : ClinitTargets.forSinks(view, method.getDeclaringClassType(), sinkCalls::isSinkStmt);
        dataflowFacts = new DataflowFacts(view, clinitTargets, method.getDeclaringClassType());
        pseudo = PseudoExceptions.forProgram(view);
        intraExtractor.setPseudoExceptions(pseudo);
        logger.info("Exceptions of unknown type modelled: {}", pseudo.enabled());

        // Extract CFG recursively starting from entry point. There is no depth limit: every method
        // is expanded once however many call sites reach it (processedMethods), so construction is
        // bounded by the number of reachable methods, recursion included.
        extractMethodRecursively(method, combinedCFG, 0);
        addExceptionalReturnEdges(combinedCFG);
        java.util.function.UnaryOperator<String> fieldLocations = FieldLocations.resolve(combinedCFG, view);

        // Library code may call back into the application; if a callback can reach an assert, so
        // may any library call (see CallbackTargets).
        if (callbackTargets) {
            Set<SootMethod> candidates = CallbackTargets.candidates(view);
            InstantiatedTypes.Result rta = null;
            if (callbackRta) {
                Set<String> names = namesInResources;
                if (names == null) {
                    // The resources could not be read: every application class may be named there
                    names = new HashSet<>();
                    for (var c : de.uzl.its.cfg.ExtractorView.classpathClasses(view).filter(c -> c.isApplicationClass()).toList()) {
                        names.add(c.getType().getFullyQualifiedName());
                    }
                }
                rta = InstantiatedTypes.analyse(view, clinitTargets, method, callbackRtaRoots, candidates, names);
            }
            CallbackTargets.Reaching result = CallbackTargets.reachingTarget(candidates, clinitTargets, rta);
            List<SootMethod> reaching = result.reaching();
            if (rta != null) {
                Map<String, Object> m = rta.metadata();
                if (rta.state() == InstantiatedTypes.State.CLOSED) {
                    m.put("kept", reaching.size());
                    m.put("dropped", result.dropped().size());
                    logger.info("Callback RTA: closed, {} instantiated types, {} reachable methods; "
                            + "{} callback(s) reaching an assert kept, {} dropped: {}", rta.instantiated().size(),
                            rta.reachable().size(), reaching.size(), result.dropped().size(),
                            result.dropped().stream().map(x -> x.getSignature().toString()).toList());
                    if (!result.dropped().isEmpty()) {
                        // For SWAT: a callback into one of these at run time refutes the analysis
                        combinedCFG.addMetadata("callbacksDroppedByRta",
                                result.dropped().stream().map(x -> x.getSignature().toString()).toList());
                    }
                } else {
                    logger.info("Callback RTA: {} ({})", rta.state().name().toLowerCase(), rta.reason());
                }
                combinedCFG.addMetadata("callbackRta", m);
            }
            if (!reaching.isEmpty()) {
                logger.info("Callbacks that may reach an assert: {}; marking {} library call(s) as assertion points",
                        reaching.stream().map(m -> m.getSignature().toString()).toList(), libraryCallSiteIds.size());
                this.assertionPointIds.addAll(libraryCallSiteIds);
                combinedCFG.addMetadata("callbacksReachingAssert",
                        reaching.stream().map(m -> m.getSignature().toString()).toList());
            }
            if (sinkClinitTargets != null) {
                // The same for the sink targets alone. Their predicate is narrower than the one
                // above, so the callbacks RTA drops here are among those it dropped there
                // (callbacksDroppedByRta), which SWAT checks at run time.
                List<SootMethod> reachingSink = CallbackTargets.reachingTarget(candidates, sinkClinitTargets, rta).reaching();
                if (!reachingSink.isEmpty()) {
                    logger.info("Callbacks that may reach a sink: {}; marking {} library call(s) as sink points",
                            reachingSink.stream().map(m -> m.getSignature().toString()).toList(), libraryCallSiteIds.size());
                    sinkPointIds.addAll(libraryCallSiteIds);
                    combinedCFG.addMetadata("callbacksReachingSink",
                            reachingSink.stream().map(m -> m.getSignature().toString()).toList());
                }
            }
        }
        if (sinkCalls != null) {
            addSinkMetadata(combinedCFG);
        }
        // How many library call sites may call back, and how many NoCallbackModel cleared
        Map<String, Integer> libraryCallSites = new LinkedHashMap<>();
        libraryCallSites.put("mayCallBack", libraryCallSiteIds.size());
        libraryCallSites.put("cannotCallBack", libraryCallSitesWithoutCallback.size());
        for (String id : libraryCallSitesWithoutCallback) {
            combinedCFG.getNode(id).ifPresent(node -> node.setNoCallback(true));
        }
        combinedCFG.addMetadata("libraryCallSites", libraryCallSites);
        de.uzl.its.cfg.ApplicationScope.Result scope = de.uzl.its.cfg.ApplicationScope.current();
        if (scope != null) {
            combinedCFG.addMetadata("scope", scope.metadata());
            if (!scope.asyncLibraryClasses().isEmpty()) {
                // Library code that may run application code outside main's call tree: the graph
                // cannot show it, so SWAT must not use the graph (SAGraph.async_entry_sites)
                combinedCFG.addMetadata("libraryAsyncEntries", scope.asyncLibraryClasses());
            }
        }

        de.uzl.its.cfg.facts.UserFacts userFacts = de.uzl.its.cfg.facts.UserFacts.current();
        if (userFacts.enabled()) {
            // Read last: the library facts list the entries the graph used
            combinedCFG.addMetadata("userFacts", userFacts.describe());
        }
        combinedCFG.addMetadata("assertionPointIds", this.assertionPointIds);
        combinedCFG.addMetadata("runtimeExceptionPointIds", runtimeExceptionPoints(combinedCFG));
        if (siteFacts != null) {
            combinedCFG.addMetadata("siteFacts", siteFacts.world);
            combinedCFG.addMetadata("raiseSites", intraExtractor.raiseStats.asMap());
        }
        combinedCFG.addMetadata("methodCount", this.processedMethods.size());
        combinedCFG.addMetadata("callsResolvedThroughSupertype", callsResolvedThroughSupertype);
        // Nodes carry data-flow facts (DataflowFacts) for SWAT's relevance analysis; the version
        // changes whenever their meaning does. Version 2: lists may refer to the sets in
        // locationSets (LocationSets); expanded, they hold the locations of version 1 (as sets:
        // order means nothing).
        // -Dcfg.locationSets=off writes version 1 (for a reader that does not know the sets).
        if ("off".equals(System.getProperty("cfg.locationSets"))) {
            combinedCFG.addMetadata("dataflowFacts", 1);
        } else {
            long sharing = System.nanoTime();
            Map<String, List<String>> locationSets = LocationSets.share(combinedCFG, dataflowFacts.sharedSets(), fieldLocations);
            logger.info("Location sets: {} shared ({} locations) in {} ms", locationSets.size(),
                    locationSets.values().stream().mapToInt(List::size).sum(), (System.nanoTime() - sharing) / 1_000_000);
            if (!locationSets.isEmpty()) {
                combinedCFG.addMetadata("locationSets", locationSets);
            }
            combinedCFG.addMetadata("dataflowFacts", 2);
        }
        // Derived rather than written during the walk: a default assigned here would overwrite
        // whatever the walk found, and one assigned before the walk would have to be kept in
        // step with every place that marks a node.
        combinedCFG.addMetadata("isIncomplete", combinedCFG.getNodes().stream().anyMatch(CFGNode::isIncomplete));

        logger.info("Inter-procedural CFG extracted: {} nodes, {} edges",
                combinedCFG.getNodes().size(),
                combinedCFG.getEdges().size());

        return combinedCFG;
    }

    /**
     * Applies the hand-written facts of a method (see de.uzl.its.cfg.facts.UserFacts): its entry is
     * an assertion point if it is a {@code @Target}; its nodes carry the irrelevance fact covering
     * them ({@code userFact}); a branch on {@code Swat.summary()} names its dead side.
     */
    private void applyUserFacts(SootMethod method, String entryId, Map<String, CFGNode> nodes,
            Map<Stmt, String> nodeIdsByStmt, Map<String, String> oldToNewId) {
        de.uzl.its.cfg.facts.UserFacts facts = de.uzl.its.cfg.facts.UserFacts.current();
        String owner = method.getDeclaringClassType().getFullyQualifiedName().replace('.', '/');
        String desc = IntraProceduralCFGExtractor.jvmDescriptor(method);
        String target = facts.target(owner, method.getName(), desc);
        if (target != null && entryId != null) {
            logger.info("{}: its entry is an assertion point", target);
            assertionPointIds.add(entryId);
        }
        String whole = facts.irrelevantFact(owner, method.getName(), desc);
        var regions = facts.regions(owner, method.getName(), desc);
        if (whole != null || !regions.isEmpty()) {
            for (CFGNode node : nodes.values()) {
                if (whole != null) {
                    node.setUserFact(whole);
                    continue;
                }
                for (var r : regions) {
                    // By line: a line whose instructions are all in the region is covered; one with
                    // instructions on both sides is only near it (used to check the fact, never to
                    // apply it)
                    if (r.lines().contains(node.getLineNumber())) {
                        node.setUserFact(r.fact());
                    } else if (r.nearLines().contains(node.getLineNumber())) {
                        node.setUserFactNear(r.fact());
                    }
                }
            }
        }
        for (Stmt stmt : method.getBody().getControlFlowGraph().getStmts()) {
            if (!(stmt instanceof sootup.core.jimple.common.stmt.JIfStmt ifStmt)) {
                continue;
            }
            String[] dead = summaryDeadSide(method, ifStmt);
            String id = dead == null ? null : oldToNewId.get(nodeIdsByStmt.get(stmt));
            if (id != null && nodes.get(id) != null) {
                logger.info("{}: the {} side of '{}' never runs", dead[1], dead[0], stmt);
                nodes.get(id).setDeadSide(dead[0], dead[1]);
            }
        }
    }

    /**
     * For an {@code if} on the result of {@code Swat.summary()} (or SWAT's replacement {@code
     * UserFacts.summary(String)}), which returns true while SWAT runs with user facts: the edge
     * type of the side that never runs and the summary's name; else null.
     */
    private static String[] summaryDeadSide(SootMethod method, sootup.core.jimple.common.stmt.JIfStmt ifStmt) {
        var cond = ifStmt.getCondition();
        if (!(cond instanceof sootup.core.jimple.common.expr.JEqExpr || cond instanceof sootup.core.jimple.common.expr.JNeExpr)) {
            return null;
        }
        var op1 = cond.getOp1();
        var op2 = cond.getOp2();
        if (!(op1 instanceof sootup.core.jimple.common.Local local && op2 instanceof sootup.core.jimple.common.constant.IntConstant c)) {
            return null;
        }
        String name = null;
        int defs = 0;
        for (Stmt s : method.getBody().getControlFlowGraph().getStmts()) {
            if (s instanceof sootup.core.jimple.common.stmt.JAssignStmt assign && assign.getLeftOp().equals(local)) {
                defs++;
                Optional<AbstractInvokeExpr> invoke = s.isInvokableStmt() ? s.asInvokableStmt().getInvokeExpr() : Optional.empty();
                if (invoke.isEmpty()) {
                    return null;
                }
                MethodSignature sig = invoke.get().getMethodSignature();
                String owner = sig.getDeclClassType().getFullyQualifiedName().replace('.', '/');
                String nd = BranchKeys.nameAndDescriptor(sig);
                if (owner.equals(de.uzl.its.cfg.facts.UserFacts.SWAT) && nd.equals("summary()Z")) {
                    name = "Swat.summary in " + method.getSignature() + " line " + PhantomGuardEmitter.lineNumberOf(s);
                } else if (owner.equals(de.uzl.its.cfg.facts.UserFacts.SWAT_USER_FACTS) && nd.equals("summary(Ljava/lang/String;)Z")
                        && invoke.get().getArg(0) instanceof sootup.core.jimple.common.constant.StringConstant id) {
                    name = id.getValue();
                } else {
                    return null;
                }
            }
        }
        if (defs != 1 || name == null) {
            return null; // javac assigns the result once; anything else is not the pattern
        }
        // The summary returns true (1): the condition decides which side runs
        boolean holds = cond instanceof sootup.core.jimple.common.expr.JEqExpr ? c.getValue() == 1 : c.getValue() != 1;
        return new String[] {holds ? "FALSE_BRANCH" : "TRUE_BRANCH", name};
    }

    private void extractMethodRecursively(SootMethod method, ControlFlowGraph combinedCFG, int depth) {
        MethodSignature methodSig = method.getSignature();

        // Prevent re-processing
        if (processedMethods.contains(methodSig)) {
            logger.debug("Skipping method (depth={}, processed={}): {}",
                    depth, processedMethods.contains(methodSig), methodSig);
            return;
        }

        logger.info("Processing method at depth {}: {}", depth, methodSig);
        processedMethods.add(methodSig);

        if (!method.hasBody()) {
            logger.warn("Method has no body: {}", methodSig);
            return;
        }

        // Merge nodes into combined CFG with unique IDs
        Map<String, String> oldToNewId = new HashMap<>();
        String methodPrefix = "m" + processedMethods.size() + "_";

        // Extract intra-procedural CFG, keeping the node each statement became so that call
        // sites can be looked up by statement identity below
        IntraProceduralCFGExtractor.MethodCFG extraction = intraExtractor.extractMethodCFG(method, view);
        ControlFlowGraph methodCFG = extraction.cfg();
        Map<Stmt, String> nodeIdsByStmt = extraction.nodeIds();
        Map<Stmt, String> entryIdsByStmt = extraction.entryIds();

        Map<String, CFGNode> newNodes = new HashMap<>();
        for (CFGNode node : methodCFG.getNodes()) {
            String newId = methodPrefix + node.getId();
            oldToNewId.put(node.getId(), newId);

            CFGNode newNode = new CFGNode(
                    newId,
                    node.getStatement(),
                    node.getStmtType(),
                    node.getLineNumber());
            newNode.setMetadata("method: " + methodSig.toString());
            newNode.setIncomplete(node.isIncomplete());
            newNode.setException(node.getExceptionType(), node.getExceptionTypeChain());
            newNode.setKey(node.getKey());
            newNode.setCannotRaise(node.getCannotRaise());
            newNode.setControl(node.getControl()); // phantom guards and switch cases
            combinedCFG.addNode(newNode);
            newNodes.put(newId, newNode);
        }

        // Combine assertions points
        var methodAssertionPointIds = (Collection<?>) methodCFG.getMetadata().get("assertionPointIds");
        if (methodAssertionPointIds != null) {
            var newIds = methodAssertionPointIds.stream().map(oldToNewId::get).collect(Collectors.toList());
            this.assertionPointIds.addAll(newIds);
            if (sinkCalls != null && SinkCalls.jvmName(method.getDeclaringClassType()).equals(de.uzl.its.cfg.sinks.SinkList.ORACLE_CLASS)) {
                // The oracle's AssertionError (prepared classes): where a sink check fails
                sinkPointIds.addAll(newIds);
            }
        }

        // Hand-written facts (user facts): targets, irrelevant code, summaries
        if (de.uzl.its.cfg.facts.UserFacts.current().enabled()) {
            applyUserFacts(method, methodCFG.getEntryNodeId() == null ? null : oldToNewId.get(methodCFG.getEntryNodeId()),
                    newNodes, nodeIdsByStmt, oldToNewId);
        }

        // Statements that may run a static initializer that can reach an assert. Static
        // initializers are not in the graph (SWAT masks them in its walk), so without this the
        // paths to such a statement would be pruned.
        for (Stmt stmt : method.getBody().getControlFlowGraph().getStmts()) {
            if (clinitTargets.triggersTarget(stmt)) {
                String nodeId = oldToNewId.get(nodeIdsByStmt.get(stmt));
                logger.info("'{}' in {} may run a static initializer that reaches an assert", stmt, methodSig);
                this.assertionPointIds.add(nodeId);
            }
            if (sinkClinitTargets != null && sinkClinitTargets.triggersTarget(stmt)) {
                sinkPointIds.add(oldToNewId.get(nodeIdsByStmt.get(stmt)));
            }
            // The initializer of a classpath library class (instrumentation scope) is library code
            // that may call back, like a library call
            if (clinitTargets.triggersClasspathLibrary(stmt)) {
                String nodeId = oldToNewId.get(nodeIdsByStmt.get(stmt));
                if (!libraryCallSiteIds.contains(nodeId)) {
                    libraryCallSiteIds.add(nodeId);
                }
            }
        }

        // Track entry and exit nodes for this method
        if (methodCFG.getEntryNodeId() != null) {
            String newEntryId = oldToNewId.get(methodCFG.getEntryNodeId());
            methodEntryNodes.put(methodSig, newEntryId);

            // Set as overall entry if this is the first method
            if (combinedCFG.getEntryNodeId() == null) {
                combinedCFG.setEntryNode(newEntryId);
            }
        }

        Set<String> newExitIds = new HashSet<>();
        for (String exitId : methodCFG.getExitNodeIds()) {
            String newExitId = oldToNewId.get(exitId);
            newExitIds.add(newExitId);
            combinedCFG.addExitNode(newExitId);
        }
        methodExitNodes.put(methodSig, newExitIds);

        Map<ClassType, String> newEscapeIds = new LinkedHashMap<>();
        extraction.escapes().forEach((type, id) -> newEscapeIds.put(type, oldToNewId.get(id)));
        methodEscapeNodes.put(methodSig, newEscapeIds);
        Map<String, String> newPseudoEscapeIds = new LinkedHashMap<>();
        extraction.pseudoEscapes().forEach((kind, id) -> newPseudoEscapeIds.put(kind, oldToNewId.get(id)));
        methodPseudoEscapeNodes.put(methodSig, newPseudoEscapeIds);

        // Merge edges (intra-procedural)
        for (CFGEdge edge : methodCFG.getEdges()) {
            String newSource = oldToNewId.get(edge.getSource());
            String newTarget = oldToNewId.get(edge.getTarget());

            combinedCFG.addEdge(new CFGEdge(
                    newSource,
                    newTarget,
                    edge.getType(),
                    edge.getLabel()));
        }

        // Find call sites and add inter-procedural edges
        Body body = method.getBody();
        // How each call site was resolved, for its data-flow facts (absent: a library call)
        Map<Stmt, DataflowFacts.CallKind> callKinds = new HashMap<>();
        Map<Stmt, Collection<SootMethod>> unresolvedTargets = new HashMap<>();

        for (Stmt stmt : body.getControlFlowGraph().getStmts()) {
            if (!isCallSite(stmt)) {
                continue;
            }

            // Get the node ID for this call site
            String callSiteId = oldToNewId.get(nodeIdsByStmt.get(stmt));

            assert callSiteId != null
                    : "Failed to find CFG node for call site statement: " + stmt + " in method: " + methodSig;

            // A sink call (--sinks): the executor's check before it may throw (see SinkCalls)
            if (sinkCalls != null && sinkCalls.isSinkStmt(stmt)) {
                logger.info("Sink call '{}' in {}: a target point", stmt, methodSig);
                sinkPointIds.add(callSiteId);
                this.assertionPointIds.add(callSiteId);
            }

            if (isReflectiveCall(getInvokeExpr(stmt).get())) {
                // Reflection can run any application method, and the JDK code in between is not
                // in the graph, so nothing here says which. Without the flag, an assert in the
                // invoked method would be unreachable and every path to this call pruned.
                logger.info("Reflective call '{}' in {}: marking call site as incomplete", stmt, methodSig);
                markIncomplete(combinedCFG, callSiteId);
                callKinds.put(stmt, DataflowFacts.CallKind.UNRESOLVED);
                unresolvedTargets.put(stmt, null);
                continue;
            }

            ReceiverTypeResolver.Dispatch dispatch = receiverTypeResolver.resolve(method, stmt);
            Optional<MethodSignature> calleeSigOpt = dispatch.getInlinableTarget();
            AbstractInvokeExpr invoke = getInvokeExpr(stmt).get();
            // Same sub-signature in another class: not the nondetObject call run as createObject()
            if ((invoke instanceof JStaticInvokeExpr || invoke instanceof JSpecialInvokeExpr) && calleeSigOpt.isPresent()
                    && calleeSigOpt.get().getSubSignature().equals(invoke.getMethodSignature().getSubSignature())
                    && !calleeSigOpt.get().getDeclClassType().equals(invoke.getMethodSignature().getDeclClassType())) {
                callsResolvedThroughSupertype++;
            }

            List<MethodSignature> calleeSigs;
            Optional<Set<MethodSignature>> exactTargets = dispatch.getExactTargets();
            if (calleeSigOpt.isPresent()) {
                MethodSignature calleeSig = calleeSigOpt.get();

                // Check if method is blacklisted
                if (isBlacklisted(calleeSig)) {
                    logger.debug("Skipping blacklisted method: {}", calleeSig);
                    addLibraryCallSite(stmt, callSiteId, method);
                    continue;
                }

                // The view contains the JDK (needed for type hierarchy resolution only), so
                // library methods now resolve. Only expand methods from the analysed input path.
                if (!isApplicationMethod(calleeSig)) {
                    logger.debug("Skipping library method: {}", calleeSig);
                    addLibraryCallSite(stmt, callSiteId, method);
                    continue;
                }

                if (view.getMethod(calleeSig).isEmpty()) {
                    logger.debug("Callee not found in view (may be library method): {}", calleeSig);
                    addLibraryCallSite(stmt, callSiteId, method);
                    continue;
                }
                calleeSigs = List.of(calleeSig);
            } else if (exactTargets.isPresent() && exactTargets.get().stream().allMatch(
                    t -> !isBlacklisted(t) && isApplicationMethod(t) && view.getMethod(t).isPresent())) {
                // Several overrides, all known and all in the application: a CALL edge to each.
                logger.info("Dispatch at '{}' in {} to {} known targets: a CALL edge to each",
                        stmt, methodSig, exactTargets.get().size());
                calleeSigs = new ArrayList<>(exactTargets.get());
            } else {
                // Dispatch could not be pinned down to known methods, so there is no callee to
                // inline. Whatever is behind such a call site is therefore missing from the CFG,
                // and an assertion among the possible overrides would make every path leading
                // here look uninteresting and be pruned. Flag the call site itself so those
                // paths survive.
                if (getInvokeExpr(stmt).get() instanceof JDynamicInvokeExpr indy
                        && CallbackTargets.lambdaTargets(indy, view).isPresent()) {
                    // String concatenation, or the creation of a lambda or method reference: the
                    // call itself runs no application code. What library code calls back (a
                    // toString(), the lambda when a library runs it) is a callback, covered as for
                    // any library call (CallbackTargets); a lambda the application calls is
                    // dispatched to where it is called (ReceiverTypeResolver).
                    addLibraryCallSite(stmt, callSiteId, method);
                } else if (mayHideApplicationCode(dispatch)) {
                    logger.info("Unresolved dispatch at '{}' in {}: {} possible target(s); "
                            + "marking call site as incomplete",
                            stmt, methodSig, dispatch.getTargets().size());
                    markIncomplete(combinedCFG, callSiteId);
                    callKinds.put(stmt, DataflowFacts.CallKind.UNRESOLVED);
                    unresolvedTargets.put(stmt, knownTargets(dispatch));
                } else {
                    addLibraryCallSite(stmt, callSiteId, method);
                }
                continue;
            }

            // Recursively extract the callees' CFGs. A callee that is already in the graph --
            // expanded by an earlier call site, or currently being expanded further up because the
            // call is recursive -- is not expanded again: this call site gets its own CALL edge
            // into the same body, and the walk's call stack keeps the two apart.
            boolean allHaveBodies = true;
            for (MethodSignature calleeSig : calleeSigs) {
                extractMethodRecursively(view.getMethod(calleeSig).get(), combinedCFG, depth + 1);
                if (methodEntryNodes.get(calleeSig) == null) {
                    // Only a method without a body gets here -- native, or abstract where dispatch
                    // resolution should have ruled that out. Whatever it runs is not in the graph.
                    logger.info("Callee {} at '{}' in {} has no body: marking call site as incomplete",
                            calleeSig, stmt, methodSig);
                    allHaveBodies = false;
                }
            }
            if (!allHaveBodies) {
                markIncomplete(combinedCFG, callSiteId);
                callKinds.put(stmt, DataflowFacts.CallKind.UNRESOLVED);
                unresolvedTargets.put(stmt, null);
                continue;
            }
            callKinds.put(stmt, DataflowFacts.CallKind.APPLICATION);

            // Where the caller resumes after the callee returns, and where after it throws.
            String returnSiteId = findReturnSite(stmt, nodeIdsByStmt, methodCFG, oldToNewId);

            assert returnSiteId != null : "Failed to find return site for call at statement: " + stmt +
                    " in method: " + methodSig + " (call to: " + calleeSigs + ")";

            Map<ClassType, String> handlers = new LinkedHashMap<>();
            body.getControlFlowGraph().exceptionalSuccessors(stmt).forEach((caughtType, handler) ->
                    handlers.put(caughtType, oldToNewId.get(entryIdsByStmt.get(handler))));
            Map<String, String> handlerNames = new LinkedHashMap<>();
            handlers.forEach((type, id) -> handlerNames.put(type.getFullyQualifiedName(), id));
            Map<String, List<String>> unknownHandlers = new LinkedHashMap<>();
            for (String kind : pseudo.enabled()) {
                List<String> catching = new ArrayList<>();
                handlers.forEach((type, id) -> {
                    if (pseudo.catches(type, kind) && !catching.contains(id)) {
                        catching.add(id);
                    }
                });
                if (!catching.isEmpty()) {
                    unknownHandlers.put(kind, catching);
                }
            }

            for (MethodSignature calleeSig : calleeSigs) {
                CFGEdge callEdge = new CFGEdge(
                        callSiteId,
                        methodEntryNodes.get(calleeSig),
                        CFGEdge.EdgeType.CALL,
                        calleeSig.getName());
                callEdge.setCallContinuations(returnSiteId, handlerNames);
                if (!unknownHandlers.isEmpty()) {
                    callEdge.setUnknownHandlers(unknownHandlers);
                }
                combinedCFG.addEdge(callEdge);

                // Add RETURN edges from callee exits to this return site. With several call sites
                // an exit gets one per return site; which of them a given return takes is the
                // walk's to decide from its call stack. They stay in the graph so that backward
                // reachability from an assert behind a return site still arrives at the callee.
                Set<String> calleeExits = methodExitNodes.get(calleeSig);
                assert calleeExits != null : "Failed to get exit nodes for callee: " + calleeSig;

                for (String exitId : calleeExits) {
                    combinedCFG.addEdge(new CFGEdge(exitId, returnSiteId, CFGEdge.EdgeType.RETURN));
                }

                expandedCalls.add(new ExpandedCall(methodSig, calleeSig, handlers));
            }
            // Remove normal/fallthrough edge
            combinedCFG.removeEdges(
                    combinedCFG.getEdges().stream().filter(
                            e -> e.getSource().equals(callSiteId) && e.getType().equals(EdgeType.NORMAL))
                            .toList());
        }

        // The statements' data-flow facts, now that every call site's resolution is known.
        for (Stmt stmt : body.getControlFlowGraph().getStmts()) {
            CFGNode node = newNodes.get(oldToNewId.get(nodeIdsByStmt.get(stmt)));
            if (node != null) {
                dataflowFacts.annotate(node, stmt, callKinds.getOrDefault(stmt, DataflowFacts.CallKind.LIBRARY),
                        unresolvedTargets.get(stmt));
            }
        }
    }

    /**
     * The sink metadata ({@code --sinks}): the list, the sink calls in the graph, the method
     * references to sinks and the calls that may run a sink under an unlisted owner (SWAT refuses
     * SAFE for those), see SinkCalls. A method reference to a sink may be run by library code, so
     * every library call is then a target point, as for a callback that reaches an assert.
     */
    private void addSinkMetadata(ControlFlowGraph combinedCFG) {
        SinkCalls.Scan scan = sinkCalls.scan();
        Map<String, Object> sinks = new LinkedHashMap<>();
        sinks.put("source", sinkList.source());
        sinks.put("digest", sinkList.digest());
        sinks.put("count", sinkList.sinks().size());
        combinedCFG.addMetadata("sinks", sinks);
        combinedCFG.addMetadata("unlistedSinkOverrides", scan.unlistedOverrides());
        if (!scan.unlistedOverrides().isEmpty()) {
            logger.info("Calls that may run a sink under an unlisted owner (not checked): {}", scan.unlistedOverrides());
        }
        if (!scan.methodRefs().isEmpty()) {
            combinedCFG.addMetadata("sinkMethodRefs", scan.methodRefs());
            if (callbackTargets) {
                logger.info("Method references to sinks {}: marking {} library call(s) as assertion and sink points",
                        scan.methodRefs(), libraryCallSiteIds.size());
                for (String id : libraryCallSiteIds) {
                    if (!assertionPointIds.contains(id)) {
                        assertionPointIds.add(id);
                    }
                }
                sinkPointIds.addAll(libraryCallSiteIds);
            }
        }
        combinedCFG.addMetadata("sinkPointIds", new ArrayList<>(sinkPointIds));
        logger.info("Sinks: {}; {} sink call(s) in the graph", sinkList.describe(), sinkPointIds.size());
    }

    /**
     * The methods an unresolved call may run, or null if they are not all known: the application
     * targets dispatch found (whose bodies SWAT's relevance analysis then takes into account).
     */
    private Collection<SootMethod> knownTargets(ReceiverTypeResolver.Dispatch dispatch) {
        if (dispatch.mayRunUnlistedApplicationCode()) {
            return null;
        }
        List<SootMethod> targets = new ArrayList<>();
        for (MethodSignature target : dispatch.getTargets()) {
            Optional<? extends SootMethod> m = view.getMethod(target);
            if (m.isEmpty() && isApplicationMethod(target)) {
                return null;
            }
            m.ifPresent(targets::add);
        }
        return targets;
    }

    /** A call site that got a CALL edge, as far as exception unwinding needs to know it. */
    private record ExpandedCall(MethodSignature caller, MethodSignature callee,
            Map<ClassType, String> handlers) {
    }

    /**
     * Adds an EXCEPTIONAL_RETURN edge from every {@code uncaught[T]} node to every handler that an
     * exception leaving there can end up in.
     *
     * <p>The walk does not follow these: it resolves an escaping exception against its call stack,
     * popping frames until one catches it. They exist for the same reason the RETURN edges do --
     * backward reachability. An assert inside a caller's handler must make the paths leading to the
     * throwing statement interesting, and those paths are only connected to it through here.
     *
     * <p>So the edges cover every stack the walk could have: from each call site of the throwing
     * method, the handler that catches {@code T} there, or, if none does, the same question one
     * frame further up. Handlers are matched with {@link ExceptionHandlers#handlerFor}, the rule the
     * consumer applies at walk time.
     */
    private void addExceptionalReturnEdges(ControlFlowGraph combinedCFG) {
        Map<MethodSignature, List<ExpandedCall>> callsTo = new HashMap<>();
        for (ExpandedCall call : expandedCalls) {
            callsTo.computeIfAbsent(call.callee(), k -> new ArrayList<>()).add(call);
        }
        var hierarchy = view.getTypeHierarchy();
        for (Map.Entry<MethodSignature, Map<ClassType, String>> method : methodEscapeNodes.entrySet()) {
            for (Map.Entry<ClassType, String> escape : method.getValue().entrySet()) {
                List<ClassType> chain = ExceptionHandlers.chainOf(escape.getKey(), hierarchy);
                Set<String> targets = new LinkedHashSet<>();
                collectHandlers(method.getKey(), chain, callsTo, new HashSet<>(), targets);
                for (String target : targets) {
                    combinedCFG.addEdge(new CFGEdge(escape.getValue(), target,
                            CFGEdge.EdgeType.EXCEPTIONAL_RETURN, "unwind"));
                }
            }
        }
        for (Map.Entry<MethodSignature, Map<String, String>> method : methodPseudoEscapeNodes.entrySet()) {
            for (Map.Entry<String, String> escape : method.getValue().entrySet()) {
                Set<String> targets = new LinkedHashSet<>();
                collectPseudoHandlers(method.getKey(), escape.getKey(), callsTo, new HashSet<>(), targets);
                for (String target : targets) {
                    combinedCFG.addEdge(new CFGEdge(escape.getValue(), target,
                            CFGEdge.EdgeType.EXCEPTIONAL_RETURN, "unwind"));
                }
            }
        }
    }

    /**
     * Every handler an exception of pseudo type {@code kind} leaving {@code method} might end up
     * in: at each call site into it, every handler that might catch it -- and, since none of them
     * is sure to, also those of the call sites further up.
     */
    private void collectPseudoHandlers(MethodSignature method, String kind,
            Map<MethodSignature, List<ExpandedCall>> callsTo, Set<MethodSignature> visited,
            Set<String> targets) {
        if (!visited.add(method)) {
            return;
        }
        for (ExpandedCall call : callsTo.getOrDefault(method, List.of())) {
            call.handlers().forEach((type, id) -> {
                if (pseudo.catches(type, kind)) {
                    targets.add(id);
                }
            });
            collectPseudoHandlers(call.caller(), kind, callsTo, visited, targets);
        }
    }

    private void collectHandlers(MethodSignature method, List<ClassType> chain,
            Map<MethodSignature, List<ExpandedCall>> callsTo, Set<MethodSignature> visited,
            Set<String> targets) {
        if (!visited.add(method)) {
            return;
        }
        for (ExpandedCall call : callsTo.getOrDefault(method, List.of())) {
            String handler = ExceptionHandlers.handlerFor(chain, call.handlers());
            if (handler != null) {
                targets.add(handler);
            } else {
                collectHandlers(call.caller(), chain, callsTo, visited, targets);
            }
        }
    }

    /**
     * Records that the graph stops describing the program faithfully at {@code nodeId}.
     *
     * <p>Marks both halves of the same situation, which do different jobs and are both needed.
     * Reporting the node as an assertion point keeps the paths <em>leading</em> to it from being
     * pruned -- a consumer marks those by walking predecessors, so without it the path would be
     * discarded before ever reaching the node. Setting the node's incomplete flag stops the graph
     * being trusted <em>beyond</em> the node: the branches of whatever was not expanded are
     * missing, and a consumer pairing this graph with a real execution positionally would have
     * every later pairing on the path shifted by them.
     */
    /** A call into library code, which may call back into the application (see CallbackTargets). */
    private void addLibraryCallSite(Stmt stmt, String callSiteId, SootMethod caller) {
        // The Verifier stubs, SWAT's helpers (prepared classes), pure methods and the other calls
        // of NoCallbackModel never call back.
        if (getInvokeExpr(stmt).map(invoke -> !noCallbackModel.cannotCallBack(invoke, stmt, caller)).orElse(true)) {
            libraryCallSiteIds.add(callSiteId);
        } else {
            libraryCallSitesWithoutCallback.add(callSiteId);
        }
    }

    private void markIncomplete(ControlFlowGraph combinedCFG, String nodeId) {
        Optional<CFGNode> node = combinedCFG.getNode(nodeId);
        assert node.isPresent() : "Cannot mark unknown node as incomplete: " + nodeId;
        node.ifPresent(cfgNode -> cfgNode.setIncomplete(true));
        this.assertionPointIds.add(nodeId);
        if (sinkCalls != null) {
            sinkPointIds.add(nodeId);
        }
    }

    /**
     * Whether a call site left out of the CFG might still run application code.
     *
     * <p>Only application methods are ever inlined, so an ambiguity among library methods hides
     * nothing that would have been in the graph anyway. The same goes for blacklisted methods,
     * which are left out by choice. What does count is a possible application target that was
     * identified but not inlined, and a dispatch nothing could be established about at all.
     */
    private boolean mayHideApplicationCode(ReceiverTypeResolver.Dispatch dispatch) {
        if (dispatch.mayRunUnlistedApplicationCode()) {
            return true;
        }
        return dispatch.getTargets().stream()
                .anyMatch(target -> !isBlacklisted(target) && isApplicationMethod(target));
    }

    /**
     * Whether {@code invoke} calls one of the JDK's reflective entry points, which run code chosen
     * at run time: {@code Method.invoke}, {@code Constructor.newInstance}, {@code
     * Class.newInstance}, {@code Class.forName} (a static initializer) and the {@code
     * MethodHandle.invoke*} methods.
     */
    static boolean isReflectiveCall(AbstractInvokeExpr invoke) {
        MethodSignature sig = invoke.getMethodSignature();
        String owner = sig.getDeclClassType().getFullyQualifiedName();
        String name = sig.getName();
        switch (owner) {
            case "java.lang.reflect.Method":
                return name.equals("invoke");
            case "java.lang.reflect.Constructor":
                return name.equals("newInstance");
            case "java.lang.Class":
                // forName also runs the static initializer of the class it loads
                return name.equals("newInstance") || name.equals("forName");
            case "java.lang.invoke.MethodHandle":
                return name.startsWith("invoke");
            default:
                return false;
        }
    }

    private boolean isApplicationMethod(MethodSignature methodSig) {
        return de.uzl.its.cfg.ExtractorView.isApplicationClass(view, methodSig.getDeclClassType());
    }

    private boolean isCallSite(Stmt stmt) {
        // Check if statement contains an invoke expression. JAssignStmt and JInvokeStmt both
        // implement InvokableStmt, which reports the invoke expression if there is one.
        return getInvokeExpr(stmt).isPresent();
    }

    private Optional<AbstractInvokeExpr> getInvokeExpr(Stmt stmt) {
        if (!stmt.isInvokableStmt()) {
            return Optional.empty();
        }
        return stmt.asInvokableStmt().getInvokeExpr();
    }

    /**
     * Where control resumes in the caller once {@code callSite} returns.
     *
     * <p>This is the call site's successor in the CFG rather than the next statement in the
     * listing, and only the unexceptional one: a call inside a try block also has EXCEPTION edges
     * to its handlers, and those are where control goes when the callee throws, not where it
     * resumes.
     */
    private String findReturnSite(Stmt callSite, Map<Stmt, String> nodeIdsByStmt,
            ControlFlowGraph cfg, Map<String, String> idMapping) {
        String oldCallSiteId = nodeIdsByStmt.get(callSite);
        if (oldCallSiteId == null) {
            return null;
        }

        for (CFGEdge edge : cfg.getEdges()) {
            if (edge.getSource().equals(oldCallSiteId) && edge.getType() == CFGEdge.EdgeType.NORMAL) {
                String newTargetId = idMapping.get(edge.getTarget());
                assert newTargetId != null
                        : "Failed to map return site node ID: " + edge.getTarget() + " (call site: " + callSite + ")";
                return newTargetId;
            }
        }

        // No successor found for call site - this should not happen for valid CFGs
        return null;
    }

    private boolean isBlacklisted(MethodSignature methodSig) {
        String sigStr = methodSig.toString();
        for (String blacklistPattern : methodPrefixBlacklist) {
            if (sigStr.startsWith(blacklistPattern)) {
                return true;
            }
        }
        return false;
    }

    public Set<String> getMethodPrefixBlacklist() {
        return new HashSet<>(methodPrefixBlacklist);
    }

    @Override
    public ControlFlowGraph.AnalysisType getAnalysisType() {
        return ControlFlowGraph.AnalysisType.INTER_PROCEDURAL;
    }
}
