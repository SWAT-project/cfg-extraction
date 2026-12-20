package de.uzl.its.cfg;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.objectweb.asm.ClassReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The headers (name, access flags, superclass, interfaces) of every class of the running JDK, per
 * module, as ExtractorView's type hierarchy needs them: found as SootUp's
 * JrtFileSystemAnalysisInputLocation finds the classes (a walk of {@code /modules/<module>} of the
 * jrt file system, every {@code .class} file but {@code module-info.class}, named by its path), in
 * the same order.
 *
 * <p>Reading them takes about 0.4 s, on every run, and depends only on the JDK, so they are kept in
 * a file named after the JDK (its {@code java.home}, runtime version, and the size and time of its
 * {@code lib/modules} image) in {@code -Dcfg.jdkHeaderCache=<dir>} (default: a directory of the
 * user's in {@code java.io.tmpdir}; {@code off}: no file). The file is written once, atomically;
 * one that cannot be read, or lists other modules, is ignored and the headers are read again.
 */
final class JdkHeaders {

    private static final Logger logger = LoggerFactory.getLogger(JdkHeaders.class);

    /** One class: its name from the path (dotted), access flags, internal superclass name (null for none), internal interface names. */
    record Header(String name, int access, String superName, String[] interfaces) {
    }

    private static final String MAGIC = "cfg-extraction JDK class headers";
    /** Bump when the file's content or format changes. */
    private static final int FORMAT = 1;

    private static final FileSystem JRT = FileSystems.getFileSystem(URI.create("jrt:/"));

    private JdkHeaders() {
    }

    /** The headers of the given modules, in that order (module name to its classes). */
    static Map<String, List<Header>> of(List<String> modules) {
        Path file = cacheFile();
        if (file != null && Files.isRegularFile(file)) {
            try {
                Map<String, List<Header>> cached = read(file);
                if (new ArrayList<>(cached.keySet()).equals(modules)) {
                    return cached;
                }
                logger.info("JDK class headers in {} list other modules; reading the JDK", file);
            } catch (IOException | RuntimeException e) {
                logger.info("Cannot read the JDK class headers in {} ({}); reading the JDK", file, e.toString());
            }
        }
        Map<String, List<Header>> headers = new LinkedHashMap<>();
        for (String module : modules) {
            headers.put(module, scan(module));
        }
        if (file != null) {
            try {
                write(file, headers);
            } catch (IOException | RuntimeException e) {
                logger.info("Cannot keep the JDK class headers in {}: {}", file, e.toString());
            }
        }
        return headers;
    }

    /** Reads one module's classes from the jrt file system. */
    static List<Header> scan(String module) {
        Path root = JRT.getPath("modules", module);
        List<Path> files;
        try (Stream<Path> paths = Files.walk(root)) {
            files = paths.filter(p -> {
                if (Files.isDirectory(p)) {
                    return false;
                }
                String s = p.toString();
                return s.endsWith(".class") && !s.endsWith("module-info.class");
            }).toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Error loading module " + module, e);
        }
        List<Header> headers = new ArrayList<>(files.size());
        for (Path p : files) {
            // As JrtFileSystemAnalysisInputLocation.fromPath: the name from the path below the module
            Path file = p.subpath(2, p.getNameCount());
            String name = file.toString().replace(file.getFileSystem().getSeparator(), ".");
            name = name.substring(0, name.length() - ".class".length());
            ClassReader reader;
            try {
                reader = new ClassReader(Files.readAllBytes(p));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            headers.add(new Header(name, reader.getAccess(), reader.getSuperName(), reader.getInterfaces()));
        }
        return headers;
    }

    /** The cache file for the running JDK, or null if the cache is off. */
    static Path cacheFile() {
        String dir = System.getProperty("cfg.jdkHeaderCache");
        if ("off".equals(dir)) {
            return null;
        }
        Path base = dir != null ? Paths.get(dir)
                : Paths.get(System.getProperty("java.io.tmpdir"), "cfg-extractor-" + System.getProperty("user.name"));
        return base.resolve("jdk-headers-" + jdkKey() + ".bin");
    }

    /** What identifies the running JDK's classes. */
    private static String jdkKey() {
        String home = System.getProperty("java.home");
        StringBuilder key = new StringBuilder(home).append('\n').append(System.getProperty("java.runtime.version"));
        try {
            Path image = Paths.get(home, "lib", "modules");
            key.append('\n').append(Files.size(image)).append('\n').append(Files.getLastModifiedTime(image).toMillis());
        } catch (IOException e) {
            key.append("\nno image");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static Map<String, List<Header>> read(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 16))) {
            if (!in.readUTF().equals(MAGIC) || in.readInt() != FORMAT) {
                throw new IOException("not a header file of this format");
            }
            Map<String, List<Header>> headers = new LinkedHashMap<>();
            int modules = in.readInt();
            for (int m = 0; m < modules; m++) {
                String module = in.readUTF();
                int n = in.readInt();
                List<Header> classes = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    String name = in.readUTF();
                    int access = in.readInt();
                    String superName = in.readBoolean() ? in.readUTF() : null;
                    String[] interfaces = new String[in.readInt()];
                    for (int k = 0; k < interfaces.length; k++) {
                        interfaces[k] = in.readUTF();
                    }
                    classes.add(new Header(name, access, superName, interfaces));
                }
                headers.put(module, classes);
            }
            if (in.read() != -1) {
                throw new IOException("trailing data");
            }
            return headers;
        }
    }

    /** Writes the file under a temporary name and moves it into place, so a reader sees all of it or nothing. */
    static void write(Path file, Map<String, List<Header>> headers) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp), 1 << 16))) {
                out.writeUTF(MAGIC);
                out.writeInt(FORMAT);
                out.writeInt(headers.size());
                for (Map.Entry<String, List<Header>> e : headers.entrySet()) {
                    out.writeUTF(e.getKey());
                    out.writeInt(e.getValue().size());
                    for (Header h : e.getValue()) {
                        out.writeUTF(h.name());
                        out.writeInt(h.access());
                        out.writeBoolean(h.superName() != null);
                        if (h.superName() != null) {
                            out.writeUTF(h.superName());
                        }
                        out.writeInt(h.interfaces().length);
                        for (String i : h.interfaces()) {
                            out.writeUTF(i);
                        }
                    }
                }
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
