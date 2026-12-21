# cfg-extraction

SootUp-based extractor for control-flow graphs of Java bytecode. Its main consumer is SWAT
(`../SWAT/symbolic-explorer`), which loads `<Target>_main_interprocedural.json` to prune symbolic
execution. See `INTER_PROCEDURAL.md` for the graph format and how it is built.

## Build and run

```bash
./gradlew fatJar
java -ea -jar build/libs/cfg-extractor-1.0-SNAPSHOT-all.jar <classes-dir> <out-dir> <MainClass> main inter
```

- The entry method is a name (the first method of that name in the class file, with a warning if it is
  overloaded) or `name(desc)` with a JVM descriptor, e.g. `drive(Ljava/lang/String;)V`; the output
  file is named by the name alone. Options (`--...`) may come anywhere; one with a value
  (`Main.VALUE_OPTIONS`) takes `--opt value` or `--opt=value`. `--instrumented-include/-exclude`
  make the rest of the classpath library code (see "Instrumentation scope"); `--sinks <file|default>` makes
  sink calls target points (see "Sinks").
- Always use `-ea` when testing. The code relies on `assert` for invariant checks, and those
  failures are real bugs.
- SWAT runs the jar straight from `build/libs/` (without `-ea`, with a 120 s timeout), so
  rebuilding changes what the next SWAT run uses. SWAT's SV-COMP archive ships the fat jar too
  (as `cfg-extraction/cfg-extractor.jar`, built in CI at the tag in `SWAT/cfg-extraction.ref`).
- `target/` holds small smoke-test programs, one entry class per file. Compile them in place with
  `javac -g -d target/ target/X.java`. `.class` files are gitignored.
- `scripts/regression_sweep.py` runs a jar over the SV-COMP benchmarks and checks that SWAT can
  load every graph. Compare two sweeps with `--compare base.jsonl new.jsonl`. Keep a copy of the
  old jar before changing anything, so you have a baseline.

## Visualization

Run the visualizer with its own venv, not the system Python, which lacks networkx and matplotlib:

```bash
visualize/.venv/bin/python visualize/visualize_cfg.py <graph.json> [out.svg] [--swat-marking]
```

- `--swat-marking` shows what SWAT's static pre-analysis prunes. It is computed with SWAT's own
  `SAGraph`, found at `../SWAT/symbolic-explorer`; override that with `--swat-explorer`.
- The graphviz backend also needs the `dot` binary.

## Regression testing

Before changing anything, keep a copy of the current jars (`cp build/libs/*.jar <scratch>/base/`):
the sweep and SWAT's comparison need the old version as the baseline.

1. **Unit tests:** `./gradlew test` (Spock: `ExceptionFreedomCheckSpec`, `SiteFactsSpec`,
   `LoopFactsSpec`, ...).
2. **Graph sweep**, for any change to the graph or the facts:
   ```bash
   scripts/regression_sweep.py --jar <base jar> --label base --out base.jsonl
   scripts/regression_sweep.py --jar build/libs/cfg-extractor-1.0-SNAPSHOT-all.jar --label new --out new.jsonl
   scripts/regression_sweep.py --compare base.jsonl new.jsonl
   scripts/regression_sweep.py --compare-graphs <work>/out/base <work>/out/new
   ```
   It checks that SWAT's `SAGraph` loads every graph. `--compare-graphs` compares every graph,
   metadata and loop facts file of two sweeps in full, up to key and list order and the numbering
   of methods in node ids (`m<k>_`, the order of expansion: it follows SootUp's hash-ordered sets,
   so it changes with unrelated code); a change that should not change the graph must show 0
   different files. Add `--prepare <symbolic-executor.jar>` to
   sweep prepared classes (what SWAT uses), `--filter <regex>` to narrow it, `--bench-root <dir>`
   for another sv-benchmarks checkout (`--prepare` runs in its `targets/sv-comp`), and
   `--extractor-args '<options>'` for extra extractor options.
3. **Pre-check gate**, for any change to `staticcheck` (and before every release):
   `scripts/precheck_gate.py --jar build/libs/cfg-extractor-precheck.jar`, 0 contradictions.
4. **SWAT runs.** Everything SWAT reads from here (graph, data-flow facts, loop facts, pre-check)
   can change verdicts, so a change that passes the sweep still needs SWAT's harness comparison:
   `../SWAT/CLAUDE.md`, "Regression testing" (baseline with the old jars, zero new false SAFE).
   SWAT runs the jars from `build/libs/` and bundles the loop library at build time, so rebuild
   the executor (`./gradlew :symbolic-executor:copyJar` in SWAT) after changing `loops`.

## The one invariant that matters

