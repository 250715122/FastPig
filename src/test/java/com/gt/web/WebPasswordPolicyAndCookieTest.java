package com.gt.web;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import com.sun.net.httpserver.Headers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 暴露到公网前补上的两道口令闸门。
 *
 * 一是口令本身：6 位门槛在公网上是离线可爆破的量级，且只卡位数会放过 123456789012。
 * 二是 cookie 的 Secure：外网形态下 TLS 终止在本机代理，服务端自己只见明文，
 * 只能靠代理送来的 X-Forwarded-Proto 判断该不该要求浏览器只在加密链路上回传会话。
 *
 * 全部走纯判定，不碰 login/setupPassword——那会经 AppConfig.save() 写真实 config.properties。
 */
class WebPasswordPolicyAndCookieTest {

    private final WebAuth auth = new WebAuth();

    private String savedMin;
    private String savedBlocklist;
    private String savedSecure;

    @BeforeEach
    void snapshot() {
        savedMin = AppConfig.getInstance().getString(ConfigKeys.WEB_PASSWORD_MIN_LENGTH);
        savedBlocklist = AppConfig.getInstance().getString(ConfigKeys.WEB_PASSWORD_BLOCKLIST);
        savedSecure = AppConfig.getInstance().getString(ConfigKeys.WEB_COOKIE_SECURE);
        AppConfig.getInstance().set(ConfigKeys.WEB_PASSWORD_MIN_LENGTH, "12");
        AppConfig.getInstance().set(ConfigKeys.WEB_PASSWORD_BLOCKLIST, "true");
        AppConfig.getInstance().set(ConfigKeys.WEB_COOKIE_SECURE, "auto");
    }

    @AfterEach
    void restore() {
        AppConfig.getInstance().set(ConfigKeys.WEB_PASSWORD_MIN_LENGTH, savedMin);
        AppConfig.getInstance().set(ConfigKeys.WEB_PASSWORD_BLOCKLIST, savedBlocklist);
        AppConfig.getInstance().set(ConfigKeys.WEB_COOKIE_SECURE, savedSecure);
    }

    // ==================== 口令门槛 ====================

    @Test
    @DisplayName("默认门槛 12 位：11 位拒，12 位过")
    void twelveIsTheFloor() {
        IllegalArgumentException short11 = assertThrows(IllegalArgumentException.class,
                () -> WebAuth.checkPolicy("Zk8t!qv7Rm".toCharArray()));
        assertTrue(short11.getMessage().contains("12"), short11.getMessage());
        assertEquals(12, WebAuth.minPasswordLength());
        WebAuth.checkPolicy("Zk8t!qv7Rm2p".toCharArray());
    }

