package com.zifang.z.ext.agent;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 端到端 attach 集成测试：起目标 JVM（注册 greeter 扩展点）→ attach → 走 HTTP 控制通道
 * 执行 list/show/active/invoke/mock/reset-mocks/unregister → 断言。
 */
class AttachIntegrationTest {

    private static Path buildAgentJar() throws Exception {
        Path classes = Path.of("target/classes").toAbsolutePath();
        if (!Files.isDirectory(classes)) {
            return null;
        }
        Manifest manifest = new Manifest();
        Attributes attrs = manifest.getMainAttributes();
        attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attrs.putValue("Premain-Class", "com.zifang.z.ext.agent.ExtAgent");
        attrs.putValue("Agent-Class", "com.zifang.z.ext.agent.ExtAgent");
        attrs.putValue("Can-Redefine-Classes", "true");
        attrs.putValue("Can-Retransform-Classes", "true");
        attrs.putValue("Class-Path", classes.toUri().toString());
        Path dir = Path.of(System.getProperty("java.io.tmpdir"), "z-ext-agent-it");
        Files.createDirectories(dir);
        Path jar = dir.resolve("z-ext-agent-it.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            // 仅 manifest：类经 Class-Path 指向 target/classes
        }
        return jar;
    }

    private record Child(Process process, long pid) {
    }

    private static Child startChild(Class<?> mainClass) throws Exception {
        String java = ProcessHandle.current().info().command().orElse("java");
        String cp = System.getProperty("java.class.path");
        Process process = new ProcessBuilder(java, "-cp", cp, mainClass.getName())
                .redirectErrorStream(true)
                .start();
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        String line = reader.readLine();
        long deadline = System.currentTimeMillis() + 20_000;
        while ((line == null || !line.startsWith("READY")) && System.currentTimeMillis() < deadline) {
            line = reader.readLine();
        }
        assumeTrue(line != null && line.startsWith("READY"), "子进程未能启动");
        Matcher m = Pattern.compile("pid=(\\d+)").matcher(line);
        long declared = m.find() ? Long.parseLong(m.group(1)) : process.pid();
        return new Child(process, declared);
    }

    @Test
    void attachAndControlExtRegistry() throws Exception {
        Path agentJar = buildAgentJar();
        assumeTrue(agentJar != null, "缺 target/classes，跳过 attach 集成测试");
        Child child = startChild(FixtureExtHost.class);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        try {
            Path portFile = Path.of(System.getProperty("java.io.tmpdir"), "z-ext-agent-" + child.pid() + ".json");
            Files.deleteIfExists(portFile);
            com.sun.tools.attach.VirtualMachine vm =
                    com.sun.tools.attach.VirtualMachine.attach(String.valueOf(child.pid()));
            try {
                vm.loadAgent(agentJar.toString(), "out=" + portFile);
                long deadline = System.currentTimeMillis() + 10_000;
                while (!Files.exists(portFile) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(100);
                }
                assertTrue(Files.exists(portFile), "端口文件未生成");
                String json = Files.readString(portFile, StandardCharsets.UTF_8);
                int port = Integer.parseInt(extract(json, "port"));
                String token = extractString(json, "token");

                String list = call(http, port, token, "list");
                assertTrue(list.contains("\"ok\":true"), list);
                assertTrue(list.contains("\"point\":\"greeter\""), list);

                String show = call(http, port, token, "show greeter");
                assertTrue(show.contains("platformGreeter") && show.contains("customGreeter"), show);

                String invDefault = call(http, port, token, "invoke greeter hello zifang");
                assertTrue(invDefault.contains("platform,zifang"), invDefault);

                String active = call(http, port, token, "active greeter customGreeter");
                assertTrue(active.contains("\"ok\":true"), active);
                String invCustom = call(http, port, token, "invoke greeter hello zifang");
                assertTrue(invCustom.contains("custom,zifang"), invCustom);

                String mock = call(http, port, token, "mock greeter mockBoom throw boom-msg");
                assertTrue(mock.contains("\"ok\":true"), mock);
                call(http, port, token, "active greeter mockBoom");
                String invBoom = call(http, port, token, "invoke greeter hello zifang");
                assertTrue(invBoom.contains("IllegalStateException") && invBoom.contains("boom-msg"), invBoom);

                String reset = call(http, port, token, "reset-mocks");
                assertTrue(reset.contains("greeter:mockBoom"), reset);
                String afterReset = call(http, port, token, "invoke greeter hello zifang");
                assertTrue(afterReset.contains("platform,zifang"), afterReset);

                String unreg = call(http, port, token, "unregister greeter customGreeter");
                assertTrue(unreg.contains("\"ok\":true"), unreg);
                String bad = call(http, port, token, "unregister greeter customGreeter");
                assertTrue(bad.contains("\"ok\":false"), bad);

                String deact = call(http, port, token, "deactivate greeter");
                assertTrue(deact.contains("\"ok\":true"), deact);

                // token 校验：错误 token 被拒
                String denied = call(http, port, "wrong-token", "list");
                assertFalse(denied.contains("\"ok\":true"), denied);

                // 重入 attach：再次 loadAgent 应复用已有服务并重写端口文件（同 port/token）
                Files.deleteIfExists(portFile);
                vm.loadAgent(agentJar.toString(), "out=" + portFile);
                deadline = System.currentTimeMillis() + 10_000;
                while (!Files.exists(portFile) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(100);
                }
                assertTrue(Files.exists(portFile), "重入 attach 后端口文件未重写");
                String json2 = Files.readString(portFile, StandardCharsets.UTF_8);
                assertTrue(extract(json2, "port").equals(String.valueOf(port))
                        && extractString(json2, "token").equals(token), "重入 attach 应复用已有服务: " + json2);

                post(http, port, token, "/shutdown");
            } finally {
                vm.detach();
            }
        } finally {
            child.process().destroyForcibly();
        }
    }

