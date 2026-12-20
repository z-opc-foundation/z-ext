package com.zifang.z.ext.agent;

import com.sun.tools.attach.VirtualMachine;
import com.sun.tools.attach.VirtualMachineDescriptor;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * z-ext-agent 客户端 CLI（对标 arthas 的 as.sh）：
 * <pre>
 *   java -jar z-ext-agent.jar list                    列出可 attach 的 JVM
 *   java -jar z-ext-agent.jar attach &lt;pid&gt;            进入交互模式（quit 退出）
 *   java -jar z-ext-agent.jar attach &lt;pid&gt; -c "list"  一次性命令
 * </pre>
 * 纯 JDK，不依赖 z-ext / z-util，可直接作为 agent jar 被 attach 加载。
 */
public final class ExtAgentClient {

    private ExtAgentClient() {
    }

    public static void main(String[] args) {
        if (args.length == 0 || "help".equals(args[0]) || "--help".equals(args[0]) || "-h".equals(args[0])) {
            printUsage();
            return;
        }
        try {
            String sub = args[0];
            if ("list".equals(sub)) {
                for (VirtualMachineDescriptor d : VirtualMachine.list()) {
                    System.out.println(d.id() + "  " + d.displayName());
                }
                return;
            }
            if (!"attach".equals(sub)) {
                printUsage();
                System.exit(1);
                return;
            }
            if (args.length < 2) {
                System.err.println("用法: z-ext-agent attach <pid> [-c <command>]");
                System.exit(1);
                return;
            }
            long pid = Long.parseLong(args[1]);
            String oneshot = null;
            for (int i = 2; i < args.length; i++) {
                if (("-c".equals(args[i]) || "--command".equals(args[i])) && i + 1 < args.length) {
                    oneshot = args[++i];
                }
            }
            try (Session session = Session.attach(pid)) {
                System.err.println("attached pid=" + pid + " port=" + session.port);
                if (oneshot != null) {
                    System.out.println(session.execute(oneshot));
                    return;
                }
                repl(session);
            }
        } catch (Exception e) {
            System.err.println("z-ext-agent: " + e.getMessage());
            System.exit(1);
        }
    }

    private static void repl(Session session) throws Exception {
        System.out.println("已连接（ext：list/show/active/deactivate/enable/mock/unregister/invoke/reset-mocks；"
                + "类级：sc/jad/mc/redefine/history/rollback；quit 退出）");
        Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8);
        while (true) {
            System.out.print("ext> ");
            System.out.flush();
            if (!scanner.hasNextLine()) {
                break;
            }
            String line = scanner.nextLine().trim();
            if (line.isEmpty()) {
                continue;
            }
            if ("quit".equals(line) || "exit".equals(line) || "detach".equals(line)) {
                break;
            }
            if ("shutdown".equals(line)) {
                session.shutdown();
                System.out.println("目标内 agent 服务已关闭");
                break;
            }
            System.out.println(session.execute(line));
        }
    }

    private static void printUsage() {
        System.out.println("用法: java -jar z-ext-agent.jar list | attach <pid> [-c <command>]");
    }

    /** attach 会话：attach 目标 JVM → loadAgent → 读端口文件 → HTTP 调用 */
    static final class Session implements AutoCloseable {

        private final HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        private VirtualMachine vm;
        private int port = -1;
        private String token;

        static Session attach(long pid) throws Exception {
            Session s = new Session();
            Path agentJar = findAgentJar();
            if (agentJar == null) {
                throw new IllegalStateException("找不到 z-ext-agent jar（请用完整 jar 运行客户端，或用 -Dzext.agent.jar=... 指定）");
            }
            s.vm = VirtualMachine.attach(String.valueOf(pid));
            Path portFile = Path.of(System.getProperty("java.io.tmpdir"), "z-ext-agent-" + pid + ".json");
            Files.deleteIfExists(portFile);
            s.vm.loadAgent(agentJar.toString(), "out=" + portFile);
            s.waitPortFile(portFile);
            return s;
        }

        private void waitPortFile(Path file) throws Exception {
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline) {
                if (Files.exists(file)) {
                    String json = Files.readString(file, StandardCharsets.UTF_8);
                    this.port = extractInt(json, "port");
                    this.token = extractString(json, "token");
                    return;
                }
                Thread.sleep(100);
            }
            throw new IllegalStateException("等待 agent 端口文件超时: " + file);
        }

        String execute(String command) throws Exception {
            String encoded = URLEncoder.encode(command, StandardCharsets.UTF_8);
            HttpResponse<String> resp = post("/card?cmd=" + encoded);
            if (resp.statusCode() != 200) {
                return "HTTP " + resp.statusCode() + " " + resp.body();
            }
            return resp.body();
        }

        void shutdown() throws Exception {
            if (port > 0) {
                post("/shutdown");
            }
        }

        private HttpResponse<String> post(String path) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("X-Ext-Agent-Token", token)
                    .POST(HttpRequest.BodyPublishers.ofString("", StandardCharsets.UTF_8))
                    .build();
            return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }

        @Override
        public void close() throws Exception {
            if (vm != null) {
                vm.detach();
                vm = null;
            }
        }

        /** 从当前 classpath/自身 jar 找 agent jar；可用 -Dzext.agent.jar=... 覆盖 */
        static Path findAgentJar() {
            String override = System.getProperty("zext.agent.jar");
            if (override != null && !override.isBlank()) {
                return Path.of(override);
            }
            try {
                var codeSource = ExtAgentClient.class.getProtectionDomain().getCodeSource();
                if (codeSource != null) {
                    Path p = Path.of(codeSource.getLocation().toURI());
                    if (p.toString().endsWith(".jar")) {
                        return p;
                    }
                }
            } catch (Exception ignored) {
                // 落到 classpath 扫描
            }
            String cp = System.getProperty("java.class.path", "");
            for (String entry : cp.split(java.io.File.pathSeparator)) {
                if (entry.endsWith("z-ext-agent.jar")) {
                    return Path.of(entry);
                }
            }
            return null;
        }

        private static int extractInt(String json, String key) {
            Matcher m = Pattern.compile("\"" + key + "\":(\\d+)").matcher(json);
            if (!m.find()) {
                throw new IllegalStateException("端口文件缺少 " + key + ": " + json);
            }
            return Integer.parseInt(m.group(1));
        }

        private static String extractString(String json, String key) {
            Matcher m = Pattern.compile("\"" + key + "\":\"([^\"]+)\"").matcher(json);
            if (!m.find()) {
                throw new IllegalStateException("端口文件缺少 " + key + ": " + json);
            }
            return m.group(1);
        }
    }
}