    @Test
    @DisplayName("空口令与缺口令直接拒，不能落到「比长度」里放过")
    void emptyIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> WebAuth.checkPolicy(null));
        assertThrows(IllegalArgumentException.class, () -> WebAuth.checkPolicy(new char[0]));
    }

    @Test
    @DisplayName("够长但进了常见口令表照样拒：大小写与常见变体都算")
    void dictionaryBeatsLength() {
        for (String weak : new String[]{"password1234", "Password1234", "qazwsxedcrfv", "1qaz2wsx3edc"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> WebAuth.checkPolicy(weak.toCharArray()), weak + " 该被字典挡掉");
            assertTrue(e.getMessage().contains("泄露口令表"), weak + " -> " + e.getMessage());
        }
    }

    @Test
    @DisplayName("全同字符与递增/递减序列：位数够也没有熵")
    void shapeChecksCatchLongRuns() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> WebAuth.checkPolicy("aaaaaaaaaaaa".toCharArray())).getMessage().contains("重复"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> WebAuth.checkPolicy("abcdefghijkl".toCharArray())).getMessage().contains("连续"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> WebAuth.checkPolicy("zyxwvutsrqpo".toCharArray())).getMessage().contains("连续"));
    }

    @Test
    @DisplayName("数字回绕成不了序列（9→0 断开），靠字典兜住 123456789012")
    void digitWrapFallsToDictionary() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> WebAuth.checkPolicy("123456789012".toCharArray())).getMessage().contains("泄露口令表"));
    }

    @Test
    @DisplayName("门槛可配：web.password.min.length=8 时 8 位就够，字典仍然生效")
    void minLengthIsConfigurable() {
        AppConfig.getInstance().set(ConfigKeys.WEB_PASSWORD_MIN_LENGTH, "8");
        WebAuth.checkPolicy("Zk8t!qv7".toCharArray());
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> WebAuth.checkPolicy("Zk8t!qv".toCharArray())).getMessage().contains("8"));
        assertThrows(IllegalArgumentException.class, () -> WebAuth.checkPolicy("password123".toCharArray()));
    }

    @Test
    @DisplayName("关掉字典只剩位数下限（留给「宁可自己承担风险」的用户）")
    void dictionaryCanBeDisabled() {
        AppConfig.getInstance().set(ConfigKeys.WEB_PASSWORD_BLOCKLIST, "false");
        WebAuth.checkPolicy("123456789012".toCharArray());
        WebAuth.checkPolicy("aaaaaaaaaaaa".toCharArray());
    }

    // ==================== cookie 的 Secure ====================

    @Test
    @DisplayName("本机直连明文：不加 Secure，否则自己也会被关在门外")
    void plainDirectConnectionGetsNoSecure() {
        String cookie = auth.cookieHeader(StubExchange.loopback(), "tok", 3600);
        assertTrue(cookie.contains("HttpOnly; SameSite=Strict"), cookie);
        assertFalse(cookie.contains("Secure"), cookie);
        assertFalse(auth.expiredCookieHeader(StubExchange.loopback()).contains("Secure"));
    }

    @Test
    @DisplayName("本机代理送来 X-Forwarded-Proto=https：会话 cookie 与过期 cookie 都带 Secure")
    void proxiedHttpsGetsSecure() {
        String cookie = auth.cookieHeader(StubExchange.proxied("X-Forwarded-Proto", "https"), "tok", 3600);
        assertTrue(cookie.endsWith("; Secure; Max-Age=3600"), cookie);
        assertTrue(auth.expiredCookieHeader(StubExchange.proxied("X-Forwarded-Proto", "https")).contains("; Secure"));
    }

    @Test
    @DisplayName("代理链条写 https, http 时取最左一跳；明文转发不加 Secure")
    void protoChainAndPlainForward() {
        assertTrue(auth.cookieHeader(StubExchange.proxied("X-Forwarded-Proto", "https, http"), "t", 1)
                .contains("; Secure"));
        assertFalse(auth.cookieHeader(StubExchange.proxied("X-Forwarded-Proto", "http"), "t", 1)
                .contains("; Secure"));
    }

    @Test
    @DisplayName("对端不是回环时不采信 X-Forwarded-Proto：外部访客伪造不出 Secure，也关不掉 Secure")
    void protoHeaderOnlyTrustedFromLocalProxy() {
        Headers h = new Headers();
        h.add("X-Forwarded-Proto", "https");
        assertFalse(auth.cookieHeader(StubExchange.of("192.168.41.94", h), "t", 1).contains("; Secure"));
    }

    @Test
    @DisplayName("web.cookie.secure 手工强制开/关压过自动判定")
    void secureModeOverrides() {
        AppConfig.getInstance().set(ConfigKeys.WEB_COOKIE_SECURE, "true");
        assertTrue(auth.cookieHeader(StubExchange.loopback(), "t", 1).contains("; Secure"));
        AppConfig.getInstance().set(ConfigKeys.WEB_COOKIE_SECURE, "false");
        assertFalse(auth.cookieHeader(StubExchange.proxied("X-Forwarded-Proto", "https"), "t", 1)
                .contains("; Secure"));
        // 认不出的取值回到 auto，而不是当成 true
        AppConfig.getInstance().set(ConfigKeys.WEB_COOKIE_SECURE, "maybe");
        assertFalse(auth.cookieHeader(StubExchange.loopback(), "t", 1).contains("; Secure"));
        assertTrue(auth.cookieHeader(StubExchange.proxied("X-Forwarded-Proto", "https"), "t", 1)
                .contains("; Secure"));
    }

    // ==================== Cloudflare 形态的真实客户端 ====================

    @Test
    @DisplayName("CF-Connecting-IP 参与判定：既是限速 key，也让请求不再算本机直连")
    void cfConnectingIpCountsAsProxied() {
        assertEquals("203.0.113.7", WebHttp.clientIp(StubExchange.proxied("CF-Connecting-IP", "203.0.113.7")));
        assertFalse(auth.isLoopback(StubExchange.proxied("CF-Connecting-IP", "203.0.113.7")),
                "隧道转发进来的外网请求不能算本机直连");
        Headers h = new Headers();
        h.add("CF-Connecting-IP", "203.0.113.7");
        assertFalse(auth.isLoopback(StubExchange.of("192.168.41.94", h)), "非回环对端本来就不是本机");
        assertEquals("192.168.41.94", WebHttp.clientIp(StubExchange.of("192.168.41.94", h)),
                "非回环对端送来的 CF-Connecting-IP 不能换掉限速 key");
    }
}
