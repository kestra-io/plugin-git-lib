package io.kestra.plugin.git.shared;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand.ResetType;
import org.eclipse.jgit.api.errors.RefNotFoundException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.errors.CorruptObjectException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.transport.FetchResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.TagOpt;
import org.eclipse.jgit.util.FS;

import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.git.shared.services.CloneService;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder(toBuilder = true)
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Clone a Git repository",
    description = "Clones a repository over HTTP(S) or SSH, optionally checking out a branch, tag, or commit. Defaults to a shallow clone (depth 1) unless a tag or commit is requested; set `cloneSubmodules` to fetch submodules. Supports repository caching to avoid full re-clones across executions."
)
public abstract class AbstractClone extends AbstractCloningTask implements RunnableTask<AbstractClone.Output> {
    // greedy up to the last '@' of the authority: passwords may hold an unencoded '@', which java.net.URI rejects
    private static final Pattern HTTP_USER_INFO = Pattern.compile("(?i)^(https?://)[^/]*@");
    private static final Pattern CONFIG_USER_INFO = Pattern.compile("(?i)https?://[^/\\s]*@");

    @Schema(
        title = "Target directory",
        description = "Subdirectory under the working directory where the repo is cloned; defaults to the working directory root."
    )
    @PluginProperty(group = "destination")
    private Property<String> directory;

    @Schema(
        title = "Branch to checkout",
        description = "Used only when no commit or tag is specified."
    )
    @PluginProperty(group = "advanced")
    private Property<String> branch;

