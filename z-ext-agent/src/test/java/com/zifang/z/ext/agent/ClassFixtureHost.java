package com.zifang.z.ext.agent;

import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * 类级命令端到端 fixture：起一个回环 HTTP 服务暴露 ModifiableTarget.value()，
 * 测试通过 HTTP 观察 jad/mc/redefine/rollback 前后的行为变化。
 */
public final class ClassFixtureHost {

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        server.createContext("/value", ex -> {
            byte[] body = new ModifiableTarget().value().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        System.out.println("READY pid=" + ProcessHandle.current().pid()
                + " port=" + server.getAddress().getPort());
        System.out.flush();
        while (true) {
            Thread.sleep(200);
        }
    }
}
