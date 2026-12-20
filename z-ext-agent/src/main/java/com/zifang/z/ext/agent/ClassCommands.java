package com.zifang.z.ext.agent;

import com.zifang.util.bc.compile.BytesJavaFileObject;
import com.zifang.util.bc.compile.CFJavaCompiler;

import java.io.File;
import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * arthas 形态的类级命令：sc / jad / mc / redefine / history / rollback。
 * 全程在目标 JVM 内直接操作 Instrumentation，不依赖 z-ext 是否加载。
 * 每次热替换前自动留快照，rollback 可回退到任意历史版本（回滚本身也记一版，可再次回滚）。
 */
final class ClassCommands {

    private final Instrumentation inst;
    /** className -> 版本历史（v0 为首次接触时的原始字节） */
    private final Map<String, List<Version>> histories = new LinkedHashMap<>();
    /** className -> 当前生效字节（redefine 后磁盘资源是旧的，必须用内存里的最新版本） */
    private final Map<String, byte[]> currentBytes = new LinkedHashMap<>();

    private record Version(int id, long time, String tag, byte[] bytes) {
    }

    ClassCommands(Instrumentation inst) {
        this.inst = inst;
    }

    Map<String, Object> handle(String name, List<String> args) throws Exception {
        return switch (name) {
            case "sc" -> sc(args);
            case "jad" -> jad(args);
            case "mc" -> mc(args);
            case "redefine" -> redefine(args);
            case "history" -> history(args);
            case "rollback" -> rollback(args);
            default -> throw new IllegalArgumentException("未知命令: " + name);
        };
    }

    // ---------------------------------------------------------------- sc

    private Map<String, Object> sc(List<String> args) {
        boolean detail = args.contains("-d");
        List<String> pos = positional(args);
        if (pos.isEmpty()) {
            throw new IllegalArgumentException("用法: sc [-d] <class-pattern>");
        }
        String pattern = pos.get(0);
        List<Class<?>> found = match(pattern);
        List<Map<String, Object>> list = new ArrayList<>();
        for (Class<?> c : found) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("className", c.getName());
            if (detail) {
                item.put("classLoader", String.valueOf(c.getClassLoader()));
                item.put("interfaces", c.getInterfaces().length);
                try {
                    item.put("bytes", bytesOf(c).length);
                } catch (Throwable t) {
                    item.put("bytes", -1);
                }
            }
            list.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", list.size());
        out.put("classes", list);
        return out;
    }

    // ---------------------------------------------------------------- jad

