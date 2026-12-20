package de.uzl.its.cfg;

import de.uzl.its.cfg.analyzer.CFGMetadataExtractor;
import de.uzl.its.cfg.extractor.CFGExtractor;
import de.uzl.its.cfg.extractor.IntraProceduralCFGExtractor;
import de.uzl.its.cfg.extractor.InterProceduralCFGExtractor;
import de.uzl.its.cfg.extractor.LocalTypeAssigner;
import de.uzl.its.cfg.extractor.NoCallbackModel;
import de.uzl.its.cfg.model.ControlFlowGraph;
import de.uzl.its.cfg.serializer.CFGJsonSerializer;
import de.uzl.its.cfg.serializer.MetadataJsonSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sootup.core.inputlocation.AnalysisInputLocation;
import sootup.core.interceptor.BodyInterceptor;
import sootup.core.model.SootMethod;
import sootup.core.model.SourceType;
import sootup.core.util.PathUtils;
import sootup.java.bytecode.frontend.inputlocation.PathBasedAnalysisInputLocation;
import sootup.java.bytecode.frontend.inputlocation.JrtFileSystemAnalysisInputLocation;
import sootup.java.core.JavaIdentifierFactory;
import sootup.java.core.JavaSootClass;
import sootup.java.core.types.JavaClassType;
import sootup.java.core.views.JavaView;
import sootup.interceptors.LocalSplitter;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Main entry point for CFG extraction.
 *
 * Usage:
 *   java -jar cfg-extractor.jar <input-path> <output-dir> [entry-class] [entry-method] [analysis-type]
 *
 * Example:
 *   java -jar cfg-extractor.jar target/ output/ Main main intra
 *   java -jar cfg-extractor.jar target/ output/ Main main inter
 *   java -jar cfg-extractor.jar target/ output/ Drive 'drive(Ljava/lang/String;)V' inter
 */
public class Main {

    private static final Logger logger = LoggerFactory.getLogger(Main.class);

    /** See InterProceduralCFGExtractor.setCallbackTargets; off with --no-callback-targets. */
    private static boolean callbackTargets = true;

    /** See RaiseSites: which sites cannot raise a RuntimeException; off with --no-site-facts. */
    private static boolean siteFacts = true;

    /**
     * Whether the callback rule counts only callbacks into objects the program may create
     * (InstantiatedTypes, a rapid type analysis from a main entry): on by default, off with
     * {@code --no-callback-rta}.
     */
    static final boolean CALLBACK_RTA_DEFAULT = true;
    private static boolean callbackRta = CALLBACK_RTA_DEFAULT;

    /** --callback-rta-roots: further roots of that analysis ({@code Class.name} or {@code Class.name(desc)}, comma-separated). */
    private static String callbackRtaRoots = null;

    /** --sinks: the sink list ({@code default} or a file, de.uzl.its.cfg.sinks.SinkList), or null. */
    private static de.uzl.its.cfg.sinks.SinkList sinks = null;

    /** --no-loop-facts: write no loop facts. */
    private static boolean noLoopFacts = false;

    /** --annotate-loop-facts: directories whose class files get the loop facts, or null. */
    private static String annotateDirs = null;

    /** Options without a value. */
    static final java.util.Set<String> FLAGS = java.util.Set.of(
            "--no-callback-targets", "--no-site-facts", "--no-loop-facts", "--user-facts", "--callback-rta",
            "--no-callback-rta");

    /** Options with a value, given as {@code --option value} or {@code --option=value}. */
    static final java.util.Set<String> VALUE_OPTIONS = java.util.Set.of("--annotate-loop-facts",
            "--instrumented-include", "--instrumented-exclude", "--callback-rta-roots", "--sinks");

    /** The command line split into flags, option values and positional arguments. */
    record Options(java.util.Set<String> flags, Map<String, String> values, List<String> positional) {

        boolean has(String flag) {
            return flags.contains(flag);
        }

        String value(String option) {
            return values.get(option);
        }
    }