    @Schema(
        title = "Shallow clone depth",
        description = "Defaults to 1. Ignored when `commit` or `tag` is set to ensure history is available."
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Integer> depth = Property.ofValue(1);

    @Schema(
        title = "Commit SHA to checkout",
        description = "Detached HEAD checkout; short SHA allowed. Overrides `branch` and disables shallow clone."
    )
    @PluginProperty(group = "advanced")
    private Property<String> commit;

    @Schema(
        title = "Tag to checkout",
        description = "Ignored when `commit` is set; performs a full fetch to reach the tag."
    )
    @PluginProperty(group = "advanced")
    private Property<String> tag;

    @Schema(
        title = "Clone all branches",
        description = "When true, clones all remote branches. When false, follows single-branch clone behavior."
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Boolean> cloneAllBranches = Property.ofValue(true);

    @Schema(
        title = "Do not fetch tags",
        description = "When true, skip fetching tags during clone and fetch fallback."
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Boolean> noTags = Property.ofValue(false);

    @Schema(
        title = "Enable repository caching",
        description = """
            When true, caches the .git directory in Kestra internal storage and restores it on subsequent runs, \
            fetching only new commits instead of performing a full clone. Note that only metadata and objects inside \
            .git are cached; working tree files outside .git are not persisted in the cache. Healing corrupted or \
            degraded object caches during incremental fetches is best-effort. Defaults to false.\
            """
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Boolean> cache = Property.ofValue(false);

    @Schema(
        title = "Cache TTL (Time To Live)",
        description = """
            After this duration, the repository cache will be invalidated. Defaults to no expiration.\
            """
    )
    @PluginProperty(group = "advanced")
    private Property<Duration> cacheTtl;

    @Override
    public AbstractClone.Output run(RunContext runContext) throws Exception {
        var rUrl = runContext.render(this.url).as(String.class).orElse(null);
        var cloneOptions = resolveCloneOptions(runContext);

        var path = runContext.workingDir().path();
        if (this.directory != null) {
            var rDirectory = runContext.render(this.directory).as(String.class)
                .orElseThrow(() -> new IllegalArgumentException("directory rendered to an empty value - set a path or remove the property"));
            path = runContext.workingDir().resolve(Path.of(rDirectory));
        }

        configureHttpTransport(runContext);

        // we add this method to configure ssl to allow self signed certs
        configureEnvironmentWithSsl(runContext);

        var rDepth = (this.commit == null && this.tag == null) ? runContext.render(this.depth).as(Integer.class).orElse(1) : null;
        var rCache = this.cache != null && runContext.render(this.cache).as(Boolean.class).orElse(false);
        var rCacheTtl = this.cacheTtl != null ? runContext.render(this.cacheTtl).as(Duration.class).orElse(null) : null;

        if (rCache && rUrl != null && !stripUserInfo(rUrl).equals(rUrl)) {
            runContext.logger().warn(
                "Caching is enabled for repository URL containing embedded credentials; sensitive user info will be stripped from Git configuration before caching."
            );
        }

        var cacheKey = "git-cache";
        var objectId = computeCacheObjectId(rUrl, cloneOptions.branch());
        var gitDir = path.resolve(".git");
        var cacheRestored = false;

        if (rCache && !isGitRepository(path)) {
            cacheRestored = restoreCache(runContext, rUrl, path, gitDir, cacheKey, objectId, rCacheTtl);
        }

        var headBefore = resolveHead(path);
        var objectsBefore = ObjectsFingerprint.of(gitDir);

        var resultDirectory = "";
        var repositoryUpdated = false;

        if (rCache && isGitRepository(path)) {
            try {
                var updateResult = updateRepository(runContext, path, rUrl, cloneOptions, rDepth, cacheRestored);
                resultDirectory = updateResult.directory();
                repositoryUpdated = updateResult.updated();
            } catch (Exception e) {
                // a missing ref or a transport failure does not mean the repository is corrupt:
                // keep the valid cache entry and surface the error instead of re-cloning
                if (isValidGitRepository(path) && isNotRepositoryCorruption(e)) {
                    throw e;
                }
                // a .git that this run did not restore may hold local-only commits (even on an unborn HEAD): only an unreadable or corrupt one is discarded
                if (!cacheRestored && canOpenRepository(path) && !hasCorruptObjects(e)) {
                    throw e;
                }
                // JGit messages embed the remote URI with its userinfo, so never log the throwable itself
                runContext.logger().warn(
                    "Failed to update existing repository for '{}', falling back to normal clone: {}",
                    stripUserInfo(rUrl), CloneService.redactUserInfo(e.getMessage())
                );
                // a .git left by an earlier task would make the fresh clone fail on already existing refs
                deleteGitDir(runContext, gitDir);
                if (cacheRestored) {
                    deleteCacheEntry(runContext, cacheKey, objectId);
                    cacheRestored = false;
                }
                var result = cloneFresh(runContext, rUrl, path, cloneOptions, rDepth);
                resultDirectory = result.directory();
            }
        } else {
            var result = cloneFresh(runContext, rUrl, path, cloneOptions, rDepth);
            resultDirectory = result.directory();
        }

        var headAfter = resolveHead(path);
        var objectsAfter = ObjectsFingerprint.of(gitDir);
        var objectsUpdated = objectsBefore.hasChanged(objectsAfter);

        if (rCache) {
            updateCache(
                runContext,
                path,
                gitDir,
                rUrl,
                cacheKey,
                objectId,
                cacheRestored,
                headBefore,
                headAfter,
                repositoryUpdated,
                objectsUpdated
            );
        }

        return Output.builder().directory(resultDirectory).build();
    }

    private CloneService.CloneResult cloneFresh(
        RunContext runContext,
        String rUrl,
        Path path,
        CloneOptions cloneOptions,
        Integer rDepth) throws Exception {
        var rCommit = this.commit != null
            ? runContext.render(this.commit).as(String.class).orElseThrow(() -> new IllegalArgumentException("commit rendered to an empty value - set a SHA or remove the property"))
            : null;
        var rTag = this.tag != null
            ? runContext.render(this.tag).as(String.class).orElseThrow(() -> new IllegalArgumentException("tag rendered to an empty value - set a tag name or remove the property"))
            : null;

        return CloneService.clone(
            runContext, this, CloneService.CloneRequest.builder()
                .url(rUrl)
                .path(path)
                .branch(cloneOptions.branch())
                .depth(rDepth)
                .commit(rCommit)
                .tag(rTag)
                .cloneAllBranches(cloneOptions.cloneAllBranches())
                .noTags(cloneOptions.noTags())
                .cloneSubmodules(this.cloneSubmodules)
                .build()
        );
    }

    private boolean restoreCache(
        RunContext runContext,
        String rUrl,
        Path path,
        Path gitDir,
        String cacheKey,
        String objectId,
        Duration rCacheTtl) {
        try {
            var maybeCacheFile = runContext.storage().getCacheFile(cacheKey, objectId, rCacheTtl);
            if (maybeCacheFile.isPresent()) {
                runContext.logger().info("Found cached repository for '{}', restoring cache...", stripUserInfo(rUrl));
                Files.createDirectories(gitDir);
                var count = 0;
                try (var is = maybeCacheFile.get()) {
                    count = extractZipArchive(is, gitDir);
                }
                if (count == 0) {
                    throw new IOException("Cache archive contained no entries or is invalid");
                }
                if (!isValidGitRepository(path)) {
                    throw new IOException("Restored repository is invalid or corrupt");
                }
                return true;
            }
        } catch (Exception e) {
            runContext.logger().warn("Failed to restore repository cache for '{}', proceeding with normal clone", stripUserInfo(rUrl), e);
            discardCache(runContext, gitDir, cacheKey, objectId);
        }
        return false;
    }

    private void updateCache(
        RunContext runContext,
        Path path,
        Path gitDir,
        String rUrl,
        String cacheKey,
        String objectId,
        boolean cacheRestored,
        ObjectId headBefore,
        ObjectId headAfter,
        boolean repositoryUpdated,
        boolean objectsUpdated) {
        var shouldUpdateCache = !cacheRestored
            || headBefore == null
            || !Objects.equals(headBefore, headAfter)
            || repositoryUpdated
            || objectsUpdated;

        if (shouldUpdateCache && Files.exists(gitDir)) {
            try {
                var originalConfigs = sanitizeGitConfigBeforeArchiving(path, runContext);
                Map<String, String[]> removedHeaders = null;
                try {
                    removedHeaders = stripAuthHeadersBeforeArchiving(path, runContext);
                    var tempZip = runContext.workingDir().createTempFile(".zip");
                    createZipArchive(gitDir, tempZip);
                    runContext.storage().putCacheFile(tempZip.toFile(), cacheKey, objectId);
                    runContext.logger().info("Updated repository cache for '{}'", stripUserInfo(rUrl));
                } finally {
                    restoreGitConfigFiles(originalConfigs, runContext);
                    restoreAuthHeaders(path, removedHeaders, runContext);
                }
            } catch (Exception e) {
                runContext.logger().warn("Failed to update repository cache for '{}'", stripUserInfo(rUrl), e);
            }
        } else if (cacheRestored) {
            runContext.logger().info("Repository cache is already up-to-date for '{}', skipping cache upload", stripUserInfo(rUrl));
        }
    }

    private void discardCache(RunContext runContext, Path gitDir, String cacheKey, String objectId) {
        deleteGitDir(runContext, gitDir);
        deleteCacheEntry(runContext, cacheKey, objectId);
    }

    private void deleteGitDir(RunContext runContext, Path gitDir) {
        try {
            if (Files.exists(gitDir)) {
                FileUtils.deleteDirectory(gitDir.toFile());
            }
        } catch (Exception e) {
            runContext.logger().warn("Failed to delete local .git directory at '{}'", gitDir, e);
        }
    }

    private void deleteCacheEntry(RunContext runContext, String cacheKey, String objectId) {
        try {
            runContext.storage().deleteCacheFile(cacheKey, objectId);
        } catch (Exception e) {
            runContext.logger().warn("Failed to delete cache file '{}' for object '{}' in storage", cacheKey, objectId, e);
        }
    }

    /**
     * Strips credentials from every URL-valued key ({@code remote.*.url|pushurl}, {@code submodule.*.url},
     * {@code url.<base>.insteadOf|pushInsteadOf}) of {@code .git/config} and of each {@code .git/modules/**}{@code /config}
     * before the {@code .git} directory is archived. Fails closed: if a config cannot be cleaned, or still holds
     * credentials in any other key, the exception propagates so the caller skips the cache upload rather than storing
     * credentials in internal storage.
     *
     * @return the original content of every rewritten config file, to put back with {@link #restoreGitConfigFiles}
     */
    public static Map<Path, byte[]> sanitizeGitConfigBeforeArchiving(Path path, RunContext runContext) {
        var originals = new LinkedHashMap<Path, byte[]>();
        try {
            for (var file : gitConfigFiles(path.resolve(".git"))) {
                var original = Files.readAllBytes(file);
                var config = new FileBasedConfig(file.toFile(), FS.DETECTED);
                config.load();
                if (stripUrlCredentials(config)) {
                    originals.put(file, original);
                    config.save();
                }
                if (CONFIG_USER_INFO.matcher(Files.readString(file)).find()) {
                    throw new IllegalStateException("credentials left in a git config value that is not a known URL key");
                }
            }
        } catch (Exception e) {
            restoreGitConfigFiles(originals, runContext);
            throw new IllegalStateException("Could not sanitize git configuration before caching, skipping cache upload", e);
        }
        if (!originals.isEmpty()) {
            runContext.logger().warn("Sanitizing repository configuration before caching: credentials in remote and submodule URLs stripped");
        }
        return originals;
    }

    public static void restoreGitConfigFiles(Map<Path, byte[]> originals, RunContext runContext) {
        originals.forEach((file, content) ->
        {
            try {
                Files.write(file, content);
            } catch (IOException e) {
                runContext.logger().debug("Could not restore git config '{}' after archiving", file, e);
            }
        });
    }

    private static List<Path> gitConfigFiles(Path gitDir) throws IOException {
        var main = gitDir.resolve("config");
        if (!Files.isRegularFile(main)) {
            throw new IOException("No git config found at " + main);
        }
        var files = new ArrayList<Path>();
        files.add(main);
        var modules = gitDir.resolve("modules");
        if (Files.isDirectory(modules)) {
            try (var stream = Files.walk(modules)) {
                stream.filter(p -> p.getFileName().toString().equals("config") && Files.isRegularFile(p)).forEach(files::add);
            }
        }
        return files;
    }

    private static boolean stripUrlCredentials(Config config) {
        var changed = false;
        for (var section : List.of("remote", "submodule")) {
            for (var subsection : List.copyOf(config.getSubsections(section))) {
                for (var name : List.of("url", "pushurl")) {
                    var values = config.getStringList(section, subsection, name);
                    var stripped = Arrays.stream(values).map(AbstractClone::stripUserInfo).toArray(String[]::new);
                    if (!Arrays.equals(values, stripped)) {
                        config.setStringList(section, subsection, name, Arrays.asList(stripped));
                        changed = true;
                    }
                }
            }
        }
        // the credentials of a url.<base>.insteadOf rewrite sit in the subsection name itself
        for (var base : List.copyOf(config.getSubsections("url"))) {
            var cleanBase = stripUserInfo(base);
            var leaks = !cleanBase.equals(base);
            var rewrites = new LinkedHashMap<String, List<String>>();
            for (var name : List.of("insteadOf", "pushInsteadOf")) {
                var values = Arrays.asList(config.getStringList("url", base, name));
                var stripped = values.stream().map(AbstractClone::stripUserInfo).toList();
                leaks |= !values.equals(stripped);
                rewrites.put(name, stripped);
            }
            if (leaks) {
                config.unsetSection("url", base);
                rewrites.forEach((name, values) -> config.setStringList("url", cleanBase, name, values));
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Removes every {@code http.extraHeader} value (global or per-URL) from {@code .git/config} before archiving, as
     * such headers typically carry an {@code Authorization} token set through {@code gitConfig}. Fails closed like
     * {@link #sanitizeGitConfigBeforeArchiving}.
     *
     * @return the removed values keyed by subsection (null for the plain {@code http} section), to restore afterwards
     */
    static Map<String, String[]> stripAuthHeadersBeforeArchiving(Path path, RunContext runContext) {
        try (var git = Git.open(path.toFile())) {
            var config = git.getRepository().getConfig();
            var removed = new HashMap<String, String[]>();
            var subsections = new ArrayList<String>();
            subsections.add(null);
            subsections.addAll(config.getSubsections("http"));
            for (var subsection : subsections) {
                var values = config.getStringList("http", subsection, "extraHeader");
                if (values.length > 0) {
                    removed.put(subsection, values);
                    config.unset("http", subsection, "extraHeader");
                }
            }
            if (!removed.isEmpty()) {
                runContext.logger().warn("Removing http.extraHeader entries from repository configuration before caching");
                config.save();
            }
            return removed;
        } catch (Exception e) {
            throw new IllegalStateException("Could not remove http.extraHeader from .git/config before caching, skipping cache upload", e);
        }
    }

    static void restoreAuthHeaders(Path path, Map<String, String[]> removed, RunContext runContext) {
        if (removed == null || removed.isEmpty()) {
            return;
        }
        try (var git = Git.open(path.toFile())) {
            var config = git.getRepository().getConfig();
            removed.forEach((subsection, values) -> config.setStringList("http", subsection, "extraHeader", Arrays.asList(values)));
            config.save();
        } catch (Exception e) {
            runContext.logger().debug("Could not restore http.extraHeader after archiving", e);
        }
    }

    public static String stripUserInfo(String url) {
        if (url == null) {
            return null;
        }
        return HTTP_USER_INFO.matcher(url).replaceFirst("$1");
    }

    private UpdateResult updateRepository(
        RunContext runContext,
        Path path,
        String rUrl,
        CloneOptions cloneOptions,
        Integer rDepth,
        boolean cacheRestored) throws Exception {
        var logger = runContext.logger();
        logger.info("Existing Git repository found at '{}', fetching latest changes from '{}'", path, stripUserInfo(rUrl));

        var hasCommit = this.commit != null;
        var hasTag = this.tag != null;
        var updated = false;

        try (var git = Git.open(path.toFile())) {
            var config = git.getRepository().getConfig();
            var existingUrl = config.getString("remote", "origin", "url");
            if (existingUrl == null || !existingUrl.equals(rUrl)) {
                config.setString("remote", "origin", "url", rUrl);
                config.save();
            }

            applyGitConfig(git.getRepository(), runContext);

            var refSpecs = new ArrayList<RefSpec>();
            if (!cloneOptions.cloneAllBranches() && cloneOptions.branch() != null) {
                var branchName = shortBranchName(cloneOptions.branch());
                refSpecs.add(new RefSpec("+refs/heads/" + branchName + ":refs/remotes/origin/" + branchName));
            } else {
                refSpecs.add(new RefSpec("+refs/heads/*:refs/remotes/origin/*"));
            }

            if (!cloneOptions.noTags()) {
                refSpecs.add(new RefSpec("+refs/tags/*:refs/tags/*"));
            }

            var fetchCommand = git.fetch()
                .setRemote("origin")
                .setRefSpecs(refSpecs);

            if (cloneOptions.noTags()) {
                fetchCommand.setTagOpt(TagOpt.NO_TAGS);
            }

            if (!hasCommit && !hasTag && rDepth != null) {
                fetchCommand.setDepth(rDepth);
            }

            var fetchResult = authentified(fetchCommand, runContext).call();
            if (
                fetchResult != null && fetchResult.getTrackingRefUpdates().stream()
                    .anyMatch(u -> u.getResult() != RefUpdate.Result.NO_CHANGE)
            ) {
                updated = true;
            }

            if (hasCommit) {
                var rSha = runContext.render(this.commit).as(String.class)
                    .orElseThrow(() -> new IllegalArgumentException("commit rendered to an empty value - set a SHA or remove the property"));
                var target = git.getRepository().resolve(rSha);
                if (isShallowRepository(git.getRepository()) && (target == null || !git.getRepository().getObjectDatabase().has(target))) {
                    logger.info("Commit '{}' not found in shallow repository, unshallowing repository...", rSha);
                    var unshallow = git.fetch()
                        .setRemote("origin")
                        .setRefSpecs(refSpecs)
                        .setUnshallow(true);
                    if (cloneOptions.noTags()) {
                        unshallow.setTagOpt(TagOpt.NO_TAGS);
                    }
                    authentified(unshallow, runContext).call();
                    updated = true;
                    target = git.getRepository().resolve(rSha);
                }
                if ((target == null || !git.getRepository().getObjectDatabase().has(target)) && !cloneOptions.cloneAllBranches() && cloneOptions.branch() != null) {
                    // the update fetch was limited to a single branch: the SHA can live on another one
                    var fetchAll = git.fetch().setRemote("origin").setRefSpecs(List.of(new RefSpec("+refs/heads/*:refs/remotes/origin/*")));
                    if (cloneOptions.noTags()) {
                        fetchAll.setTagOpt(TagOpt.NO_TAGS);
                    }
                    authentified(fetchAll, runContext).call();
                    updated = true;
                    target = git.getRepository().resolve(rSha);
                }
                // an unknown SHA is a user error: fail before the checkout so it is not taken for a corrupt cache
                if (target == null || !git.getRepository().getObjectDatabase().has(target)) {
                    throw new IllegalArgumentException("commit not found: '" + rSha + "' does not exist in repository, check the 'commit' property");
                }
                CloneService.checkoutCommit(runContext, this, git, rSha, logger, cloneOptions.noTags());
                git.reset().setMode(ResetType.HARD).call();
            } else if (hasTag) {
                var rTagName = runContext.render(this.tag).as(String.class)
                    .orElseThrow(() -> new IllegalArgumentException("tag rendered to an empty value - set a tag name or remove the property"));
                var tagTarget = git.getRepository().resolve("refs/tags/" + rTagName);
                if (tagTarget == null) {
                    tagTarget = git.getRepository().resolve(rTagName);
                }
                if (isShallowRepository(git.getRepository()) && (tagTarget == null || !git.getRepository().getObjectDatabase().has(tagTarget))) {
                    logger.info("Tag '{}' not found in shallow repository, unshallowing repository...", rTagName);
                    var unshallow = git.fetch()
                        .setRemote("origin")
                        .setRefSpecs(refSpecs)
                        .setUnshallow(true);
                    if (cloneOptions.noTags()) {
                        unshallow.setTagOpt(TagOpt.NO_TAGS);
                    }
                    authentified(unshallow, runContext).call();
                    updated = true;
                }
                CloneService.checkoutTag(runContext, this, git, rTagName, logger, cloneOptions.noTags());
                git.reset().setMode(ResetType.HARD).call();
            } else {
                var targetBranch = cloneOptions.branch();
                if (targetBranch == null) {
                    // JGit's clone never creates refs/remotes/origin/HEAD: a restored HEAD is the remote default branch,
                    // while a .git left by an earlier task only gets there when the remote does not name its default
                    if (!cacheRestored) {
                        targetBranch = remoteDefaultBranch(git, runContext, fetchResult);
                    }
                    if (targetBranch == null) {
                        var fullBranch = git.getRepository().getFullBranch();
                        if (fullBranch != null && fullBranch.startsWith(Constants.R_HEADS)) {
                            targetBranch = fullBranch.substring(Constants.R_HEADS.length());
                        }
                    }
                }

                if (targetBranch == null) {
                    if (git.getRepository().exactRef("refs/remotes/origin/main") != null) {
                        targetBranch = "main";
                    } else if (git.getRepository().exactRef("refs/remotes/origin/master") != null) {
                        targetBranch = "master";
                    } else {
                        throw new IllegalStateException(
                            "Cannot determine the default branch. Please specify the 'branch' property explicitly."
                        );
                    }
                }

                var cleanBranch = shortBranchName(targetBranch);
                var remoteBranch = "origin/" + cleanBranch;
                var localBranchExists = git.getRepository().exactRef("refs/heads/" + cleanBranch) != null;

                if (!localBranchExists) {
                    git.checkout()
                        .setName(cleanBranch)
                        .setCreateBranch(true)
                        .setStartPoint(remoteBranch)
                        .call();

                    git.reset()
                        .setMode(ResetType.HARD)
                        .setRef(remoteBranch)
                        .call();
                } else {
                    git.checkout()
                        .setName(cleanBranch)
                        .call();

                    git.reset()
                        .setMode(ResetType.HARD)
                        .setRef(remoteBranch)
                        .call();
                }

                logger.info("Checked out and updated branch {} from {}", cleanBranch, remoteBranch);
            }

            if (this.cloneSubmodules != null && runContext.render(this.cloneSubmodules).as(Boolean.class).orElse(false)) {
                git.submoduleInit().call();
                authentified(git.submoduleUpdate(), runContext).call();
            }

            return new UpdateResult(git.getRepository().getDirectory().getParent(), updated);
        }
    }

    private String remoteDefaultBranch(Git git, RunContext runContext, FetchResult fetchResult) {
        try {
            // the update fetch already received the advertisement: only ask again when it carries no HEAD symref
            var head = fetchResult != null ? fetchResult.getAdvertisedRef(Constants.HEAD) : null;
            if (head == null || !head.isSymbolic()) {
                head = authentified(git.lsRemote().setRemote("origin"), runContext).callAsMap().get(Constants.HEAD);
            }
            if (head != null && head.isSymbolic() && head.getTarget().getName().startsWith(Constants.R_HEADS)) {
                return head.getTarget().getName().substring(Constants.R_HEADS.length());
            }
        } catch (Exception e) {
            // JGit messages embed the remote URI with its userinfo, so never log the throwable itself
            runContext.logger().debug(
                "Could not resolve the remote default branch, falling back to main/master: {}",
                CloneService.redactUserInfo(e.getMessage())
            );
        }
        return null;
    }

    private record UpdateResult(String directory, boolean updated) {
    }

    private record ObjectsFingerprint(Set<String> packFiles, long looseObjectsCount) {
        static ObjectsFingerprint of(Path gitDir) {
            if (!Files.isDirectory(gitDir)) {
                return new ObjectsFingerprint(Collections.emptySet(), 0);
            }
            var objectsDir = gitDir.resolve("objects");
            if (!Files.isDirectory(objectsDir)) {
                return new ObjectsFingerprint(Collections.emptySet(), 0);
            }
            var packDir = objectsDir.resolve("pack");
            var packFiles = new HashSet<String>();
            if (Files.isDirectory(packDir)) {
                try (var stream = Files.list(packDir)) {
                    stream.filter(p -> p.getFileName().toString().endsWith(".pack"))
                        .map(p -> p.getFileName().toString())
                        .forEach(packFiles::add);
                } catch (IOException ignored) {
                }
            }
            var looseCount = 0L;
            try (var stream = Files.list(objectsDir)) {
                looseCount = stream
                    .filter(p -> Files.isDirectory(p) && !p.getFileName().toString().equals("pack") && !p.getFileName().toString().equals("info"))
                    .mapToLong(p ->
                    {
                        try (var sub = Files.list(p)) {
                            return sub.count();
                        } catch (IOException e) {
                            return 0L;
                        }
                    })
                    .sum();
            } catch (IOException ignored) {
            }
            return new ObjectsFingerprint(packFiles, looseCount);
        }

        boolean hasChanged(ObjectsFingerprint after) {
            if (after == null) {
                return false;
            }
            return !this.packFiles.equals(after.packFiles) || this.looseObjectsCount != after.looseObjectsCount;
        }
    }

    private static boolean isGitRepository(Path path) {
        if (!Files.exists(path)) {
            return false;
        }
        var gitDir = path.resolve(".git").toFile();
        return gitDir.exists() && (gitDir.isDirectory() || gitDir.isFile());
    }

    private static boolean canOpenRepository(Path path) {
        try (var ignored = Git.open(path.toFile())) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isValidGitRepository(Path path) {
        if (!isGitRepository(path)) {
            return false;
        }
        try (var git = Git.open(path.toFile())) {
            return git.getRepository().resolve("HEAD") != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean hasCorruptObjects(Throwable e) {
        for (var cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof MissingObjectException || cause instanceof CorruptObjectException) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNotRepositoryCorruption(Throwable e) {
        // JGit wraps missing or corrupt local objects hit during a fetch in a TransportException:
        // those are repository failures, so check them first
        if (hasCorruptObjects(e)) {
            return false;
        }
        for (var cause = e; cause != null; cause = cause.getCause()) {
            if (
                cause instanceof RefNotFoundException
                    || cause instanceof IllegalArgumentException
                    || cause instanceof TransportException
                    || cause instanceof org.eclipse.jgit.errors.TransportException
            ) {
                return true;
            }
        }
        return false;
    }

    private static boolean isShallowRepository(Repository repo) {
        try {
            return Files.exists(repo.getDirectory().toPath().resolve("shallow"))
                || !repo.getObjectDatabase().getShallowCommits().isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private static ObjectId resolveHead(Path path) {
        if (!isGitRepository(path)) {
            return null;
        }
        try (var git = Git.open(path.toFile())) {
            return git.getRepository().resolve("HEAD");
        } catch (Exception e) {
            return null;
        }
    }

    private static String shortBranchName(String branch) {
        if (branch == null) {
            return null;
        }
        return branch.startsWith("refs/heads/") ? branch.substring("refs/heads/".length()) : branch;
    }

    public static String computeCacheObjectId(String url, String branch) {
        var sanitizedUrl = stripUserInfo(url);
        var key = sanitizedUrl + (branch != null && !branch.isBlank() ? ":" + shortBranchName(branch) : "");
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var hash = digest.digest(key.getBytes(StandardCharsets.UTF_8));
            var hexString = new StringBuilder();
            for (var b : hash) {
                var hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) {
                    hexString.append('0');
                }
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(key.hashCode());
        }
    }

    public static void createZipArchive(Path gitDir, Path zipFile) throws IOException {
        try (var zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(zipFile)))) {
            Files.walkFileTree(gitDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (attrs.isSymbolicLink()) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (!gitDir.equals(dir)) {
                        var entryName = gitDir.relativize(dir).toString().replace('\\', '/') + "/";
                        zos.putNextEntry(new ZipEntry(entryName));
                        zos.closeEntry();
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    // FETCH_HEAD records the remote URI, userinfo (often a token) included
                    if (attrs.isSymbolicLink() || file.equals(zipFile) || file.getFileName().toString().equals(Constants.FETCH_HEAD)) {
                        return FileVisitResult.CONTINUE;
                    }
                    var entryName = gitDir.relativize(file).toString().replace('\\', '/');
                    var entry = new ZipEntry(entryName);
                    entry.setTime(attrs.lastModifiedTime().toMillis());
                    zos.putNextEntry(entry);
                    Files.copy(file, zos);
                    zos.closeEntry();
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    public static int extractZipArchive(InputStream is, Path targetDir) throws IOException {
        // normalize first: a directory such as ./repo keeps its "." segment otherwise and no entry would match
        var base = targetDir.toAbsolutePath().normalize();
        var count = 0;
        try (var zis = new ZipInputStream(new BufferedInputStream(is))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                var targetPath = base.resolve(entry.getName()).normalize();
                if (!targetPath.startsWith(base)) {
                    throw new IOException("Zip entry escapes target directory: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(targetPath);
                } else {
                    Files.createDirectories(targetPath.getParent());
                    Files.copy(zis, targetPath, StandardCopyOption.REPLACE_EXISTING);
                }
                zis.closeEntry();
                count++;
            }
        }
        return count;
    }

    private CloneOptions resolveCloneOptions(RunContext runContext) throws Exception {
        var rBranch = runContext.render(this.branch).as(String.class).orElse(null);
        var rCloneAllBranches = runContext.render(this.cloneAllBranches).as(Boolean.class).orElse(true);
        var rNoTags = runContext.render(this.noTags).as(Boolean.class).orElse(false);

        if (!rCloneAllBranches) {
            if (rBranch == null || rBranch.isBlank()) {
                throw new IllegalArgumentException(
                    "Invalid clone configuration: when `cloneAllBranches` is false, `branch` must be set."
                );
            }
        }

        if (this.tag != null && rNoTags) {
            throw new IllegalArgumentException("Invalid clone configuration: `tag` cannot be used with `noTags: true`.");
        }

        return new CloneOptions(rBranch, rCloneAllBranches, rNoTags);
    }

    private record CloneOptions(
        String branch,
        boolean cloneAllBranches,
        boolean noTags) {
    }

    @Override
    @NotNull
    public Property<String> getUrl() {
        return super.getUrl();
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(
            title = "Path where the repository is cloned"
        )
        private final String directory;
    }
}