SWAT walks this graph **in lockstep** with the execution tree, pairing branch for branch **by
position**. If the graph has a branch the execution doesn't, or the other way round, every later
pairing on that path is off: it prunes the wrong paths and can produce false SAFE verdicts. SWAT
checks the pairing where both sides have a key (`BranchKeys`, the node's `key` field); at a
mismatch (a desync) its walk is *lost*: it prunes nothing until it finds the graph again by key.
A branch without a key goes unchecked, though, so the structure must still be right.

Branch and call-site keys are `owner.name(desc)|line|kind|ordinal`, and must equal what SWAT's
executor computes from bytecode (`instrument/BranchKeys`). SootUp keeps no bytecode offsets and its
statement order is not the bytecode order (not even within a line), so `BranchKeys` reads the class
file and only keeps an ordinal it can prove; otherwise it writes `*` or no key. It reads the class
file through ASM's `JSRInlinerAdapter`, as SootUp's `AsmMethodSource` and SWAT's JSR rewrite step
do, so a JSR/RET subroutine (class files before version 51) counts once per call site.

So every change to the branch structure must match what SWAT's executor actually reports. Check
`../SWAT/symbolic-executor` (mainly `SymbolicInstructionVisitor`, and the transformers under
`instrument/`), not intuition. Known sources of branch events:

- every `if` bytecode instruction;
- one event per switch case tested;
- implicit guards: integer division, array access, array allocation;
- SWAT's reference-equality rewrite: every `IF_ACMPEQ`/`IF_ACMPNE` becomes a call to the
  instrumented helper `UtilInstrumented.refEquals` and a jump on its result. The helper's branches
  depend on the operands' runtime types, so they are not in the graph: SWAT flags them like
  callbacks (`ShadowContext.inSwatHelper`) and the walk holds its place. The comparison is its own
  `if` (same kind and ordinal as the original `IF_ACMP*`).

Concrete (non-symbolic) branches count too. Invokes, returns, `goto` and `athrow` do not.

Where the graph cannot describe what runs, mark the node incomplete with `markIncomplete`. That
flags the node itself and also reports it as an assertion point, so SWAT's walk is lost beyond
the node but still treats the paths leading to it as interesting.

Assertion points (`new java.lang.AssertionError`) are only the first kind of target, chosen
because they are easy to test. Later targets include shell calls, SQL statement building and
uncaught exceptions, so keep target detection separate from the graph construction and avoid
designs that only work for `AssertionError`.

`Verifier.nondetObject(type, factory)` is not a leaf: SWAT runs it as `factory.createObject()`, so
`ReceiverTypeResolver` dispatches it on the factory argument and `BranchKeys` keys it as
`call:createObject()Ljava/lang/Object;`, as the executor reports it (in unprepared classes; prepared
ones call `createObject()` already, see "Prepared classes").

Library calls are leaf calls, but if an application method library code may call back (an
override of a library method, a lambda) can reach an assert, every library call counts as an
assertion point (`CallbackTargets`; off with `--no-callback-targets`), except the calls
`NoCallbackModel` proves to run only JDK code (built in, also for SV-COMP, so every rule must be
sound: no collections, no `toString()` of anything but String, the boxes and StringBuilder, read
from the argument's definitions, not its inferred type; see the class comment and
`NoCallbackModelSpec`). Creating a lambda is not a callback, but a static-initializer trigger: it
initializes the functional interface's superinterfaces with default methods (`ClinitTargets`). A
method reference to a static method or a constructor (`Foo::m`, `Foo::new`) initializes `Foo` only
when it runs, so such a callback reaches an assert if `Foo`'s initializer does; a reference to an
instance method (`Base::m`) dispatches on its receiver, so its application overrides are callbacks
too. A class with a supertype missing from the view (a jar not on the input path) has all its
methods as candidates. A call site with several
known application targets gets a CALL edge to each (see `INTER_PROCEDURAL.md`, Dispatch
Resolution). Static and special calls are resolved like the JVM from the class the bytecode names
(an inherited static, `super.m()` declared further up or as a default method), not looked up in it
alone (`ReceiverTypeResolver.resolveNamed`, `CallResolutionSpec`; graph metadata
`callsResolvedThroughSupertype`).

**Callback RTA (`InstantiatedTypes`, on by default, off with `--no-callback-rta`).** A callback
counts only if the program may create an object library code could call it on: a rapid type
analysis from the entry collects the instantiated application classes and the reachable methods
(callback candidates of live classes included) to a fixed point. The rest are logged and listed in
metadata `callbacksDroppedByRta` (SWAT: a callback into one at run time refutes the analysis,
`SAGraph.refuted_by_callbacks`; likewise one from a library call site with `noCallback`),
`callbackRta` = {state, reason, counts}. Rules that must stay sound:
- **Roots:** only a `static main(String[])` entry, plus its class's initializer; any other entry is
  `not_applied` unless `--callback-rta-roots Class.m[(desc)],...` names the code that ran before it
  in the same JVM (TargetDriver: main). A root that is not static, takes objects (other than
  Strings, boxes, primitives, arrays of them) or is a JUnit/TestNG test makes it `open`.
- **Instantiated:** `new`, any reachable `<init>` (`Foo::new`), class literals and
  `forName("constant")` (with their initializers), string constants naming an application class
  (not those passed to SWAT's helpers: `Witness.recordValue(.., "Main", ..)`), every application
  class named in a non-class classpath resource (any token, also in jars and nested jars), lambda
  interfaces. Constructors and initializers of classes named by a string or resource count as
  callbacks (a constructor's walk counts its class's initializer).
- **Open** (every candidate counts, as before) on anything reachable that creates objects out of
  sight: reflection and method handles, `Class` methods other than a harmless list, class
  loaders, natives, an opaque `invokedynamic`, (de)serialization, the JDK services that load
  classes by name (`OPEN_PACKAGES`/`OPEN_CLASSES`: ServiceLoader, java.beans, logging, JAXP, URL
  handlers, script, JNDI, RMI, JMX, ResourceBundle, DriverManager, Security, AWT/Swing),
  `System.setProperty/getProperties`, a call into a class not in the view or classpath library
  code (ApplicationScope; SWAT's modelled helpers excepted), a class with a missing supertype.
  A call is checked by the code it may run, not only the class it names (`libraryCodeOwners`):
  the superclass chain from the first library class on (`Res.getBundle` with `Res extends
  ListResourceBundle` runs `ResourceBundle.getBundle`; a subclass of an open class is open), and
  library interfaces declaring the method if no class does. Not every interface: `Class`
  implements `java.lang.invoke.TypeDescriptor`.
- **Assumed:** the JVM's arguments name no application class (no `-D...class=`, no agent of the
  program's own). Not used for relevance (`DataflowFacts` still takes every candidate).
- **Tests:** `CallbackRtaSpec`; SWAT's `swat-benchmarks/sa-soundness/callback-*`.

Exceptions without a phantom guard (casts, null dereferences, exceptions thrown by library calls,
Errors) are modelled as pseudo exception types (`PseudoExceptions`, see `INTER_PROCEDURAL.md`):
extra EXCEPTION edges and `uncaught[?...]` escapes for backward marking only. The walk never
follows them; after such an exception SWAT's walk is lost until it finds the graph again at a
later branch by key (resync, see the branch keys below).

**Relevance and loop summarization (merged into `master` 2026-10-27, tag `v0.2.0`).** Nodes carry data-flow facts (`DataflowFacts`: which abstract locations each
statement writes and reads, call arguments, terminators such as `System.exit` and
`Verifier.assume`). SWAT uses them to compute which branches are irrelevant to the targets (a
static slice) and stops flipping those. Loop summarization lives in SWAT's executor
(`symbolic/summary`); it uses the relevance analysis to decide whether a summarized loop's other
effects can matter (`Relevance.summary_ok`), so it needs these facts too.
Limitations of the facts: all library state is one location `g:lib` (a finer split, by type
family or by allocation site with an escape check, belongs in `DataflowFacts`; see SWAT's
swat-benchmarks/RESULTS.md, relevance "Open"; hand-written library facts split it by family, see
"Hand-written facts"), fields are by declaring class, name and type (no points-to analysis, see
`FieldLocations`).

## Instrumentation scope (`ApplicationScope`, `--instrumented-include/-exclude`)

Without these options the whole classpath is application code (expanded), the JDK library. The
walk needs the graph to expand exactly what SWAT's executor instruments, so the options give the
executor's scope and the rest of the classpath becomes library code, like the JDK.

- **CLI contract (SWAT's drivers pass it, `svcomp/InstrumentationScope.py`):**
  `--instrumented-include <list>` and `--instrumented-exclude <list>`, each the executor's *effective* `instrumentation.includePackages`
  / `excludePackages` array (after its `-D`, config-file and default lookup) joined with `:`,
  slash-separated prefixes, exactly as `Config.readList` splits them (`split(":")`, so `""` is
  `[""]`, which matches like an empty list). The scope is on iff either option is given; a missing
  one is an empty list. The classpath must be the one the executor runs (the prepared one), with
  every jar: trimming jars hides callbacks. A consumer that passes the scope must reject the graph
  (no SA) if its metadata has a non-empty `libraryAsyncEntries` (library classes that may run
  code outside main's call tree; same as a matching call site in `SAGraph.async_entry_sites`).
- **The rule:** `ApplicationScope.instrumented` ports `Util.shouldInstrument` (longest `startsWith`
  prefix wins, a tie goes to exclude, no includes = everything not excluded; without its two
  SWAT special cases). Change both together (the spec's prefix table).
- **Kept as application (pulled in, may desync, which is sound):** the carve-outs
  `org/sosy_lab/sv_benchmarks/`, `de/uzl/its/swat/annotations/`, `de/uzl/its/sinkcheck/` (modelled
  by name); hazards, which library code must not be: a class naming `java/lang/AssertionError`, a
  reflective call (`isReflectiveCall`), an `invokedynamic` other than lambda or concatenation, a
  `@Target` method; any class naming (CONSTANT_Class) an application class, transitively; the
  entry class. Scan with ASM over every class on the classpath, first definition wins.
- **Library classes on the classpath** (`Result.isClasspathLibrary`): Main splits each entry into
  an application and a library `FilteredInputLocation` (SootUp takes the SourceType per location),
  so every `isApplicationClass()` agrees. Their fields are `g:lib` (`FieldLocations`), their static
  initializers do what a heap library call does (`DataflowFacts.clinitEffects`) and a statement
  that may run one is a library call site (`ClinitTargets.triggersClasspathLibrary`); their
  constructors get callback effects even with value arguments. The JDK is unchanged.
- **Metadata:** `scope` (`include`, `exclude`, `application`, `library`, `pulledInCount`, the first
  50 `pulledIn` with the reason, `asyncLibraryClasses`) and `libraryAsyncEntries`.
- **Tests:** `ApplicationScopeSpec` (its prefix table is SWAT's `InstrumentationScopeSpec`'s);
  SWAT's `swat-benchmarks/sa-soundness/scope-*` exercise it end to end.
- **Not handled:** nested jars (Spring Boot `BOOT-INF/lib`); classes only loaded by name from
  non-class resources (the JDK assumption, now also for third-party code).

## Prepared classes

SWAT's driver can run the extractor on *prepared classes*: SWAT's semantic rewrites (no-cache,
reference equality, SV-COMP; SWAT's `de.uzl.its.swat.prepare.Prepare`) applied ahead of time, so
that the graph, keys, site facts and loop facts describe exactly the code the executor runs.
Prepared classes carry the invisible annotation `Lde/uzl/its/swat/Prepared;`. The extractor must
also keep working on unprepared classes (SWAT's fallback when preparation fails).

- **What the extractor sees:** calls into SWAT's classes, which are not on its classpath. Each is a
  leaf library call; `staticcheck.SwatHelpers` says what it stands for: SWAT's
  `Verifier.nondetX(J)` (input) and `assume(Z)` (terminator), `SystemExit` (`System.exit`,
  `Runtime.exit/halt`), `Intrinsics.liftValue` (identity), `UtilInstrumented.refEquals` and
  `intern`, and bookkeeping without effect (`Witness.recordValue/recordThrow`,
  `RefIdentity.markDeInterned`). Also `new String(literal)` and `new Integer(..)` etc. in place of
  literals and `valueOf`, `ObjectFactory.createObject()` in place of `nondetObject`, and SWAT's
  `Socket` mock (an ordinary library class).
- **Where they are modelled:** `DataflowFacts` (inputs, terminators, no effects), callback call
  sites (`DataflowFacts.modelledNoCallback` via `NoCallbackModel`: the helpers, except the exits,
  and pure library calls are not), `PseudoExceptions` (the helpers SWAT adds throw nothing), the pre-check's site facts
  (`ExceptionFreedomCheck` models the helpers like the SV-COMP `Verifier`, so the world stays
  closed; `Runtime.exit/halt` stay unmodelled as in the original), and `BranchKeys` (an `if` on a
  `refEquals` result has the signature `==ref`/`!=ref`). Change `SwatHelpers` with SWAT's rewrites.
- **The lockstep invariant holds without special cases:** the `IFEQ`/`IFNE` after `refEquals` is
  the branch the executor reports for the original `IF_ACMP*` (same kind, same ordinal); the
  inserted `dup`s and helper calls add no branch. On 64 sampled tasks the prepared graphs have the
  same branches, branch keys, assertion points, runtime-exception points and terminators as the
  original ones; only call nodes are added.
- **Special cases that only matter for unprepared classes** (dead on prepared ones, kept for the
  fallback): `Verifier.nondetObject` dispatched on the factory and keyed as `createObject`
  (`ReceiverTypeResolver`, `BranchKeys`, `DataflowFacts`); the `IF_ACMP*` signature in
  `BranchKeys`; the SV-COMP `Verifier` and `System.exit`/`Runtime.exit/halt` in `DataflowFacts`.
- **The property pre-check proper** runs on the original classes in SWAT; on prepared ones it gives
  the same result. `scripts/regression_sweep.py --prepare <symbolic-executor.jar>` sweeps the
  benchmarks on prepared classes.

## Property pre-check (`staticcheck`)

`de.uzl.its.cfg.staticcheck.ExceptionFreedomCheck` is a separate entry point: a conservative ASM pass
over the whole task classpath, from `Main.main`, that proves or fails to prove `exception_free`
(no-runtime-exception) and `assertion_free` (valid-assert). It builds no SootUp view (about 0.2 s
instead of the extractor's 5 s start-up) and does not use the graph. It moved here from SWAT's
executor (issue SWAT-project/SWAT#93).

```bash
./gradlew precheckJar     # build/libs/cfg-extractor-precheck.jar: staticcheck and ASM only
java -cp build/libs/cfg-extractor-precheck.jar de.uzl.its.cfg.staticcheck.ExceptionFreedomCheck <classpath...>
```

- **Output:** one JSON line: `tool`, `version` (git describe at build time), `exception_free`,
  `reason`, `assertion_free`, `assertion_reason`. SWAT reads it in `svcomp/PropertyPreCheck.py`;
  keep the fields stable.
- **A proof is a SAFE verdict without exploring, and skips all of SWAT's downgrades,** so a wrong
  proof is a false SAFE. Everything the check cannot prove must stay "not proven": closed world
  (application code, the modelled `Verifier`, `JdkModel`'s whitelist), no reflection or
  `invokedynamic` beyond string concatenation, platform-package classes on the classpath fail.
  Do not port it onto SootUp (dispatch, exceptional flow and local types are too loose for a proof).
- **Values** (`AbsValue`, `FactInterpreter`, `RangeFrame`): nullness, exact and static types,
  enum ordinals, constants, and (since 2026-11-23) int ranges and minimum array lengths. Ranges are
  wrap-around safe (a result that may overflow is unknown), refined by int comparisons on each edge
  of a branch (`RangeFrame.initJumpTarget`: the compared local, if the stack value still is it), and
  widened to the method's constants after a frame changed three times; facts joined across methods
  (fields, parameters, returns) widen to the full range after three changes. So an index or divisor
  behind a clamp or a loop bound, `x % n` of a masked value, or `new int[n]` with a clamped `n` are
  proven; relations between values (an index below another array's length) are not. Every new
  kind of fact needs counterexamples in `ExceptionFreedomCheckSpec` ("may throw despite ranges").
- **Site facts:** `ExceptionFreedomCheck.siteFacts` (`--sites` on the command line) says per
  instruction whether it can raise a RuntimeException, for the graph (`SiteFacts`): guards by
  their exact branch key, statement sites by method, line and kind. Under a closed world the
  methods reachable from `Main.main` use the check's facts; everything else only what the method
  shows itself, which holds in any world. A site wrongly named safe lets SWAT prune a violation.
- **Tests:** `./gradlew test` runs `ExceptionFreedomCheckSpec` (Spock): the counterexamples from
  the adversarial reviews, which must never be proven. Add every new counterexample there.
  `SiteFactsSpec` covers the site facts.
- **Release gate:** `scripts/precheck_gate.py --jar build/libs/cfg-extractor-precheck.jar` runs it
  over sv-benchmarks and fails on any proof that contradicts an expected verdict. It must pass
  with 0 contradictions before a release.
- **Releases:** SWAT ships the jar in its SV-COMP archive, built in CI at the tag named in
  `SWAT/cfg-extraction.ref`. To release: pass the gate, tag, push the tag, then move the ref.
  `v0.1.0` is the pre-check alone; `v0.2.0` adds the data-flow facts for SWAT's relevance analysis
  (same pre-check); `v0.3.0` (2026-11-13) adds the loop facts library (`loops`, with call sites
  and class-file annotations), prepared-class support, hand-written facts (`facts`) and the pre-check's
  `@Target`; `v0.3.1` (2026-11-17): a constructor defines the object it initializes (data-flow
  facts); `v0.3.2` (2026-11-27): loop summaries with `&&` / `||` conditions and locals declared
  inside a side, and the pre-check's int ranges (refined by branches) and minimum array lengths;
  `v0.3.3` (2026-12-04): locals of reused slots split and typed (`LocalSplitter`,
  `LocalTypeAssigner`), and `TaintCheck` lets merged values leave their method (only library calls
  stop a summary); `v0.3.4` (2026-12-07): field locations by declaring class (`FieldLocations`).
  The gate needs PyYAML.
- **License:** MIT (`LICENSE`); both jars carry it (`META-INF/LICENSE`, in the fat jar
  `META-INF/LICENSE-cfg-extraction`). The repository is public, so SWAT's CI checks it out
  without a token.
- **Bundled dependencies:** both jars list what they bundle in `META-INF/swat-third-party.json`
  (`precheckComponentList`, `fatJarComponentList`: license and URL from each POM), from which
  SWAT writes the archive's THIRD-PARTY-LICENSES.md; an unmapped license fails its packaging.
  Since the fat jar is redistributed, no dependency may be GPL: graph4j (GPL, from
  `sootup.callgraph`, only used by its `GraphBasedCallGraph`) is excluded, and
  `sootup.analysis.interprocedural` (heros, functionaljava) is not a dependency since nothing uses
  it. Check the list (`unzip -p build/libs/cfg-extractor-1.0-SNAPSHOT-all.jar
  META-INF/swat-third-party.json`) after adding or upgrading a dependency.

## Loop facts (`loops`)

`de.uzl.its.cfg.loops` holds the loop analyses SWAT's executor uses: `LoopHeads` (the loop heads
and the locals defined there, for loop-state matching) and `LoopSummaries` with `BodyAnalysis` and
`TaintCheck` (diamonds and counting loops the executor merges into formulas). They moved here from
the executor on 2026-11-04. ASM only, no SootUp, no other dependency. A diamond's condition may use
`&&`/`||` (a chain of nested diamonds), and lists its scratch locals (written by a side, no int at
the join, e.g. declared inside it), which the executor leaves out of the merge (2026-11-23).

- **Two consumers, one implementation.** `Main` writes `loop_facts.json` (`LoopFactsJson`) into the
  output directory before building the SootUp view (`--no-loop-facts` skips it), and SWAT's
  executor bundles `build/libs/cfg-extractor-loops.jar` (`./gradlew loopsJar`: these classes
  only) to read the file and to compute the facts of methods the file lacks. A change here changes
  both after a rebuild of the executor (SWAT's `cfgLoopsJar` task rebuilds the jar when these
  sources change).
- **Facts in the class files** (since 2026-11-11): with `--annotate-loop-facts <dir>:...` the
  extractor also writes each method's facts into the class files of those directories, in place,
  as an invisible method annotation `@de.uzl.its.swat.facts.LoopFacts(version, hash, facts)`
  (`LoopFactsAnnotations`; `facts` is the method's file entry in chunks). SWAT passes its prepared
  copies, never the task's own classes, and its executor prefers the annotation to the file. The
  annotation name is in SWAT's namespace so that the executor's shadow jar does not relocate it.
- **Facts are keyed by code, not by name alone.** Each method's entry has `LoopFacts.hash`, over its
  real instructions; the executor ignores facts whose hash differs. Bump `LoopFacts.VERSION` when
  the meaning or the format of the facts changes.
- **Heads hash live locals only** (`LoopHeads.liveIn`, since `VERSION` 2): a local dead at the head
  is left out; liveness follows the analyzer's control flow, exception edges included.
- **Call sites** (`LoopHeads.callSites`, `"calls"`, since `VERSION` 3): the calls (not into the
  JDK, not in constructors) whose operand stack holds only the call's receiver and arguments, by
  their ordinal among the method's method-call instructions, with the locals live after the call
  (normal and exceptional edges). The executor records them at the call, so that a head in a
  callee is hashed with its callers' frames (SWAT's `LoopStateMatcher`).
- **Positions.** Jumps are named by their ordinal among the method's jump instructions, labels by
  the number of real instructions before them (`Positions`), so that the facts do not depend on
  how the class was read (frames, debug info). Join ids are unique per method.
- **TaintCheck is the fast path of a run-time check.** The executor keeps merged values symbolic
  in the heap, in arrays (indices and sizes too) and across application calls and returns; only
  the library calls it ignores drop them, and SWAT's `Merger` undoes a summary for the execution
  in which a merged value reaches one (`Merger.concretized`, `Verifier.assume`), in whatever
  method that happens. `TaintCheck` only spares the executor the merges that would be undone
  anyway: a merged value passed to library code in its own method (also through application
  calls, lambdas, multi-dimensional allocations). If the executor starts dropping values
  elsewhere without a trace, `Merger` must report that place, or summaries become unsound.
- **Tests:** `./gradlew test --tests 'de.uzl.its.cfg.loops.*'`. `LoopFactsSpec` checks the
  round trip through the file and that facts and hash do not depend on how a class was read.

## Hand-written facts (`facts`, `--user-facts`)

SWAT's user facts (since 2026-11-13 also in the extractor): annotations of SWAT's annotations
module in the program's class files, and library facts in a stub file. Read only with
`--user-facts` (`facts/UserFacts.read`, ASM, prepared or original classes alike), which SWAT passes
only with its own `--user-facts`, never for SV-COMP. Without the option nothing here changes the
graph.

- **`@Target`** (method): its entry node is an assertion point. The property pre-check reads it
  too (`ExceptionFreedomCheck.assertionCreation`: a reachable `@Target` method is not
  assertion-free), with or without the option. SWAT's prepared classes start the method with a call
  to `UserFacts.target` (an unmodelled SWAT helper: open world for the pre-check), and keep its
  code.
- **`@Irrelevant`** (class, method, constructor) and **`Swat.beginIrrelevant/endIrrelevant`**
  regions (the instructions from the begin call to the end call in bytecode order, or to the end
  of the method without one, as the executor applies them): their nodes get `userFact`, named as
  SWAT's executor names the fact; a node on a line that also has instructions outside the region
  gets `userFactNear` (checked, never applied). SWAT's relevance analysis checks and uses them
  (SWAT's CLAUDE.md). A `@Target` also counts where it is reached through a callback or a static
  initializer (`ClinitTargets`), and jars' annotations are read too.
- **`Swat.summary()`** (or `UserFacts.summary(String)` in prepared classes): the `if` on its result
  gets `deadSide` (the edge type of the loop's side, which never runs while SWAT runs with user
  facts) and `summaryFact`. SWAT replaces that edge's target by a dead end. The branch stays, so
  the lockstep walk is unchanged.
- **`@NotCalledBack`** (method): left out of `CallbackTargets.candidates`, so it neither makes
  library calls assertion points nor adds callback effects.
- **Library facts** (`facts/LibraryFacts`): `swat-library-facts.txt` at the root of a classpath
  directory (Prepare copies it), one library method per line with `reads=`/`writes=` families,
  `arrays`, `nocallback`, `pure`. `DataflowFacts`: a call with facts reads and writes
  `g:lib:<family>` (writes are read too: a may-write), its arguments flow into its result, and
  unless `nocallback` it gets the callbacks' effects; every other library call, and every library
  constructor, reads and writes `g:lib` and every family. `NoCallbackModel` clears a call with
  `nocallback`. A malformed line rejects the file (the extraction fails, SWAT runs without SA).
- **Metadata:** `userFacts` lists the facts read and the library entries used (SWAT counts those,
  and `@NotCalledBack`, as assumptions of a SAFE verdict).
- **Not done** (2026-11-13, see SWAT's RESULTS.md): aliasing facts (locations have no object
  identity to refine), dispatch facts, exception facts (`@NoThrow`), hidden entry points, input
  domains, loop invariants.
- **Tests:** `facts/UserFactsSpec` (the stub format, the annotation reader); end to end SWAT's
  swat-benchmarks `extractor-facts`.

## Sinks (`sinks`, `--sinks`)

SWAT's sink checks (2026-12): calls to listed library methods (command, SQL, path, URL, HTML,
header and expression-language injection) are
target points, and SWAT's executor inserts a check before each one (its `SinkTransformer`, oracle
`de.uzl.its.sinkcheck.SinkChecks`, SWAT's CLAUDE.md "Sink checks"). Without `--sinks` nothing here
changes the graph (sweep identical).

- **The list** (`sinks/SinkList`, JDK only, bundled in `cfg-extractor-loops.jar` so the executor
  reads the same list): `owner.name(desc)` or `owner.name(*)`, a check (`path`, `subpath`,
  `command`, `sql`, `url`, `html`, `header`, `el`, `canary`; `SinkList.Kind`, predicates in SWAT's
  `SinkChecks`) and argument indices or `*`; `@canary <text>` (default `PWN`), `@default` (the
  default list too). `checks(owner, name, desc)` gives one check per listed argument of a checkable
  type (`String`, `String[]`, `List` for commands); none means not a sink call; several lines may
  name one method for different arguments (`File(String,String)`: `path` on the parent, `subpath`
  on the child, which Java joins to the parent even when absolute). `--sinks default` is
  `DEFAULT_TEXT`: Runtime.exec, ProcessBuilder; File/FileInputStream/.../Paths.get/Path.resolve and
  the servlet dispatchers and resource lookups (`getRequestDispatcher`, `getResource*`,
  `getRealPath`); JDBC Statement/PreparedStatement/CallableStatement/Connection; URLs (`URL`, `URI`,
  okhttp `HttpUrl`/`Request.Builder`, httpclient request constructors, `sendRedirect`); response
  writers (`PrintWriter.print/println/write(String)`, `ServletOutputStream`, `JspWriter`,
  `sendError`; find-sec-bugs' xss-servlet/xss-jsp); response headers and cookies (find-sec-bugs'
  response-splitting); expression parsers (SpEL `ExpressionParser`/`SpelExpressionParser`, OGNL,
  `javax.el`/`jakarta.el` `ExpressionFactory`). javax and jakarta, and the subinterfaces and
  wrappers that javac may name (`HttpServletRequest`, `...Wrapper`). Not listed: loggers (log
  injection would fire on every symbolic log message of a library), `java.io.Writer` (pieces of a
  page). Later (taint or state oracles, not string checks): XML parser factories, deserialization
  (`ObjectInputStream.readObject`, XStream, Yaml). Zip slip is not a `path` check: `new File(dir,
  name)` runs before the fixes' guards (the Vul4J drivers use a containment oracle instead).
- **Matching is by the bytecode-named method** (the invoke expression's signature, before
  `ReceiverTypeResolver`), exactly as the executor's ASM rewrite matches it (`SinkCalls`). Such a
  call site is in `sinkPointIds` and `assertionPointIds`; so is a lambda/method-reference
  `invokedynamic` whose implementation handle is a listed sink (SWAT's prepared classes route it
  through a bridge with the check, so this fires only for classes seen unprepared, e.g. jars), and
  then every library call is an assertion point too (`sinkMethodRefs`, as for a callback).
  `ClinitTargets` takes the target predicate (`ClinitTargets(view, entry, isTarget)`): sink calls
  in static initializers and callbacks count like an `AssertionError` allocation.
- **`unlistedSinkOverrides`**: application calls (whole application, clinits and callbacks
  included) naming an owner that is not listed but is a subtype or supertype of a listed owner
  with the same name and descriptor (an inherited or implemented sink, e.g. a JDBC driver class),
  and LambdaMetafactory method references whose handle names such an owner (`st::executeQuery`
  typed with a driver class; javac names the declaring class, so an inherited sink is listed).
  The executor does not check those; SWAT refuses SAFE when the list is non-empty.
- **In prepared classes** the check (`SinkChecks.x` before the call) is application code (SWAT's
  `Prepare` adds it as an extra classpath entry; `ApplicationScope` carve-out
  `de/uzl/its/sinkcheck/`), so its `new AssertionError` is an ordinary assertion point; the raw
  call is marked as well (harmless), which keeps jars and the unprepared fallback sound.
- **`sinkPointIds` are the sinks' targets alone** (SWAT's `no-injection.prp`, whose violations are
  the checks' only): the sink calls and sink method references, the AssertionError allocations in
  the oracle class (`SinkList.ORACLE_CLASS`, prepared classes), incomplete nodes, the triggers of
  static initializers and, if a callback may reach a sink (`callbacksReachingSink`) or a sink
  method reference exists, every library call that may call back. The clinit and callback closure
  is `ClinitTargets.forSinks`: sink calls and the oracle's AssertionErrors only, no `@Target`, not
  the program's own asserts. Its predicate is narrower than the assert one, so the callbacks RTA
  drops for it are among `callbacksDroppedByRta`. `assertionPointIds` stays the union.
- **Metadata** (only with `--sinks`): `sinks` (`source`, `digest`, `count`), `sinkPointIds`,
  `unlistedSinkOverrides`, `sinkMethodRefs`, `callbacksReachingSink`.
- **Not done:** sinks called from library code are out of scope by definition; reflective calls
  of sinks are incomplete calls as before.
- **Tests:** `sinks/SinkListSpec`, `extractor/SinkTargetsSpec`; end to end SWAT's swat-benchmarks
  `sinks`.

## SootUp traps

- **Only renaming body interceptors.** The graph must match the bytecode statement for statement,
  and SootUp's default interceptors reshape Jimple (fold constant branches, aggregate, propagate,
  remove dead code). Application bodies get only the `LocalSplitter` (one local per web of a
  slot's definitions and uses) and our `LocalTypeAssigner` (the types SootUp's type inference finds,
  run on a copy of the body so that its cast statements stay out: `extractor.LocalTypeAssigner`).
  Without them, a variable in a reused slot shares the earlier variable's local and type, which hid
  array writes, call targets and division guards (`LocalTypesSpec`, swat-benchmarks
  `*-reused-slot`). The JDK bodies get none.
- **`TypeHierarchy.isSubtype(a, b)` takes the supertype first**, and it is strict (no reflexive
  case). Use `ReceiverTypeResolver.isSubtypeOf`, or check equality separately.
- **`Stmt` has no structural equality.** Maps keyed by `Stmt` work by identity, which is what you
  want: a method can contain several identical-looking statements. Never look nodes up by
  statement text.
- **javac reuses local variable slots.** The `LocalSplitter` gives the variables of a reused slot
  locals of their own, but a local can still have several definitions, so a union over all of
  them can mislead. Filter by type or use the definitions that actually reach the use.
- `exceptionalSuccessors()` returns an unordered map; handler order is lost.
- **Never call `view.getClasses()`, and never `getClass` on every type a hierarchy query returns.**
  In SootUp 3.0.1 `getClasses()` converts every class of every input location, the JDK's ~27,000
  included (2-3 s and over 1 GB per run), and so does `ViewTypeHierarchy`'s first query. Main's view
  is an `ExtractorView`: its hierarchy reads the JDK's class headers only (`JdkHeaders`, kept in a
  file per JDK in `java.io.tmpdir`, `-Dcfg.jdkHeaderCache=<dir>|off`), and converts a JDK class
  when asked for it. Use `ExtractorView.classpathClasses(view)` for "all application classes" and
  `ExtractorView.isApplicationClass(view, type)` instead of `view.getClass(type).map(isApplicationClass)`
  (`subtypesOf(java.lang.Object)` is the whole JDK). Both fall back to the plain lookups on any
  other view.
- **Whole-program walks are shared.** `DataflowFacts.transitiveEffects` caches each method's part of
  a walk (`Step`) and each walk by its starts, `ClinitTargets.possibleCallees` its result per
  signature and call kind; the callback candidates are computed once. The walks only depend on the view, so
  this changes no fact (sweep: identical graphs), but a new input to a walk must be part of the key.
- **Large location sets are written once** (`LocationSets`, `dataflowFacts` version 2): the sets
  `DataflowFacts.sharedSets()` names (callbacks, transitive walks, static initializers; field
  locations resolved as on the nodes) go to `metadata.locationSets`, factored by what they share,
  and a dataflow list refers to those it holds as `@<name>`. A list is a set: its locations and
  those of the sets it refers to, in no order (nothing reads the order of a list); expanded, it
  holds exactly the locations of version 1. `-ea` checks every list; `-Dcfg.locationSets=off`
  writes version 1. A new kind of large set added to many lists belongs in `sharedSets()`;
  a reader of the graph must expand the references (SWAT's `SAGraph.expand_locations`,
  `scripts/regression_sweep.py` `expand_location_sets`) or handle them (SWAT's `Relevance`).
- The JDK is in the view only so types resolve. Only application classes are expanded, which
  mirrors SWAT's instrumentation scope (`instrumentation.excludePackages` in
  `../SWAT/targets/sv-comp/sv-comp.cfg`).

## Conventions

- Gson serializes the model classes reflectively. A new field shows up in the JSON automatically,
  and `null` fields are left out.
- When you add a synthetic node or edge type, also add it to `visualize/graphviz_render.py`, which
  styles nodes by `stmtType` and edges by `type`.
