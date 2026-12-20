package com.zifang.z.ext.agent;

import org.jetbrains.java.decompiler.api.Decompiler;
import org.jetbrains.java.decompiler.main.extern.IContextSource;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.Manifest;

/**
 * 用 Vineflower 把单个 class 字节反编译成可直接编辑回灌的 Java 源码。
 * 输入只给目标类自己的字节（不解析宿主 classpath），Vineflower 对缺失类型按名称保留。
 */
final class ClassDecompiler {

    private ClassDecompiler() {
    }

    /** 传入内部名（如 demo/greet/FormalGreet）与 class 字节，返回 Java 源码 */
    static String decompile(String internalName, byte[] classBytes) {
        String entry = internalName + ".class";
        Map<String, byte[]> single = new LinkedHashMap<>();
        single.put(entry, classBytes);
        Map<String, String> out = new LinkedHashMap<>();

        IContextSource source = new IContextSource() {
            @Override
            public String getName() {
                return "z-ext-agent";
            }

            @Override
            public Entries getEntries() {
                return new Entries(
                        Collections.singletonList(new Entry(entry, Entry.BASE_VERSION)),
                        Collections.emptyList(), Collections.emptyList());
            }

            @Override
            public boolean isLazy() {
                return true;
            }

            @Override
            public boolean hasClass(String name) {
                return single.containsKey(name);
            }

            @Override
            public byte[] getClassBytes(String name) {
                return single.get(name);
            }

            @Override
            public InputStream getInputStream(String name) {
                byte[] b = single.get(name);
                return b == null ? null : new ByteArrayInputStream(b);
            }

            @Override
            public IOutputSink createOutputSink(final IResultSaver saver) {
                return new IOutputSink() {
                    @Override
                    public void begin() {
                    }

                    @Override
                    public void acceptClass(String qualifiedName, String fileName, String content, int[] mapping) {
                        out.put(qualifiedName, content);
                    }

                    @Override
                    public void acceptDirectory(String directory) {
                    }

                    @Override
                    public void acceptOther(String path) {
                    }

                    @Override
                    public void close() {
                    }
                };
            }
        };

        IResultSaver saver = new IResultSaver() {
            @Override
            public void saveFolder(String path) {
            }

            @Override
            public void copyFile(String source, String path, String entryName) {
            }

            @Override
            public void saveClassFile(String path, String qualifiedName, String entryName, String content, int[] mapping) {
                out.put(qualifiedName, content);
            }

            @Override
            public void createArchive(String path, String archiveName, Manifest manifest) {
            }

            @Override
            public void saveDirEntry(String path, String archiveName, String entryName) {
            }

            @Override
            public void copyEntry(String source, String path, String archiveName, String entry) {
            }

            @Override
            public void saveClassEntry(String path, String archiveName, String qualifiedName, String entryName, String content) {
                out.put(qualifiedName, content);
            }

            @Override
            public void closeArchive(String path, String archiveName) {
            }
        };

        Decompiler.builder()
                .inputs(source)
                .output(saver)
                .option(IFernflowerPreferences.LOG_LEVEL, "WARN")
                .option(IFernflowerPreferences.THREADS, "1")
                .option(IFernflowerPreferences.REMOVE_BRIDGE, "1")
                .option(IFernflowerPreferences.REMOVE_SYNTHETIC, "1")
                .option(IFernflowerPreferences.DECOMPILE_INNER, "1")
                .option(IFernflowerPreferences.DECOMPILE_GENERIC_SIGNATURES, "1")
                .option(IFernflowerPreferences.USE_DEBUG_VAR_NAMES, "1")
                .logger(new IFernflowerLogger() {
                    {
                        setSeverity(Severity.WARN);
                    }

                    @Override
                    public void writeMessage(String message, Severity severity) {
                        // 静默：反编译告警不污染控制通道输出
                    }

                    @Override
                    public void writeMessage(String message, Severity severity, Throwable t) {
                        // 静默
                    }
                })
                .build()
                .decompile();

        String src = out.get(internalName.replace('.', '/'));
        if (src == null && !out.isEmpty()) {
            src = out.values().iterator().next();
        }
        if (src == null) {
            throw new IllegalStateException("Vineflower 未产出源码: " + internalName);
        }
        return src;
    }
}
