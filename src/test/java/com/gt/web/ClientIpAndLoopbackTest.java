package com.gt.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 反向代理下的来源判定。
 *
 * 本机代理会把所有外网请求的 socket 对端变成回环，于是两件事同时失效：
 * 「首次设置口令仅回环」会让外网访客抢占初始化，「按 IP 限速」会把所有人算成同一个 IP
 * 而让任何访客输错 5 次就锁死主人。这里验的就是这两条的判据。
 *
 * 只测纯判定函数，不驱动 WebAuth.login —— 那会经 AppConfig.save() 往真实 config.properties 落盘。
 * 锁定按 IP 分开这一结论由 clientIp 对不同来源返回不同 key 直接得出。
 */
class ClientIpAndLoopbackTest {

    private static final String LOOPBACK = "127.0.0.1";
    private static final String LAN_PEER = "192.168.41.94";
    private static final String CLIENT_A = "203.0.113.7";
    private static final String CLIENT_B = "198.51.100.22";

    private final WebAuth auth = new WebAuth();

    // ==================== 本机直连：行为必须与改动前一致 ====================

    @Test
    @DisplayName("本机直连无转发头：仍判为本机，clientIp 取对端")
    void directLoopbackStaysLoopback() {
        HttpExchange ex = exchange(LOOPBACK);
        assertTrue(auth.isLoopback(ex));
        assertFalse(WebHttp.isProxied(ex));
        assertEquals(LOOPBACK, WebHttp.clientIp(ex));
    }

    @Test
    @DisplayName("局域网直连无转发头：不判为本机，clientIp 取对端")
    void directLanIsNotLoopback() {
        HttpExchange ex = exchange(LAN_PEER);
        assertFalse(auth.isLoopback(ex));
        assertEquals(LAN_PEER, WebHttp.clientIp(ex));
    }

    // ==================== 经本机代理：堵初始化抢占 ====================

    @Test
    @DisplayName("回环对端 + 任一转发头：不再判为本机，外网无法抢占首次设置口令")
    void proxiedRequestIsNotLoopback() {
        for (String header : new String[]{"X-Real-IP", "X-Forwarded-For", "Forwarded"}) {
            Headers h = new Headers();
            h.add(header, header.equals("Forwarded") ? "for=" + CLIENT_A : CLIENT_A);
            HttpExchange ex = exchange(LOOPBACK, h);
            assertTrue(WebHttp.isProxied(ex), header);
            assertFalse(auth.isLoopback(ex), header + " 转发进来的请求不能算本机直连");
        }
    }

    @Test
    @DisplayName("非回环对端本来就不是本机，带不带头都一样")
    void nonLoopbackPeerIsNeverLoopback() {
        Headers h = new Headers();
        h.add("X-Real-IP", LOOPBACK);
        assertFalse(auth.isLoopback(exchange(LAN_PEER, h)));
    }

    // ==================== 经本机代理：恢复按 IP 限速 ====================

    @Test
    @DisplayName("回环对端 + X-Real-IP：取真实客户端，两个访客拿到不同的限速 key")
    void realIpSeparatesClients() {
        assertEquals(CLIENT_A, WebHttp.clientIp(proxied("X-Real-IP", CLIENT_A)));
        assertEquals(CLIENT_B, WebHttp.clientIp(proxied("X-Real-IP", CLIENT_B)));
    }

    @Test
    @DisplayName("X-Forwarded-For 取最左一跳，不是代理自己追加的那跳")
    void forwardedForTakesLeftmost() {
        assertEquals(CLIENT_A, WebHttp.clientIp(proxied("X-Forwarded-For", CLIENT_A + ", " + CLIENT_B)));
    }

    @Test
    @DisplayName("X-Real-IP 优先于 X-Forwarded-For")
    void realIpWinsOverChain() {
        Headers h = new Headers();
        h.add("X-Forwarded-For", CLIENT_B);
        h.add("X-Real-IP", CLIENT_A);
        assertEquals(CLIENT_A, WebHttp.clientIp(exchange(LOOPBACK, h)));
    }

    @Test
    @DisplayName("Forwarded 的 for=：带引号、带端口、方括号包 IPv6 都能解析")
    void forwardedHeaderForms() {
        assertEquals(CLIENT_A, WebHttp.clientIp(proxied("Forwarded", "for=" + CLIENT_A)));
        assertEquals(CLIENT_A, WebHttp.clientIp(proxied("Forwarded", "for=\"" + CLIENT_A + ":443\";proto=https")));
        assertEquals(CLIENT_A, WebHttp.clientIp(proxied("Forwarded", "for=" + CLIENT_A + ":443")));
        assertEquals("2001:db8::1", WebHttp.clientIp(proxied("Forwarded", "for=\"[2001:db8::1]:443\"")));
        assertEquals(CLIENT_A, WebHttp.clientIp(proxied("Forwarded", "for=" + CLIENT_A + ", for=" + CLIENT_B)));
    }

