package com.gt.web;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import com.gt.crypto.NoteCrypto;
import com.sun.net.httpserver.HttpExchange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单用户登录：口令只存 PBKDF2 校验值，会话走 HttpOnly + SameSite=Strict cookie。
 *
 * 首次设置口令只接受本机直连（回环对端且不带转发头），避免局域网里别人抢先把口令设成他自己的，
 * 也避免经本机反向代理转发进来的外网请求被误判成本机。
 * 这个口令与坚果云口令、笔记主密码相互独立。
 */
public final class WebAuth {

    private static final Logger logger = LogManager.getLogger(WebAuth.class);
    public static final String COOKIE = "fp_session";

    private static final int ITERATIONS = 210_000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;
    private static final int MAX_FAILURES = 5;
    private static final long LOCK_MILLIS = 5 * 60_000L;

    /**
     * 弱口令字典。只收「公开语料里出现频率高到可以当作先验」的量，宁可少收也不要把正常口令误判掉；
     * 位数够了但内容是 123456789012 这类序列的，由下面两个形状检查兜住。
     */
    private static final Set<String> WEAK_PASSWORDS = Set.of(
            "password", "passw0rd", "p@ssw0rd", "passwd", "password1", "password12", "password123",
            "password1234", "passwort", "iloveyou", "letmein", "welcome", "welcome1", "admin",
            "admin123", "admin1234", "admin12345", "admin123456", "administrator", "root", "root123",
            "toor", "system", "system32", "server", "guest", "guest123", "test", "test1234",
            "qwerty", "qwerty123", "qwertyuiop", "asdfgh", "asdfghjkl", "asdfghjkl;", "zxcvbnm",
            "abc123", "abcd1234", "abcdef", "a123456", "a1234567", "a12345678", "a123456789",
            "12345678", "123456789", "1234567890", "12345678901", "123456789012", "111111111111",
            "000000000000", "012345678901", "666666666666", "888888888888", "123123123123",
            "4545454545", "1q2w3e4r5t6y", "1qaz2wsx3edc", "qazwsxedcrfv", "pa55word", "pa55w0rd",
            "123qweasd", "1234qwer", "woaini1314", "520131452013", "woai1314", "wojiushi",
            "mima123456", "mimamimamima", "guolaoban", "hongdaquan", "zhongguo1949", "woaizhongguo");

    private static final SecureRandom RANDOM = new SecureRandom();

    private record Session(String token, long expiresAt, String ip) {
    }

    private record Failure(int count, long firstAt, long lockedUntil) {
    }

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Failure> failures = new ConcurrentHashMap<>();

    public boolean setupRequired() {
        return configuredHash() == null;
    }

    /**
     * 是否本机直连。带转发头就不算——本机反向代理会把所有外网请求的对端地址变成回环，
     * 只看地址会让外网访客也能通过「首次设置口令仅回环」这道闸，抢在主人之前接管实例。
     */
    public boolean isLoopback(HttpExchange ex) {
        return ex.getRemoteAddress().getAddress().isLoopbackAddress() && !WebHttp.isProxied(ex);
    }

    /** 生效的口令最少位数，供 /api/auth/status 与前端表单文案使用。 */
    public static int minPasswordLength() {
        return AppConfig.getInstance().getInt(ConfigKeys.WEB_PASSWORD_MIN_LENGTH);
    }

    /** 首次设置口令。仅回环地址且尚未设置时可用。 */
    public synchronized void setupPassword(HttpExchange ex, char[] password) throws Exception {
        if (!setupRequired()) {
            throw new IllegalStateException("登录口令已设置，如需修改请在设置页重置");
        }
        if (!isLoopback(ex)) {
            throw new IllegalStateException("首次设置登录口令只能在本机浏览器完成");
        }
        checkPolicy(password);
        storeHash(password);
        logger.info("[Web] 已设置网页端登录口令");
    }

    /**
     * 已登录会话改口令：必须先验当前口令。
     *
     * 没有这一步的话，一枚被偷走的会话 cookie 就能把口令改成攻击者的、
     * 顺带踢掉全部会话，主人下次登录直接被拒——一次失窃变成永久接管，只能翻数据库或重启才能救回来。
     * 验旧口令后，拿到 cookie 的人只能在已授权的会话里做事，改不走身份。
     * CLI 的 --web-password= 仍是忘记口令时的恢复通道，走 resetPassword。
     */
    public synchronized void changePassword(HttpExchange ex, char[] current, char[] fresh) throws Exception {
        String stored = configuredHash();
        if (stored == null) {
            throw new IllegalStateException("尚未设置登录口令");
        }
        String ip = WebHttp.clientIp(ex);
        assertNotLocked(ip);
        checkPolicy(fresh);
        if (!matches(stored, current)) {
            registerFailure(ip, "改口令");
            throw new IllegalArgumentException("当前登录口令不正确");
        }
        failures.remove(ip);
        storeHash(fresh);
        sessions.clear();
        logger.info("[Web] 已修改网页端登录口令，全部会话失效");
    }

