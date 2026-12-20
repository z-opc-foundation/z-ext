package com.zifang.z.ext.agent;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * 目标 JVM 内的 z-ext 控制服务：JDK 内置 HttpServer，本地回环 + token 校验。
 * <ul>
 *   <li>POST /card?cmd=...  → 执行 ext 命令并同步返回 JSON 结果</li>
 *   <li>POST /shutdown      → 关闭服务</li>
 * </ul>
 * 全部接口要求 X-Ext-Agent-Token 头匹配，token 只经本地端口文件传递。
 */
final class ExtAgentServer {

    private final ExtAgentCommands commands;
    private final String token;
    private volatile HttpServer server;

    ExtAgentServer(ExtAgentCommands commands, String token) {
        this.commands = commands;
        this.token = token;
    }

    void start() throws IOException {
        HttpServer hs = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        hs.setExecutor(Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "z-ext-agent-server");
            t.setDaemon(true);
            return t;
        }));
        hs.createContext("/card", this::handleCommand);
        hs.createContext("/shutdown", ex -> guarded(ex, () -> {
            requirePost(ex);
            write(ex, 200, json(ok("已于 200ms 后关闭 agent 服务")));
            new Thread(() -> {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ignored) {
                }
                HttpServer s = server;
                if (s != null) {
                    s.stop(0);
                }
            }, "z-ext-agent-shutdown").start();
        }));
        server = hs;
        hs.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    String token() {
        return token;
    }

    void shutdown() {
        HttpServer s = server;
        if (s != null) {
            s.stop(0);
        }
    }

    // ---------------------------------------------------------------- 处理器

    private void handleCommand(HttpExchange ex) {
        try {
            guarded(ex, () -> {
                requirePost(ex);
                String cmd = query(ex, "cmd");
                if (cmd == null || cmd.isBlank()) {
                    write(ex, 400, json(error("cmd 参数为空")));
                    return;
                }
                Map<String, Object> result = commands.handle(URLDecoder.decode(cmd, StandardCharsets.UTF_8));
                write(ex, 200, json(result));
            });
        } catch (Throwable t) {
            // guarded 内部已关闭 response；这里再兜一层避免异常冒泡打断 HttpServer 线程
        }
    }

    private interface Action {
        void run() throws Exception;
    }

    private void guarded(HttpExchange ex, Action action) throws IOException {
        try {
            String provided = ex.getRequestHeaders().getFirst("X-Ext-Agent-Token");
            if (provided == null || !provided.equals(token)) {
                write(ex, 401, json(error("token 不匹配")));
                return;
            }
            action.run();
        } catch (Exception e) {
            write(ex, 500, json(error(String.valueOf(e))));
        } finally {
            ex.close();
        }
    }

    private void requirePost(HttpExchange ex) {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            throw new IllegalStateException("只接受 POST");
        }
    }

    private static String query(HttpExchange ex, String name) {
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) {
            return null;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }

    private static void write(HttpExchange ex, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    // ---------------------------------------------------------------- JSON

    static Map<String, Object> ok(Object data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("data", data);
        return out;
    }

    static Map<String, Object> error(String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", message);
        return out;
    }

    static String json(Map<String, Object> value) {
        StringBuilder sb = new StringBuilder();
        writeJson(sb, value);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void writeJson(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean || value instanceof Number) {
            sb.append(value);
        } else if (value instanceof String s) {
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            sb.append('"');
        } else if (value instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeJson(sb, String.valueOf(e.getKey()));
                sb.append(':');
                writeJson(sb, e.getValue());
            }
            sb.append('}');
        } else if (value instanceof Iterable<?> iterable) {
            sb.append('[');
            boolean first = true;
            for (Object item : iterable) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeJson(sb, item);
            }
            sb.append(']');
        } else {
            writeJson(sb, String.valueOf(value));
        }
    }
}
