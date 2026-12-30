package com.att.integration.zk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * 中控智慧云考勤接口客户端（仅依赖 JDK + Jackson）。
 * <p>
 * 鉴权协议严格对齐中控前端 static/js/app.ec5af2a7.js 的 login()（2026-12-17 抓包逐字段核对一致）：
 * <ol>
 *   <li>GET /v1/SystemModule/GetApiVersion 取 timestamp（整形毫秒，转字符串）；</li>
 *   <li>SM4-ECB(PKCS7, key=3b2502c01a45d638) + Base64 加密 username / password / timestamp，
 *       并把结果中的 + / ? # &amp; = 逐个替换为 %2B %2F %3F %23 %26 %3D（前端逐字符替换等价）；</li>
 *   <li>POST /v1/SystemModule/Login?userAccount=&amp;userPwd=，body 为
 *       {"userAccount":密文账号,"userPwd":密文密码,"timestamp":密文时间戳}，取 data.token；</li>
 *   <li>Token 内存缓存，从 JWT exp 解析过期时间，过期前 5 分钟自动重新登录；</li>
 *   <li>只读查询：POST /v1/LeaveApplication/DepartGetUserAttendPageList，支持日期范围与分页；
 *       HTTP 401/403 或未授权响应自动重新登录并重试一次。</li>
 * </ol>
 * <p>
 * 两种鉴权模式：
 * <ul>
 *   <li>账号密码模式（默认）：用上面的登录流程换 Token，凭据由调用方解密后传入；</li>
 *   <li>静态 Token 模式：调用方直接提供 Bearer Token（如浏览器 F12 抓包获取），跳过登录。
 *       该 Token 有有效期（实测 10 小时），过期后需更新；用于凭据密钥丢失时的兜底。</li>
 * </ul>
 * <p>
 * 安全口径：响应体读取上限（默认 8MB）、固定直连（Proxy.NO_PROXY）、禁重定向、
 * 日志与异常均不输出密码/Token；只调用三个只读接口，不修改外部数据。
 */
public class ZkAttendanceClient {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String ENDPOINT_VERSION = "/v1/SystemModule/GetApiVersion";
    private static final String ENDPOINT_LOGIN = "/v1/SystemModule/Login?userAccount=&userPwd=";
    private static final String ENDPOINT_ATTEND_PAGE = "/v1/LeaveApplication/DepartGetUserAttendPageList";

    /** 系统前端硬编码的 16 字节 ASCII 密钥（与页面 sm4.js 一致） */
    private static final String SM4_KEY = "3b2502c01a45d638";

    /** 单次响应体读取上限：默认 8MB */
    public static final int DEFAULT_MAX_RESPONSE_BYTES = 8 * 1024 * 1024;

    private final String baseUrl;
    private final String username;
    private final String password;
    /** 静态 Token 模式：非空时直接使用，跳过账号密码登录；过期后需更新配置 */
    private final String staticToken;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final long refreshAheadMs;
    private final int maxResponseBytes;
    private final Object loginLock = new Object();

    private volatile String cachedToken;
    private volatile long cachedTokenExpireAt;

    public ZkAttendanceClient(String baseUrl, String username, String password) {
        this(baseUrl, username, password, 5000, 60000, 5 * 60 * 1000L, DEFAULT_MAX_RESPONSE_BYTES, null);
    }

    public ZkAttendanceClient(String baseUrl, String username, String password,
                              int connectTimeoutMs, int readTimeoutMs, long refreshAheadMs) {
        this(baseUrl, username, password, connectTimeoutMs, readTimeoutMs, refreshAheadMs,
            DEFAULT_MAX_RESPONSE_BYTES, null);
    }

    /** 包内可见：允许单测指定更小的响应体上限验证封顶逻辑 */
    ZkAttendanceClient(String baseUrl, String username, String password,
                       int connectTimeoutMs, int readTimeoutMs, long refreshAheadMs, int maxResponseBytes) {
        this(baseUrl, username, password, connectTimeoutMs, readTimeoutMs, refreshAheadMs,
            maxResponseBytes, null);
    }