    /** 只供 CLI --web-password= 恢复通道使用：无法验旧口令时才会走到这里。 */
    public synchronized void resetPassword(char[] password) throws Exception {
        checkPolicy(password);
        storeHash(password);
        sessions.clear();
        logger.info("[Web] 已重置网页端登录口令，全部会话失效");
    }

    private void storeHash(char[] password) throws Exception {
        byte[] salt = NoteCrypto.randomBytes(SALT_BYTES);
        byte[] hash = derive(password, salt);
        String value = "pbkdf2$" + ITERATIONS + "$" + Base64.getEncoder().encodeToString(salt)
                + "$" + Base64.getEncoder().encodeToString(hash);
        AppConfig.getInstance().setString(AppConfig.WEB_AUTH_PASSWORD_HASH, value);
        AppConfig.getInstance().save();
    }

    /** 登录成功返回会话 token；失败抛异常，连续失败触发限速。 */
    public synchronized String login(HttpExchange ex, char[] password) throws Exception {
        String ip = WebHttp.clientIp(ex);
        assertNotLocked(ip);
        String stored = configuredHash();
        if (stored == null) {
            throw new IllegalStateException("尚未设置登录口令");
        }
        if (!matches(stored, password)) {
            int count = registerFailure(ip, "登录");
            throw new IllegalArgumentException(count >= MAX_FAILURES
                    ? "失败次数过多，已锁定 5 分钟"
                    : "口令错误（剩余 " + (MAX_FAILURES - count) + " 次尝试）");
        }
        failures.remove(ip);
        String token = newToken();
        long ttl = AppConfig.getInstance().getInt(ConfigKeys.WEB_SESSION_TTL) * 60_000L;
        sessions.put(token, new Session(token, System.currentTimeMillis() + ttl, ip));
        return token;
    }

    /** 按 IP 的失败窗口是否还在锁定中。 */
    private void assertNotLocked(String ip) {
        Failure f = failures.get(ip);
        long now = System.currentTimeMillis();
        if (f != null && f.lockedUntil() > now) {
            throw new IllegalStateException("失败次数过多，请 " + ((f.lockedUntil() - now) / 1000 + 1) + " 秒后再试");
        }
    }

    /** 记一次口令校验失败，返回该地址在本窗口内的累计次数。 */
    private int registerFailure(String ip, String what) {
        long now = System.currentTimeMillis();
        Failure f = failures.get(ip);
        boolean freshWindow = f == null || now - f.firstAt() > LOCK_MILLIS;
        int count = freshWindow ? 1 : f.count() + 1;
        long lockedUntil = count >= MAX_FAILURES ? now + LOCK_MILLIS : 0;
        failures.put(ip, new Failure(count, freshWindow ? now : f.firstAt(), lockedUntil));
        logger.warn("[Web] {}失败 ip={} 第 {} 次", what, ip, count);
        return count;
    }

    public void logout(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    /**
     * 会话是否可用。
     *
     * 除有效期外还比对登录时记下的客户端地址：cookie 一旦被复制走，换个地方就用不上。
     * 代价是客户端换网络（4G 与 WiFi 切换、运营商 NAT 池轮换）会被要求重新登录，
     * 觉得太扰可以在设置里关掉 web.session.bind.ip。
     */
    public boolean isAuthenticated(HttpExchange ex) {
        String token = WebHttp.cookies(ex).get(COOKIE);
        if (token == null || token.isEmpty()) {
            return false;
        }
        Session s = sessions.get(token);
        if (s == null) {
            return false;
        }
        if (s.expiresAt() < System.currentTimeMillis()) {
            sessions.remove(token);
            return false;
        }
        if (AppConfig.getInstance().getBoolean(ConfigKeys.WEB_SESSION_BIND_IP)
                && !s.ip().equals(WebHttp.clientIp(ex))) {
            sessions.remove(token);
            logger.warn("[Web] 会话客户端地址从 {} 变成 {}，已作废该会话", s.ip(), WebHttp.clientIp(ex));
            return false;
        }
        return true;
    }

    /**
     * 会话 cookie。经本机反向代理且代理侧是 TLS 时自动加 Secure，
     * 这样口令与 cookie 不会以明文再走一次非加密链路；直连明文 HTTP 时保持不加，否则自己也会被锁在外面。
     */
    public String cookieHeader(HttpExchange ex, String token, long maxAgeSeconds) {
        return COOKIE + "=" + token + "; Path=/; HttpOnly; SameSite=Strict"
                + secureSuffix(ex) + "; Max-Age=" + maxAgeSeconds;
    }

    private String secureSuffix(HttpExchange ex) {
        return wantSecure(ex) ? "; Secure" : "";
    }

    /** web.cookie.secure = true 强制加 / false 强制不加 / 其余（含 auto）按代理侧协议自动判定。 */
    private static boolean wantSecure(HttpExchange ex) {
        String mode = AppConfig.getInstance().getString(ConfigKeys.WEB_COOKIE_SECURE);
        String v = mode == null ? "" : mode.strip();
        if ("true".equalsIgnoreCase(v)) {
            return true;
        }
        if ("false".equalsIgnoreCase(v)) {
            return false;
        }
        return WebHttp.isProxiedTls(ex);
    }

    /**
     * 口令门槛：位数下限 + 常见弱口令字典 + 全同字符 + 连续序列。
     *
     * 只卡位数会放过 123456789012 这种「够长但零熵」的口令，四条一起查才真的挡得住字典与形状猜测。
     */
    static void checkPolicy(char[] password) {
        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("登录口令不能为空");
        }
        int min = minPasswordLength();
        if (password.length < min) {
            throw new IllegalArgumentException("登录口令至少 " + min + " 位");
        }
        if (!AppConfig.getInstance().getBoolean(ConfigKeys.WEB_PASSWORD_BLOCKLIST)) {
            return;
        }
        String v = new String(password).toLowerCase(java.util.Locale.ROOT);
        if (WEAK_PASSWORDS.contains(v)) {
            throw new IllegalArgumentException("这个口令在公开泄露口令表里，换一个");
        }
        if (isRepeating(v)) {
            throw new IllegalArgumentException("口令不能是同一个字符重复");
        }
        if (isRun(v)) {
            throw new IllegalArgumentException("口令不能是连续递增或递减的字符序列");
        }
    }