    @Test
    void jadCompileRedefineHistoryAndRollback() throws Exception {
        Path agentJar = buildAgentJar();
        assumeTrue(agentJar != null, "缺 target/classes，跳过 attach 集成测试");
        String java = ProcessHandle.current().info().command().orElse("java");
        Process process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                ClassFixtureHost.class.getName()).redirectErrorStream(true).start();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            String ready = reader.readLine();
            long deadline = System.currentTimeMillis() + 20_000;
            while ((ready == null || !ready.startsWith("READY")) && System.currentTimeMillis() < deadline) {
                ready = reader.readLine();
            }
            assumeTrue(ready != null && ready.startsWith("READY"), "类级 fixture 未能启动: " + ready);
            Matcher pm = Pattern.compile("pid=(\\d+)").matcher(ready);
            assertTrue(pm.find(), "READY 缺 pid: " + ready);
            long pid = Long.parseLong(pm.group(1));
            Matcher om = Pattern.compile("port=(\\d+)").matcher(ready);
            assertTrue(om.find(), "READY 缺 port: " + ready);
            String hostPort = om.group(1);
            String endpoint = "http://127.0.0.1:" + hostPort + "/value";

            assertTrue("v1".equals(httpGet(http, endpoint)), "fixture 初始返回值应为 v1");