    /**
     * 完整构造器：staticToken 非空时使用静态 Token 模式（跳过登录），否则用账号密码自动登录。
     */
    public ZkAttendanceClient(String baseUrl, String username, String password,
                              int connectTimeoutMs, int readTimeoutMs, long refreshAheadMs,
                              int maxResponseBytes, String staticToken) {
        this.baseUrl = trimTrailingSlash(baseUrl == null || baseUrl.isBlank()
            ? com.att.util.ZkSyncValidator.DEFAULT_BASE_URL : baseUrl.trim());
        this.username = username == null ? "" : username.trim();
        this.password = password == null ? "" : password;
        this.staticToken = normalizeToken(staticToken);
        this.connectTimeoutMs = connectTimeoutMs > 0 ? connectTimeoutMs : 5000;
        this.readTimeoutMs = readTimeoutMs > 0 ? readTimeoutMs : 60000;
        this.refreshAheadMs = refreshAheadMs >= 0 ? refreshAheadMs : 5 * 60 * 1000L;
        this.maxResponseBytes = maxResponseBytes > 0 ? maxResponseBytes : DEFAULT_MAX_RESPONSE_BYTES;
    }

    /** 是否为静态 Token 模式（供上层在失效时给出"更新 token"而非"检查密码"的提示） */
    public boolean isStaticTokenMode() {
        return staticToken != null;
    }

    private static String normalizeToken(String token) {
        if (token == null || token.isBlank()) return null;
        String t = token.trim();
        // 允许粘贴时带 "Bearer " 前缀，统一去掉
        if (t.regionMatches(true, 0, "Bearer ", 0, 7)) t = t.substring(7).trim();
        return t.isEmpty() ? null : t;
    }

    /* ======================= 鉴权 ======================= */

    public String getAuthorization() {
        return "Bearer " + getToken(false);
    }

    public void invalidateToken() {
        synchronized (loginLock) {
            cachedToken = null;
            cachedTokenExpireAt = 0L;
        }
    }

    private String getToken(boolean forceRefresh) {
        // 静态 Token 模式：无法自动重新登录；失效时明确抛出可被上层分类的异常
        if (staticToken != null) {
            if (forceRefresh) {
                throw new ZkAttendanceException("静态访问令牌已失效，请更新令牌或改回账号密码登录");
            }
            return staticToken;
        }
        long now = System.currentTimeMillis();
        String token = cachedToken;
        if (!forceRefresh && token != null && cachedTokenExpireAt - now > refreshAheadMs) {
            return token;
        }
        synchronized (loginLock) {
            now = System.currentTimeMillis();
            token = cachedToken;
            if (!forceRefresh && token != null && cachedTokenExpireAt - now > refreshAheadMs) {
                return token;
            }
            String newToken = login();
            cachedToken = newToken;
            long exp = jwtExpMs(newToken);
            cachedTokenExpireAt = exp > 0 ? exp : (now + 9 * 3600 * 1000L);
            return newToken;
        }
    }

