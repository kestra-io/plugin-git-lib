package io.kestra.plugin.git.shared.services;

import java.util.function.Supplier;

import javax.net.ssl.TrustManager;

import org.eclipse.jgit.api.TransportConfigCallback;
import org.eclipse.jgit.transport.SshTransport;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.TransportHttp;
import org.eclipse.jgit.transport.http.HttpConnectionFactory;
import org.eclipse.jgit.transport.http.apache.HttpClientConnectionFactory;

/**
 * Applies SSH key setup to SSH transports and the task's trusted CA to HTTP(S) transports, so the two settings
 * compose instead of one replacing the other.
 *
 * <p>HTTP transports are always built on a fresh Apache HTTP client factory owned by that transport. JGit's static
 * default is the JDK client, which behaves differently (e.g. it disables Basic auth for HTTPS proxy tunnelling), and
 * replacing the JVM-global factory would leak one task's settings to every other task on the worker.
 */
public class TaskTransportConfigCallback implements TransportConfigCallback {
    private final SshTransportConfigCallback ssh;
    private final TrustManager[] trustManagers;
    private final HttpSettings httpSettings;
    private final Supplier<HttpConnectionFactory> baseFactory;

    /**
     * @param ssh           applied to {@link SshTransport}; may be null
     * @param trustManagers applied to {@link TransportHttp}; may be null
     */
    public TaskTransportConfigCallback(SshTransportConfigCallback ssh, TrustManager[] trustManagers) {
        this(ssh, trustManagers, HttpSettings.NONE);
    }

    /**
     * @param httpSettings {@code noProxy} and timeouts applied to {@link TransportHttp}
     */
    public TaskTransportConfigCallback(SshTransportConfigCallback ssh, TrustManager[] trustManagers, HttpSettings httpSettings) {
        this(ssh, trustManagers, httpSettings, HttpClientConnectionFactory::new);
    }

    /**
     * @param baseFactory creates the per-transport factory the settings are layered on; injectable for tests
     */
    public TaskTransportConfigCallback(
        SshTransportConfigCallback ssh,
        TrustManager[] trustManagers,
        HttpSettings httpSettings,
        Supplier<HttpConnectionFactory> baseFactory
    ) {
        this.baseFactory = baseFactory;
        this.ssh = ssh;
        this.httpSettings = httpSettings == null ? HttpSettings.NONE : httpSettings;
        this.trustManagers = trustManagers == null ? null : trustManagers.clone();
    }

    @Override
    public void configure(Transport transport) {
        if (transport instanceof SshTransport && ssh != null) {
            ssh.configure(transport);
        } else if (transport instanceof TransportHttp http) {
            // Never HttpTransport.setConnectionFactory: that is JVM-global and would leak to other tasks.
            HttpConnectionFactory factory = baseFactory.get();
            if (!httpSettings.isDefault()) {
                factory = new TaskHttpConnectionFactory(factory, httpSettings);
            }
            if (trustManagers != null) {
                factory = new TrustedCaHttpConnectionFactory(factory, trustManagers);
            }
            http.setHttpConnectionFactory(factory);
            if (httpSettings.hasTimeout()) {
                // -1 makes TransportHttp keep the factory's millisecond timeouts instead of resetting them to
                // the command's timeout (seconds, default 0 = no limit).
                http.setTimeout(-1);
            }
        }
    }
}
