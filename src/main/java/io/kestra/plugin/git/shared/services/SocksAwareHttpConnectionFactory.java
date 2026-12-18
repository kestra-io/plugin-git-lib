package io.kestra.plugin.git.shared.services;

import java.io.IOException;
import java.net.Proxy;
import java.net.URL;

import org.eclipse.jgit.transport.http.HttpConnection;
import org.eclipse.jgit.transport.http.HttpConnectionFactory;
import org.eclipse.jgit.transport.http.JDKHttpConnectionFactory;
import org.eclipse.jgit.transport.http.apache.HttpClientConnectionFactory;

/**
 * Default per-transport base factory: Apache HTTP client, except for SOCKS proxies.
 *
 * <p>The JDK {@code ProxySelector} can return a SOCKS proxy for http(s) URLs ({@code socksProxyHost}), but the Apache
 * connection treats any proxy other than {@code NO_PROXY} as an HTTP proxy. The JDK client handles SOCKS natively.
 */
class SocksAwareHttpConnectionFactory implements HttpConnectionFactory {
    private final HttpConnectionFactory apache = new HttpClientConnectionFactory();
    private final HttpConnectionFactory jdk = new JDKHttpConnectionFactory();

    @Override
    public HttpConnection create(URL url) throws IOException {
        return apache.create(url);
    }

    @Override
    public HttpConnection create(URL url, Proxy proxy) throws IOException {
        return proxy != null && proxy.type() == Proxy.Type.SOCKS ? jdk.create(url, proxy) : apache.create(url, proxy);
    }
}
