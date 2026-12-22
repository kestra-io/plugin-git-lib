package io.kestra.plugin.git.shared;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.jgit.lib.Constants;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.sdk.KestraClient;
import io.kestra.sdk.internal.ApiException;
import io.kestra.sdk.model.PagedResultsNamespace;
import io.kestra.sdk.model.QueryFilter;
import io.kestra.sdk.model.QueryFilterField;
import io.kestra.sdk.model.QueryFilterOp;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.*;
import lombok.experimental.SuperBuilder;
import lombok.extern.jackson.Jacksonized;

@SuperBuilder(toBuilder = true)
@NoArgsConstructor
@Getter
public abstract class AbstractCloningTask extends AbstractGitTask {
    @Schema(
        title = "Kestra API URL",
        description = """
            URL of the Kestra server API.
            If not set, the URL of the default SDK authentication is used, set with the `kestra.tasks.sdk.authentication.url` \
            configuration property, or at the namespace or the tenant level on the Enterprise Edition.
            It then falls back to the `kestra.url` configuration property, and finally to `http://localhost:8080`.

            The task calls the Kestra API at this URL from the worker. If the URL is HTTPS with a self-signed or private-CA \
            certificate, the CA must be in the JVM truststore of the worker, for example with \
            `-Djavax.net.ssl.trustStore=... -Djavax.net.ssl.trustStorePassword=...` in `JAVA_OPTS`, \
            using a truststore built from the JDK `cacerts` plus the CA."""
    )
    @PluginProperty(group = "connection")
    protected Property<String> kestraUrl;

    @Schema(
        title = "Clone submodules",
        description = "Default false; enable to fetch and initialize nested submodules."
    )
    @PluginProperty(group = "advanced")
    protected Property<Boolean> cloneSubmodules;

    @Schema(title = "Kestra API authentication")
    @PluginProperty(group = "connection")
    protected Auth auth;

    protected KestraClient kestraClient(RunContext runContext) throws IllegalVariableEvaluationException {
        return KestraApiConnection.buildClient(runContext, kestraUrl, auth, KestraTaskFamily.CLONING, trustedCaSslContext(runContext).orElse(null));
    }

    /** Call from the catch block of a Kestra API call, as {@code throw explainKestraApiError(runContext, e)}: explains an untrusted server certificate, and returns {@code error} unchanged otherwise. */
    protected RuntimeException explainKestraApiError(RunContext runContext, RuntimeException error) {
        return KestraApiConnection.explainApiError(runContext, kestraUrl, auth, error);
    }

    /**
     * @deprecated Ignored: {@link #kestraClient(RunContext)} now always fails when no credential resolves and
     * {@code auth.auto} is on. Remove any override; this method will be deleted in the next minor release.
     */
    @Deprecated(forRemoval = true)
    protected boolean requireKestraAuthentication() {
        return true;
    }

    protected List<String> descendantNamespaces(RunContext runContext, String tenantId, String namespace) throws IllegalVariableEvaluationException, ApiException {
        var client = kestraClient(runContext);
        List<String> out = new ArrayList<>();
        int page = 1;
        int size = 200;
        List<io.kestra.sdk.model.Namespace> results;
        do {
            // QUERY/EQUALS is a server-side contains filter, so prefix matches are never missed
            PagedResultsNamespace result;
            try {
                result = client.namespaces().searchNamespaces(
                    tenantId,
                    page,
                    size,
                    null,
                    false,
                    List.of(new QueryFilter().field(QueryFilterField.QUERY).operation(QueryFilterOp.EQUALS).value(namespace + "."))
                );
            } catch (RuntimeException e) {
                throw explainKestraApiError(runContext, e);
            }
            results = result.getResults();
            if (results == null) {
                break;
            }
            results.forEach(ns ->
            {
                if (isDescendant(namespace, ns.getId())) {
                    out.add(ns.getId());
                }
            });
            page++;
        } while (results.size() == size);
        return out;
    }

    /** Fails when the real location of {@code gitDirectory}, symlinks included, is outside the cloned repository or inside {@code .git}. */
    protected static Path resolveGitDirectory(RunContext runContext, String rGitDirectory) throws IOException {
        var message = "Invalid `gitDirectory` '%s': it must be inside the cloned repository and outside `.git`.".formatted(rGitDirectory);
        Path gitDirectory;
        try {
            gitDirectory = runContext.workingDir().resolve(Path.of(rGitDirectory));
        } catch (IllegalArgumentException e) {
            // Core rejects `..` itself, with a message that does not name the property.
            throw new IllegalArgumentException(message, e);
        }
        var cloneDirectory = runContext.workingDir().path().toRealPath();
        var target = realLocation(gitDirectory.normalize());

        if (!target.startsWith(cloneDirectory) || isGitMetadata(cloneDirectory, target)) {
            throw new IllegalArgumentException(message);
        }
        return gitDirectory;
    }

    /** Resolves the symlinks of a normalized path that may not exist yet. */
    static Path realLocation(Path path) throws IOException {
        var existing = path;
        // A dangling symlink counts as existing so toRealPath fails on it: a later write could complete it.
        while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        return existing.toRealPath().resolve(existing.relativize(path));
    }

    static boolean isGitMetadata(Path cloneDirectory, Path target) {
        for (var name : cloneDirectory.relativize(target)) {
            if (name.toString().equalsIgnoreCase(Constants.DOT_GIT)) {
                return true;
            }
        }
        return false;
    }

    protected static boolean isDescendant(String rootNamespace, String namespace) {
        return namespace != null && namespace.startsWith(rootNamespace + ".");
    }

    @Builder
    @Getter
    @ToString
    @Jacksonized
    public static class Auth implements KestraApiAuth {
        @Schema(title = "Username for HTTP Basic authentication.")
        @PluginProperty(secret = true, group = "connection")
        @ToString.Exclude
        private Property<String> username;

        @Schema(title = "Password for HTTP Basic authentication.")
        @PluginProperty(secret = true, group = "connection")
        @ToString.Exclude
        private Property<String> password;

        @Schema(title = "API token for authentication.")
        @PluginProperty(secret = true, group = "connection")
        @ToString.Exclude
        private Property<String> apiToken;

        @Schema(
            title = "Automatically retrieve the URL and the credentials from Kestra's configuration if available",
            description = """
                Can be configured globally in the Kestra configuration file:
                - Set `kestra.tasks.sdk.authentication.url` for the API URL
                - Set `kestra.tasks.sdk.authentication.api-token` for API token auth
                - Set `kestra.tasks.sdk.authentication.username` and `kestra.tasks.sdk.authentication.password` for HTTP Basic auth
                The Enterprise Edition also allows an administrator to set these defaults at the namespace or the tenant level.
                Set this to `false` without any credentials to call a Kestra API that requires no authentication. Turning it off also ignores the default URL, so set `kestraUrl` as well."""
        )
        @Builder.Default
        @PluginProperty(group = "advanced")
        private Property<Boolean> auto = Property.ofValue(Boolean.TRUE);
    }
}