    private Map<String, Object> jad(List<String> args) throws Exception {
        String outDir = option(args, "-o");
        List<String> pos = positional(args);
        if (pos.isEmpty()) {
            throw new IllegalArgumentException("用法: jad <class-pattern> [-o <dir>]");
        }
        List<Class<?>> found = match(pos.get(0));
        if (found.isEmpty()) {
            throw new IllegalArgumentException("未找到匹配的已加载类: " + pos.get(0));
        }
        Path dir = outDir == null ? null : Path.of(outDir);
        if (dir != null) {
            Files.createDirectories(dir);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Class<?> c : found) {
            byte[] bytes = bytesOf(c);
            String source = ClassDecompiler.decompile(c.getName().replace('.', '/'), bytes);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("className", c.getName());
            item.put("bytes", bytes.length);
            item.put("sha256", sha256(bytes));
            if (dir != null) {
                Path file = dir.resolve(c.getSimpleName() + ".java");
                Files.writeString(file, source, StandardCharsets.UTF_8);
                item.put("file", file.toAbsolutePath().toString());
            } else {
                item.put("source", source);
            }
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", items.size());
        out.put("classes", items);
        if (items.size() == 1 && items.get(0).containsKey("source")) {
            out.put("className", items.get(0).get("className"));
            out.put("source", items.get(0).get("source"));
        }
        return out;
    }

    // ---------------------------------------------------------------- mc

    private Map<String, Object> mc(List<String> args) throws Exception {
        String file = option(args, "-f");
        String inline = option(args, "-c");
        String outDir = option(args, "-o");
        String cpOpt = option(args, "-cp");
        boolean redefine = args.contains("--redefine");
        List<String> pos = positional(args);
        String source;
        String className;
        if (file != null) {
            Path path = Path.of(file);
            if (!Files.isRegularFile(path)) {
                throw new IllegalArgumentException("源文件不存在: " + file);
            }
            source = Files.readString(path, StandardCharsets.UTF_8);
            className = !pos.isEmpty() ? pos.get(0) : inferClassName(source, path.getFileName().toString());
        } else if (inline != null) {
            if (pos.isEmpty()) {
                throw new IllegalArgumentException("用法: mc <className> -c '<source>' [-o dir] [--redefine] | mc -f <Foo.java> [className]");
            }
            className = pos.get(0);
            source = inline;
        } else {
            throw new IllegalArgumentException("用法: mc <className> -c '<source>' [-o dir] [--redefine] | mc -f <Foo.java> [className]");
        }
        String classpath = cpOpt != null ? cpOpt : buildClasspath(className);
        CFJavaCompiler.CompileResult result = CFJavaCompiler.compileDetailed(className, source, classpath);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", result.success());
        if (!result.success()) {
            out.put("diagnostics", result.diagnostics());
            return out;
        }
        Path dir = Path.of(outDir != null ? outDir
                : System.getProperty("java.io.tmpdir") + "/z-ext-agent-mc-" + System.currentTimeMillis());
        Files.createDirectories(dir);
        List<Map<String, Object>> produced = new ArrayList<>();
        List<Map<String, Object>> redefined = new ArrayList<>();
        for (Map.Entry<String, BytesJavaFileObject> e : result.classes().entrySet()) {
            byte[] bytes = e.getValue().getBytes();
            if (bytes.length == 0) {
                continue;
            }
            Path outFile = dir.resolve(e.getKey().replace('.', '/') + ".class");
            Files.createDirectories(outFile.getParent() == null ? dir : outFile.getParent());
            Files.write(outFile, bytes);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("className", e.getKey());
            item.put("file", outFile.toAbsolutePath().toString());
            item.put("bytes", bytes.length);
            produced.add(item);
            if (redefine) {
                Map<String, Object> r = tryRedefine(e.getKey(), bytes, "mc");
                if (!r.isEmpty()) {
                    redefined.add(r);
                }
            }
        }
        out.put("outDir", dir.toAbsolutePath().toString());
        out.put("classes", produced);
        if (redefine) {
            out.put("redefined", redefined);
        }
        return out;
    }

    // ---------------------------------------------------------------- redefine

    private Map<String, Object> redefine(List<String> args) throws Exception {
        String file = option(args, "-f");
        List<String> pos = positional(args);
        if (file == null) {
            throw new IllegalArgumentException("用法: redefine <class-pattern> -f <path/to/Class.class>");
        }
        if (pos.isEmpty()) {
            throw new IllegalArgumentException("用法: redefine <class-pattern> -f <path/to/Class.class>");
        }
        Path path = Path.of(file);
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("类文件不存在: " + file);
        }
        byte[] bytes = Files.readAllBytes(path);
        List<Map<String, Object>> results = new ArrayList<>();
        for (Class<?> c : match(pos.get(0))) {
            Map<String, Object> r = redefineOne(c, bytes, "redefine:" + path.getFileName());
            results.add(r);
        }
        if (results.isEmpty()) {
            throw new IllegalArgumentException("未找到匹配的已加载类: " + pos.get(0));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", results.size());
        out.put("results", results);
        return out;
    }

    private Map<String, Object> tryRedefine(String className, byte[] bytes, String tag) {
        List<Class<?>> targets = new ArrayList<>();
        if (inst != null) {
            for (Class<?> c : inst.getAllLoadedClasses()) {
                if (c.getName().equals(className)) {
                    targets.add(c);
                }
            }
        }
        if (targets.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> r = redefineOne(targets.get(0), bytes, tag);
        return r;
    }

    private Map<String, Object> redefineOne(Class<?> c, byte[] newBytes, String tag) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("className", c.getName());
        try {
            if (inst == null) {
                throw new IllegalStateException("无 Instrumentation");
            }
            if (!inst.isRedefineClassesSupported()) {
                throw new IllegalStateException("当前 JVM 不支持 redefineClasses");
            }
            String name = c.getName();
            byte[] current = bytesOf(c);
            ensureHistory(name, current);
            inst.redefineClasses(new ClassDefinition(c, newBytes));
            currentBytes.put(name, newBytes);
            int version = recordVersion(name, newBytes, tag);
            r.put("ok", true);
            r.put("version", version);
            r.put("bytes", newBytes.length);
        } catch (Throwable t) {
            r.put("ok", false);
            r.put("error", t.getClass().getName() + ": " + (t.getMessage() == null ? "" : t.getMessage()));
        }
        return r;
    }

    // ---------------------------------------------------------------- history / rollback

    private Map<String, Object> history(List<String> args) {
        List<String> pos = positional(args);
        String filter = pos.isEmpty() ? null : pos.get(0);
        List<Map<String, Object>> items = new ArrayList<>();
        synchronized (histories) {
            for (Map.Entry<String, List<Version>> e : histories.entrySet()) {
                if (filter != null && !e.getKey().equals(filter) && !e.getKey().endsWith("." + filter)) {
                    continue;
                }
                Map<String, Object> cls = new LinkedHashMap<>();
                cls.put("className", e.getKey());
                List<Map<String, Object>> versions = new ArrayList<>();
                for (Version v : e.getValue()) {
                    Map<String, Object> vi = new LinkedHashMap<>();
                    vi.put("id", v.id);
                    vi.put("tag", v.tag);
                    vi.put("time", v.time);
                    vi.put("bytes", v.bytes.length);
                    vi.put("sha256", sha256(v.bytes));
                    versions.add(vi);
                }
                cls.put("currentVersion", e.getValue().size() - 1);
                cls.put("versions", versions);
                items.add(cls);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("classes", items);
        return out;
    }

    private Map<String, Object> rollback(List<String> args) throws Exception {
        List<String> pos = positional(args);
        if (pos.isEmpty()) {
            throw new IllegalArgumentException("用法: rollback <className> [versionId]");
        }
        String className = pos.get(0);
        Class<?> target = findLoadedExact(className);
        if (target == null) {
            throw new IllegalArgumentException("未找到已加载类: " + className);
        }
        Version chosen;
        int currentVersion;
        synchronized (histories) {
            byte[] current = bytesOf(target);
            ensureHistory(className, current);
            List<Version> versions = histories.get(className);
            currentVersion = versions.size() - 1;
            int targetId;
            if (pos.size() >= 2) {
                targetId = Integer.parseInt(pos.get(1));
            } else {
                targetId = currentVersion - 1;
            }
            if (targetId < 0 || targetId >= versions.size()) {
                throw new IllegalArgumentException("版本不存在: " + targetId + "（有效 0.." + currentVersion + "）");
            }
            chosen = versions.get(targetId);
        }
        Map<String, Object> r = redefineOne(target, chosen.bytes, "rollback->v" + chosen.id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("className", className);
        out.put("restoredVersion", chosen.id);
        out.put("restoredTag", chosen.tag);
        out.put("result", r);
        if (histories.get(className) != null) {
            out.put("newVersion", histories.get(className).size() - 1);
        }
        return out;
    }

    private void ensureHistory(String className, byte[] initialBytes) {
        synchronized (histories) {
            histories.computeIfAbsent(className, k -> {
                List<Version> list = new ArrayList<>();
                list.add(new Version(0, System.currentTimeMillis(), "original", initialBytes));
                return list;
            });
        }
    }

    private int recordVersion(String className, byte[] bytes, String tag) {
        synchronized (histories) {
            List<Version> list = histories.computeIfAbsent(className, k -> new ArrayList<>());
            int id = list.size();
            list.add(new Version(id, System.currentTimeMillis(), tag, bytes));
            return id;
        }
    }

    // ---------------------------------------------------------------- 工具

    private byte[] bytesOf(Class<?> c) throws Exception {
        String name = c.getName();
        byte[] tracked = currentBytes.get(name);
        if (tracked != null) {
            return tracked;
        }
        String resource = name.replace('.', '/') + ".class";
        ClassLoader cl = c.getClassLoader();
        InputStream found = cl == null
                ? ClassLoader.getSystemResourceAsStream(resource)
                : cl.getResourceAsStream(resource);
        if (found == null) {
            found = ClassLoader.getSystemResourceAsStream(resource);
        }
        if (found == null) {
            throw new IllegalStateException("无法读取类字节: " + name);
        }
        try (InputStream in = found) {
            return in.readAllBytes();
        }
    }

    private Class<?> findLoadedExact(String className) {
        if (inst == null) {
            return null;
        }
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c.getName().equals(className)) {
                return c;
            }
        }
        return null;
    }

    private List<Class<?>> match(String pattern) {
        List<Class<?>> out = new ArrayList<>();
        if (inst == null) {
            return out;
        }
        String p = pattern.replace('.', '/');
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c.isArray() || c.isPrimitive() || c.isInterface() || c.isSynthetic()
                    || c.getName().contains("$$Lambda") || c.getName().contains("$Proxy")) {
                continue;
            }
            if (wildcard(p, c.getName().replace('.', '/'))) {
                out.add(c);
            }
        }
        out.sort(Comparator.comparing(Class::getName));
        return out;
    }

