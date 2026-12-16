package io.kestra.plugin.git.shared;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.Test;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.queues.DispatchQueueInterface;
import io.kestra.core.runners.RunContext;
import io.kestra.core.utils.IdUtils;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.git.shared.services.CloneServiceTest.GitHttpServer;

import jakarta.inject.Inject;
import lombok.*;
import lombok.experimental.SuperBuilder;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class AbstractCloneTest {
    @SuperBuilder
    @ToString
    @EqualsAndHashCode(callSuper = true)
    @Getter
    @NoArgsConstructor
    public static class TestClone extends AbstractClone {
    }

    @Inject
    private RunContextFactory runContextFactory;

    @Inject
    private DispatchQueueInterface<LogEntry> logQueue;

    @Test
    void appliesGitConfig_coreFileModeFalse_and_ignoresPermChanges() throws Exception {
        RunContext runContext = runContextFactory.of();

        Path remote = Files.createTempDirectory("git-remote-filemode-");
        PersonIdent author = new PersonIdent("Test User", "test@example.com");
        try (Git remoteGit = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("README.md"), "hello\n");
            remoteGit.add().addFilepattern("README.md").call();
            remoteGit.commit().setMessage("init").setAuthor(author).setCommitter(author).call();
        }

        TestClone task = TestClone.builder()
            .url(Property.ofValue("file://" + remote))
            .gitConfig(
                Property.ofValue(
                    Map.of(
                        "core.fileMode", false
                    )
                )
            )
            .build();

        AbstractClone.Output out = task.run(runContext);
        Path repoPath = Path.of(out.getDirectory());

        try (Git git = Git.open(repoPath.toFile())) {
            boolean fileMode = git.getRepository().getConfig().getBoolean("core", null, "fileMode", true);
            assertThat(fileMode, is(false));
        }

        Path testFile = repoPath.resolve("filemode_test.sh");
        Files.writeString(testFile, "#!/bin/sh\necho hi\n");
        Files.setPosixFilePermissions(testFile, PosixFilePermissions.fromString("rw-r--r--"));

        try (Git git = Git.open(repoPath.toFile())) {
            git.add().addFilepattern("filemode_test.sh").call();
            git.commit().setMessage("baseline").setAuthor(author).setCommitter(author).call();

            Files.setPosixFilePermissions(testFile, PosixFilePermissions.fromString("rwxr-xr-x"));

            var status = git.status().addPath("filemode_test.sh").call();

            assertThat(
                status.getModified().isEmpty() && status.getChanged().isEmpty() &&
                    status.getAdded().isEmpty() && status.getRemoved().isEmpty() && status.getUncommittedChanges().isEmpty(),
                is(true)
            );
        }
    }

    @Test
    void cloneAtSpecificCommit() throws Exception {
        // Given a local repo with 2 commits
        Path remote = Files.createTempDirectory("git-remote-");
        Path file1 = remote.resolve("file1.txt");
        Path file2 = remote.resolve("file2.txt");

        String firstCommitSha;
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(file1, "first\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("first").call();
            firstCommitSha = git.getRepository().resolve("HEAD").name();

            Files.writeString(file2, "second\n");
            git.add().addFilepattern("file2.txt").call();
            git.commit().setMessage("second").call();
        }

        // When cloning at a specific commit
        RunContext runContext = runContextFactory.of();

        TestClone task = TestClone.builder()
            .url(Property.ofValue(remote.toUri().toString()))
            .commit(Property.ofValue(firstCommitSha))
            .build();

        AbstractClone.Output out = task.run(runContext);
        Path repoPath = Path.of(out.getDirectory());

        // Then the repo is cloned at the specified commit
        try (Git cloned = Git.open(repoPath.toFile())) {
            String fullBranch = cloned.getRepository().getFullBranch();
            assertThat(fullBranch, is(firstCommitSha));
        }

        assertThat(Files.exists(repoPath.resolve("file1.txt")), is(true));
        assertThat(Files.exists(repoPath.resolve("file2.txt")), is(false));

        assertThat(repoPath.resolve(".git").toFile().exists(), is(true));
    }

    @Test
    void cloneIntoNonEmptyDirectory() throws Exception {
        // Given a local repo to clone from
        Path remote = Files.createTempDirectory("git-remote-");
        Path remoteFile = remote.resolve("repo-file.txt");

        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remoteFile, "from repo\n");
            git.add().addFilepattern("repo-file.txt").call();
            git.commit().setMessage("initial").call();
        }

        // And a working directory that already has files (simulating WorkingDirectory inputFiles)
        RunContext runContext = runContextFactory.of();
        Path workingDir = runContext.workingDir().path();
        Files.writeString(workingDir.resolve("pre-existing.txt"), "I was here first\n");

        // When cloning into the non-empty working directory
        TestClone task = TestClone.builder()
            .url(Property.ofValue(remote.toUri().toString()))
            .build();

        AbstractClone.Output out = task.run(runContext);

        // Then both the pre-existing file and the cloned file should be present
        Path repoPath = Path.of(out.getDirectory());
        assertThat(Files.exists(repoPath.resolve("pre-existing.txt")), is(true));
        assertThat(Files.readString(repoPath.resolve("pre-existing.txt")), is("I was here first\n"));
        assertThat(Files.exists(repoPath.resolve("repo-file.txt")), is(true));
        assertThat(Files.readString(repoPath.resolve("repo-file.txt")), is("from repo\n"));
        assertThat(repoPath.resolve(".git").toFile().exists(), is(true));
    }

    @Test
    void cloneIntoNonEmptySubdirectory() throws Exception {
        // Given a local repo to clone from
        Path remote = Files.createTempDirectory("git-remote-");

        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("repo-file.txt"), "from repo\n");
            git.add().addFilepattern("repo-file.txt").call();
            git.commit().setMessage("initial").call();
        }

        // And a working directory with a non-empty subdirectory
        RunContext runContext = runContextFactory.of();
        Path subDir = runContext.workingDir().resolve(Path.of("myrepo"));
        Files.createDirectories(subDir);
        Files.writeString(subDir.resolve("pre-existing.txt"), "I was here first\n");

        // When cloning into the non-empty subdirectory
        TestClone task = TestClone.builder()
            .url(Property.ofValue(remote.toUri().toString()))
            .directory(Property.ofValue("myrepo"))
            .build();

        AbstractClone.Output out = task.run(runContext);

        // Then both files should be present
        Path repoPath = Path.of(out.getDirectory());
        assertThat(Files.exists(repoPath.resolve("pre-existing.txt")), is(true));
        assertThat(Files.exists(repoPath.resolve("repo-file.txt")), is(true));
        assertThat(repoPath.resolve(".git").toFile().exists(), is(true));
    }

    @Test
    void cloneAtSpecificTag() throws Exception {
        // Given a local repo with 2 commits and a tag
        Path remote = Files.createTempDirectory("git-remote-");
        Path file1 = remote.resolve("file1.txt");

        String tagName = "v1.0";
        String tagCommitSha;

        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(file1, "first\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("first").call();
            tagCommitSha = git.getRepository().resolve("HEAD").name();

            git.tag()
                .setName(tagName)
                .setMessage("Release " + tagName)
                .setTagger(new PersonIdent("Test User", "test@example.com"))
                .call();

            Files.writeString(file1, "second\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("second").call();
        }

        RunContext runContext = runContextFactory.of();

        TestClone task = TestClone.builder()
            .url(Property.ofValue(remote.toUri().toString()))
            .tag(Property.ofValue(tagName))
            .build();

        AbstractClone.Output out = task.run(runContext);
        Path repoPath = Path.of(out.getDirectory());

        try (Git cloned = Git.open(repoPath.toFile())) {
            String headCommit = cloned.getRepository().findRef("HEAD").getObjectId().name();

            assertThat(headCommit, is(tagCommitSha));
        }

        String content = Files.readString(repoPath.resolve("file1.txt"));
        assertThat(content, is("first\n"));
    }

    @Test
    void cloneOnlyConfiguredBranches() throws Exception {
        // Given a local remote with two branches
        Path remote = Files.createTempDirectory("git-remote-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            String initialBranch = git.getRepository().getBranch();

            Files.writeString(remote.resolve("main.txt"), "main\n");
            git.add().addFilepattern("main.txt").call();
            git.commit().setMessage("main").call();

            git.checkout().setCreateBranch(true).setName("feature/only").call();
            Files.writeString(remote.resolve("feature.txt"), "feature\n");
            git.add().addFilepattern("feature.txt").call();
            git.commit().setMessage("feature").call();

            git.checkout().setName(initialBranch).call();

            git.checkout().setCreateBranch(true).setName("extra/branch").call();
            Files.writeString(remote.resolve("extra.txt"), "extra\n");
            git.add().addFilepattern("extra.txt").call();
            git.commit().setMessage("extra").call();

            git.checkout().setName(initialBranch).call();
        }

        RunContext runContext = runContextFactory.of();
        Files.writeString(runContext.workingDir().path().resolve("pre-existing.txt"), "trigger fallback\n");

        TestClone task = TestClone.builder()
            .url(Property.ofValue(remote.toUri().toString()))
            .branch(Property.ofValue("feature/only"))
            .cloneAllBranches(Property.ofValue(false))
            .build();

        AbstractClone.Output out = task.run(runContext);
        Path repoPath = Path.of(out.getDirectory());

        try (Git cloned = Git.open(repoPath.toFile())) {
            assertNotNull(cloned.getRepository().exactRef("refs/remotes/origin/feature/only"));
            assertNull(cloned.getRepository().exactRef("refs/remotes/origin/extra/branch"));
        }
    }

    @Test
    void cloneNoTagsDoesNotFetchTags() throws Exception {
        // Given a local remote with a tag
        Path remote = Files.createTempDirectory("git-remote-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("tagged.txt"), "v1\n");
            git.add().addFilepattern("tagged.txt").call();
            git.commit().setMessage("first").call();
            git.tag().setName("v1.0").call();
        }

        RunContext runContext = runContextFactory.of();
        Files.writeString(runContext.workingDir().path().resolve("pre-existing.txt"), "trigger fallback\n");

        TestClone task = TestClone.builder()
            .url(Property.ofValue(remote.toUri().toString()))
            .noTags(Property.ofValue(true))
            .build();

        AbstractClone.Output out = task.run(runContext);
        Path repoPath = Path.of(out.getDirectory());

        try (Git cloned = Git.open(repoPath.toFile())) {
            assertNull(cloned.getRepository().findRef("refs/tags/v1.0"));
        }
    }

    @Test
    void cloneNoTagsMainPath() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("tagged.txt"), "v1\n");
            git.add().addFilepattern("tagged.txt").call();
            git.commit().setMessage("first").call();
            git.tag().setName("v1.0").call();
        }

        RunContext runContext = runContextFactory.of();

        TestClone task = TestClone.builder()
            .url(Property.ofValue(remote.toUri().toString()))
            .noTags(Property.ofValue(true))
            .build();

        AbstractClone.Output out = task.run(runContext);
        Path repoPath = Path.of(out.getDirectory());

        try (Git cloned = Git.open(repoPath.toFile())) {
            assertNull(cloned.getRepository().findRef("refs/tags/v1.0"));
        }
    }

    @Test
    void cloneSingleBranchWithoutBranchFailsFast() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("main.txt"), "main\n");
            git.add().addFilepattern("main.txt").call();
            git.commit().setMessage("main").call();
        }

        RunContext runContext = runContextFactory.of();

        TestClone task = TestClone.builder()
            .url(Property.ofValue(remote.toUri().toString()))
            .cloneAllBranches(Property.ofValue(false))
            .build();

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> task.run(runContext));
        assertThat(ex.getMessage(), containsString("`branch` must be set"));
    }

    @Test
    void cloneSingleBranchDefaultsToCheckoutBranchWhenNoBranchesConfigured() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            String initialBranch = git.getRepository().getBranch();

            Files.writeString(remote.resolve("main.txt"), "main\n");
            git.add().addFilepattern("main.txt").call();
            git.commit().setMessage("main").call();

            git.checkout().setCreateBranch(true).setName("feature/only").call();
            Files.writeString(remote.resolve("feature.txt"), "feature\n");
            git.add().addFilepattern("feature.txt").call();
            git.commit().setMessage("feature").call();

            git.checkout().setName(initialBranch).call();
        }

        RunContext runContext = runContextFactory.of();
        Files.writeString(runContext.workingDir().path().resolve("pre-existing.txt"), "trigger fallback\n");

        TestClone task = TestClone.builder()
            .url(Property.ofValue(remote.toUri().toString()))
            .branch(Property.ofValue("feature/only"))
            .cloneAllBranches(Property.ofValue(false))
            .build();

        AbstractClone.Output out = task.run(runContext);
        Path repoPath = Path.of(out.getDirectory());

        try (Git cloned = Git.open(repoPath.toFile())) {
            assertNotNull(cloned.getRepository().exactRef("refs/remotes/origin/feature/only"));
            assertNull(cloned.getRepository().exactRef("refs/remotes/origin/master"));
            assertNull(cloned.getRepository().exactRef("refs/remotes/origin/main"));
        }
    }

    @Test
    void cloneCommitWithNoTagsDoesNotFetchTagsInPostCloneCheckout() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-");
        Path file = remote.resolve("file.txt");
        String firstCommitSha;
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(file, "first\n");
            git.add().addFilepattern("file.txt").call();
            git.commit().setMessage("first").call();
            firstCommitSha = git.getRepository().resolve("HEAD").name();

            git.tag().setName("v1.0").call();

            Files.writeString(file, "second\n");
            git.add().addFilepattern("file.txt").call();
            git.commit().setMessage("second").call();
        }

        RunContext runContext = runContextFactory.of();

        TestClone task = TestClone.builder()
            .url(Property.ofValue(remote.toUri().toString()))
            .commit(Property.ofValue(firstCommitSha))
            .noTags(Property.ofValue(true))
            .build();

        AbstractClone.Output out = task.run(runContext);
        Path repoPath = Path.of(out.getDirectory());

        try (Git cloned = Git.open(repoPath.toFile())) {
            assertThat(cloned.getRepository().getFullBranch(), is(firstCommitSha));
            assertNull(cloned.getRepository().findRef("refs/tags/v1.0"));
        }
    }

    @Test
    void cloneTagWithNoTagsFailsFast() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("file.txt"), "first\n");
            git.add().addFilepattern("file.txt").call();
            git.commit().setMessage("first").call();
            git.tag().setName("v1.0").call();
        }

        RunContext runContext = runContextFactory.of();

        TestClone task = TestClone.builder()
            .url(Property.ofValue(remote.toUri().toString()))
            .tag(Property.ofValue("v1.0"))
            .noTags(Property.ofValue(true))
            .build();

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> task.run(runContext));
        assertThat(ex.getMessage(), containsString("`tag` cannot be used with `noTags: true`"));
    }

    @Test
    void cloneExistingRepositoryIncrementalUpdate() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-incremental-");
        Path file1 = remote.resolve("file1.txt");
        Path file2 = remote.resolve("file2.txt");

        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(file1, "first\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("first").setSign(false).call();
        }

        TestClone task = TestClone.builder()
            .id("clone-incremental-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        AbstractClone.Output out1 = task.run(runContext);
        Path repoPath = Path.of(out1.getDirectory());
        assertThat(Files.exists(repoPath.resolve("file1.txt")), is(true));
        assertThat(Files.readString(repoPath.resolve("file1.txt")).trim(), is("first"));
        assertThat(Files.exists(repoPath.resolve("file2.txt")), is(false));

        // Add a second commit to the remote repository
        try (Git git = Git.open(remote.toFile())) {
            Files.writeString(file2, "second\n");
            git.add().addFilepattern("file2.txt").call();
            git.commit().setMessage("second").setSign(false).call();
        }

        // Run clone again on the exact same directory (which already contains a git repo)
        AbstractClone.Output out2 = task.run(runContext);
        assertThat(out2.getDirectory(), is(out1.getDirectory()));
        assertThat(Files.exists(repoPath.resolve("file1.txt")), is(true));
        assertThat(Files.exists(repoPath.resolve("file2.txt")), is(true));
        assertThat(Files.readString(repoPath.resolve("file2.txt")).trim(), is("second"));
    }

    @Test
    void cloneIntoBrokenGitDirectory_shouldCloneFresh() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-broken-gitdir-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("file1.txt"), "first\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("first").setSign(false).call();
        }

        for (boolean cache : List.of(false, true)) {
            TestClone task = TestClone.builder()
                .id("clone-broken-gitdir-" + cache + "-" + IdUtils.create())
                .type(TestClone.class.getName())
                .url(Property.ofValue(remote.toUri().toString()))
                .cache(Property.ofValue(cache))
                .build();
            RunContext runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

            // a .git left behind by a failed earlier step that JGit cannot open
            Path gitDir = Files.createDirectories(runContext.workingDir().path().resolve(".git"));
            Files.writeString(gitDir.resolve("HEAD"), "garbage\n");

            AbstractClone.Output out = task.run(runContext);
            Path repoPath = Path.of(out.getDirectory());
            assertThat(Files.readString(repoPath.resolve("file1.txt")).trim(), is("first"));
        }
    }

    @Test
    void cloneCachedWithMissingTag_shouldKeepCacheEntry() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-missing-tag-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("file1.txt"), "first\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("first").setSign(false).call();
        }

        TestClone seed = TestClone.builder()
            .id("clone-missing-tag-seed-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        RunContext seedContext = TestsUtils.mockRunContext(runContextFactory, seed, Map.of());
        seed.run(seedContext);

        String objectId = AbstractClone.computeCacheObjectId(remote.toUri().toString(), null);
        assertThat(hasCacheEntry(seedContext, objectId), is(true));

        TestClone task = TestClone.builder()
            .id("clone-missing-tag-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .tag(Property.ofValue("v9.9"))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        assertThrows(Exception.class, () -> task.run(runContext));
        assertThat(
            "A missing tag must not discard a valid cache entry",
            hasCacheEntry(runContext, objectId),
            is(true)
        );
    }

    @Test
    void cloneCachedWithUnreachableRemote_shouldKeepCacheEntry() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-unreachable-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("file1.txt"), "first\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("first").setSign(false).call();
        }
        String url = remote.toUri().toString();

        TestClone seed = TestClone.builder()
            .id("clone-unreachable-seed-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(url))
            .cache(Property.ofValue(true))
            .build();
        RunContext seedContext = TestsUtils.mockRunContext(runContextFactory, seed, Map.of());
        seed.run(seedContext);

        String objectId = AbstractClone.computeCacheObjectId(url, null);
        assertThat(hasCacheEntry(seedContext, objectId), is(true));

        // the remote disappears, so the fetch on the restored cache fails with a transport error
        FileUtils.deleteDirectory(remote.toFile());

        TestClone task = TestClone.builder()
            .id("clone-unreachable-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(url))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        assertThrows(Exception.class, () -> task.run(runContext));
        assertThat(
            "A transport failure must not discard a valid cache entry",
            hasCacheEntry(runContext, objectId),
            is(true)
        );
    }

    @Test
    void cloneWithCacheProperty() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-cache-");
        Path file1 = remote.resolve("file1.txt");
        Path file2 = remote.resolve("file2.txt");

        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(file1, "first\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("first").setSign(false).call();
        }

        // RunContext 1 with cache enabled using real mock context (with namespace & flow)
        TestClone task1 = TestClone.builder()
            .id("clone-cache-1-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext1 = TestsUtils.mockRunContext(runContextFactory, task1, Map.of());

        AbstractClone.Output out1 = task1.run(runContext1);
        Path repoPath1 = Path.of(out1.getDirectory());
        assertThat(Files.exists(repoPath1.resolve("file1.txt")), is(true));

        // Verify cache file was stored in internal storage
        String objectId = AbstractClone.computeCacheObjectId(remote.toUri().toString(), null);
        assertThat("Cache file should exist in storage after first clone", hasCacheEntry(runContext1, objectId), is(true));

        // Add second commit to remote
        try (Git git = Git.open(remote.toFile())) {
            Files.writeString(file2, "second\n");
            git.add().addFilepattern("file2.txt").call();
            git.commit().setMessage("second").setSign(false).call();
        }

        // RunContext 2 (fresh directory) with cache enabled - restores cache and updates to commit 2
        TestClone task2 = TestClone.builder()
            .id("clone-cache-2-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext2 = TestsUtils.mockRunContext(runContextFactory, task2, Map.of());

        AbstractClone.Output out2 = task2.run(runContext2);
        Path repoPath2 = Path.of(out2.getDirectory());
        assertThat(Files.exists(repoPath2.resolve("file1.txt")), is(true));
        assertThat(Files.exists(repoPath2.resolve("file2.txt")), is(true));
        assertThat(Files.readString(repoPath2.resolve("file2.txt")).trim(), is("second"));

        // RunContext 3: without new commits on remote, cache is restored and kept up-to-date
        // Regression guard: ensure the cache is NOT re-uploaded when HEAD did not change.
        // JGit 7.8.0 emits NO_CHANGE TrackingRefUpdates on every shallow fetch; previously this
        // caused the cache to be re-uploaded on every run even when nothing had changed.
        List<LogEntry> logs3 = new CopyOnWriteArrayList<>();
        logQueue.addListener(logs3::add);

        TestClone task3 = TestClone.builder()
            .id("clone-cache-3-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext3 = TestsUtils.mockRunContext(runContextFactory, task3, Map.of());

        AbstractClone.Output out3 = task3.run(runContext3);
        Path repoPath3 = Path.of(out3.getDirectory());
        assertThat(Files.exists(repoPath3.resolve("file1.txt")), is(true));
        assertThat(Files.exists(repoPath3.resolve("file2.txt")), is(true));
        assertThat(Files.readString(repoPath3.resolve("file2.txt")).trim(), is("second"));

        List<LogEntry> skipLogs = TestsUtils.awaitLogs(
            logs3,
            e -> e.getMessage() != null && e.getMessage().contains("skipping cache upload"),
            1
        );
        assertThat("Cache must not be re-uploaded when nothing changed on remote", skipLogs, hasSize(1));
    }

    @Test
    void cloneWithCorruptedCache_shouldRecoverGracefully() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-corrupt-");
        Path file1 = remote.resolve("file1.txt");

        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(file1, "first\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("first").setSign(false).call();
        }

        TestClone task = TestClone.builder()
            .id("clone-corrupted-cache-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        // Seed storage with a corrupt non-zip file
        String objectId = AbstractClone.computeCacheObjectId(remote.toUri().toString(), null);
        Path garbage = runContext.workingDir().createTempFile(".bin");
        Files.writeString(garbage, "NOT_A_VALID_ZIP_ARCHIVE_DATA_GARBAGE");
        runContext.storage().putCacheFile(garbage.toFile(), "git-cache", objectId);

        // Run clone: should detect corrupt cache, clean up, and successfully clone
        AbstractClone.Output out = task.run(runContext);
        Path repoPath = Path.of(out.getDirectory());
        assertThat(Files.exists(repoPath.resolve("file1.txt")), is(true));
        assertThat(Files.readString(repoPath.resolve("file1.txt")).trim(), is("first"));

        // Verify corrupted cache was replaced by a valid cache
        assertThat(hasCacheEntry(runContext, objectId), is(true));
    }

    @Test
    void cloneShallowCachedThenPinOlderCommit_shouldUnshallowAndSucceed() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-shallow-");
        Path file1 = remote.resolve("file1.txt");
        Path file2 = remote.resolve("file2.txt");
        Path file3 = remote.resolve("file3.txt");

        String commit1Sha;
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(file1, "commit 1\n");
            git.add().addFilepattern("file1.txt").call();
            commit1Sha = git.commit().setMessage("commit 1").setSign(false).call().name();

            Files.writeString(file2, "commit 2\n");
            git.add().addFilepattern("file2.txt").call();
            git.commit().setMessage("commit 2").setSign(false).call();

            Files.writeString(file3, "commit 3\n");
            git.add().addFilepattern("file3.txt").call();
            git.commit().setMessage("commit 3").setSign(false).call();
        }

        // Run 1: seed cache with default depth: 1 (shallow)
        TestClone task1 = TestClone.builder()
            .id("clone-shallow-seed-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext1 = TestsUtils.mockRunContext(runContextFactory, task1, Map.of());
        AbstractClone.Output out1 = task1.run(runContext1);
        assertThat(Files.exists(Path.of(out1.getDirectory()).resolve("file3.txt")), is(true));

        List<LogEntry> logs = new CopyOnWriteArrayList<>();
        logQueue.addListener(logs::add);

        // Run 2: fresh directory with cache enabled, pinning older commit 1
        TestClone task2 = TestClone.builder()
            .id("clone-pin-older-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .commit(Property.ofValue(commit1Sha))
            .build();
        RunContext runContext2 = TestsUtils.mockRunContext(runContextFactory, task2, Map.of());
        AbstractClone.Output out2 = task2.run(runContext2);
        Path repoPath2 = Path.of(out2.getDirectory());
        assertThat(Files.exists(repoPath2.resolve("file1.txt")), is(true));
        assertThat(Files.exists(repoPath2.resolve("file2.txt")), is(false));
        assertThat(Files.exists(repoPath2.resolve("file3.txt")), is(false));
        assertThat(Files.readString(repoPath2.resolve("file1.txt")).trim(), is("commit 1"));

        boolean fallbackWarning = logs.stream()
            .anyMatch(l -> l.getMessage() != null && l.getMessage().contains("falling back to normal clone"));
        assertThat("Expected cached update with unshallow instead of fallback to normal clone", fallbackWarning, is(false));

        List<LogEntry> unshallow = TestsUtils.awaitLogs(
            logs,
            l -> l.getMessage() != null && l.getMessage().contains("unshallowing repository"),
            1
        );
        assertThat("Expected unshallowing log to confirm unshallow fetch was executed", unshallow.isEmpty(), is(false));
    }

    @Test
    void cloneWithDegradedPackFiles_shouldHealAndReUploadCache() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-pack-heal-");
        Path file1 = remote.resolve("file1.txt");

        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(file1, "pack healing\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("initial commit").setSign(false).call();
        }

        TestClone task1 = TestClone.builder()
            .id("clone-pack-seed-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext1 = TestsUtils.mockRunContext(runContextFactory, task1, Map.of());
        task1.run(runContext1);

        String objectId = AbstractClone.computeCacheObjectId(remote.toUri().toString(), null);
        var initialCache = runContext1.storage().getCacheFile("git-cache", objectId, null);
        assertThat("Initial cache should exist", initialCache.isPresent(), is(true));

        // Unpack initial cache, strip .pack and .idx files, and re-zip as degraded cache
        Path unpackDir = Files.createTempDirectory("git-unpack-degraded-");
        try (var is = initialCache.get()) {
            AbstractClone.extractZipArchive(is, unpackDir);
        }

        Path packDir = unpackDir.resolve("objects").resolve("pack");
        if (Files.isDirectory(packDir)) {
            try (var stream = Files.list(packDir)) {
                stream.filter(p -> p.getFileName().toString().endsWith(".pack") || p.getFileName().toString().endsWith(".idx"))
                    .forEach(p ->
                    {
                        try {
                            Files.delete(p);
                        } catch (Exception ignored) {
                        }
                    });
            }
        }

        Path degradedZip = Files.createTempFile("git-degraded-", ".zip");
        AbstractClone.createZipArchive(unpackDir, degradedZip);

        // Put degraded cache into storage
        runContext1.storage().putCacheFile(degradedZip.toFile(), "git-cache", objectId);

        // Run 2: restore degraded cache, fetch missing objects, heal and re-upload
        List<LogEntry> logs = new CopyOnWriteArrayList<>();
        logQueue.addListener(logs::add);

        TestClone task2 = TestClone.builder()
            .id("clone-pack-heal-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext2 = TestsUtils.mockRunContext(runContextFactory, task2, Map.of());
        AbstractClone.Output out2 = task2.run(runContext2);

        Path repoPath2 = Path.of(out2.getDirectory());
        assertThat(Files.exists(repoPath2.resolve("file1.txt")), is(true));
        assertThat(Files.readString(repoPath2.resolve("file1.txt")).trim(), is("pack healing"));

        boolean fallbackWarning = logs.stream()
            .anyMatch(l -> l.getMessage() != null && (l.getMessage().contains("falling back to normal clone") || l.getMessage().contains("proceeding with normal clone")));
        assertThat("Expected cached update and heal instead of fallback to normal clone", fallbackWarning, is(false));

        List<LogEntry> updated = TestsUtils.awaitLogs(
            logs,
            l -> l.getMessage() != null && l.getMessage().contains("Updated repository cache"),
            1
        );
        assertThat("Expected cache to be updated after healing missing objects", updated.isEmpty(), is(false));

        // Verify that the restored cache in storage now contains pack files
        var healedCache = runContext2.storage().getCacheFile("git-cache", objectId, null);
        assertThat(healedCache.isPresent(), is(true));

        Path verifyDir = Files.createTempDirectory("git-verify-healed-");
        try (var is = healedCache.get()) {
            AbstractClone.extractZipArchive(is, verifyDir);
        }
        Path healedPackDir = verifyDir.resolve("objects").resolve("pack");
        var packCount = 0L;
        if (Files.isDirectory(healedPackDir)) {
            try (var stream = Files.list(healedPackDir)) {
                packCount = stream.filter(p -> p.getFileName().toString().endsWith(".pack")).count();
            }
        }
        assertThat("Cache archive should be healed with newly downloaded pack files", packCount, greaterThan(0L));
    }

    @Test
    void cloneCachedWithMissingObjectsAndNewRemoteCommit_shouldFallBackAndHealCache() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-missing-objects-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("file1.txt"), "first\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("first").setSign(false).call();
        }

        TestClone seed = TestClone.builder()
            .id("clone-missing-objects-seed-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        RunContext seedContext = TestsUtils.mockRunContext(runContextFactory, seed, Map.of());
        seed.run(seedContext);

        String objectId = AbstractClone.computeCacheObjectId(remote.toUri().toString(), null);
        var initialCache = seedContext.storage().getCacheFile("git-cache", objectId, null);
        assertThat(initialCache.isPresent(), is(true));

        // Strip every object from the cached .git but keep the refs, so HEAD still resolves
        Path unpackDir = Files.createTempDirectory("git-unpack-missing-objects-");
        try (var is = initialCache.get()) {
            AbstractClone.extractZipArchive(is, unpackDir);
        }
        try (var stream = Files.walk(unpackDir.resolve("objects"))) {
            for (var file : stream.filter(Files::isRegularFile).toList()) {
                Files.delete(file);
            }
        }
        Path degradedZip = Files.createTempFile("git-missing-objects-", ".zip");
        AbstractClone.createZipArchive(unpackDir, degradedZip);
        seedContext.storage().putCacheFile(degradedZip.toFile(), "git-cache", objectId);

        // A new remote commit makes the fetch walk the missing local commits:
        // JGit then fails with a TransportException caused by a MissingObjectException
        try (Git git = Git.open(remote.toFile())) {
            Files.writeString(remote.resolve("file2.txt"), "second\n");
            git.add().addFilepattern("file2.txt").call();
            git.commit().setMessage("second").setSign(false).call();
        }

        TestClone task = TestClone.builder()
            .id("clone-missing-objects-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        AbstractClone.Output out = task.run(runContext);
        assertThat(Files.readString(Path.of(out.getDirectory()).resolve("file2.txt")).trim(), is("second"));

        // The corrupt entry must be replaced, otherwise every later run fails the same way
        Path verifyDir = Files.createTempDirectory("git-verify-missing-objects-");
        try (var is = runContext.storage().getCacheFile("git-cache", objectId, null).orElseThrow()) {
            AbstractClone.extractZipArchive(is, verifyDir);
        }
        try (var stream = Files.walk(verifyDir.resolve("objects"))) {
            assertThat("Cache should be rewritten with the objects of a fresh clone", stream.anyMatch(Files::isRegularFile), is(true));
        }
    }

    // default branch plus a second one, each with its own file.txt; returns the tip SHA of the second
    private static String remoteWithSecondBranch(Path remote, String defaultBranch, String branch) throws Exception {
        try (var git = Git.init().setDirectory(remote.toFile()).setInitialBranch(defaultBranch).call()) {
            Files.writeString(remote.resolve("file.txt"), defaultBranch + "\n");
            git.add().addFilepattern("file.txt").call();
            git.commit().setMessage(defaultBranch).setSign(false).call();

            git.checkout().setCreateBranch(true).setName(branch).call();
            Files.writeString(remote.resolve("file.txt"), branch + "\n");
            git.add().addFilepattern("file.txt").call();
            var tip = git.commit().setMessage(branch).setSign(false).call();
            git.checkout().setName(defaultBranch).call();
            return tip.name();
        }
    }

    @Test
    void cloneCachedWithoutBranch_shouldUseRemoteDefaultBranchNotLocalHead() throws Exception {
        var remote = Files.createTempDirectory("git-remote-default-branch-");
        remoteWithSecondBranch(remote, "trunk", "main");

        var task = TestClone.builder()
            .id("clone-default-branch-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());
        var repoPath = Path.of(task.run(runContext).getDirectory());

        // an earlier task in the same working directory leaves the repository on another branch
        try (var git = Git.open(repoPath.toFile())) {
            git.checkout().setCreateBranch(true).setName("main").setStartPoint("origin/main").call();
        }

        task.run(runContext);

        try (var git = Git.open(repoPath.toFile())) {
            assertThat(git.getRepository().getBranch(), is("trunk"));
        }
        assertThat(Files.readString(repoPath.resolve("file.txt")).trim(), is("trunk"));
    }

    @Test
    void cloneCachedSingleBranchWithCommitOnAnotherBranch_shouldFetchAndCheckoutCommit() throws Exception {
        var remote = Files.createTempDirectory("git-remote-commit-other-branch-");
        var developSha = remoteWithSecondBranch(remote, "main", "develop");

        var seed = TestClone.builder()
            .id("clone-commit-other-seed-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .branch(Property.ofValue("main"))
            .cloneAllBranches(Property.ofValue(false))
            .cache(Property.ofValue(true))
            .build();
        seed.run(TestsUtils.mockRunContext(runContextFactory, seed, Map.of()));

        var task = TestClone.builder()
            .id("clone-commit-other-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .branch(Property.ofValue("main"))
            .cloneAllBranches(Property.ofValue(false))
            .commit(Property.ofValue(developSha))
            .cache(Property.ofValue(true))
            .build();
        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        var repoPath = Path.of(task.run(runContext).getDirectory());

        try (var git = Git.open(repoPath.toFile())) {
            assertThat(git.getRepository().getFullBranch(), is(developSha));
        }
        assertThat(Files.readString(repoPath.resolve("file.txt")).trim(), is("develop"));
    }

    @Test
    void cloneCachedUpdateFailureOnUnrestoredRepository_shouldKeepLocalCommits() throws Exception {
        var remote = Files.createTempDirectory("git-remote-local-work-");
        remoteWithSecondBranch(remote, "main", "other");

        var first = TestClone.builder()
            .id("clone-local-work-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        var runContext = TestsUtils.mockRunContext(runContextFactory, first, Map.of());
        var repoPath = Path.of(first.run(runContext).getDirectory());

        // a script commits locally and leaves an uncommitted edit of the same file
        String localSha;
        try (var git = Git.open(repoPath.toFile())) {
            Files.writeString(repoPath.resolve("file.txt"), "local\n");
            git.add().addFilepattern("file.txt").call();
            localSha = git.commit().setMessage("local only").setSign(false).call().name();
            Files.writeString(repoPath.resolve("file.txt"), "dirty\n");
        }

        // checking out `other` conflicts with the dirty file, which is not a ref or transport error
        var second = TestClone.builder()
            .id("clone-local-work-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .branch(Property.ofValue("other"))
            .cache(Property.ofValue(true))
            .build();

        assertThrows(Exception.class, () -> second.run(runContext));

        try (var git = Git.open(repoPath.toFile())) {
            assertThat(git.getRepository().resolve(localSha), is(notNullValue()));
            assertThat(git.getRepository().getObjectDatabase().has(git.getRepository().resolve(localSha)), is(true));
        }
        assertThat(Files.readString(repoPath.resolve("file.txt")).trim(), is("dirty"));
    }

    @Test
    void cloneCachedUpdateFailureOnOrphanBranch_shouldKeepLocalCommits() throws Exception {
        var remote = Files.createTempDirectory("git-remote-orphan-");
        remoteWithSecondBranch(remote, "main", "other");

        var first = TestClone.builder()
            .id("clone-orphan-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .build();
        var runContext = TestsUtils.mockRunContext(runContextFactory, first, Map.of());
        var repoPath = Path.of(first.run(runContext).getDirectory());

        // a script starts an unrelated history: HEAD is unborn until its first commit
        String localSha;
        try (var git = Git.open(repoPath.toFile())) {
            git.checkout().setOrphan(true).setName("orphan").call();
            Files.writeString(repoPath.resolve("orphan.txt"), "local\n");
            git.add().addFilepattern("orphan.txt").call();
            localSha = git.commit().setMessage("local only").setSign(false).call().name();
            git.checkout().setOrphan(true).setName("unborn").call();
        }

        var second = TestClone.builder()
            .id("clone-orphan-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .branch(Property.ofValue("does-not-exist"))
            .cache(Property.ofValue(true))
            .build();

        assertThrows(Exception.class, () -> second.run(runContext));

        try (var git = Git.open(repoPath.toFile())) {
            assertThat(git.getRepository().getObjectDatabase().has(ObjectId.fromString(localSha)), is(true));
        }
    }

    @Test
    void cloneCachedWithoutBranchOnRemoteWithoutHeadSymref_shouldKeepLocalHeadBranch() throws Exception {
        var remote = Files.createTempDirectory("git-remote-no-symref-");
        seedRemote(remote, "trunk");

        var task = cachedClone("clone-no-symref", remote.toUri().toString());
        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());
        var repoPath = Path.of(task.run(runContext).getDirectory());

        // a detached remote HEAD is advertised without a symref and there is no main or master branch
        try (var git = Git.open(remote.toFile())) {
            git.checkout().setName(git.getRepository().resolve("HEAD").name()).call();
        }

        task.run(runContext);

        try (var git = Git.open(repoPath.toFile())) {
            assertThat(git.getRepository().getBranch(), is("trunk"));
        }
    }

    @Test
    void cloneCachedCommitOnlyOnNonDefaultBranchWithoutBranch_shouldCheckoutCommit() throws Exception {
        var remote = Files.createTempDirectory("git-remote-commit-no-branch-");
        var developSha = remoteWithSecondBranch(remote, "main", "develop");

        var seed = cachedClone("clone-commit-no-branch-seed", remote.toUri().toString());
        var seedContext = TestsUtils.mockRunContext(runContextFactory, seed, Map.of());
        seed.run(seedContext);

        var task = TestClone.builder()
            .id("clone-commit-no-branch-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .commit(Property.ofValue(developSha))
            .cache(Property.ofValue(true))
            .build();

        // cache restored in a fresh working directory
        var repoPath = Path.of(task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of())).getDirectory());
        try (var git = Git.open(repoPath.toFile())) {
            assertThat(git.getRepository().getFullBranch(), is(developSha));
        }

        // .git already present in the same working directory
        var present = Path.of(task.run(seedContext).getDirectory());
        try (var git = Git.open(present.toFile())) {
            assertThat(git.getRepository().getFullBranch(), is(developSha));
        }
    }

    @Test
    void extractZipArchive_shouldHandleNonNormalizedTargetDirectory() throws Exception {
        var zip = new ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(zip)) {
            zos.putNextEntry(new ZipEntry("HEAD"));
            zos.write("ref: refs/heads/main\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        // what a "directory: ./repo" property resolves to before normalization
        Path targetDir = Files.createTempDirectory("git-unzip-").resolve("./repo");
        int count = AbstractClone.extractZipArchive(new ByteArrayInputStream(zip.toByteArray()), targetDir);

        assertThat(count, is(1));
        assertThat(Files.readString(targetDir.resolve("HEAD")), is("ref: refs/heads/main\n"));
    }

    @Test
    void cacheKey_shouldStripUserInfo() {
        var urlWithCreds = "https://user:secret-token@github.com/kestra-io/plugin-git.git";
        var cleanUrl = "https://github.com/kestra-io/plugin-git.git";
        var sshUrl = "ssh://git@github.com/kestra-io/plugin-git.git";

        assertThat(AbstractClone.stripUserInfo(urlWithCreds), is(cleanUrl));
        assertThat(AbstractClone.stripUserInfo(cleanUrl), is(cleanUrl));
        assertThat(AbstractClone.stripUserInfo(sshUrl), is(sshUrl));
        assertThat(
            AbstractClone.computeCacheObjectId(urlWithCreds, "main"),
            is(AbstractClone.computeCacheObjectId(cleanUrl, "main"))
        );
    }

    @Test
    void sanitizeGitConfigBeforeArchiving_shouldStripCredentials() throws Exception {
        var repoDir = Files.createTempDirectory("git-sanitize-test-");
        var originalUrl = "https://oauth2:secret@github.com/org/repo.git";
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            var config = git.getRepository().getConfig();
            config.setString("remote", "origin", "url", originalUrl);
            config.save();
        }

        var runContext = runContextFactory.of();
        var originals = AbstractClone.sanitizeGitConfigBeforeArchiving(repoDir, runContext);
        assertThat(originals.keySet(), contains(repoDir.resolve(".git/config")));

        try (Git git = Git.open(repoDir.toFile())) {
            var config = git.getRepository().getConfig();
            assertThat(
                config.getString("remote", "origin", "url"),
                is("https://github.com/org/repo.git")
            );
        }

        AbstractClone.restoreGitConfigFiles(originals, runContext);
        try (Git git = Git.open(repoDir.toFile())) {
            var config = git.getRepository().getConfig();
            assertThat(
                config.getString("remote", "origin", "url"),
                is(originalUrl)
            );
        }
    }

    @Test
    void sanitizeGitConfigBeforeArchiving_shouldNotStripSshUser() throws Exception {
        var repoDir = Files.createTempDirectory("git-sanitize-ssh-test-");
        var sshUrl = "ssh://git@github.com/org/repo.git";
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            var config = git.getRepository().getConfig();
            config.setString("remote", "origin", "url", sshUrl);
            config.save();
        }

        var runContext = runContextFactory.of();
        var originals = AbstractClone.sanitizeGitConfigBeforeArchiving(repoDir, runContext);
        assertThat(originals.isEmpty(), is(true));

        try (Git git = Git.open(repoDir.toFile())) {
            var config = git.getRepository().getConfig();
            assertThat(
                config.getString("remote", "origin", "url"),
                is(sshUrl)
            );
        }
    }

    @Test
    void cloneCachedFallback_shouldNotLogCredentialsFromUrlOrError() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-fallback-secret-");
        seedRemote(remote, "main");
        try (var origin = Git.open(remote.toFile()); var server = new GitHttpServer(origin.getRepository(), "gituser", "s3cr3t-token")) {
            var cleanUrl = server.getUrl();
            var url = cleanUrl.replace("://", "://gituser:s3cr3t-token@");

            var seed = cachedClone("clone-fallback-secret-seed", url);
            var seedContext = TestsUtils.mockRunContext(runContextFactory, seed, Map.of());
            seed.run(seedContext);
            var objectId = AbstractClone.computeCacheObjectId(url, null);

            // Strip every object but keep the refs, then add a remote commit so the fetch hits the missing objects
            Path unpackDir = Files.createTempDirectory("git-unpack-fallback-secret-");
            try (var is = seedContext.storage().getCacheFile("git-cache", objectId, null).orElseThrow()) {
                AbstractClone.extractZipArchive(is, unpackDir);
            }
            try (var stream = Files.walk(unpackDir.resolve("objects"))) {
                for (var file : stream.filter(Files::isRegularFile).toList()) {
                    Files.delete(file);
                }
            }
            Path degradedZip = Files.createTempFile("git-fallback-secret-", ".zip");
            AbstractClone.createZipArchive(unpackDir, degradedZip);
            seedContext.storage().putCacheFile(degradedZip.toFile(), "git-cache", objectId);

            Files.writeString(remote.resolve("file2.txt"), "second\n");
            origin.add().addFilepattern("file2.txt").call();
            origin.commit().setMessage("second").setSign(false).call();

            List<LogEntry> logs = new CopyOnWriteArrayList<>();
            logQueue.addListener(logs::add);

            var task = cachedClone("clone-fallback-secret", url);
            task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

            var warnings = TestsUtils.awaitLogs(logs, e -> e.getMessage() != null && e.getMessage().contains("falling back to normal clone"), 1);
            assertThat("Expected the cached fallback warning", warnings.isEmpty(), is(false));
            assertThat(warnings.getFirst().getMessage(), containsString(cleanUrl));
            assertThat(
                logs.stream().map(LogEntry::getMessage).filter(m -> m != null && m.contains("s3cr3t-token")).toList(),
                is(empty())
            );
        }
    }

    @Test
    void cloneFailure_shouldNotLogCredentialsFromUrl() {
        List<LogEntry> logs = new CopyOnWriteArrayList<>();
        logQueue.addListener(logs::add);

        TestClone task = TestClone.builder()
            .id("clone-secret-url-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue("http://user:s3cr3t-token@localhost:1/org/repo.git"))
            .build();

        assertThrows(Exception.class, () -> task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of())));

        assertThat(logs.stream().map(LogEntry::getMessage).toList(), hasItem(containsString("http://localhost:1/org/repo.git")));
        assertThat(logs.stream().map(LogEntry::getMessage).filter(m -> m != null && m.contains("s3cr3t-token")).toList(), is(empty()));
    }

    @Test
    void sanitizeGitConfigBeforeArchiving_shouldFailClosedWhenConfigCannotBeCleaned() throws Exception {
        var notARepo = Files.createTempDirectory("git-sanitize-not-a-repo-");

        assertThrows(
            IllegalStateException.class,
            () -> AbstractClone.sanitizeGitConfigBeforeArchiving(notARepo, runContextFactory.of())
        );
    }

    @Test
    void stripAuthHeadersBeforeArchiving_shouldRemoveAndRestoreExtraHeaders() throws Exception {
        var repoDir = Files.createTempDirectory("git-strip-headers-test-");
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            var config = git.getRepository().getConfig();
            config.setString("http", null, "extraHeader", "Authorization: Bearer global-secret");
            config.setString("http", "https://github.com/", "extraHeader", "Authorization: Bearer scoped-secret");
            config.save();
        }

        var runContext = runContextFactory.of();
        var removed = AbstractClone.stripAuthHeadersBeforeArchiving(repoDir, runContext);
        assertThat(removed.keySet(), containsInAnyOrder(null, "https://github.com/"));
        assertThat(Files.readString(repoDir.resolve(".git/config")), not(containsString("secret")));

        AbstractClone.restoreAuthHeaders(repoDir, removed, runContext);
        assertThat(Files.readString(repoDir.resolve(".git/config")), allOf(containsString("global-secret"), containsString("scoped-secret")));
    }

    @Test
    void cloneWithCache_shouldNotStoreAuthHeaderFromGitConfig() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-header-cache-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("file1.txt"), "first\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("first").setSign(false).call();
        }

        TestClone task = TestClone.builder()
            .id("clone-header-cache-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .cache(Property.ofValue(true))
            .gitConfig(Property.ofValue(Map.of("http.extraHeader", "Authorization: Bearer cache-leak-secret")))
            .build();
        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        AbstractClone.Output out = task.run(runContext);

        var cached = runContext.storage().getCacheFile("git-cache", AbstractClone.computeCacheObjectId(remote.toUri().toString(), null), null);
        assertThat(cached.isPresent(), is(true));
        var unpacked = Files.createTempDirectory("git-header-unpack-");
        try (var is = cached.get()) {
            AbstractClone.extractZipArchive(is, unpacked);
        }
        assertThat(Files.readString(unpacked.resolve("config")), not(containsString("cache-leak-secret")));
        // the working copy keeps its header for later use in the same run
        assertThat(Files.readString(Path.of(out.getDirectory()).resolve(".git/config")), containsString("cache-leak-secret"));
    }

    private static boolean hasCacheEntry(RunContext runContext, String objectId) throws IOException {
        var cache = runContext.storage().getCacheFile("git-cache", objectId, null);
        if (cache.isEmpty()) {
            return false;
        }
        cache.get().close();
        return true;
    }

    private static void seedRemote(Path remote, String initialBranch) throws Exception {
        try (Git git = Git.init().setDirectory(remote.toFile()).setInitialBranch(initialBranch).call()) {
            Files.writeString(remote.resolve("file1.txt"), "first\n");
            git.add().addFilepattern("file1.txt").call();
            git.commit().setMessage("first").setSign(false).call();
        }
    }

    private TestClone cachedClone(String id, String url) {
        return TestClone.builder()
            .id(id + "-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(url))
            .cache(Property.ofValue(true))
            .build();
    }

    @Test
    void cloneWithCacheOnTopOfExistingBrokenGitDir_shouldCloneFresh() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-existing-gitdir-");
        seedRemote(remote, "main");

        var first = TestClone.builder()
            .id("clone-existing-gitdir-first-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(remote.toUri().toString()))
            .build();
        var task = cachedClone("clone-existing-gitdir", remote.toUri().toString());
        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        // a .git left by an earlier task of the same working directory, with no cache entry in storage
        Path repoPath = Path.of(first.run(runContext).getDirectory());
        try (var stream = Files.walk(repoPath.resolve(".git/objects"))) {
            for (var file : stream.filter(Files::isRegularFile).toList()) {
                Files.delete(file);
            }
        }
        Files.delete(repoPath.resolve("file1.txt"));

        try (Git git = Git.open(remote.toFile())) {
            Files.writeString(remote.resolve("file2.txt"), "second\n");
            git.add().addFilepattern("file2.txt").call();
            git.commit().setMessage("second").setSign(false).call();
        }

        var out = task.run(runContext);
        assertThat(Files.readString(Path.of(out.getDirectory()).resolve("file2.txt")).trim(), is("second"));
    }

    @Test
    void cloneCachedWithUnsetBranch_shouldUseLocalHeadBranch() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-trunk-");
        seedRemote(remote, "trunk");
        var url = remote.toUri().toString();

        var seed = cachedClone("clone-trunk-seed", url);
        seed.run(TestsUtils.mockRunContext(runContextFactory, seed, Map.of()));

        List<LogEntry> logs = new CopyOnWriteArrayList<>();
        logQueue.addListener(logs::add);

        var task = cachedClone("clone-trunk", url);
        task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

        var updated = TestsUtils.awaitLogs(logs, e -> e.getMessage() != null && e.getMessage().contains("Checked out and updated branch trunk"), 1);
        assertThat(updated, hasSize(1));
        assertThat(logs.stream().filter(e -> e.getMessage() != null && e.getMessage().contains("falling back to normal clone")).toList(), is(empty()));
    }

    @Test
    void cloneCachedWithUnknownFullSha_shouldKeepCacheEntry() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-unknown-sha-");
        seedRemote(remote, "main");
        var url = remote.toUri().toString();

        var seed = cachedClone("clone-unknown-sha-seed", url);
        var seedContext = TestsUtils.mockRunContext(runContextFactory, seed, Map.of());
        seed.run(seedContext);
        var objectId = AbstractClone.computeCacheObjectId(url, null);
        assertThat(hasCacheEntry(seedContext, objectId), is(true));

        var task = TestClone.builder()
            .id("clone-unknown-sha-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(url))
            .commit(Property.ofValue("0123456789abcdef0123456789abcdef01234567"))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        var ex = assertThrows(IllegalArgumentException.class, () -> task.run(runContext));
        assertThat(ex.getMessage(), containsString("commit not found"));
        assertThat(
            "An unknown commit must not discard a valid cache entry",
            hasCacheEntry(runContext, objectId),
            is(true)
        );
    }

    @Test
    void cloneShallowCachedWithUnknownFullSha_shouldKeepCacheEntryWithoutFallback() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-shallow-unknown-sha-");
        try (Git git = Git.init().setDirectory(remote.toFile()).call()) {
            for (var name : List.of("file1.txt", "file2.txt", "file3.txt")) {
                Files.writeString(remote.resolve(name), name + "\n");
                git.add().addFilepattern(name).call();
                git.commit().setMessage(name).setSign(false).call();
            }
        }
        try (var origin = Git.open(remote.toFile()); var server = new GitHttpServer(origin.getRepository(), "gituser", "gitpassword")) {
        var url = server.getUrl();

        var seed = TestClone.builder()
            .id("clone-shallow-unknown-sha-seed-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(url))
            .username(Property.ofValue("gituser"))
            .password(Property.ofValue("gitpassword"))
            .depth(Property.ofValue(1))
            .cache(Property.ofValue(true))
            .build();
        var seedContext = TestsUtils.mockRunContext(runContextFactory, seed, Map.of());
        seed.run(seedContext);
        var objectId = AbstractClone.computeCacheObjectId(url, null);
        assertThat(hasCacheEntry(seedContext, objectId), is(true));

        List<LogEntry> logs = new CopyOnWriteArrayList<>();
        logQueue.addListener(logs::add);

        var task = TestClone.builder()
            .id("clone-shallow-unknown-sha-" + IdUtils.create())
            .type(TestClone.class.getName())
            .url(Property.ofValue(url))
            .username(Property.ofValue("gituser"))
            .password(Property.ofValue("gitpassword"))
            .commit(Property.ofValue("0123456789abcdef0123456789abcdef01234567"))
            .cache(Property.ofValue(true))
            .build();
        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        var ex = assertThrows(IllegalArgumentException.class, () -> task.run(runContext));
        assertThat(ex.getMessage(), containsString("commit not found"));
        assertThat(
            "An unknown commit must not discard a valid cache entry",
            hasCacheEntry(runContext, objectId),
            is(true)
        );
        var unshallowed = TestsUtils.awaitLogs(logs, e -> e.getMessage() != null && e.getMessage().contains("unshallowing repository"), 1);
        assertThat(unshallowed, hasSize(1));
        assertThat(logs.stream().filter(e -> e.getMessage() != null && e.getMessage().contains("falling back to normal clone")).toList(), is(empty()));
            }
    }

    @Test
    void cloneCachedAtCommit_shouldAuthenticateCheckoutFetch() throws Exception {
        Path remote = Files.createTempDirectory("git-remote-auth-commit-");
        try (Git origin = Git.init().setDirectory(remote.toFile()).call()) {
            Files.writeString(remote.resolve("file1.txt"), "first\n");
            origin.add().addFilepattern("file1.txt").call();
            var commit = origin.commit().setMessage("first").setSign(false).call();

            try (var server = new GitHttpServer(origin.getRepository(), "gituser", "gitpassword")) {
                var seed = TestClone.builder()
                    .id("clone-auth-commit-seed-" + IdUtils.create())
                    .type(TestClone.class.getName())
                    .url(Property.ofValue(server.getUrl()))
                    .username(Property.ofValue("gituser"))
                    .password(Property.ofValue("gitpassword"))
                    .cache(Property.ofValue(true))
                    .build();
                seed.run(TestsUtils.mockRunContext(runContextFactory, seed, Map.of()));

                List<LogEntry> logs = new CopyOnWriteArrayList<>();
                logQueue.addListener(logs::add);

                var task = TestClone.builder()
                    .id("clone-auth-commit-" + IdUtils.create())
                    .type(TestClone.class.getName())
                    .url(Property.ofValue(server.getUrl()))
                    .username(Property.ofValue("gituser"))
                    .password(Property.ofValue("gitpassword"))
                    .commit(Property.ofValue(commit.name()))
                    .cache(Property.ofValue(true))
                    .build();
                task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

                var checkedOut = TestsUtils.awaitLogs(logs, e -> e.getMessage() != null && e.getMessage().contains("Checked out commit " + commit.name()), 1);
                assertThat(checkedOut, hasSize(1));
                assertThat(logs.stream().filter(e -> e.getMessage() != null && e.getMessage().contains("Fetch before checkout failed")).toList(), is(empty()));
            }
        }
    }

    @Test
    void createZipArchive_shouldLeaveOutFetchHead() throws Exception {
        var gitDir = Files.createTempDirectory("git-zip-fetch-head-");
        Files.writeString(gitDir.resolve("HEAD"), "ref: refs/heads/main\n");
        Files.writeString(gitDir.resolve("FETCH_HEAD"), "abc\t\tbranch 'main' of https://secret-token@host/org/repo.git\n");
        var zip = Files.createTempFile("git-zip-fetch-head-", ".zip");

        AbstractClone.createZipArchive(gitDir, zip);

        try (var zipFile = new ZipFile(zip.toFile())) {
            var names = zipFile.stream().map(ZipEntry::getName).toList();
            assertThat(names, hasItem("HEAD"));
            assertThat(names, not(hasItem("FETCH_HEAD")));
        }
    }

    @Test
    void stripUserInfo_shouldHandlePasswordsThatUriRejects() {
        assertThat(AbstractClone.stripUserInfo("https://user:p@ss@host/org/repo.git"), is("https://host/org/repo.git"));
        assertThat(AbstractClone.stripUserInfo("https://user:p^s|s#x y@host:8443/org/repo.git"), is("https://host:8443/org/repo.git"));
        assertThat(AbstractClone.stripUserInfo("https://token@host/org/repo.git"), is("https://host/org/repo.git"));
    }

    @Test
    void sanitizeGitConfigBeforeArchiving_shouldStripEveryUrlValuedKeyIncludingSubmodules() throws Exception {
        var repoDir = Files.createTempDirectory("git-sanitize-all-urls-");
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            var config = git.getRepository().getConfig();
            config.setString("remote", "origin", "url", "https://user:secret1@host/org/repo.git");
            config.setString("remote", "upstream", "pushurl", "https://secret2@host/org/up.git");
            config.setString("submodule", "lib", "url", "https://oauth2:secret3@host/org/lib.git");
            config.setString("url", "https://secret4@host/", "insteadOf", "https://host/");
            config.save();
        }
        var moduleConfig = repoDir.resolve(".git/modules/lib/config");
        Files.createDirectories(moduleConfig.getParent());
        Files.writeString(moduleConfig, "[remote \"origin\"]\n\turl = https://oauth2:secret5@host/org/lib.git\n");

        var runContext = runContextFactory.of();
        var originals = AbstractClone.sanitizeGitConfigBeforeArchiving(repoDir, runContext);

        var archived = Files.readString(repoDir.resolve(".git/config")) + Files.readString(moduleConfig);
        assertThat(archived, not(containsString("secret")));
        assertThat(archived, containsString("https://host/org/lib.git"));
        assertThat(archived, containsString("https://host/"));

        AbstractClone.restoreGitConfigFiles(originals, runContext);
        var restored = Files.readString(repoDir.resolve(".git/config")) + Files.readString(moduleConfig);
        assertThat(restored, allOf(containsString("secret1"), containsString("secret2"), containsString("secret3"), containsString("secret4"), containsString("secret5")));
    }

    @Test
    void sanitizeGitConfigBeforeArchiving_shouldFailClosedWhenCredentialsRemainInConfig() throws Exception {
        var repoDir = Files.createTempDirectory("git-sanitize-leftover-");
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            var config = git.getRepository().getConfig();
            config.setString("custom", null, "mirror", "https://secret@host/org/repo.git");
            config.save();
        }

        assertThrows(IllegalStateException.class, () -> AbstractClone.sanitizeGitConfigBeforeArchiving(repoDir, runContextFactory.of()));
        assertThat(Files.readString(repoDir.resolve(".git/config")), containsString("secret"));
    }
}