    private String login() {
        if (username.isEmpty() || password.isEmpty()) {
            throw new ZkAttendanceException("登录失败：账号或密码为空（凭据可能解密失败，请检查加密密钥）");
        }
        // 1) 取服务器时间戳：浏览器前端判断 code==200，取 timestamp 字段
        HttpResult tsRes = request("GET", baseUrl + ENDPOINT_VERSION, null, null);
        JsonNode tj = tsRes.json;
        if (tj == null || respCode(tj) != 200 || tj.get("timestamp") == null) {
            throw new ZkAttendanceException("获取服务器时间戳失败：" +
                (isBlank(respDesc(tj)) ? ("HTTP " + tsRes.status) : respDesc(tj)));
        }
        String timestamp = tj.get("timestamp").asText();

        // 2) SM4-ECB 加密账号 / 密码 / 时间戳，并按登录接口要求逐字符 URL 编码
        ObjectNode body = JSON.createObjectNode();
        body.put("userAccount", encryptField(username));
        body.put("userPwd", encryptField(password));
        body.put("timestamp", encryptField(timestamp));

        // 3) 登录换 Token：取 data.token；失败时保留服务端 Description 供上层分类
        //    （如 .NET "Arithmetic operation resulted in an overflow" 需归为服务端异常）
        HttpResult lr = request("POST", baseUrl + ENDPOINT_LOGIN, body.toString(), null);
        JsonNode lj = lr.json;
        int code = respCode(lj);
        String token = lj == null ? "" : firstNonBlank(
            lj.path("data").path("token").asText(""),
            lj.path("token").asText(""));
        if (lj == null || code != 200 || token.isEmpty()) {
            throw new ZkAttendanceException("登录失败：HTTP " + lr.status + "，code=" + code + "，" + respDesc(lj));
        }
        return token;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) if (v != null && !v.isBlank()) return v;
        return "";
    }

    private static long jwtExpMs(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) return 0L;
            String p = parts[1];
            int mod = p.length() % 4;
            if (mod > 0) p = p + "====".substring(0, 4 - mod);
            byte[] decoded = Base64.getUrlDecoder().decode(p);
            JsonNode payload = JSON.readTree(new String(decoded, StandardCharsets.UTF_8));
            JsonNode exp = payload.get("exp");
            return exp == null ? 0L : exp.asLong(0L) * 1000L;
        } catch (Exception e) {
            return 0L;
        }
    }

    /* ======================= 考勤查询 ======================= */

    /** 查询一页考勤明细（日期范围按 attendanceYearMonth，含首尾） */
    public PageResult queryPage(String startTime, String endTime, int pageIndex, int pageSize) {
        return queryPageByBody(buildDateRangeBody(startTime, endTime, pageIndex, pageSize));
    }

    /**
     * 用自定义请求体查询一页（字段 / 运算符 / 值；rules[].data 必须是字符串）。
     */
    public PageResult queryPageByBody(JsonNode body) {
        if (body == null) throw new IllegalArgumentException("body 不能为空");
        String payload = body.toString();
        String auth = getAuthorization();
        HttpResult res = postQuery(payload, auth);

        boolean refreshed = false;
        if (isAuthExpired(res)) {
            invalidateToken();
            auth = "Bearer " + getToken(true);
            res = postQuery(payload, auth);
            refreshed = true;
            if (isAuthExpired(res)) {
                throw new ZkAttendanceException("Authorization 失效后已自动重新登录并重试，但接口仍返回未授权：HTTP " +
                    res.status + "，" + respDesc(res.json));
            }
        }

        if (res.json == null) {
            throw new ZkAttendanceException("接口返回非 JSON（HTTP " + res.status + "）：" + abbreviate(res.text, 160));
        }
        int code = respCode(res.json);
        if (res.status >= 400 || code != 200) {
            throw new ZkAttendanceException("接口调用失败：HTTP " + res.status + "，code=" + code + "，" + respDesc(res.json));
        }

        JsonNode data = res.json.path("data");
        JsonNode dataSource = data.path("dataSource");
        List<JsonNode> rows = new ArrayList<>();
        if (dataSource.isArray()) {
            for (JsonNode row : dataSource) rows.add(row);
        }
        long total = data.has("totalItemCount") && !data.get("totalItemCount").isNull()
            ? data.get("totalItemCount").asLong() : rows.size();
        int pageCount = data.has("pageCount") && !data.get("pageCount").isNull()
            ? data.get("pageCount").asInt(1) : 1;
        int reqPageIndex = body.path("pageIndex").asInt(1);
        int respPageIndex = data.has("pageIndex") && !data.get("pageIndex").isNull()
            ? data.get("pageIndex").asInt(reqPageIndex) : reqPageIndex;
        int pageSize = body.path("pageSize").asInt(rows.size());
        return new PageResult(rows, total, pageCount, respPageIndex, pageSize, res.json, refreshed);
    }

    /** 按日期范围自动翻页拉取全部记录，每页回调 pageConsumer */
    public int fetchAll(String startTime, String endTime, int pageSize, int maxPages,
                        java.util.function.Consumer<PageResult> pageConsumer) {
        int safePageSize = Math.max(1, pageSize);
        int safeMaxPages = Math.max(1, maxPages);
        int page = 1;
        int pageCount = 1;
        int pagesFetched = 0;
        int rowsFetched = 0;
        while (page <= pageCount && pagesFetched < safeMaxPages) {
            PageResult result = queryPage(startTime, endTime, page, safePageSize);
            pagesFetched++;
            rowsFetched += result.rows.size();
            if (pageConsumer != null) pageConsumer.accept(result);
            pageCount = Math.max(1, result.pageCount);
            if (result.rows.isEmpty()) break;
            page++;
        }
        return rowsFetched;
    }

    private HttpResult postQuery(String payload, String authorization) {
        return request("POST", baseUrl + ENDPOINT_ATTEND_PAGE, payload, authorization);
    }

    private static ObjectNode buildDateRangeBody(String startTime, String endTime, int pageIndex, int pageSize) {
        ObjectNode body = JSON.createObjectNode();
        body.put("pageIndex", Math.max(1, pageIndex));
        body.put("pageSize", Math.max(1, pageSize));
        body.put("SortColumn", "");
        body.put("SortOrder", "asc");
        ObjectNode where = body.putObject("where");
        ArrayNode groups = where.putArray("groups");
        ObjectNode group = groups.addObject();
        group.put("groupOperator", "AND");
        ArrayNode rules = group.putArray("rules");
        addRule(rules, "attendanceYearMonth", "GreaterThanOrEqual", startTime);
        addRule(rules, "attendanceYearMonth", "LessThanOrEqual", endTime);
        return body;
    }

    private static void addRule(ArrayNode rules, String field, String operator, String data) {
        ObjectNode rule = rules.addObject();
        rule.put("field", field);
        rule.put("operator", operator);
        rule.put("data", data == null ? "" : data.trim());
    }

    /* ======================= HTTP 与响应解析 ======================= */

    private HttpResult request(String method, String url, String jsonBody, String authorization) {
        HttpURLConnection conn = null;
        try {
            // 内网接口固定直连：忽略 JVM 全局代理设置与系统代理环境变量
            conn = (HttpURLConnection) new URL(url).openConnection(Proxy.NO_PROXY);
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
            if (authorization != null && !authorization.isEmpty()) {
                conn.setRequestProperty("Authorization", authorization);
            }
            if (jsonBody != null) {
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = conn.getOutputStream();
                try {
                    os.write(bytes);
                    os.flush();
                } finally {
                    os.close();
                }
            }

            int status = conn.getResponseCode();
            InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = "";
            if (is != null) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int total = 0;
                int n;
                try {
                    while ((n = is.read(buf)) != -1) {
                        total += n;
                        if (total > maxResponseBytes) {
                            throw new ZkAttendanceException("接口响应超过大小上限（" + maxResponseBytes + " 字节）");
                        }
                        bos.write(buf, 0, n);
                    }
                } finally {
                    is.close();
                }
                text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            }
            JsonNode json = null;
            if (!text.isEmpty()) {
                try {
                    json = JSON.readTree(text);
                } catch (Exception ignore) {
                    // 保留 json = null，由调用方按非 JSON 处理
                }
            }
            return new HttpResult(status, text, json);
        } catch (IOException e) {
            throw new ZkAttendanceException("HTTP 请求失败（" + method + " " + url + "）：" + e.getMessage(), e);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static int respCode(JsonNode json) {
        if (json == null) return -1;
        JsonNode v = json.has("code") ? json.get("code") : (json.has("Code") ? json.get("Code") : null);
        if (v == null || v.isNull()) return -1;
        if (v.isNumber()) return v.asInt();
        try {
            return Integer.parseInt(v.asText().trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private static String respDesc(JsonNode json) {
        if (json == null) return "";
        String[] keys = {"description", "Description", "message", "Message", "msg", "Msg"};
        for (String key : keys) {
            JsonNode v = json.get(key);
            if (v != null && !v.isNull()) return v.asText("");
        }
        return "";
    }

    /** 是否表示 Authorization 失效 / 未登录（兼容 HTTP 401/403 与 Code=201 UnAuthorized） */
    private static boolean isAuthExpired(HttpResult res) {
        if (res == null) return false;
        if (res.status == 401 || res.status == 403) return true;
        if (res.json == null) return false;
        int code = respCode(res.json);
        String desc = respDesc(res.json);
        if (code == 401 || code == 403) return true;
        if (code == 201 && desc.matches("(?is).*(unauthor|未授权|未登录|登录|token|失效|过期).*")) return true;
        return desc.matches("(?is).*(unauthor|未登录|登录.{0,6}(失效|过期|超时)|token.{0,8}(失效|过期|无效|不存在|错误)|invalid.{0,6}token|expired.{0,6}token).*");
    }

    /* ======================= SM4-ECB（与系统前端 sm4.js 输出一致） ======================= */

    private static final int[] SBOX = {
        0xd6, 0x90, 0xe9, 0xfe, 0xcc, 0xe1, 0x3d, 0xb7, 0x16, 0xb6, 0x14, 0xc2, 0x28, 0xfb, 0x2c, 0x05,
        0x2b, 0x67, 0x9a, 0x76, 0x2a, 0xbe, 0x04, 0xc3, 0xaa, 0x44, 0x13, 0x26, 0x49, 0x86, 0x06, 0x99,
        0x9c, 0x42, 0x50, 0xf4, 0x91, 0xef, 0x98, 0x7a, 0x33, 0x54, 0x0b, 0x43, 0xed, 0xcf, 0xac, 0x62,
        0xe4, 0xb3, 0x1c, 0xa9, 0xc9, 0x08, 0xe8, 0x95, 0x80, 0xdf, 0x94, 0xfa, 0x75, 0x8f, 0x3f, 0xa6,
        0x47, 0x07, 0xa7, 0xfc, 0xf3, 0x73, 0x17, 0xba, 0x83, 0x59, 0x3c, 0x19, 0xe6, 0x85, 0x4f, 0xa8,
        0x68, 0x6b, 0x81, 0xb2, 0x71, 0x64, 0xda, 0x8b, 0xf8, 0xeb, 0x0f, 0x4b, 0x70, 0x56, 0x9d, 0x35,
        0x1e, 0x24, 0x0e, 0x5e, 0x63, 0x58, 0xd1, 0xa2, 0x25, 0x22, 0x7c, 0x3b, 0x01, 0x21, 0x78, 0x87,
        0xd4, 0x00, 0x46, 0x57, 0x9f, 0xd3, 0x27, 0x52, 0x4c, 0x36, 0x02, 0xe7, 0xa0, 0xc4, 0xc8, 0x9e,
        0xea, 0xbf, 0x8a, 0xd2, 0x40, 0xc7, 0x38, 0xb5, 0xa3, 0xf7, 0xf2, 0xce, 0xf9, 0x61, 0x15, 0xa1,
        0xe0, 0xae, 0x5d, 0xa4, 0x9b, 0x34, 0x1a, 0x55, 0xad, 0x93, 0x32, 0x30, 0xf5, 0x8c, 0xb1, 0xe3,
        0x1d, 0xf6, 0xe2, 0x2e, 0x82, 0x66, 0xca, 0x60, 0xc0, 0x29, 0x23, 0xab, 0x0d, 0x53, 0x4e, 0x6f,
        0xd5, 0xdb, 0x37, 0x45, 0xde, 0xfd, 0x8e, 0x2f, 0x03, 0xff, 0x6a, 0x72, 0x6d, 0x6c, 0x5b, 0x51,
        0x8d, 0x1b, 0xaf, 0x92, 0xbb, 0xdd, 0xbc, 0x7f, 0x11, 0xd9, 0x5c, 0x41, 0x1f, 0x10, 0x5a, 0xd8,
        0x0a, 0xc1, 0x31, 0x88, 0xa5, 0xcd, 0x7b, 0xbd, 0x2d, 0x74, 0xd0, 0x12, 0xb8, 0xe5, 0xb4, 0xb0,
        0x89, 0x69, 0x97, 0x4a, 0x0c, 0x96, 0x77, 0x7e, 0x65, 0xb9, 0xf1, 0x09, 0xc5, 0x6e, 0xc6, 0x84,
        0x18, 0xf0, 0x7d, 0xec, 0x3a, 0xdc, 0x4d, 0x20, 0x79, 0xee, 0x5f, 0x3e, 0xd7, 0xcb, 0x39, 0x48
    };
    private static final int[] FK = {0xa3b1bac6, 0x56aa3350, 0x677d9197, 0xb27022dc};
    private static final int[] CK = {
        0x00070e15, 0x1c232a31, 0x383f464d, 0x545b6269, 0x70777e85, 0x8c939aa1, 0xa8afb6bd, 0xc4cbd2d9,
        0xe0e7eef5, 0xfc030a11, 0x181f262d, 0x343b4249, 0x50575e65, 0x6c737a81, 0x888f969d, 0xa4abb2b9,
        0xc0c7ced5, 0xdce3eaf1, 0xf8ff060d, 0x141b2229, 0x30373e45, 0x4c535a61, 0x686f767d, 0x848b9299,
        0xa0a7aeb5, 0xbcc3cad1, 0xd8dfe6ed, 0xf4fb0209, 0x10171e25, 0x2c333a41, 0x484f565d, 0x646b7279
    };

    private static String encryptField(String plainText) {
        return sm4EncryptBase64(SM4_KEY.getBytes(StandardCharsets.US_ASCII), plainText)
            .replace("+", "%2B").replace("/", "%2F").replace("?", "%3F")
            .replace("#", "%23").replace("&", "%26").replace("=", "%3D");
    }

    /** SM4 单块原始加密（无填充），包内可见供已知向量单测使用 */
    static byte[] sm4EncryptBlockRaw(byte[] key, byte[] block) {
        if (key == null || key.length != 16) throw new IllegalArgumentException("SM4 key must be 16 bytes");
        if (block == null || block.length != 16) throw new IllegalArgumentException("SM4 block must be 16 bytes");
        return sm4EncryptBlock(block, sm4KeySchedule(key));
    }

    /** SM4-ECB + PKCS7 + Base64，包内可见供单测调用 */
    static String sm4EncryptBase64(byte[] key, String plainText) {
        try {
            int[] roundKeys = sm4KeySchedule(key);
            byte[] input = pkcs7Pad(plainText.getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream out = new ByteArrayOutputStream(input.length);
            for (int offset = 0; offset < input.length; offset += 16) {
                byte[] block = Arrays.copyOfRange(input, offset, offset + 16);
                out.write(sm4EncryptBlock(block, roundKeys));
            }
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (Exception e) {
            throw new ZkAttendanceException("SM4 加密失败：" + e.getMessage(), e);
        }
    }

    private static byte[] pkcs7Pad(byte[] input) {
        int pad = 16 - (input.length % 16);
        byte[] out = Arrays.copyOf(input, input.length + pad);
        for (int i = input.length; i < out.length; i++) out[i] = (byte) pad;
        return out;
    }

    private static int[] sm4KeySchedule(byte[] key) {
        int[] mk = new int[4];
        for (int i = 0; i < 4; i++) {
            mk[i] = ((key[i * 4] & 0xff) << 24) | ((key[i * 4 + 1] & 0xff) << 16)
                | ((key[i * 4 + 2] & 0xff) << 8) | (key[i * 4 + 3] & 0xff);
        }
        int[] k = new int[36];
        int[] rk = new int[32];
        for (int i = 0; i < 4; i++) k[i] = mk[i] ^ FK[i];
        for (int i = 0; i < 32; i++) {
            k[i + 4] = k[i] ^ tPrime(k[i + 1] ^ k[i + 2] ^ k[i + 3] ^ CK[i]);
            rk[i] = k[i + 4];
        }
        return rk;
    }

    private static byte[] sm4EncryptBlock(byte[] block, int[] rk) {
        int[] x = new int[36];
        for (int i = 0; i < 4; i++) {
            x[i] = ((block[i * 4] & 0xff) << 24) | ((block[i * 4 + 1] & 0xff) << 16)
                | ((block[i * 4 + 2] & 0xff) << 8) | (block[i * 4 + 3] & 0xff);
        }
        for (int i = 0; i < 32; i++) x[i + 4] = x[i] ^ t(x[i + 1] ^ x[i + 2] ^ x[i + 3] ^ rk[i]);
        byte[] out = new byte[16];
        putIntBE(out, 0, x[35]);
        putIntBE(out, 4, x[34]);
        putIntBE(out, 8, x[33]);
        putIntBE(out, 12, x[32]);
        return out;
    }

    private static int t(int a) {
        int b = tau(a);
        return b ^ rotl(b, 2) ^ rotl(b, 10)
            ^ rotl(b, 18) ^ rotl(b, 24);
    }

    private static int tPrime(int a) {
        int b = tau(a);
        return b ^ rotl(b, 13) ^ rotl(b, 23);
    }

    /**
     * 与云端前端 sm4.js 的 ROTL(x, n) = (x << n) | (x >> (32 - n)) 完全一致。
     * <p>
     * 注意：这里必须保留算术右移 {@code >>}，不能替换为 {@link Integer#rotateLeft}。
     * 前端脚本的右移会做符号扩展，属于该实现的既有行为；中控云登录接口只接受按此算法
     * 产出的密文，换成标准循环左移会导致账号密码解密不一致（服务端抛 overflow 异常）。
     */
    private static int rotl(int x, int n) {
        return (x << n) | (x >> (32 - n));
    }

    private static int tau(int a) {
        return ((SBOX[(a >>> 24) & 0xff] & 0xff) << 24)
            | ((SBOX[(a >>> 16) & 0xff] & 0xff) << 16)
            | ((SBOX[(a >>> 8) & 0xff] & 0xff) << 8)
            | (SBOX[a & 0xff] & 0xff);
    }

    private static void putIntBE(byte[] out, int offset, int value) {
        out[offset] = (byte) (value >>> 24);
        out[offset + 1] = (byte) (value >>> 16);
        out[offset + 2] = (byte) (value >>> 8);
        out[offset + 3] = (byte) value;
    }

    /* ======================= 工具 ======================= */

    private static String trimTrailingSlash(String s) {
        String out = s == null ? "" : s.trim();
        while (out.endsWith("/")) out = out.substring(0, out.length() - 1);
        return out;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    /* ======================= 嵌套类型 ======================= */

    private static final class HttpResult {
        final int status;
        final String text;
        final JsonNode json;

        HttpResult(int status, String text, JsonNode json) {
            this.status = status;
            this.text = text;
            this.json = json;
        }
    }

    /** 一页查询结果 */
    public static final class PageResult {
        public final List<JsonNode> rows;
        public final long total;
        public final int pageCount;
        public final int pageIndex;
        public final int pageSize;
        public final JsonNode raw;
        public final boolean refreshed;

        public PageResult(List<JsonNode> rows, long total, int pageCount, int pageIndex,
                          int pageSize, JsonNode raw, boolean refreshed) {
            this.rows = rows;
            this.total = total;
            this.pageCount = pageCount;
            this.pageIndex = pageIndex;
            this.pageSize = pageSize;
            this.raw = raw;
            this.refreshed = refreshed;
        }
    }

    /** 客户端异常（网络失败、登录失败、接口业务失败等），消息中不包含密码/Token */
    public static class ZkAttendanceException extends RuntimeException {
        public ZkAttendanceException(String message) {
            super(message);
        }

        public ZkAttendanceException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