    private String buildClasspath(String className) {
        Set<String> entries = new LinkedHashSet<>();
        String cp = System.getProperty("java.class.path", "");
        for (String entry : cp.split(File.pathSeparator)) {
            if (!entry.isBlank()) {
                entries.add(entry);
            }
        }
        Class<?> target = findLoadedExact(className);
        ClassLoader cl = target != null && target.getClassLoader() != null
                ? target.getClassLoader()
                : Thread.currentThread().getContextClassLoader();
        for (; cl != null; cl = cl.getParent()) {
            if (cl instanceof URLClassLoader ucl) {
                for (URL u : ucl.getURLs()) {
                    String resolved = resolveClasspathEntry(u);
                    if (resolved != null) {
                        entries.add(resolved);
                    }
                }
            }
        }
        return String.join(File.pathSeparator, entries);
    }

    /**
     * 把 ClassLoader 的 URL 落成 javac 可读的本地路径。
     * Spring Boot fat jar 的 LaunchedURLClassLoader 给出的是 {@code jar:file:/app.jar!/BOOT-INF/lib/x.jar!/}
     * 或 {@code jar:file:/app.jar!/BOOT-INF/classes!/} 这种嵌套 jar URL，javac 读不了，
     * 这里按需提取到 /tmp/z-ext-agent-cp-<pid>/ 下并缓存复用。
     */
    private static String resolveClasspathEntry(URL u) {
        try {
            String spec = u.toString();
            if (spec.startsWith("file:")) {
                return Path.of(u.toURI()).toString();
            }
            if (!spec.startsWith("jar:file:")) {
                return null;
            }
            String rest = spec.substring("jar:".length());
            int bang = rest.indexOf("!/");
            if (bang < 0) {
                return null;
            }
            Path outer = Path.of(java.net.URI.create(rest.substring(0, bang)));
            String inner = rest.substring(bang + 2);
            if (inner.endsWith("!/")) {
                inner = inner.substring(0, inner.length() - 2);
            }
            if (inner.isEmpty()) {
                return outer.toString();
            }
            return extractNested(outer, inner).toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static synchronized Path extractNested(Path outer, String inner) {
        try {
            Path cacheDir = Path.of(System.getProperty("java.io.tmpdir"),
                    "z-ext-agent-cp-" + ProcessHandle.current().pid());
            Files.createDirectories(cacheDir);
            try (java.util.jar.JarFile jar = new java.util.jar.JarFile(outer.toFile())) {
                java.util.jar.JarEntry entry = jar.getJarEntry(inner);
                if (entry != null && !entry.isDirectory()) {
                    Path target = cacheDir.resolve(inner.substring(inner.lastIndexOf('/') + 1));
                    if (!Files.exists(target)) {
                        try (InputStream in = jar.getInputStream(entry)) {
                            Files.copy(in, target);
                        }
                    }
                    return target;
                }
                // 目录（如 BOOT-INF/classes）：把该前缀下的条目解到目录
                Path dir = cacheDir.resolve(inner.replace('/', File.separatorChar));
                java.nio.file.Files.createDirectories(dir);
                String prefix = inner.endsWith("/") ? inner : inner + "/";
                java.util.Enumeration<java.util.jar.JarEntry> en = jar.entries();
                while (en.hasMoreElements()) {
                    java.util.jar.JarEntry e = en.nextElement();
                    if (!e.getName().startsWith(prefix) || e.isDirectory()) {
                        continue;
                    }
                    Path out = cacheDir.resolve(e.getName());
                    if (Files.exists(out)) {
                        continue;
                    }
                    Files.createDirectories(out.getParent());
                    try (InputStream in = jar.getInputStream(e)) {
                        Files.copy(in, out);
                    }
                }
                return dir;
            }
        } catch (Exception e) {
            throw new IllegalStateException("提取嵌套类路径失败: " + outer + "!/" + inner + " -> " + e, e);
        }
    }

    static String inferClassName(String source, String fileName) {
        String simple = fileName.endsWith(".java")
                ? fileName.substring(0, fileName.length() - 5) : fileName;
        int idx = simple.lastIndexOf('.');
        if (idx > 0) {
            simple = simple.substring(idx + 1);
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;").matcher(source);
        return m.find() ? m.group(1) + "." + simple : simple;
    }

    private static String sha256(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes)).substring(0, 16);
        } catch (Exception e) {
            return "";
        }
    }

    private static String option(List<String> args, String flag) {
        for (int i = 0; i < args.size() - 1; i++) {
            if (args.get(i).equals(flag)) {
                return args.get(i + 1);
            }
        }
        return null;
    }

    private static List<String> positional(List<String> args) {
        Set<String> withValue = Set.of("-o", "-f", "-c", "-cp");
        List<String> out = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (withValue.contains(a)) {
                i++;
                continue;
            }
            if (a.startsWith("-")) {
                continue;
            }
            out.add(a);
        }
        return out;
    }

    private static boolean wildcard(String p, int pi, String t, int ti) {
        int star = p.indexOf('*', pi);
        if (star < 0) {
            return p.length() - pi == t.length() - ti && p.regionMatches(pi, t, ti, p.length() - pi);
        }
        String head = p.substring(pi, star);
        if (!t.regionMatches(ti, head, 0, head.length())) {
            return false;
        }
        int from = ti + head.length();
        int next = star + 1;
        if (next >= p.length()) {
            return true;
        }
        for (int k = from; k <= t.length(); k++) {
            if (wildcard(p, next, t, k)) {
                return true;
            }
        }
        return false;
    }

    private static boolean wildcard(String pattern, String text) {
        return wildcard(pattern, 0, text, 0);
    }
}