            Path portFile = Path.of(System.getProperty("java.io.tmpdir"), "z-ext-agent-" + pid + ".json");
            Files.deleteIfExists(portFile);
            Path workDir = Files.createTempDirectory("z-ext-agent-class-it");
            com.sun.tools.attach.VirtualMachine vm =
                    com.sun.tools.attach.VirtualMachine.attach(String.valueOf(pid));
            try {
                vm.loadAgent(agentJar.toString(), "out=" + portFile);
                deadline = System.currentTimeMillis() + 10_000;
                while (!Files.exists(portFile) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(100);
                }
                assertTrue(Files.exists(portFile), "端口文件未生成");
                String json = Files.readString(portFile, StandardCharsets.UTF_8);
                int port = Integer.parseInt(extract(json, "port"));
                String token = extractString(json, "token");

                String sc = call(http, port, token, "sc com.zifang.z.ext.agent.ModifiableTarget");
                assertTrue(sc.contains("\"count\":1") && sc.contains("com.zifang.z.ext.agent.ModifiableTarget"), sc);

                String jad = call(http, port, token, "jad com.zifang.z.ext.agent.ModifiableTarget");
                assertTrue(jad.contains("\"ok\":true") && jad.contains("return \\\"v1\\\";"), jad);

                Path srcDir = workDir.resolve("src");
                String jadOut = call(http, port, token,
                        "jad com.zifang.z.ext.agent.ModifiableTarget -o " + srcDir);
                assertTrue(jadOut.contains("\"ok\":true"), jadOut);
                Path javaFile = srcDir.resolve("ModifiableTarget.java");
                assertTrue(Files.exists(javaFile), "jad -o 未写出源码: " + jadOut);
                String source = Files.readString(javaFile, StandardCharsets.UTF_8).replace("\"v1\"", "\"v2-hot\"");
                Files.writeString(javaFile, source, StandardCharsets.UTF_8);

                // mc 只编译写出 class 文件，再用 redefine -f 热替换
                Path classOutDir = workDir.resolve("classes");
                String mc = call(http, port, token, "mc -f " + javaFile + " -o " + classOutDir);
                assertTrue(mc.contains("\"success\":true"), mc);
                Path classFile = classOutDir.resolve("com/zifang/z/ext/agent/ModifiableTarget.class");
                assertTrue(Files.exists(classFile), "mc 未产出 class: " + mc);

                String red = call(http, port, token,
                        "redefine com.zifang.z.ext.agent.ModifiableTarget -f " + classFile);
                assertTrue(red.contains("\"ok\":true") && red.contains("\"version\":1"), red);
                assertTrue("v2-hot".equals(httpGet(http, endpoint)), "redefine 后行为应变为 v2-hot");

                // mc --redefine 一步热替换
                String inlineSource = "package com.zifang.z.ext.agent;"
                        + " public class ModifiableTarget {"
                        + " public String value() { return \"v3-hot\"; } }";
                String mcRedefine = call(http, port, token,
                        "mc com.zifang.z.ext.agent.ModifiableTarget -c '" + inlineSource + "' --redefine");
                assertTrue(mcRedefine.contains("\"success\":true") && mcRedefine.contains("\"version\":2"), mcRedefine);
                assertTrue("v3-hot".equals(httpGet(http, endpoint)), "mc --redefine 后行为应变为 v3-hot");

                String history = call(http, port, token, "history com.zifang.z.ext.agent.ModifiableTarget");
                assertTrue(history.contains("original") && history.contains("\"currentVersion\":2"), history);

                // 默认回滚到上一版（v2-hot），再回滚到原始版（v1）
                String rb1 = call(http, port, token, "rollback com.zifang.z.ext.agent.ModifiableTarget");
                assertTrue(rb1.contains("\"restoredVersion\":1"), rb1);
                assertTrue("v2-hot".equals(httpGet(http, endpoint)), "回滚后应回到 v2-hot");
                String rb2 = call(http, port, token, "rollback com.zifang.z.ext.agent.ModifiableTarget 0");
                assertTrue(rb2.contains("\"restoredVersion\":0"), rb2);
                assertTrue("v1".equals(httpGet(http, endpoint)), "回滚到 v0 后应回到 v1");

                post(http, port, token, "/shutdown");
            } finally {
                vm.detach();
            }
        } finally {
            process.destroyForcibly();
        }
    }

    private static String httpGet(HttpClient http, String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body();
    }

    private static String call(HttpClient http, int port, String token, String cmd) throws Exception {
        String encoded = URLEncoder.encode(cmd, StandardCharsets.UTF_8);
        return post(http, port, token, "/card?cmd=" + encoded).body();
    }

    private static HttpResponse<String> post(HttpClient http, int port, String token, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("X-Ext-Agent-Token", token)
                .POST(HttpRequest.BodyPublishers.ofString("", StandardCharsets.UTF_8))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String extract(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\":(\\d+)").matcher(json);
        assertTrue(m.find(), "缺少 " + key + ": " + json);
        return m.group(1);
    }

    private static String extractString(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\":\"([^\"]+)\"").matcher(json);
        assertTrue(m.find(), "缺少 " + key + ": " + json);
        return m.group(1);
    }
}
