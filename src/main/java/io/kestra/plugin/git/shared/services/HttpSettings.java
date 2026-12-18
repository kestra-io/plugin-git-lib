package io.kestra.plugin.git.shared.services;

/**
 * Per-task HTTP transport settings. A {@code null} timeout means "leave the connection's default"; {@code 0} means
 * no limit.
 *
 * @param noProxy          force direct connections, ignoring the JVM proxy settings
 * @param connectTimeoutMs TCP connect timeout in milliseconds
 * @param readTimeoutMs    socket inactivity timeout in milliseconds
 */
public record HttpSettings(boolean noProxy, Integer connectTimeoutMs, Integer readTimeoutMs) {
    public static final HttpSettings NONE = new HttpSettings(false, null, null);

    boolean hasTimeout() {
        return connectTimeoutMs != null || readTimeoutMs != null;
    }

    boolean isDefault() {
        return !noProxy && !hasTimeout();
    }
}
