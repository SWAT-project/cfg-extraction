package de.uzl.its.cfg.sinks;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A list of sinks: library methods whose arguments must not carry an attack (command, SQL, path,
 * URL, HTML, header and expression-language injection). One parser and one default list for both sides: the extractor marks the calls as
 * target points ({@code --sinks}), SWAT's executor inserts a check before each call (its
 * SinkTransformer, which bundles this package with the loop facts) that throws an
 * AssertionError ("SWAT sink violation") when the argument is an attack.
 *
 * <p>Format, one sink per line, JVM names as in the call instruction:
 *
 * <pre>
 * # comment
 * &#64;canary PWN                                     the canary (default PWN), at most once
 * &#64;default                                        every sink of the default list too
 * java/io/File.&lt;init&gt;(Ljava/lang/String;)V  path     0
 * java/lang/Runtime.exec(*)                     command  *
 * </pre>
 *
 * The method is {@code owner.name(desc)}, or {@code owner.name(*)} for every overload. Then the
 * check (a {@link Kind}) and the arguments it applies to: indices (0 is the first argument after
 * the receiver), comma-separated, or {@code *} for all. Only arguments of a checkable type are
 * checked ({@link #checks}); a call of a listed method with none is not a sink call.
 *
 * <p>Matching is by the method the call instruction names (owner, name, descriptor), exactly: no
 * hierarchy, so both sides agree whatever is loaded. A call naming another owner (a subclass or
 * subinterface that inherits the method) is not checked; the extractor reports such calls
 * ({@code unlistedSinkOverrides}) and SWAT then never answers SAFE.
 */
public final class SinkList {

    /** SWAT's oracle class, which the inserted checks call. Outside de/uzl/its/swat: not a helper. */
    public static final String ORACLE_CLASS = "de/uzl/its/sinkcheck/SinkChecks";

    /** The canary when the list names none. */
    public static final String DEFAULT_CANARY = "PWN";

    /** What a check looks for. */
    public enum Kind {
        /** A path that leaves its directory: a {@code ..} segment followed by the canary, or an absolute path to it. */
        PATH,
        /** A command whose shell runs the canary as a command (or an argv whose program is the canary). */
        COMMAND,
        /** SQL with the canary outside every quoted literal. */
        SQL,
        /** The canary anywhere in the argument (as the OWASP probe's mocks). */
        CANARY,
        /**
         * A child path that climbs out of its parent: a {@code ..} segment followed by the canary
         * ({@link #PATH} without absolute paths, which {@code new File(parent, child)} joins to the parent).
         */
        SUBPATH,
        /**
         * A URL whose component the canary escapes: in the scheme or the authority, a segment after
         * a {@code ..} segment, a query parameter of its own ({@code ?C}, {@code &C}), or a new line.
         */
        URL,
        /** HTML that would run the canary as JavaScript (script content, {@code on...} attribute, {@code javascript:} URL). */
        HTML,
        /** A header (or line) value with the canary right after a line break: a header or response of its own. */
        HEADER,
        /** An expression (SpEL, OGNL, EL) with the canary outside its string literals: input became expression syntax. */
        EL;

        String id() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** One line of the list; {@code desc} null for every overload, {@code args} null for all arguments. */
    public record Sink(String owner, String name, String desc, Kind kind, int[] args, String line) {

        public String method() {
            return owner + "." + name + (desc == null ? "(*)" : desc);
        }

        /** Whether the line checks argument {@code index}. */
        boolean applies(int index) {
            if (args == null) {
                return true;
            }
            for (int a : args) {
                if (a == index) {
                    return true;
                }
            }
            return false;
        }

        boolean matches(String owner, String name, String desc) {
            return this.owner.equals(owner) && this.name.equals(name) && (this.desc == null || this.desc.equals(desc));
        }
    }

    /**
     * One check to insert before a sink call: argument {@code index} (after the receiver) of JVM
     * type {@code type} goes to {@code ORACLE_CLASS.method(desc)}, whose parameters are the value,
     * the canary and the sink's id.
     */
    public record Check(int index, String type, Kind kind, String method, String desc) {
    }

    /** The default list: command, SQL, path, URL, HTML (XSS), header and expression-language injection. */
    public static final String DEFAULT_TEXT = """
            # SWAT's default sinks (cfg-extraction's SinkList.DEFAULT_TEXT)
            # Command injection: the command is the first argument (exec's environment is not
            # checked); ProcessBuilder at construction, start() reads state the oracle cannot see
            java/lang/Runtime.exec(*)                      command 0
            java/lang/ProcessBuilder.<init>(*)             command 0
            java/lang/ProcessBuilder.command(*)            command 0
            # Path traversal
            # (an absolute child is joined to the parent: only climbing out of it counts)
            java/io/File.<init>(Ljava/lang/String;)V       path    0
            java/io/File.<init>(Ljava/lang/String;Ljava/lang/String;)V path 0
            java/io/File.<init>(Ljava/lang/String;Ljava/lang/String;)V subpath 1
            java/io/File.<init>(Ljava/io/File;Ljava/lang/String;)V subpath 1
            java/io/FileInputStream.<init>(*)              path    *
            java/io/FileOutputStream.<init>(*)             path    *
            java/io/FileReader.<init>(*)                   path    0
            java/io/FileWriter.<init>(*)                   path    0
            java/io/RandomAccessFile.<init>(*)             path    0
            java/io/PrintStream.<init>(*)                  path    0
            java/io/PrintWriter.<init>(*)                  path    0
            java/nio/file/Paths.get(*)                     path    *
            java/nio/file/Path.of(*)                       path    *
            java/nio/file/Path.resolve(*)                  path    *
            java/nio/file/Path.resolveSibling(*)           path    *
            # (the subinterface and the wrappers too: javac names the receiver's static type)
            javax/servlet/ServletRequest.getRequestDispatcher(*) path 0
            javax/servlet/http/HttpServletRequest.getRequestDispatcher(*) path 0
            javax/servlet/ServletRequestWrapper.getRequestDispatcher(*) path 0
            javax/servlet/http/HttpServletRequestWrapper.getRequestDispatcher(*) path 0
            javax/servlet/ServletContext.getRequestDispatcher(*) path 0
            javax/servlet/ServletContext.getResource(*)    path    0
            javax/servlet/ServletContext.getResourceAsStream(*) path 0
            javax/servlet/ServletContext.getRealPath(*)    path    0
            jakarta/servlet/ServletRequest.getRequestDispatcher(*) path 0
            jakarta/servlet/http/HttpServletRequest.getRequestDispatcher(*) path 0
            jakarta/servlet/ServletRequestWrapper.getRequestDispatcher(*) path 0
            jakarta/servlet/http/HttpServletRequestWrapper.getRequestDispatcher(*) path 0
            jakarta/servlet/ServletContext.getRequestDispatcher(*) path 0
            jakarta/servlet/ServletContext.getResource(*)  path    0
            jakarta/servlet/ServletContext.getResourceAsStream(*) path 0
            jakarta/servlet/ServletContext.getRealPath(*)  path    0
            # SQL injection (the subinterfaces too: javac names the receiver's static type)
            java/sql/Statement.execute(*)                  sql     0
            java/sql/Statement.executeQuery(*)             sql     0
            java/sql/Statement.executeUpdate(*)            sql     0
            java/sql/Statement.executeLargeUpdate(*)       sql     0
            java/sql/Statement.addBatch(*)                 sql     0
            java/sql/PreparedStatement.execute(*)          sql     0
            java/sql/PreparedStatement.executeQuery(*)     sql     0
            java/sql/PreparedStatement.executeUpdate(*)    sql     0
            java/sql/PreparedStatement.executeLargeUpdate(*) sql   0
            java/sql/PreparedStatement.addBatch(*)         sql     0
            java/sql/CallableStatement.execute(*)          sql     0
            java/sql/CallableStatement.executeQuery(*)     sql     0
            java/sql/CallableStatement.executeUpdate(*)    sql     0
            java/sql/CallableStatement.executeLargeUpdate(*) sql   0
            java/sql/CallableStatement.addBatch(*)         sql     0
            java/sql/Connection.prepareStatement(*)        sql     0
            java/sql/Connection.prepareCall(*)             sql     0
            java/sql/Connection.nativeSQL(*)               sql     0
            # URL injection (SSRF, open redirect, parameter injection): the URL a request goes to
            java/net/URL.<init>(Ljava/lang/String;)V       url     0
            java/net/URL.<init>(Ljava/net/URL;Ljava/lang/String;)V url 1
            java/net/URI.<init>(Ljava/lang/String;)V       url     0
            java/net/URI.create(*)                         url     0
            java/net/URI.resolve(Ljava/lang/String;)Ljava/net/URI; url 0
            okhttp3/HttpUrl.parse(*)                       url     0
            okhttp3/HttpUrl.get(Ljava/lang/String;)Lokhttp3/HttpUrl; url 0
            okhttp3/HttpUrl.resolve(*)                     url     0
            okhttp3/HttpUrl.newBuilder(Ljava/lang/String;)Lokhttp3/HttpUrl$Builder; url 0
            okhttp3/Request$Builder.url(Ljava/lang/String;)Lokhttp3/Request$Builder; url 0
            org/apache/http/client/methods/HttpGet.<init>(Ljava/lang/String;)V url 0
            org/apache/http/client/methods/HttpPost.<init>(Ljava/lang/String;)V url 0
            org/apache/http/client/methods/HttpPut.<init>(Ljava/lang/String;)V url 0
            org/apache/http/client/methods/HttpDelete.<init>(Ljava/lang/String;)V url 0
            org/apache/http/client/methods/HttpHead.<init>(Ljava/lang/String;)V url 0
            org/apache/http/client/methods/HttpPatch.<init>(Ljava/lang/String;)V url 0
            org/apache/commons/httpclient/methods/GetMethod.<init>(Ljava/lang/String;)V url 0
            org/apache/commons/httpclient/methods/PostMethod.<init>(Ljava/lang/String;)V url 0
            javax/servlet/http/HttpServletResponse.sendRedirect(*) url 0
            javax/servlet/http/HttpServletResponseWrapper.sendRedirect(*) url 0
            jakarta/servlet/http/HttpServletResponse.sendRedirect(*) url 0
            # Cross-site scripting: what a servlet or JSP writes into the page (find-sec-bugs' xss-servlet, xss-jsp)
            java/io/PrintWriter.print(Ljava/lang/String;)V html  0
            java/io/PrintWriter.println(Ljava/lang/String;)V html 0
            java/io/PrintWriter.write(Ljava/lang/String;)V html  0
            java/io/PrintWriter.write(Ljava/lang/String;II)V html 0
            javax/servlet/ServletOutputStream.print(Ljava/lang/String;)V html 0
            javax/servlet/ServletOutputStream.println(Ljava/lang/String;)V html 0
            jakarta/servlet/ServletOutputStream.print(Ljava/lang/String;)V html 0
            jakarta/servlet/ServletOutputStream.println(Ljava/lang/String;)V html 0
            javax/servlet/jsp/JspWriter.print(Ljava/lang/String;)V html 0
            javax/servlet/jsp/JspWriter.println(Ljava/lang/String;)V html 0
            javax/servlet/jsp/JspWriter.write(Ljava/lang/String;)V html 0
            jakarta/servlet/jsp/JspWriter.print(Ljava/lang/String;)V html 0
            jakarta/servlet/jsp/JspWriter.println(Ljava/lang/String;)V html 0
            jakarta/servlet/jsp/JspWriter.write(Ljava/lang/String;)V html 0
            javax/servlet/http/HttpServletResponse.sendError(ILjava/lang/String;)V html 1
            javax/servlet/http/HttpServletResponseWrapper.sendError(ILjava/lang/String;)V html 1
            jakarta/servlet/http/HttpServletResponse.sendError(ILjava/lang/String;)V html 1
            # Header injection (response splitting; find-sec-bugs' response-splitting)
            javax/servlet/http/HttpServletResponse.setHeader(*) header *
            javax/servlet/http/HttpServletResponse.addHeader(*) header *
            javax/servlet/http/HttpServletResponseWrapper.setHeader(*) header *
            javax/servlet/http/HttpServletResponseWrapper.addHeader(*) header *
            javax/servlet/http/Cookie.<init>(*)            header  *
            javax/servlet/http/Cookie.setValue(*)          header  0
            jakarta/servlet/http/HttpServletResponse.setHeader(*) header *
            jakarta/servlet/http/HttpServletResponse.addHeader(*) header *
            jakarta/servlet/http/Cookie.<init>(*)          header  *
            jakarta/servlet/http/Cookie.setValue(*)        header  0
            # Expression-language injection: an expression parsed from a string (SpEL, OGNL, Unified EL)
            org/springframework/expression/ExpressionParser.parseExpression(*) el 0
            org/springframework/expression/common/TemplateAwareExpressionParser.parseExpression(*) el 0
            org/springframework/expression/spel/standard/SpelExpressionParser.parseExpression(*) el 0
            org/springframework/expression/spel/standard/SpelExpressionParser.parseRaw(*) el 0
            ognl/Ognl.parseExpression(*)                   el      0
            ognl/Ognl.getValue(Ljava/lang/String;Ljava/lang/Object;)Ljava/lang/Object; el 0
            ognl/Ognl.getValue(Ljava/lang/String;Ljava/util/Map;Ljava/lang/Object;)Ljava/lang/Object; el 0
            ognl/Ognl.setValue(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V el 0
            ognl/Ognl.setValue(Ljava/lang/String;Ljava/util/Map;Ljava/lang/Object;Ljava/lang/Object;)V el 0
            javax/el/ExpressionFactory.createValueExpression(Ljavax/el/ELContext;Ljava/lang/String;Ljava/lang/Class;)Ljavax/el/ValueExpression; el 1
            javax/el/ExpressionFactory.createMethodExpression(*) el 1
            jakarta/el/ExpressionFactory.createValueExpression(Ljakarta/el/ELContext;Ljava/lang/String;Ljava/lang/Class;)Ljakarta/el/ValueExpression; el 1
            jakarta/el/ExpressionFactory.createMethodExpression(*) el 1
            """;

    private final List<Sink> sinks;
    private final String canary;
    private final String source;
    private final String digest;

    private SinkList(List<Sink> sinks, String canary, String source, String text) {
        this.sinks = Collections.unmodifiableList(sinks);
        this.canary = canary;
        this.source = source;
        this.digest = sha256(text);
    }

    /** {@code default} for {@link #DEFAULT_TEXT}, else a file. */
    public static SinkList load(String spec) throws IOException {
        if (spec.equals("default")) {
            return parse(DEFAULT_TEXT, "default");
        }
        return parse(Files.readString(Path.of(spec), StandardCharsets.UTF_8), spec);
    }

    /** Parses a list; a malformed line is an error (naming {@code source} and the line number). */
    public static SinkList parse(String text, String source) {
        List<Sink> sinks = new ArrayList<>();
        String canary = null;
        String[] lines = text.split("\r?\n", -1);
        for (int n = 0; n < lines.length; n++) {
            String line = lines[n].strip();
            int hash = line.indexOf('#');
            if (hash >= 0) {
                line = line.substring(0, hash).strip();
            }
            if (line.isEmpty()) {
                continue;
            }
            String where = source + ":" + (n + 1) + ": ";
            String[] f = line.split("\\s+");
            if (f[0].equals("@default") && f.length == 1) {
                if (!source.equals("default")) {
                    for (Sink s : parse(DEFAULT_TEXT, "default").sinks()) {
                        sinks.add(s);
                    }
                    text = text + "\n" + DEFAULT_TEXT; // the digest covers what the list says
                }
                continue;
            }
            if (f[0].equals("@canary")) {
                if (f.length != 2 || canary != null) {
                    throw new IllegalArgumentException(where + "expected '@canary <text>' once: " + line);
                }
                canary = f[1];
                continue;
            }
            if (f.length != 3) {
                throw new IllegalArgumentException(where + "expected '<owner>.<name>(<desc>|*) <check> <args>': " + line);
            }
            int paren = f[0].indexOf('(');
            int dot = paren < 0 ? -1 : f[0].lastIndexOf('.', paren);
            if (paren < 0 || dot <= 0 || dot + 1 == paren) {
                throw new IllegalArgumentException(where + "not owner.name(desc): " + f[0]);
            }
            String owner = f[0].substring(0, dot);
            String name = f[0].substring(dot + 1, paren);
            String desc = f[0].substring(paren);
            if (owner.contains(".")) {
                throw new IllegalArgumentException(where + "owner must be a JVM name (a/b/C): " + owner);
            }
            if (desc.equals("(*)")) {
                desc = null;
            } else if (!desc.matches("\\((\\[*([BCDFIJSZ]|L[^;]+;))*\\)(V|\\[*([BCDFIJSZ]|L[^;]+;))")) {
                throw new IllegalArgumentException(where + "not a JVM descriptor: " + desc);
            }
            Kind kind;
            try {
                kind = Kind.valueOf(f[1].toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(where + "unknown check " + f[1] + " (path, subpath, command, sql, url, html, header, el, canary)");
            }
            int[] args = null;
            if (!f[2].equals("*")) {
                String[] parts = f[2].split(",");
                args = new int[parts.length];
                for (int i = 0; i < parts.length; i++) {
                    try {
                        args[i] = Integer.parseInt(parts[i]);
                    } catch (NumberFormatException e) {
                        args[i] = -1;
                    }
                    if (args[i] < 0) {
                        throw new IllegalArgumentException(where + "arguments must be indices or '*': " + f[2]);
                    }
                }
            }
            sinks.add(new Sink(owner, name, desc, kind, args, line));
        }
        if (canary != null && canary.isEmpty()) {
            throw new IllegalArgumentException(source + ": empty canary");
        }
        return new SinkList(sinks, canary == null ? DEFAULT_CANARY : canary, source, text);
    }

    public List<Sink> sinks() {
        return sinks;
    }

    public String canary() {
        return canary;
    }

    /** Where the list came from ({@code default} or the file). */
    public String source() {
        return source;
    }

    /** A hash of the list's text (SWAT's configHash covers it). */
    public String digest() {
        return digest;
    }

    /** The listed sinks a call naming {@code owner.name(desc)} matches. */
    public List<Sink> matching(String owner, String name, String desc) {
        List<Sink> result = new ArrayList<>();
        for (Sink s : sinks) {
            if (s.matches(owner, name, desc)) {
                result.add(s);
            }
        }
        return result;
    }

    /**
     * The checks to run before a call naming {@code owner.name(desc)}: one per listed argument of a
     * checkable type ({@code String}, {@code String[]}, and {@code List} for commands), in argument
     * order, each argument once (the first matching line decides its check). Empty: not a sink call.
     */
    public List<Check> checks(String owner, String name, String desc) {
        List<Sink> matching = matching(owner, name, desc);
        if (matching.isEmpty()) {
            return List.of();
        }
        List<String> params = parameterTypes(desc);
        Map<Integer, Check> byIndex = new LinkedHashMap<>();
        for (Sink s : matching) {
            for (int i = 0; i < params.size(); i++) {
                if (byIndex.containsKey(i) || !s.applies(i)) {
                    continue;
                }
                Check c = check(i, params.get(i), s.kind());
                if (c != null) {
                    byIndex.put(i, c);
                }
            }
        }
        List<Check> result = new ArrayList<>(byIndex.values());
        result.sort(java.util.Comparator.comparingInt(Check::index));
        return result;
    }

    /** Whether a call naming {@code owner.name(desc)} is a sink call (it gets at least one check). */
    public boolean isSinkCall(String owner, String name, String desc) {
        return !checks(owner, name, desc).isEmpty();
    }

    /**
     * The listed sinks with this name whose descriptor fits {@code desc}, for any owner: the
     * candidates a call naming an unlisted owner may still run (an inherited or overridden sink).
     */
    public List<Sink> sameMethod(String name, String desc) {
        List<Sink> result = new ArrayList<>();
        for (Sink s : sinks) {
            if (s.name().equals(name) && (s.desc() == null || s.desc().equals(desc))
                    && !checks(s.owner(), name, desc).isEmpty()) {
                result.add(s);
            }
        }
        return result;
    }

    private static Check check(int index, String type, Kind kind) {
        String oracle = kind.id();
        String rest = "Ljava/lang/String;Ljava/lang/String;)V";
        switch (type) {
            case "Ljava/lang/String;":
                return new Check(index, type, kind, oracle, "(Ljava/lang/String;" + rest);
            case "[Ljava/lang/String;":
                return new Check(index, type, kind, oracle + "Array", "([Ljava/lang/String;" + rest);
            case "Ljava/util/List;":
                return kind == Kind.COMMAND ? new Check(index, type, kind, oracle + "List", "(Ljava/util/List;" + rest) : null;
            default:
                return null;
        }
    }

    /** The parameter types of a method descriptor, as JVM type descriptors. */
    public static List<String> parameterTypes(String desc) {
        List<String> types = new ArrayList<>();
        int i = 1;
        while (desc.charAt(i) != ')') {
            int start = i;
            while (desc.charAt(i) == '[') {
                i++;
            }
            if (desc.charAt(i) == 'L') {
                i = desc.indexOf(';', i);
            }
            i++;
            types.add(desc.substring(start, i));
        }
        return types;
    }

    private static String sha256(String text) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Short description for logs. */
    public String describe() {
        return sinks.size() + " sinks from " + source + " (canary " + canary + ", digest " + digest + ")";
    }
}