    /**
     * Splits the command line. Options may come anywhere; the rest are positional. An unknown
     * option is ignored with a warning (as before: every {@code --} argument was dropped), an
     * option value missing at the end is an error.
     */
    static Options parseOptions(String[] args) {
        java.util.Set<String> flags = new java.util.HashSet<>();
        Map<String, String> values = new java.util.HashMap<>();
        List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) {
                positional.add(arg);
                continue;
            }
            int eq = arg.indexOf('=');
            String name = eq >= 0 ? arg.substring(0, eq) : arg;
            if (VALUE_OPTIONS.contains(name)) {
                if (eq >= 0) {
                    values.put(name, arg.substring(eq + 1));
                } else if (i + 1 < args.length) {
                    values.put(name, args[++i]);
                } else {
                    throw new IllegalArgumentException("Option " + name + " needs a value");
                }
            } else if (FLAGS.contains(arg)) {
                flags.add(arg);
            } else {
                logger.warn("Ignoring unknown option {}", arg);
            }
        }
        return new Options(flags, values, positional);
    }

    public static void main(String[] args) {
        Options options;
        try {
            options = parseOptions(args);
        } catch (IllegalArgumentException e) {
            System.out.println(e.getMessage());
            printUsage();
            System.exit(1);
            return;
        }
        callbackTargets = !options.has("--no-callback-targets");
        callbackRta = options.has("--no-callback-rta") ? false : options.has("--callback-rta") || CALLBACK_RTA_DEFAULT;
        callbackRtaRoots = options.value("--callback-rta-roots");
        siteFacts = !options.has("--no-site-facts");
        noLoopFacts = options.has("--no-loop-facts");
        annotateDirs = options.value("--annotate-loop-facts");
        boolean userFacts = options.has("--user-facts");
        sinks = null;
        if (options.value("--sinks") != null) {
            try {
                sinks = de.uzl.its.cfg.sinks.SinkList.load(options.value("--sinks"));
            } catch (IOException | IllegalArgumentException e) {
                System.out.println("--sinks: " + e.getMessage());
                System.exit(1);
                return;
            }
        }
        String include = options.value("--instrumented-include");
        String exclude = options.value("--instrumented-exclude");
        ApplicationScope scope = include == null && exclude == null ? null
                : new ApplicationScope(ApplicationScope.parseList(include), ApplicationScope.parseList(exclude));
        ApplicationScope.install(null);
        args = options.positional().toArray(String[]::new);
        if (args.length < 2) {
            printUsage();
            System.exit(1);
        }

        String inputPath = args[0];
        String outputDir = args[1];
        String entryClassName = args.length > 2 ? args[2] : "Main";
        String entryMethodName = args.length > 3 ? args[3] : "main";
        String analysisType = args.length > 4 ? args[4] : "intra";

        logger.info("Starting CFG extraction");
        logger.info("Input path: {}", inputPath);
        logger.info("Output directory: {}", outputDir);
        logger.info("Entry class: {}", entryClassName);
        logger.info("Entry method: {}", entryMethodName);
        logger.info("Analysis type: {}", analysisType);

        try {
            // Create output directory if it doesn't exist
            Path outputPath = Paths.get(outputDir);
            Files.createDirectories(outputPath);

            // The loop facts first: they need no SootUp view and SWAT's executor can use them
            // even if the graph is not done in time
            if (!noLoopFacts) {
                writeLoopFacts(inputPath, outputPath);
                // Into the class files of these directories too (SWAT's prepared copies, never the
                // task's own classes): the executor reads them from there
                if (annotateDirs != null) {
                    annotateLoopFacts(annotateDirs);
                }
            }

            // Hand-written facts (SWAT's user facts; never for SV-COMP): annotations in the classes,
            // library facts in a stub file next to them
            if (userFacts) {
                List<Path> classpath = new java.util.ArrayList<>();
                for (String entry : inputPath.split(File.pathSeparator)) {
                    if (!entry.isEmpty()) {
                        classpath.add(Paths.get(entry));
                    }
                }
                de.uzl.its.cfg.facts.UserFacts facts = de.uzl.its.cfg.facts.UserFacts.read(classpath);
                de.uzl.its.cfg.facts.UserFacts.install(facts);
                logger.info("User facts: {}", facts.describe());
            }

            // The application set: SWAT's instrumentation scope and what the graph must keep
            // expanding; the rest of the classpath is library code (see ApplicationScope)
            if (scope != null) {
                List<Path> classpath = new java.util.ArrayList<>();
                for (String entry : inputPath.split(File.pathSeparator)) {
                    if (!entry.isEmpty()) {
                        classpath.add(Paths.get(entry));
                    }
                }
                ApplicationScope.install(scope.resolve(classpath, entryClassName));
            }

            // Run analysis
            extractCFGs(inputPath, outputPath, entryClassName, entryMethodName, analysisType);

            logger.info("CFG extraction completed successfully!");
            logger.info("Results written to: {}", outputPath.toAbsolutePath());

        } catch (Exception e) {
            logger.error("Error during CFG extraction", e);
            System.exit(1);
        }
    }

    /** The name of the loop facts file in the output directory (SWAT's driver passes it on). */
    public static final String LOOP_FACTS_FILE = "loop_facts.json";

    /** Writes the loop facts of every class on the input path (de.uzl.its.cfg.loops). */
    private static void writeLoopFacts(String inputPath, Path outputDir) {
        long start = System.nanoTime();
        try {
            int[] classes = {0};
            var methods = de.uzl.its.cfg.loops.LoopFactsMain.analyze(
                    List.of(inputPath.split(File.pathSeparator)), outputDir, classes);
            de.uzl.its.cfg.loops.LoopFactsMain.write(methods, outputDir.resolve(LOOP_FACTS_FILE));
            logger.info("Loop facts: {} classes, {} methods, {} with facts, in {} ms", classes[0], methods.size(),
                    methods.values().stream().filter(f -> !f.isEmpty()).count(), (System.nanoTime() - start) / 1_000_000);
        } catch (IOException | RuntimeException e) {
            // Not fatal: the executor computes the facts itself
            logger.warn("Could not write the loop facts: {}", e.toString());
        }
    }

    /**
     * Writes the loop facts of every class in the given directories into the class files
     * themselves (de.uzl.its.cfg.loops.LoopFactsAnnotations), in place. Not fatal on failure.
     */
    private static void annotateLoopFacts(String dirs) {
        long start = System.nanoTime();
        int[] total = new int[3];
        for (String d : dirs.split(File.pathSeparator)) {
            if (d.isEmpty()) continue;
            try {
                int[] c = de.uzl.its.cfg.loops.LoopFactsAnnotations.annotateDirectory(Paths.get(d));
                for (int k = 0; k < 3; k++) total[k] += c[k];
            } catch (IOException | RuntimeException e) {
                logger.warn("Could not annotate the loop facts in {}: {}", d, e.toString());
            }
        }
        logger.info("Loop facts annotated: {} classes, {} methods, {} with facts, in {} ms", total[0], total[1],
                total[2], (System.nanoTime() - start) / 1_000_000);
    }

    /**
     * Returns the paths to exclude when scanning {@code entryPath} for classes.
     *
     * <p>The output directory is only excluded when it is strictly nested inside the classpath
     * entry, which is the case that causes trouble. If the two are equal, or the entry sits inside
     * the output directory, excluding it would discard the very classes we were asked to analyse,
     * so nothing is ignored and the caller is warned instead.
     */
    private static Collection<Path> ignoredPathsFor(Path entryPath, Path outputDir) {
        Path ignore = outputDir.toAbsolutePath().normalize();
        if (ignore.startsWith(entryPath) && !ignore.equals(entryPath)) {
            return List.of(ignore);
        }
        if (entryPath.startsWith(ignore)) {
            logger.warn("Classpath entry {} lies inside the output directory {}; "
                    + "analysing it as-is, output artifacts may be picked up as classes",
                    entryPath, ignore);
        }
        return List.of();
    }

    /**
     * The BodyInterceptors for application bodies. The graph must contain exactly the branches,
     * calls and guarded instructions that SWAT's executor sees in the bytecode, so nothing that adds,
     * removes, moves or folds statements may run (SootUp's default set does all of these). The
     * LocalSplitter only renames: SootUp's frontend maps a local slot to one Jimple local, so the
     * variables javac puts in a reused slot, and independent assignments to one variable, would
     * share a local (and one data-flow location, and one set of receiver types). It splits such a
     * local into one per web of definitions and uses; statements, edges and positions stay the
     * same. The split locals still carry the type of the slot's first variable, which the
     * LocalTypeAssigner then replaces with the inferred one, again without touching a statement.
     */
    private static final List<BodyInterceptor> APPLICATION_BODY_INTERCEPTORS =
            List.of(new LocalSplitter(), new LocalTypeAssigner());

    private static void extractCFGs(String inputPath, Path outputDir,
            String entryClassName, String entryMethodName,
            String analysisType) throws IOException {

        // Step 1: Create SootUp View for bytecode analysis
        logger.info("Creating SootUp view for bytecode analysis...");
        // Built per classpath entry rather than via JavaClassPathAnalysisInputLocation, which
        // hardcodes an empty ignoredPaths and so would also scan the output directory. That
        // matters when the output directory is nested inside a classpath entry, as it is when a
        // target keeps logs/ next to its classes: the executor dumps instrumented copies to
        // <outputDir>/instrumented, and SootUp then opens each one only to reject it, since the
        // name declared in the bytecode cannot match the one implied by its path ("Class names do
        // not match"). Excluding the output directory skips the pointless parse and the
        // accompanying warnings, and keeps build artifacts out of the analysis scope generally.
        List<AnalysisInputLocation> inputLocations = new ArrayList<>();
        for (String entry : inputPath.split(File.pathSeparator)) {
            if (entry.isEmpty()) {
                continue;
            }
            Path entryPath = Paths.get(entry).toAbsolutePath().normalize();
            if (!Files.exists(entryPath) || !(Files.isDirectory(entryPath) || PathUtils.isArchive(entryPath))) {
                logger.warn("Skipping classpath entry (not a directory or archive): {}", entryPath);
                continue;
            }
            ApplicationScope.Result scope = ApplicationScope.current();
            if (scope == null) {
                inputLocations.add(PathBasedAnalysisInputLocation.create(entryPath, SourceType.Application,
                        APPLICATION_BODY_INTERCEPTORS, ignoredPathsFor(entryPath, outputDir)));
            } else {
                // The entry's application classes and its library classes, in classpath order
                inputLocations.add(new FilteredInputLocation(PathBasedAnalysisInputLocation.create(entryPath,
                        SourceType.Application, APPLICATION_BODY_INTERCEPTORS, ignoredPathsFor(entryPath, outputDir)),
                        scope::isApplication));
                inputLocations.add(new FilteredInputLocation(PathBasedAnalysisInputLocation.create(entryPath,
                        SourceType.Library, APPLICATION_BODY_INTERCEPTORS, ignoredPathsFor(entryPath, outputDir)),
                        name -> !scope.isApplication(name)));
            }
        }
        if (inputLocations.isEmpty()) {
            throw new IllegalArgumentException("No usable classpath entries in: " + inputPath);
        }

        // The JDK is needed so that the view's TypeHierarchy can resolve java.lang.* types.
        // Without it, anything that looks up an exception type (e.g. StmtExceptionAnalyzer)
        // fails with "The given exceptionType ... is not in type hierarchy!".
        // ExtractorView reads only the JDK classes' headers for the type hierarchy and converts a JDK
        // class when it is asked for (2-3 s and over 1 GB of heap less per run, same hierarchy).
        JrtFileSystemAnalysisInputLocation jdkInputLocation = new JrtFileSystemAnalysisInputLocation(SourceType.Library,
                List.of() /* no BodyInterceptors to prevent Jimple reshaping the code */);

        JavaView view = new ExtractorView(inputLocations, jdkInputLocation);
        logger.info("SootUp view created successfully");

        // Step 2: Get all classes in the analysis scope
        logger.info("Discovering classes...");
        JavaIdentifierFactory identifierFactory = view.getIdentifierFactory();

        // Start with the entry class
        JavaClassType entryClassType = identifierFactory.getClassType(entryClassName);
        Optional<JavaSootClass> entryClassOpt = view.getClass(entryClassType);

        if (!entryClassOpt.isPresent()) {
            logger.error("Entry class not found: {}", entryClassName);
            throw new RuntimeException("Entry class not found: " + entryClassName);
        }

        JavaSootClass entryClass = entryClassOpt.get();
        logger.info("Found entry class: {}", entryClass.getType());

        // Get the entry method
        Optional<? extends SootMethod> entryMethodOpt = entryMethod(entryClass, entryMethodName);

        if (!entryMethodOpt.isPresent()) {
            logger.error("Entry method not found: {}", entryMethodName);
            throw new RuntimeException("Entry method not found: " + entryMethodName);
        }

        SootMethod entryMethod = entryMethodOpt.get();
        logger.info("Entry method: {}", entryMethod.getSignature());
        // Output files are named by the method name alone, also for an entry given as name(desc).
        entryMethodName = entryMethod.getName();

        // Step 3: Choose extractor based on analysis type
        CFGExtractor extractor;
        CFGJsonSerializer serializer = new CFGJsonSerializer();

        if (analysisType.equalsIgnoreCase("inter")) {
            // Inter-procedural analysis: create single CFG with all reachable methods
            logger.info("Using inter-procedural analysis");
            InterProceduralCFGExtractor interExtractor = new InterProceduralCFGExtractor(view,
                    Collections.singletonList(entryMethod));
            interExtractor.setCallbackTargets(callbackTargets);
            if (sinks != null) {
                logger.info("Sinks: {}", sinks.describe());
                interExtractor.setSinks(sinks);
            }
            List<Path> scanned = new java.util.ArrayList<>();
            for (String entry : inputPath.split(java.io.File.pathSeparator)) {
                if (!entry.isEmpty()) {
                    scanned.add(Paths.get(entry));
                }
            }
            interExtractor.setNoCallbackModel(new NoCallbackModel(NoCallbackModel.mayReplacePrintStreams(scanned)));
            if (callbackTargets && callbackRta) {
                interExtractor.setCallbackRta(true, rtaRoots(view, callbackRtaRoots),
                        InterProceduralCFGExtractor.namesInResources(scanned));
            }
            if (siteFacts) {
                List<Path> classpath = new java.util.ArrayList<>();
                for (String entry : inputPath.split(java.io.File.pathSeparator)) {
                    if (!entry.isEmpty()) {
                        classpath.add(Paths.get(entry));
                    }
                }
                de.uzl.its.cfg.staticcheck.SiteFacts facts = de.uzl.its.cfg.staticcheck.ExceptionFreedomCheck.siteFacts(classpath);
                logger.info("Site facts: {} world", facts.world);
                interExtractor.setSiteFacts(facts);
            }

            // Extract single inter-procedural CFG
            ControlFlowGraph cfg = interExtractor.extractCFG(entryMethod, view);

            String filename = String.format("%s_%s_interprocedural.json",
                    entryClass.getType().getClassName(),
                    entryMethodName.replace("<", "").replace(">", ""));

            Path outputFile = outputDir.resolve(filename);
            serializer.serialize(cfg, outputFile);

            logger.info("Saved inter-procedural CFG to: {}", outputFile.getFileName());
            logger.info("Processed {} methods total", cfg.getMetadata().get("methodCount"));

            // Extract and save metadata from the CFG
            CFGMetadataExtractor metadataExtractor = new CFGMetadataExtractor();
            Map<String, Object> metadata = metadataExtractor.extractMetadata(cfg,
                    interExtractor.getMethodPrefixBlacklist());

            // Log statistics to console
            metadataExtractor.logStatistics(metadata);

            String metadataFilename = String.format("%s_%s_metadata.json",
                    entryClass.getType().getClassName(),
                    entryMethodName.replace("<", "").replace(">", ""));
            Path metadataFile = outputDir.resolve(metadataFilename);

            MetadataJsonSerializer metadataSerializer = new MetadataJsonSerializer();
            metadataSerializer.serialize(metadata, metadataFile);

            logger.info("Saved metadata to: {}", metadataFile.getFileName());

        } else {
            // Intra-procedural analysis: separate CFG for each method
            logger.info("Using intra-procedural analysis");
            extractor = new IntraProceduralCFGExtractor();

            int methodCount = 0;
            for (SootMethod method : entryClass.getMethods()) {
                try {
                    logger.info("Processing method: {}", method.getSignature());

                    ControlFlowGraph cfg = extractor.extractCFG(method, view);

                    // Generate output filename
                    String methodName = method.getName();
                    String safeMethodName = methodName.replace("<", "").replace(">", "");
                    String filename = String.format("%s_%s.json",
                            entryClass.getType().getClassName(),
                            safeMethodName);

                    Path outputFile = outputDir.resolve(filename);
                    serializer.serialize(cfg, outputFile);

                    methodCount++;
                    logger.info("Saved CFG to: {}", outputFile.getFileName());

                } catch (Exception e) {
                    logger.warn("Failed to process method {}: {}",
                            method.getSignature(), e.getMessage());
                }
            }

            // Step 4: Also extract CFGs for other classes found
            logger.info("Extracting CFGs for all discovered classes...");
            for (JavaSootClass sootClass : view.getClasses().toList()) {
                // Skip the entry class (already processed)
                if (sootClass.equals(entryClass)) {
                    continue;
                }

                // The view also contains the JDK (needed for type hierarchy resolution only),
                // so restrict extraction to classes from the analysed input path.
                if (!sootClass.isApplicationClass()) {
                    continue;
                }

                String className = sootClass.getType().getClassName();
                logger.info("Processing class: {}", className);

                for (SootMethod method : sootClass.getMethods()) {
                    try {
                        ControlFlowGraph cfg = extractor.extractCFG(method, view);

                        String methodName = method.getName();
                        String safeMethodName = methodName.replace("<", "").replace(">", "");
                        String filename = String.format("%s_%s.json", className, safeMethodName);

                        Path outputFile = outputDir.resolve(filename);
                        serializer.serialize(cfg, outputFile);

                        methodCount++;

                    } catch (Exception e) {
                        logger.warn("Failed to process method {}: {}",
                                method.getSignature(), e.getMessage());
                    }
                }
            }

            logger.info("Processed {} methods total", methodCount);
        } // End of if-else for analysis type
    }

    /**
     * The entry method: {@code name(desc)} (a JVM descriptor, e.g. {@code drive(Ljava/lang/String;)V})
     * selects that overload; a plain name selects the first method of that name, as before, and
     * warns when there are several.
     */
    /**
     * The methods {@code --callback-rta-roots} names: {@code pkg.Class.name} (every overload) or
     * {@code pkg.Class.name(desc)}, comma-separated. A root that names nothing is an error: the
     * analysis would miss what it runs.
     */
    static List<SootMethod> rtaRoots(JavaView view, String spec) {
        List<SootMethod> roots = new ArrayList<>();
        if (spec == null || spec.isBlank()) {
            return roots;
        }
        for (String root : spec.split(",")) {
            root = root.trim();
            int paren = root.indexOf('(');
            int dot = root.lastIndexOf('.', paren < 0 ? root.length() : paren);
            if (dot <= 0) {
                throw new IllegalArgumentException("--callback-rta-roots: not Class.method: " + root);
            }
            String className = root.substring(0, dot), method = root.substring(dot + 1);
            Optional<JavaSootClass> c = view.getClass(view.getIdentifierFactory().getClassType(className));
            List<SootMethod> found = c.map(cls -> cls.getMethods().stream()
                    .filter(m -> method.indexOf('(') < 0 ? m.getName().equals(method)
                            : (m.getName() + IntraProceduralCFGExtractor.jvmDescriptor(m)).equals(method))
                    .map(m -> (SootMethod) m).toList()).orElse(List.of());
            if (found.isEmpty()) {
                throw new IllegalArgumentException("--callback-rta-roots: no method " + root);
            }
            roots.addAll(found);
        }
        logger.info("Callback RTA roots: {}", roots.stream().map(m -> m.getSignature().toString()).toList());
        return roots;
    }

    static Optional<? extends SootMethod> entryMethod(JavaSootClass entryClass, String entry) {
        int paren = entry.indexOf('(');
        if (paren >= 0) {
            String name = entry.substring(0, paren), desc = entry.substring(paren);
            return entryClass.getMethods().stream()
                    .filter(m -> m.getName().equals(name) && IntraProceduralCFGExtractor.jvmDescriptor(m).equals(desc))
                    .findFirst();
        }
        // In the class file's order: SootUp's method set iterates in identity-hash order, which
        // changes with anything else the JVM allocates, so "the first" was arbitrary
        List<String> declared = declarationOrder(entryClass);
        List<? extends SootMethod> named = entryClass.getMethods().stream()
                .filter(m -> m.getName().equals(entry))
                .sorted(java.util.Comparator.<SootMethod>comparingInt(m -> {
                    int i = declared.indexOf(m.getName() + IntraProceduralCFGExtractor.jvmDescriptor(m));
                    return i < 0 ? Integer.MAX_VALUE : i;
                }).thenComparing(m -> IntraProceduralCFGExtractor.jvmDescriptor(m)))
                .toList();
        if (named.size() > 1) {
            logger.warn("Entry method name {} has {} overloads {}; taking the first, give name(desc) to choose",
                    entry, named.size(), named.stream().map(m -> entry + IntraProceduralCFGExtractor.jvmDescriptor(m)).toList());
        }
        return named.stream().findFirst();
    }

    /** The class's methods as {@code name(desc)}, in the order its class file declares them; empty if unreadable. */
    private static List<String> declarationOrder(JavaSootClass c) {
        List<String> order = new ArrayList<>();
        try {
            byte[] bytes = Files.readAllBytes(c.getClassSource().getSourcePath());
            new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                @Override
                public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    order.add(name + desc);
                    return null;
                }
            }, org.objectweb.asm.ClassReader.SKIP_CODE);
        } catch (IOException | RuntimeException e) {
            logger.debug("Could not read the declaration order of {}: {}", c.getType(), e.toString());
        }
        return order;
    }

    private static void printUsage() {
        System.out.println("CFG Extractor - Extract Control Flow Graphs from Java bytecode");
        System.out.println();
        System.out.println("Usage:");
        System.out.println(
                "  java -jar cfg-extractor.jar <input-path> <output-dir> [entry-class] [entry-method] [analysis-type] [--no-callback-targets] [--no-site-facts] [--no-loop-facts] [--annotate-loop-facts <dir>:...] [--user-facts] [--instrumented-include <p/q:...>] [--instrumented-exclude <p/q:...>] [--no-callback-rta] [--callback-rta-roots <Class.m,...>] [--sinks <file|default>]");
        System.out.println();
        System.out.println("Arguments:");
        System.out.println("  input-path    : Directory containing .class files (e.g., target/)");
        System.out.println("  output-dir    : Directory to write JSON output files");
        System.out.println("  entry-class   : Entry point class name (default: Main)");
        System.out.println("  entry-method  : Entry point method name, or name(desc) with a JVM descriptor to pick an overload (default: main)");
        System.out.println("  analysis-type : 'intra' for per-method CFGs, 'inter' for combined (default: intra)");
        System.out.println("  --instrumented-include/--instrumented-exclude : SWAT's instrumentation scope (slash prefixes,");
        System.out.println("                  ':'-separated); the rest of the classpath is library code (see ApplicationScope)");
        System.out.println("  --no-callback-rta : count every callback, not only those into objects a main entry may create");
        System.out.println("  --callback-rta-roots : further roots of that analysis, Class.method or Class.method(desc), ','-separated");
        System.out.println("                  (code that runs before the entry in the same JVM, e.g. main before a window)");
        System.out.println("  --sinks       : sink calls (a list file, or 'default', see de.uzl.its.cfg.sinks.SinkList) are target points");
        System.out.println();
        System.out.println("Examples:");
        System.out.println("  java -jar cfg-extractor.jar target/ output/ Main main intra");
        System.out.println("  java -jar cfg-extractor.jar target/ output/ Main main inter");
        System.out.println("  java -jar cfg-extractor.jar target/ output/ Drive 'drive(Ljava/lang/String;)V' inter");
    }
}