    @Test
    @DisplayName("IPv6 客户端地址原样保留，含 zone id 时去掉 zone")
    void ipv6Literal() {
        assertEquals("2001:db8::1", WebHttp.clientIp(proxied("X-Real-IP", "2001:db8::1")));
        assertEquals("fe80::1", WebHttp.clientIp(proxied("X-Real-IP", "fe80::1%eth0")));
    }

    // ==================== 防伪造绕过限速 ====================

    @Test
    @DisplayName("对端不是回环时一律不采信转发头，外部伪造头换不掉限速 key")
    void untrustedPeerCannotSpoofIp() {
        Headers h = new Headers();
        h.add("X-Real-IP", CLIENT_B);
        h.add("X-Forwarded-For", CLIENT_A);
        HttpExchange ex = exchange(LAN_PEER, h);
        assertTrue(WebHttp.isProxied(ex));
        assertEquals(LAN_PEER, WebHttp.clientIp(ex), "非回环对端必须用 socket 地址，否则伪造头即可绕过锁定");
    }

    @Test
    @DisplayName("头里是主机名或非法 IP 时回落到对端，不发起 DNS 解析")
    void illegalValuesFallBackToPeer() {
        for (String bad : new String[]{"evil.example.com", "999.1.1.1", "1.2.3", "", "  ", "1.2.3.4.5", "-1.2.3.4"}) {
            assertEquals(LOOPBACK, WebHttp.clientIp(proxied("X-Real-IP", bad)), "非法值: '" + bad + "'");
        }
    }

    @Test
    @DisplayName("X-Real-IP 非法但 X-Forwarded-For 合法时，继续往后试而不是直接回落")
    void fallsThroughToNextHeader() {
        Headers h = new Headers();
        h.add("X-Real-IP", "not-an-ip");
        h.add("X-Forwarded-For", CLIENT_A);
        assertEquals(CLIENT_A, WebHttp.clientIp(exchange(LOOPBACK, h)));
    }

    @Test
    @DisplayName("带转发头但全都解析不出 IP：回落对端，初始化抢占仍然被堵住")
    void proxiedWithoutUsableIpStillNotLoopback() {
        HttpExchange ex = proxied("X-Forwarded-For", "unknown");
        assertEquals(LOOPBACK, WebHttp.clientIp(ex));
        assertFalse(auth.isLoopback(ex), "解析不出 IP 也不能算本机直连");
    }

    // ==================== 桩 ====================

    private static HttpExchange proxied(String header, String value) {
        Headers h = new Headers();
        h.add(header, value);
        return exchange(LOOPBACK, h);
    }

    private static HttpExchange exchange(String peer) {
        return exchange(peer, new Headers());
    }

    private static HttpExchange exchange(String peer, Headers headers) {
        InetSocketAddress address = new InetSocketAddress(peer, 40000);
        return new HttpExchange() {
            @Override
            public Headers getRequestHeaders() {
                return headers;
            }

            @Override
            public InetSocketAddress getRemoteAddress() {
                return address;
            }

            @Override
            public Headers getResponseHeaders() {
                throw new UnsupportedOperationException();
            }

            @Override
            public URI getRequestURI() {
                throw new UnsupportedOperationException();
            }

            @Override
            public String getRequestMethod() {
                throw new UnsupportedOperationException();
            }

            @Override
            public HttpContext getHttpContext() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void close() {
            }

            @Override
            public InputStream getRequestBody() {
                throw new UnsupportedOperationException();
            }

            @Override
            public OutputStream getResponseBody() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void sendResponseHeaders(int code, long len) {
                throw new UnsupportedOperationException();
            }

            @Override
            public int getResponseCode() {
                throw new UnsupportedOperationException();
            }

            @Override
            public InetSocketAddress getLocalAddress() {
                throw new UnsupportedOperationException();
            }

            @Override
            public String getProtocol() {
                throw new UnsupportedOperationException();
            }

            @Override
            public Object getAttribute(String name) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void setAttribute(String name, Object value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void setStreams(InputStream in, OutputStream out) {
                throw new UnsupportedOperationException();
            }

            @Override
            public HttpPrincipal getPrincipal() {
                throw new UnsupportedOperationException();
            }
        };
    }
}