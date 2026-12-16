package io.kestra.plugin.git.shared;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.VoidOutput;
import io.kestra.core.runners.RunContext;

import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

/**
 * Minimal concrete subclasses of the abstract task hierarchy, used only to unit-test the shared abstracts —
 * {@code AbstractKestraTask} and {@code AbstractCloningTask} have no registered task of their own in this
 * repository (see AGENTS.md).
 */
public final class TestTasks {

    private TestTasks() {
    }

    @SuperBuilder
    @ToString
    @EqualsAndHashCode(callSuper = true)
    @Getter
    @NoArgsConstructor
    public static class TestKestraTask extends AbstractKestraTask implements RunnableTask<VoidOutput> {
        @Override
        public Property<String> getBranch() {
            return Property.ofValue("main");
        }

        @Override
        public VoidOutput run(RunContext runContext) {
            return null;
        }
    }

    @SuperBuilder
    @ToString
    @EqualsAndHashCode(callSuper = true)
    @Getter
    @NoArgsConstructor
    public static class TestCloningTask extends AbstractCloningTask implements RunnableTask<VoidOutput> {
        @Override
        public Property<String> getBranch() {
            return Property.ofValue("main");
        }

        @Override
        public VoidOutput run(RunContext runContext) {
            return null;
        }
    }

    /**
     * An Enterprise-Edition-style cloning task: identical to {@link TestCloningTask} but opting out of installing the
     * JVM-global HTTP connection factory when nothing is configured (the EE seam behavior), so the shared
     * {@code alwaysConfigureHttpTransport()} hook can be exercised from the lib's own tests.
     */
    @SuperBuilder
    @ToString
    @EqualsAndHashCode(callSuper = true)
    @Getter
    @NoArgsConstructor
    public static class TestEeCloningTask extends AbstractCloningTask implements RunnableTask<VoidOutput> {
        @Override
        public Property<String> getBranch() {
            return Property.ofValue("main");
        }

        @Override
        @SuppressWarnings("removal")
        protected boolean alwaysConfigureHttpTransport() {
            return false;
        }

        @Override
        public VoidOutput run(RunContext runContext) {
            return null;
        }
    }

    /**
     * Minimal concrete {@code AbstractPushTask}, backed by an in-memory {@code filesToWrite} map instead of a real
     * instance resource fetch, used to unit-test the shared push flow (deletion staging, commit/push, and the
     * per-edition hooks) without a registered task of its own (see AGENTS.md).
     */
    @SuperBuilder(toBuilder = true)
    @ToString
    @EqualsAndHashCode(callSuper = true)
    @Getter
    @NoArgsConstructor
    public static class TestPushTask extends AbstractPushTask<TestPushTask.Output> {
        @Builder.Default
        private Property<String> gitDirectory = Property.ofValue(".");

        @Builder.Default
        private Map<String, String> filesToWrite = Map.of();

        /**
         * Globs restricting which resources are considered current on the instance, mirroring a concrete task's
         * {@code flows}/{@code namespaceFiles}-style filter — needed to exercise {@code deleteOutdatedResources}'
         * glob-matching (path, filename, and stem) from the shared kernel's own tests.
         */
        private List<String> globs;

        private Property<String> fetchedNamespace;

        @Override
        public Property<String> getBranch() {
            return Property.ofValue("main");
        }

        @Override
        public Property<String> getGitDirectory() {
            return gitDirectory;
        }

        @Override
        public Object globs() {
            return globs;
        }

        @Override
        public Property<String> fetchedNamespace() {
            return fetchedNamespace;
        }

