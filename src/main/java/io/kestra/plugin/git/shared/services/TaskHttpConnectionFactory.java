package io.kestra.plugin.git.shared.services;

import java.io.IOException;
import java.net.Proxy;
import java.net.URL;

import org.eclipse.jgit.transport.http.HttpConnection;
import org.eclipse.jgit.transport.http.HttpConnectionFactory;

/**
 * Wraps the connection factory of one transport and applies a task's {@code noProxy} and millisecond timeouts to each
 * connection it creates, so the settings never leave that transport.
 */
public class TaskHttpConnectionFactory implements HttpConnectionFactory {
    private final HttpConnectionFactory delegate;
    private final HttpSettings settings;

    public TaskHttpConnectionFactory(HttpConnectionFactory delegate, HttpSettings settings) {
        this.delegate = delegate;
        this.settings = settings;
    }

    @Override
    public HttpConnection create(URL url) throws IOException {
        return settings.noProxy() ? create(url, Proxy.NO_PROXY) : configure(delegate.create(url));
    }

    @Override
    public HttpConnection create(URL url, Proxy proxy) throws IOException {
        return configure(delegate.create(url, settings.noProxy() ? Proxy.NO_PROXY : proxy));
    }

    private HttpConnection configure(HttpConnection connection) {
        if (settings.connectTimeoutMs() != null) {
            connection.setConnectTimeout(settings.connectTimeoutMs());
        }
        if (settings.readTimeoutMs() != null) {
            connection.setReadTimeout(settings.readTimeoutMs());
        }
        return connection;
    }
}