    private static boolean isRepeating(String v) {
        for (int i = 1; i < v.length(); i++) {
            if (v.charAt(i) != v.charAt(0)) {
                return false;
            }
        }
        return v.length() > 1;
    }

    /** 整串步长恒为 +1 或恒为 -1 即键盘/数字序列，如 123456789012、987654321098、abcdefghijkl。 */
    private static boolean isRun(String v) {
        if (v.length() < 4) {
            return false;
        }
        boolean asc = true;
        boolean desc = true;
        for (int i = 1; i < v.length(); i++) {
            int d = v.charAt(i) - v.charAt(i - 1);
            asc &= d == 1;
            desc &= d == -1;
        }
        return asc || desc;
    }

    // ==================== agent 只读令牌 ====================

    /**
     * agent 令牌与登录会话是两套身份。
     *
     * 登录口令一交出去就是全权：能删笔记、改配置、触发云同步。所以给 agent 另发一把
     * 只读令牌，它只能走 AI 作用域接口（见 WebMain 的路由守卫），读不到人用与敏感内容。
     */
    public boolean isAgent(HttpExchange ex) {
        String expected = agentToken();
        if (expected == null) {
            return false;
        }
        String header = ex.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return false;
        }
        String presented = header.substring(7).strip();
        return !presented.isEmpty() && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8));
    }

    /** 生效的 agent 令牌；接口未启用或令牌还没生成时返回 null。 */
    public static String agentToken() {
        AppConfig config = AppConfig.getInstance();
        if (!config.getBoolean(ConfigKeys.MCP_ENABLED)) {
            return null;
        }
        String token = config.getString(ConfigKeys.MCP_TOKEN);
        return token == null || token.isBlank() ? null : token;
    }

    /** 首次启用时生成令牌并落盘。令牌只回给调用方去展示，不写进日志。 */
    public static String ensureAgentToken() {
        AppConfig config = AppConfig.getInstance();
        String existing = config.getString(ConfigKeys.MCP_TOKEN);
        if (existing != null && !existing.isBlank()) {
            return existing;
        }
        String token = newToken();
        config.setString(ConfigKeys.MCP_TOKEN.key, token);
        config.save();
        return token;
    }

    public String expiredCookieHeader(HttpExchange ex) {
        return COOKIE + "=; Path=/; HttpOnly; SameSite=Strict" + secureSuffix(ex) + "; Max-Age=0";
    }

    public int activeSessions() {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(e -> e.getValue().expiresAt() < now);
        return sessions.size();
    }

    // ==================== 内部 ====================

    private static String configuredHash() {
        String value = AppConfig.getInstance().getString(AppConfig.WEB_AUTH_PASSWORD_HASH);
        return value == null || value.isBlank() ? null : value;
    }

    private static boolean matches(String stored, char[] password) {
        try {
            String[] parts = stored.split("\\$");
            if (parts.length != 4 || !"pbkdf2".equals(parts[0])) {
                return false;
            }
            int iterations = Integer.parseInt(parts[1]);
            byte[] salt = Base64.getDecoder().decode(parts[2]);
            byte[] expected = Base64.getDecoder().decode(parts[3]);
            byte[] actual = derive(password, salt, iterations);
            return MessageDigest.isEqual(expected, actual);
        } catch (Exception e) {
            logger.error("[Web] 口令校验值解析失败: {}", e.getMessage());
            return false;
        }
    }

    private static byte[] derive(char[] password, byte[] salt) throws Exception {
        return derive(password, salt, ITERATIONS);
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 请求体里的口令字段，用完即清。 */
    public static char[] charsOf(String value) {
        return value == null ? new char[0] : value.toCharArray();
    }

    public static byte[] utf8(char[] chars) {
        return new String(chars).getBytes(StandardCharsets.UTF_8);
    }
}