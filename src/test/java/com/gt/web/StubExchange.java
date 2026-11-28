package com.gt.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;

/**
 * 只喂判定函数用的 HttpExchange 桩：对端地址与请求头可控，其余一律不支持。
 *
 * 网页端的来源判定（是否本机直连、真实客户端是谁、代理侧是不是 TLS）只读这两样，
 * 所以测试不需要真的起服务，也就不会往真实 config.properties 落盘。
 */
final class StubExchange {

    private StubExchange() {
    }

    static HttpExchange loopback() {
        return of("127.0.0.1", new Headers());
    }

    static HttpExchange of(String peer) {
        return of(peer, new Headers());
    }

    /** 回环对端 + 一条转发头，即「本机反向代理转发进来」的形态。 */
    static HttpExchange proxied(String header, String value) {
        Headers h = new Headers();
        h.add(header, value);
        return of("127.0.0.1", h);
    }

    static HttpExchange of(String peer, Headers headers) {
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
