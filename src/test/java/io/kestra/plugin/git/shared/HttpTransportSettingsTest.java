package io.kestra.plugin.git.shared;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.TrustManager;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.transport.HttpTransport;
import org.eclipse.jgit.transport.SshTransport;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.TransportHttp;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.http.HttpConnection;
import org.eclipse.jgit.transport.http.HttpConnectionFactory;
import org.eclipse.jgit.transport.http.JDKHttpConnectionFactory;
import org.eclipse.jgit.transport.http.apache.HttpClientConnection;
import org.eclipse.jgit.transport.http.apache.HttpClientConnectionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.git.shared.TestTasks.TestCloningTask;
import io.kestra.plugin.git.shared.services.HttpSettings;
import io.kestra.plugin.git.shared.services.SshTransportConfigCallback;
import io.kestra.plugin.git.shared.services.TaskHttpConnectionFactory;
import io.kestra.plugin.git.shared.services.TaskTransportConfigCallback;
import io.kestra.plugin.git.shared.services.TrustedCaHttpConnectionFactory;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * {@code noProxy}, {@code connectTimeout} and {@code readTimeout} must apply to the transport of the task that sets
 * them and to nothing else. Re-run on every JGit bump: the read timeout relies on {@code TransportHttp} keeping the
 * factory's timeouts when its own timeout is {@code -1}.
 */
@KestraTest
@Execution(ExecutionMode.SAME_THREAD)
class HttpTransportSettingsTest {
    @TempDir
    Path tempDir;

    @Inject
    private RunContextFactory runContextFactory;

    private HttpConnectionFactory previousFactory;
    private ProxySelector previousSelector;
    private final List<ServerSocket> sockets = new CopyOnWriteArrayList<>();

    @BeforeEach
    void rememberGlobalState() {
        previousFactory = HttpTransport.getConnectionFactory();
        previousSelector = ProxySelector.getDefault();
    }

    @AfterEach
    void restoreGlobalState() throws IOException {
        HttpTransport.setConnectionFactory(previousFactory);
        ProxySelector.setDefault(previousSelector);
        for (var socket : sockets) {
            socket.close();
        }
    }

