package com.frostwork.bgenhance.testing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/** Compiles isolated Java test fixtures into memory without polluting the shared test classpath. */
public final class InMemoryFixtureClassLoader extends ClassLoader {
    private final Map<String, byte[]> bytecode;
    private final Set<String> blockedNames;

    private InMemoryFixtureClassLoader(
            ClassLoader parent,
            Map<String, byte[]> bytecode,
            Set<String> blockedNames) {
        super(Objects.requireNonNull(parent, "parent"));
        this.bytecode = Collections.unmodifiableMap(new HashMap<>(bytecode));
        this.blockedNames = Collections.unmodifiableSet(new HashSet<>(blockedNames));
    }

    public static InMemoryFixtureClassLoader compile(
            ClassLoader parent,
            Map<String, String> sources,
            Set<String> blockedNames) {
        Objects.requireNonNull(parent, "parent");
        Objects.requireNonNull(sources, "sources");
        Objects.requireNonNull(blockedNames, "blockedNames");
        if (sources.isEmpty()) {
            return new InMemoryFixtureClassLoader(parent, Map.of(), blockedNames);
        }

        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory("bgenhance-fixture-");
            Path srcDir = Files.createDirectories(tempDir.resolve("src"));
            Path outDir = Files.createDirectories(tempDir.resolve("out"));

            List<String> command = new ArrayList<>();
            command.add(findJavacExecutable());
            command.add("-proc:none");
            command.add("-encoding");
            command.add("UTF-8");
            command.add("-classpath");
            command.add(System.getProperty("java.class.path", ""));
            command.add("-d");
            command.add(outDir.toString());

            for (Map.Entry<String, String> entry : sources.entrySet()) {
                Path javaFile = srcDir.resolve(entry.getKey().replace('.', '/') + ".java");
                Files.createDirectories(javaFile.getParent());
                Files.write(javaFile, entry.getValue().getBytes(StandardCharsets.UTF_8));
                command.add(javaFile.toString());
            }

            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output = readAllUtf8(process.getInputStream());
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new AssertionError(
                        "Fixture compilation failed (exit=" + exitCode + "):\n" + output);
            }

            Map<String, byte[]> compiled = readCompiledClasses(outDir);
            return new InMemoryFixtureClassLoader(parent, compiled, blockedNames);
        } catch (IOException error) {
            throw new AssertionError("Failed to compile in-memory fixtures", error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while compiling in-memory fixtures", error);
        } finally {
            deleteRecursively(tempDir);
        }
    }

    public static InMemoryFixtureClassLoader blockingOnly(
            ClassLoader parent, Set<String> blockedNames) {
        return new InMemoryFixtureClassLoader(
                parent, Map.of(), Objects.requireNonNull(blockedNames, "blockedNames"));
    }

    public InMemoryFixtureClassLoader excluding(Set<String> excludedNames) {
        Objects.requireNonNull(excludedNames, "excludedNames");
        Map<String, byte[]> remaining = new HashMap<>(bytecode);
        for (String name : bytecode.keySet()) {
            if (matchesAny(name, excludedNames)) {
                remaining.remove(name);
            }
        }
        Set<String> combinedBlocked = new HashSet<>(blockedNames);
        combinedBlocked.addAll(excludedNames);
        return new InMemoryFixtureClassLoader(getParent(), remaining, combinedBlocked);
    }

    @Override
    protected synchronized Class<?> loadClass(String name, boolean resolve)
            throws ClassNotFoundException {
        Class<?> loaded = findLoadedClass(name);
        if (loaded != null) {
            if (resolve) resolveClass(loaded);
            return loaded;
        }
        byte[] bytes = bytecode.get(name);
        if (bytes != null) {
            Class<?> defined = defineClass(name, bytes, 0, bytes.length);
            if (resolve) resolveClass(defined);
            return defined;
        }
        if (matchesAny(name, blockedNames)) {
            throw new ClassNotFoundException("blocked fixture: " + name);
        }
        return super.loadClass(name, resolve);
    }

    private static String findJavacExecutable() {
        String javaHome = System.getProperty("java.home");
        String[] candidates = {"javac", "javac.exe"};
        if (javaHome != null && !javaHome.isEmpty()) {
            Path home = Paths.get(javaHome);
            for (String name : candidates) {
                Path direct = home.resolve("bin").resolve(name);
                if (Files.isExecutable(direct)) return direct.toString();
            }
            Path parent = home.getParent();
            if (parent != null) {
                for (String name : candidates) {
                    Path sibling = parent.resolve("bin").resolve(name);
                    if (Files.isExecutable(sibling)) return sibling.toString();
                }
            }
        }
        return "javac";
    }

    private static String readAllUtf8(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int read;
        while ((read = input.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }

    private static Map<String, byte[]> readCompiledClasses(Path outDir) throws IOException {
        Map<String, byte[]> compiled = new HashMap<>();
        try (Stream<Path> paths = Files.walk(outDir)) {
            List<Path> classFiles = new ArrayList<>();
            paths.filter(path -> Files.isRegularFile(path)
                    && path.getFileName().toString().endsWith(".class"))
                    .forEach(classFiles::add);
            for (Path classFile : classFiles) {
                String relative = outDir.relativize(classFile).toString();
                String binaryName = relative
                        .substring(0, relative.length() - ".class".length())
                        .replace('/', '.')
                        .replace('\\', '.');
                compiled.put(binaryName, Files.readAllBytes(classFile));
            }
        }
        return compiled;
    }

    private static void deleteRecursively(Path root) {
        if (root == null) return;
        try (Stream<Path> paths = Files.walk(root)) {
            List<Path> ordered = new ArrayList<>();
            paths.sorted(Comparator.reverseOrder()).forEach(ordered::add);
            for (Path path : ordered) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Best-effort cleanup of temporary fixture files.
                }
            }
        } catch (IOException ignored) {
            // Best-effort cleanup of temporary fixture files.
        }
    }

    private static boolean matchesAny(String name, Set<String> patterns) {
        for (String pattern : patterns) {
            if (pattern.endsWith(".")) {
                if (name.startsWith(pattern)) return true;
            } else if (pattern.equals(name)) {
                return true;
            }
        }
        return false;
    }
}
