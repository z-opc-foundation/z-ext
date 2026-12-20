package com.zifang.z.ext.agent;

import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * z-ext agent 入口（premain / agentmain）。
 * <p>
 * 参数 {@code out=<端口文件路径>}：服务启动后把 {"port":N,"token":"..."} 写进该文件，
 * 客户端读它建连。只依赖 JDK（HttpServer / Instrumentation），不捆绑 z-ext 任何类；
 * 全部操作在运行期反射目标 JVM 已加载的 {@code ExtRegistry}。
 */
public final class ExtAgent {

    private ExtAgent() {
    }

    public static void premain(String args, Instrumentation inst) {
        agentmain(args, inst);
    }

    public static void agentmain(String args, Instrumentation inst) {
        try {
            boot(args, inst);
        } catch (Throwable t) {
            // agent 阶段不得影响目标进程
            System.err.println("[z-ext-agent] 启动失败: " + t);
        }
    }

    private static void boot(String args, Instrumentation inst) throws Exception {
        ExtAgentServer server = Holder.INSTANCE;
        boolean fresh = server == null;
        if (fresh) {
            synchronized (ExtAgent.class) {
                server = Holder.INSTANCE;
                if (server == null) {
                    server = new ExtAgentServer(
                            new ExtAgentCommands(inst, ExtReflect.find(inst)), newToken());
                    server.start();
                    Holder.INSTANCE = server;
                }
            }
        }
        // 每次 attach（含重入）都重写端口文件，客户端据此复用已有服务
        String out = arg(args, "out");
        if (out != null) {
            String json = "{\"port\":" + server.port() + ",\"token\":\"" + server.token() + "\",\"pid\":"
                    + ProcessHandle.current().pid() + "}";
            Path file = Path.of(out);
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, json, StandardCharsets.UTF_8);
        }
        if (fresh) {
            // agent 阶段用 System.err（stderr 不影响宿主标准输入输出协议，也便于排障）
            System.err.println("[z-ext-agent] 就绪，监听 127.0.0.1:" + server.port());
        }
    }

    private static String arg(String args, String name) {
        if (args == null) {
            return null;
        }
        for (String pair : args.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).trim().equals(name)) {
                return pair.substring(eq + 1).trim();
            }
        }
        return null;
    }

    private static String newToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** 单例持有（premain + agentmain 双入口只起一个服务） */
    private static final class Holder {
        private static volatile ExtAgentServer INSTANCE;
    }
}