    /** Accepts connections and never answers; counts them. */
    private ServerSocket silentServer(AtomicInteger accepted) throws IOException {
        var socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        sockets.add(socket);
        var held = new CopyOnWriteArrayList<Socket>();
        Thread.ofVirtual().start(() -> {
            try {
                while (!socket.isClosed()) {
                    held.add(socket.accept());
                    accepted.incrementAndGet();
                }
            } catch (IOException ignored) {
                // closed by the test
            } finally {
                held.forEach(s -> {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                        // best effort
                    }
                });
            }
        });
        return socket;
    }

    private static String urlOf(ServerSocket socket) {
        return "http://127.0.0.1:" + socket.getLocalPort() + "/repo.git";
    }

    private TestCloningTask.TestCloningTaskBuilder<?, ?> task() {
        return TestCloningTask.builder()
            .id("clone-" + IdUtils.create())
            .type(TestCloningTask.class.getName())
            .url(Property.ofValue("http://unused"))
            .auth(AbstractCloningTask.Auth.builder().auto(Property.ofValue(false)).build());
    }

    private void lsRemote(TestCloningTask task, String url) throws Exception {
        var command = Git.lsRemoteRepository().setRemote(url);
        task.authentified(command, TestsUtils.mockRunContext(runContextFactory, task, Map.of())).call();
    }

    @Test
    void settingsOfOneTaskDoNotLeakToTheJvmOrToAnotherTask() throws Exception {
        var accepted = new AtomicInteger();
        var url = urlOf(silentServer(accepted));
        var before = HttpTransport.getConnectionFactory();
        var taskA = task().noProxy(Property.ofValue(true)).readTimeout(Property.ofValue(300)).build();

        assertThrows(TransportException.class, () -> lsRemote(taskA, url));

        assertThat(HttpTransport.getConnectionFactory(), is(sameInstance(before)));

        // Task B sets nothing: it must go through the JVM ProxySelector, which A's noProxy must not have bypassed
        var proxied = new AtomicInteger();
        var proxy = silentServer(proxied);
        ProxySelector.setDefault(selectorTo(proxy));
        var taskB = task().readTimeout(Property.ofValue(300)).build();

        assertThrows(TransportException.class, () -> lsRemote(taskB, url));

        assertThat(proxied.get(), is(1));
    }

    @Test
    void noProxyIsIsolatedBetweenConcurrentTasks() throws Exception {
        var directHits = new AtomicInteger();
        var proxyHits = new AtomicInteger();
        var direct = silentServer(directHits);
        var proxy = silentServer(proxyHits);
        ProxySelector.setDefault(selectorTo(proxy));
        var withNoProxy = task().noProxy(Property.ofValue(true)).readTimeout(Property.ofValue(500)).build();
        var withoutNoProxy = task().readTimeout(Property.ofValue(500)).build();
        var url = urlOf(direct);

        var a = CompletableFuture.runAsync(() -> run(withNoProxy, url));
        var b = CompletableFuture.runAsync(() -> run(withoutNoProxy, url));
        CompletableFuture.allOf(a, b).join();

        assertThat("only the task without noProxy reaches the proxy", proxyHits.get(), is(1));
        assertThat("only the noProxy task connects directly", directHits.get(), is(1));
    }

    private void run(TestCloningTask task, String url) {
        try {
            lsRemote(task, url);
        } catch (TransportException expected) {
            // read timeout
        } catch (Exception e) {
            throw new UncheckedIOException(new IOException(e));
        }
    }

    private static ProxySelector selectorTo(ServerSocket proxy) {
        return new ProxySelector() {
            @Override
            public List<java.net.Proxy> select(URI uri) {
                return List.of(new java.net.Proxy(java.net.Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", proxy.getLocalPort())));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
                // nothing to do
            }
        };
    }

    @Test
    void readTimeoutEndsARequestToAServerThatNeverAnswers() throws Exception {
        var url = urlOf(silentServer(new AtomicInteger()));
        var task = task().readTimeout(Property.ofValue(500)).build();

        var failure = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(TransportException.class, () -> lsRemote(task, url)));

        assertThat(failure.toString(), failure.toString().toLowerCase().contains("time"), is(true));
    }

    @Test
    void readTimeoutAppliesToAClone() throws Exception {
        var url = urlOf(silentServer(new AtomicInteger()));
        var task = task().readTimeout(Property.ofValue(500)).build();

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(TransportException.class, () -> {
            var command = Git.cloneRepository().setURI(url).setDirectory(tempDir.resolve("clone").toFile());
            task.authentified(command, TestsUtils.mockRunContext(runContextFactory, task, Map.of())).call();
        }));
    }

    @Test
    void negativeTimeoutsAreRejectedWithTheirPropertyName() {
        var task = task().readTimeout(Property.ofValue(-1)).build();

        var failure = assertThrows(IllegalArgumentException.class, () -> lsRemote(task, "http://127.0.0.1:1/repo.git"));

        assertThat(failure.getMessage(), containsString("readTimeout"));
    }

    @Test
    void negativeConnectTimeoutIsRejectedWithItsPropertyName() {
        var task = task().connectTimeout(Property.ofValue(-1)).build();

        var failure = assertThrows(IllegalArgumentException.class, () -> lsRemote(task, "http://127.0.0.1:1/repo.git"));

        assertThat(failure.getMessage(), containsString("connectTimeout"));
    }

    @Test
    void negativeTimeoutFromAnExpressionIsRejected() {
        var task = task().readTimeout(Property.ofExpression("{{ -1 }}")).build();

        var failure = assertThrows(IllegalArgumentException.class, () -> lsRemote(task, "http://127.0.0.1:1/repo.git"));

        assertThat(failure.getMessage(), containsString("readTimeout"));
    }

    @Test
    void httpTransportUsesAnApacheChainWhateverTheGlobalFactoryIs() throws Exception {
        HttpTransport.setConnectionFactory(new JDKHttpConnectionFactory());
        var global = HttpTransport.getConnectionFactory();
        var callback = new TaskTransportConfigCallback(null, null, HttpSettings.NONE);

        try (var git = Git.init().setDirectory(tempDir.resolve("local").toFile()).call();
            var transport = Transport.open(git.getRepository(), new URIish("http://127.0.0.1/repo.git"))) {
            callback.configure(transport);

            var factory = ((TransportHttp) transport).getHttpConnectionFactory();
            assertThat(factory, is(not(sameInstance(global))));
            assertThat(factory.create(new URL("http://127.0.0.1:1/")), instanceOf(HttpClientConnection.class));
            assertThat(HttpTransport.getConnectionFactory(), is(sameInstance(global)));
        }
    }

    @Test
    void socksProxyKeepsTheJdkClientWhileOtherProxiesUseApache() throws Exception {
        var callback = new TaskTransportConfigCallback(null, null, new HttpSettings(false, 1000, 2000));
        var address = new InetSocketAddress("127.0.0.1", 1);
        var url = new URL("http://127.0.0.1:2/");

        try (var git = Git.init().setDirectory(tempDir.resolve("local").toFile()).call();
            var transport = Transport.open(git.getRepository(), new URIish("http://127.0.0.1/repo.git"))) {
            callback.configure(transport);
            var factory = ((TransportHttp) transport).getHttpConnectionFactory();

            var socks = factory.create(url, new java.net.Proxy(java.net.Proxy.Type.SOCKS, address));
            assertThat(socks, is(not(instanceOf(HttpClientConnection.class))));
            assertThat(socks.getClass().getName(), containsString("JDKHttpConnection"));
            assertThat(factory.create(url, new java.net.Proxy(java.net.Proxy.Type.HTTP, address)), instanceOf(HttpClientConnection.class));
            assertThat(factory.create(url, java.net.Proxy.NO_PROXY), instanceOf(HttpClientConnection.class));
            assertThat(factory.create(url), instanceOf(HttpClientConnection.class));
        }
    }

    @Test
    void settingsAreLayeredOnTheInjectedBaseFactory() throws Exception {
        var base = new AtomicInteger();
        var callback = new TaskTransportConfigCallback(null, new TrustManager[0], new HttpSettings(false, 1000, 2000), () -> {
            base.incrementAndGet();
            return new HttpClientConnectionFactory();
        });

        try (var git = Git.init().setDirectory(tempDir.resolve("local").toFile()).call();
            var transport = Transport.open(git.getRepository(), new URIish("https://127.0.0.1/repo.git"))) {
            callback.configure(transport);

            assertThat(base.get(), is(1));
            assertThat(((TransportHttp) transport).getHttpConnectionFactory(), instanceOf(TrustedCaHttpConnectionFactory.class));
        }
    }

    @Test
    void wrapperAppliesTimeoutsAndNoProxyToEachConnection() throws Exception {
        var calls = new ArrayList<String>();
        var usedProxy = new ArrayList<java.net.Proxy>();
        var connection = (HttpConnection) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[]{HttpConnection.class},
            (proxy, method, args) -> {
                if (method.getName().startsWith("set")) {
                    calls.add(method.getName() + "=" + args[0]);
                }
                return null;
            }
        );
        var delegate = new HttpConnectionFactory() {
            @Override
            public HttpConnection create(URL url) {
                usedProxy.add(null);
                return connection;
            }

            @Override
            public HttpConnection create(URL url, java.net.Proxy proxy) {
                usedProxy.add(proxy);
                return connection;
            }
        };
        var factory = new TaskHttpConnectionFactory(delegate, new HttpSettings(true, 1234, 567));

        factory.create(new URL("http://127.0.0.1/"), new java.net.Proxy(java.net.Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 1)));
        factory.create(new URL("http://127.0.0.1/"));

        assertThat(calls, is(List.of("setConnectTimeout=1234", "setReadTimeout=567", "setConnectTimeout=1234", "setReadTimeout=567")));
        assertThat(usedProxy, is(List.of(java.net.Proxy.NO_PROXY, java.net.Proxy.NO_PROXY)));
    }

    @Test
    void callbackComposesCaAndTaskSettingsOnHttpOnly() throws Exception {
        var ssh = new SshTransportConfigCallback("key".getBytes(), null, false, null);
        var callback = new TaskTransportConfigCallback(ssh, new TrustManager[0], new HttpSettings(true, 1000, 2000));

        try (var git = Git.init().setDirectory(tempDir.resolve("local").toFile()).call()) {
            try (var http = Transport.open(git.getRepository(), new URIish("https://127.0.0.1/repo.git"));
                var sshTransport = Transport.open(git.getRepository(), new URIish("ssh://git@127.0.0.1/repo.git"))) {
                var defaultSshFactory = ((SshTransport) sshTransport).getSshSessionFactory();

                callback.configure(http);
                callback.configure(sshTransport);

                assertThat(((TransportHttp) http).getHttpConnectionFactory(), instanceOf(TrustedCaHttpConnectionFactory.class));
                assertThat(http.getTimeout(), is(-1));
                assertThat(sshTransport.getTimeout(), is(0));
                assertThat(((SshTransport) sshTransport).getSshSessionFactory() == defaultSshFactory, is(false));
            }
        }
    }

    @Test
    void callbackWithoutSettingsOnlySwitchesToTheApacheClientAndKeepsTimeouts() throws Exception {
        var callback = new TaskTransportConfigCallback(null, null);

        try (var git = Git.init().setDirectory(tempDir.resolve("local").toFile()).call();
            var http = Transport.open(git.getRepository(), new URIish("https://127.0.0.1/repo.git"))) {
            callback.configure(http);

            var connection = ((TransportHttp) http).getHttpConnectionFactory().create(new URL("https://127.0.0.1:1/"));
            assertThat(connection, instanceOf(HttpClientConnection.class));
            assertThat(http.getTimeout(), is(0));
        }
    }
}
