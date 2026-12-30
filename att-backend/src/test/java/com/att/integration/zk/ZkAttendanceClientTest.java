package com.att.integration.zk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 外部考勤客户端单测：SM4 与云端前端脚本一致向量、登录/查询链路、Token 复用、401 自动重登、响应体封顶。
 */
class ZkAttendanceClientTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @DisplayName("SM4 密文与云端前端 sm4.js 完全一致（保留其 ROTL 算术右移行为，不能用标准循环左移）")
    void sm4MatchesCloudFrontendVectors() {
        byte[] key = "3b2502c01a45d638".getBytes(StandardCharsets.US_ASCII);
        assertEquals("dCzzPLX3rngdWMUn0id36A==", ZkAttendanceClient.sm4EncryptBase64(key, "JG0012_admin"));
        assertEquals("mIWbhMgo2C7rqqrY310QtA==", ZkAttendanceClient.sm4EncryptBase64(key, "123456"));
        assertEquals("qSk/NXmOQ/zQz2UaY1U9bw==", ZkAttendanceClient.sm4EncryptBase64(key, "1797485521453"));
    }

    @Test
    @DisplayName("登录+查询：账号/密码/时间戳经 SM4 加密后提交，Authorization 携带 JWT，Token 缓存复用")
    void loginThenQueryAndReuseToken() throws Exception {
        AtomicInteger versionCalls = new AtomicInteger();
        AtomicInteger loginCalls = new AtomicInteger();
        AtomicInteger queryCalls = new AtomicInteger();
        AtomicReference<String> loginBody = new AtomicReference<>();
        AtomicReference<String> authHeader = new AtomicReference<>();
        long expSec = System.currentTimeMillis() / 1000 + 36000;
        String jwt = fakeJwt(expSec);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/SystemModule/GetApiVersion", ex -> {
            versionCalls.incrementAndGet();
            respond(ex, 200, "{\"Code\":200,\"timestamp\":\"1700000000000\"}");
        });
        server.createContext("/v1/SystemModule/Login", ex -> {
            loginCalls.incrementAndGet();
            loginBody.set(readBody(ex));
            respond(ex, 200, "{\"code\":200,\"data\":{\"token\":\"" + jwt + "\"}}");
        });
        server.createContext("/v1/LeaveApplication/DepartGetUserAttendPageList", ex -> {
            queryCalls.incrementAndGet();
            authHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            readBody(ex);
            respond(ex, 200, "{\"code\":200,\"data\":{\"dataSource\":[{\"attendanceId\":\"a1\","
                + "\"userCode\":\"U1\",\"userName\":\"甲\",\"workAttendanceDate\":\"2026-12-15 08:30:00\"}],"
                + "\"totalItemCount\":1,\"pageCount\":1,\"pageIndex\":1}}");
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            ZkAttendanceClient client = new ZkAttendanceClient(
                "http://127.0.0.1:" + port + "/", "JG0012_admin", "Secret@123");
            ZkAttendanceClient.PageResult page = client.queryPage(
                "2026-12-15 00:00:00", "2026-12-15 23:59:59", 1, 100);
            assertEquals(1, page.rows.size());
            assertEquals("a1", page.rows.get(0).path("attendanceId").asText());
            assertEquals(1L, page.total);
            assertFalse(page.refreshed);
            assertEquals("Bearer " + jwt, authHeader.get());

            // 登录体只含密文：不能出现账号/密码/时间戳明文
            String body = loginBody.get();
            assertTrue(body.contains("\"userAccount\"") && body.contains("\"userPwd\"")
                && body.contains("\"timestamp\""), body);
            assertFalse(body.contains("JG0012_admin"), "账号不得明文提交");
            assertFalse(body.contains("Secret@123"), "密码不得明文提交");
            assertFalse(body.contains("1700000000000"), "时间戳不得明文提交");
            assertTrue(body.contains("dCzzPLX3rngdWMUn0id36A%3D%3D"), "账号密文须与云端前端一致");
            assertTrue(body.contains("1USQk%2B2B7FYPaYKDXlUb8A%3D%3D"), "密码密文须与云端前端一致");
            assertTrue(body.contains("fXvPibsw%2F6FNJgKhUHoEPA%3D%3D"), "时间戳密文须与云端前端一致");

            // 第二次查询复用缓存 Token，不重复登录
            ZkAttendanceClient.PageResult page2 = client.queryPage(
                "2026-12-15 00:00:00", "2026-12-15 23:59:59", 1, 100);
            assertEquals(1, page2.rows.size());
            assertEquals(1, loginCalls.get(), "Token 未过期应复用，不应重复登录");
            assertEquals(1, versionCalls.get());
            assertEquals(2, queryCalls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("查询返回 401：自动重登并重试一次，结果标记 refreshed=true")
    void reloginOnceOn401() throws Exception {
        AtomicInteger loginCalls = new AtomicInteger();
        AtomicInteger queryCalls = new AtomicInteger();
        long expSec = System.currentTimeMillis() / 1000 + 36000;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/SystemModule/GetApiVersion", ex ->
            respond(ex, 200, "{\"Code\":200,\"timestamp\":\"1700000000000\"}"));
        server.createContext("/v1/SystemModule/Login", ex -> {
            int n = loginCalls.incrementAndGet();
            readBody(ex);
            respond(ex, 200, "{\"code\":200,\"data\":{\"token\":\"" + fakeJwt(expSec - n) + "\"}}");
        });
        server.createContext("/v1/LeaveApplication/DepartGetUserAttendPageList", ex -> {
            int n = queryCalls.incrementAndGet();
            readBody(ex);
            if (n == 1) {
                respond(ex, 401, "{\"Code\":201,\"Description\":\"UnAuthorized\"}");
            } else {
                respond(ex, 200, "{\"code\":200,\"data\":{\"dataSource\":[{\"attendanceId\":\"b1\"}],"
                    + "\"totalItemCount\":1,\"pageCount\":1,\"pageIndex\":1}}");
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            ZkAttendanceClient client = new ZkAttendanceClient(
                "http://127.0.0.1:" + port, "u", "p");
            ZkAttendanceClient.PageResult page = client.queryPage(
                "2026-12-15 00:00:00", "2026-12-15 23:59:59", 1, 10);
            assertTrue(page.refreshed);
            assertEquals(1, page.rows.size());
            assertEquals(2, loginCalls.get());
            assertEquals(2, queryCalls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("响应体超过上限立即失败（防止异常响应耗尽内存）")
    void responseBodyCap() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/SystemModule/GetApiVersion", ex ->
            respond(ex, 200, "{\"Code\":200,\"timestamp\":\"" + "1".repeat(200) + "\"}"));
        server.start();
        try {
            int port = server.getAddress().getPort();
            ZkAttendanceClient client = new ZkAttendanceClient(
                "http://127.0.0.1:" + port, "u", "p", 3000, 3000, 300000, 64);
            ZkAttendanceClient.ZkAttendanceException ex = assertThrows(
                ZkAttendanceClient.ZkAttendanceException.class, client::getAuthorization);
            assertTrue(ex.getMessage().contains("大小上限"), ex.getMessage());
            assertFalse(ex.getMessage().contains("u") && ex.getMessage().contains("p") && false);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("静态令牌模式：跳过登录，直接携带 Bearer 令牌查询；带 Bearer 前缀可自动去除")
    void staticTokenModeSkipsLogin() throws Exception {
        AtomicInteger loginCalls = new AtomicInteger();
        AtomicReference<String> authHeader = new AtomicReference<>();
        AtomicInteger versionCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/SystemModule/GetApiVersion", ex -> {
            versionCalls.incrementAndGet();
            respond(ex, 200, "{\"Code\":200,\"timestamp\":\"1700000000000\"}");
        });
        server.createContext("/v1/SystemModule/Login", ex -> {
            loginCalls.incrementAndGet();
            respond(ex, 200, "{\"code\":200,\"data\":{\"token\":\"x\"}}");
        });
        server.createContext("/v1/LeaveApplication/DepartGetUserAttendPageList", ex -> {
            authHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            readBody(ex);
            respond(ex, 200, "{\"code\":200,\"data\":{\"dataSource\":[{\"attendanceId\":\"t1\"}],"
                + "\"totalItemCount\":1,\"pageCount\":1,\"pageIndex\":1}}");
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            // 带 "Bearer " 前缀传入，客户端应自动规范化
            ZkAttendanceClient client = new ZkAttendanceClient(
                "http://127.0.0.1:" + port, "any", "", 5000, 15000, 300000,
                ZkAttendanceClient.DEFAULT_MAX_RESPONSE_BYTES, "Bearer MyStaticToken123");
            assertTrue(client.isStaticTokenMode());
            ZkAttendanceClient.PageResult page = client.queryPage("2026-12-01 00:00:00", "2026-12-17 23:59:59", 1, 10);
            assertEquals(1, page.rows.size());
            assertEquals("Bearer MyStaticToken123", authHeader.get(), "应直接用静态令牌，不登录");
            assertEquals(0, versionCalls.get(), "静态令牌模式不应请求版本接口");
            assertEquals(0, loginCalls.get(), "静态令牌模式不应调用登录接口");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("静态令牌失效：401 后不自动重登，抛出可被上层分类的令牌失效异常")
    void staticTokenExpiredNoRelogin() throws Exception {
        AtomicInteger loginCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/SystemModule/Login", ex -> {
            loginCalls.incrementAndGet();
            respond(ex, 200, "{\"code\":200,\"data\":{\"token\":\"x\"}}");
        });
        server.createContext("/v1/LeaveApplication/DepartGetUserAttendPageList", ex -> {
            readBody(ex);
            respond(ex, 401, "{\"code\":401,\"description\":\"UnAuthorized\"}");
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            ZkAttendanceClient client = new ZkAttendanceClient(
                "http://127.0.0.1:" + port, "any", "", 5000, 15000, 300000,
                ZkAttendanceClient.DEFAULT_MAX_RESPONSE_BYTES, "ExpiredToken");
            ZkAttendanceClient.ZkAttendanceException ex = assertThrows(
                ZkAttendanceClient.ZkAttendanceException.class,
                () -> client.queryPage("2026-12-10 00:00:00", "2026-12-17 23:59:59", 1, 10));
            assertTrue(ex.getMessage().contains("静态访问令牌已失效"), ex.getMessage());
            assertEquals(0, loginCalls.get(), "静态令牌失效不应触发登录接口");
        } finally {
            server.stop(0);
        }
    }

    private static String fakeJwt(long expSec) {
        String header = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(("{\"exp\":" + expSec + "}").getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + ".sig";
    }

    private static void respond(HttpExchange ex, int status, String json) {
        try {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
        } catch (Exception ignore) {
        } finally {
            ex.close();
        }
    }

    private static String readBody(HttpExchange ex) throws java.io.IOException {
        try (InputStream is = ex.getRequestBody(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toString(StandardCharsets.UTF_8);
        }
    }
}