        @Override
        protected Map<Path, Supplier<InputStream>> instanceResourcesContentByPath(RunContext runContext, Path baseDirectory, List<String> globs) {
            Map<Path, Supplier<InputStream>> result = new LinkedHashMap<>();
            filesToWrite.forEach((relativePath, content) ->
                result.put(baseDirectory.resolve(relativePath), () -> new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8))));
            return result;
        }

        @Override
        protected Output output(AbstractPushTask.Output pushOutput, URI diffFileStorageUri) {
            return Output.builder()
                .commitId(pushOutput.getCommitId())
                .commitURL(pushOutput.getCommitURL())
                .diffFileStorageUri(diffFileStorageUri)
                .build();
        }

        @SuperBuilder
        @Getter
        public static class Output extends AbstractPushTask.Output {
            private URI diffFileStorageUri;

            @Override
            public URI diffFileUri() {
                return diffFileStorageUri;
            }
        }
    }

    /**
     * An Enterprise-Edition-style push task: identical to {@link TestPushTask} but staging the whole git directory
     * in one {@code git add} call instead of per resolved file (the EE seam behavior), so {@code DELETE_ONLY}'s
     * {@code AddCommand}-skip can be verified against that code path too.
     */
    @SuperBuilder(toBuilder = true)
    @ToString
    @EqualsAndHashCode(callSuper = true)
    @Getter
    @NoArgsConstructor
    public static class TestEeStylePushTask extends TestPushTask {
        @Override
        protected boolean stageWholeGitDirectory() {
            return true;
        }
    }

    /**
     * Minimal concrete {@code AbstractSyncTask}, with every resource-fetching/writing hook a no-op, used to
     * unit-test {@code gitResourcesContentByUri} (symlink-following and git-internal-path exclusion) without a
     * registered task of its own (see AGENTS.md).
     */
    @SuperBuilder(toBuilder = true)
    @ToString
    @EqualsAndHashCode(callSuper = true)
    @Getter
    @NoArgsConstructor
    public static class TestSyncTask extends AbstractSyncTask<String, TestSyncTask.Output> {
        @Builder.Default
        private Property<String> gitDirectory = Property.ofValue(".");

        @Builder.Default
        private Property<String> branch = Property.ofValue("main");

        @Builder.Default
        private Property<Boolean> delete = Property.ofValue(false);

        /** Pre-existing instance resources fetched before the sync; each entry must be a valid resource URI string (see {@link #toUri}). */
        @Builder.Default
        private List<String> existingResources = List.of();

        /** Records every resource the sync actually deletes, so tests can assert nothing was deleted on failure. */
        @Builder.Default
        private List<String> deletedResources = new CopyOnWriteArrayList<>();

        /** Records the decoded path of every resource the sync writes (or simulates writing). */
        @Builder.Default
        private List<String> writtenPaths = new CopyOnWriteArrayList<>();

        @Override
        public Property<String> getBranch() {
            return branch;
        }

        @Override
        public Property<Boolean> getDelete() {
            return delete;
        }

        @Override
        public Property<String> getGitDirectory() {
            return gitDirectory;
        }

        @Override
        public Property<String> fetchedNamespace() {
            return Property.ofValue(null);
        }

        @Override
        protected void deleteResource(RunContext runContext, String renderedNamespace, String instanceResource) {
            deletedResources.add(instanceResource);
        }

        @Override
        protected String simulateResourceWrite(RunContext runContext, String renderedNamespace, URI uri, InputStream inputStream) {
            writtenPaths.add(uri.getPath());
            return uri.toString();
        }

        @Override
        protected String writeResource(RunContext runContext, String renderedNamespace, URI uri, InputStream inputStream) {
            writtenPaths.add(uri.getPath());
            return uri.toString();
        }

        @Override
        protected SyncResult wrapper(RunContext runContext, String renderedGitDirectory, String renderedNamespace, URI resourceUri, String resourceBeforeUpdate, String resourceAfterUpdate) {
            return null;
        }

        @Override
        protected List<String> fetchResources(RunContext runContext, String renderedNamespace) {
            return existingResources;
        }

        @Override
        protected URI toUri(String renderedNamespace, String resource) {
            return URI.create(resource);
        }

        @Override
        protected Output output(URI diffFileStorageUri, String commitId, String commitURL) {
            return Output.builder().diffFileUri(diffFileStorageUri).commitId(commitId).commitURL(commitURL).build();
        }

        @SuperBuilder
        @Getter
        public static class Output extends AbstractSyncTask.Output {
            private URI diffFileUri;

            @Override
            public URI diffFileUri() {
                return diffFileUri;
            }
        }
    }

    /**
     * A {@link TestSyncTask} resolving each file to the resource {@code <folder>/<id>}, the id being read from an
     * {@code id: <x>} line of the content (mimics namespace-from-folder + id-from-content of the flow sync).
     */
    @SuperBuilder(toBuilder = true)
    @ToString
    @EqualsAndHashCode(callSuper = true)
    @Getter
    @NoArgsConstructor
    public static class TestKeyedSyncTask extends TestSyncTask {
        @Override
        protected Optional<URI> resourceKey(RunContext runContext, String renderedNamespace, URI gitUri, InputStream content) throws IOException {
            var id = new String(content.readAllBytes(), StandardCharsets.UTF_8).lines()
                .filter(line -> line.startsWith("id:"))
                .map(line -> line.substring(3).trim())
                .findFirst()
                .orElse(null);
            if (id == null) {
                return Optional.empty();
            }
            var path = gitUri.getPath();
            var dir = path.substring(0, path.lastIndexOf('/'));
            return Optional.of(URI.create(dir + "/" + id));
        }
    }

    /**
     * A {@link TestSyncTask} keeping per-run counters in its own {@link TestRunState}, and recording the state each
     * {@code RunState}-aware hook receives.
     */
    @SuperBuilder(toBuilder = true)
    @ToString
    @EqualsAndHashCode(callSuper = true)
    @Getter
    @NoArgsConstructor
    public static class TestStatefulSyncTask extends TestSyncTask {
        @Builder.Default
        private List<RunState> seenRunStates = new CopyOnWriteArrayList<>();

        @Override
        protected RunState newRunState() {
            return new TestRunState();
        }

        @Override
        protected List<String> fetchResources(RunContext runContext, String renderedNamespace, RunState runState) {
            seenRunStates.add(runState);
            ((TestRunState) runState).fetches++;
            return super.fetchResources(runContext, renderedNamespace);
        }

        @Override
        protected String simulateResourceWrite(RunContext runContext, String renderedNamespace, URI uri, InputStream inputStream, RunState runState) {
            seenRunStates.add(runState);
            ((TestRunState) runState).writes++;
            return super.simulateResourceWrite(runContext, renderedNamespace, uri, inputStream);
        }

        @Override
        protected String writeResource(RunContext runContext, String renderedNamespace, URI uri, InputStream inputStream, RunState runState) {
            seenRunStates.add(runState);
            ((TestRunState) runState).writes++;
            return super.writeResource(runContext, renderedNamespace, uri, inputStream);
        }

        public static class TestRunState extends RunState {
            int fetches;
            int writes;
        }
    }
}
