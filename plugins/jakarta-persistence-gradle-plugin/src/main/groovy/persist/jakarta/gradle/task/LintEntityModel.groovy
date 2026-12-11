/*
 * Copyright 2024-2026 JPersist
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package persist.jakarta.gradle.task

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.workers.WorkerExecutor
import persist.jakarta.gradle.util.JPMSWorkerSupport
import persist.jakarta.gradle.worker.EntityModelLintParameters
import persist.jakarta.gradle.worker.EntityModelLintWorker

import javax.inject.Inject

/**
 * Cacheable Gradle task that inspects compiled JPA entity classes via {@link persistence.tools.EntityModelLinter}
 * to detect mapping, structural, and performance anti-patterns at build time.
 *
 * @since 1.10.0
 */
@CacheableTask
abstract class LintEntityModel extends DefaultTask {

    /**
     * The active JPA specification version (e.g., {@code "2.2"} or {@code "3.1"}).
     *
     * @return The lazy property tracking the JPA specification version.
     */
    @Input
    abstract Property<String> getJpaVersion()

    /**
     * Whether discovering an entity model anti-pattern error should immediately fail the Gradle build.
     * <p>Defaults to {@code true}. When set to {@code false}, errors are logged as warnings.</p>
     *
     * @return The lazy property tracking the build failure strategy on errors.
     */
    @Input
    abstract Property<Boolean> getFailOnError()

    /**
     * Whether sub-critical semantic validation warnings should be muted.
     * <p>Defaults to {@code false}.</p>
     *
     * @return The lazy property tracking the warning suppression strategy.
     */
    @Input
    abstract Property<Boolean> getIgnoreWarnings()

    /**
     * Optional allow-list of specific entity model rule IDs to enforce
     * (e.g., {@code ['JPA001', 'JPA002', 'JPA005']}). When empty, all rules are active.
     *
     * @return The lazy set property tracking included entity model lint rule IDs.
     */
    @Optional
    @Input
    abstract SetProperty<String> getIncludedRules()

    /**
     * Optional set of rule IDs to suppress during entity model linting
     * (e.g., {@code ['JPA003', 'JPA007']}).
     *
     * @return The lazy set property tracking excluded entity model lint rule IDs.
     */
    @Optional
    @Input
    abstract SetProperty<String> getExcludedRules()

    /**
     * The list of discovered JPA entity class names to inspect.
     *
     * @return The lazy list property tracking discovered entity class names.
     */
    @Input
    abstract ListProperty<String> getDiscoveredEntityClasses()

    /**
     * Vendor-specific configuration settings forwarded to the underlying
     * {@link persistence.tools.spi.EntityModelLinterFactory}.
     *
     * @return The lazy map property tracking vendor-specific linter settings.
     */
    @Optional
    @Input
    abstract MapProperty<String, Object> getSettings()

    /** Per-rule diagnostic severity overrides. */
    @Input
    @Optional
    abstract MapProperty<String, String> getSeverityOverrides()

    /** Maps source names relative to their source roots to repository-relative URIs. */
    @Input
    abstract MapProperty<String, String> getSourceUris()

    /**
     * The input source directory holding the compiled Java entity class files.
     *
     * @return The lazy directory property tracking the compiled classes directory.
     */
    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    abstract DirectoryProperty getClassesDir()

    /**
     * The runtime and compilation classpath containing the JPA provider binaries
     * and entity dependencies needed for reflection and bytecode analysis.
     *
     * @return The file collection managing the linter classpath.
     */
    @Classpath
    abstract ConfigurableFileCollection getClasspath()

    /**
     * The destination file where the structured JSON diagnostic report is written.
     *
     * @return The lazy file property tracking the JSON report destination.
     */
    @OutputFile
    abstract RegularFileProperty getLintReportFile()

    /** The SARIF diagnostic report destination. */
    @OutputFile
    abstract RegularFileProperty getSarifReportFile()

    /**
     * The injected Gradle worker executor used to submit isolated linter work actions.
     *
     * @return The injected worker executor.
     */
    @Inject
    abstract WorkerExecutor getWorkerExecutor()

    /**
     * Executes the entity model lint analysis by submitting an {@link EntityModelLintWorker}
     * action to an isolated worker queue configured for JPMS or standard classloader isolation.
     * <p>
     * If no entity classes are discovered, execution is skipped cleanly.
     * </p>
     */
    @TaskAction
    void lintModel() {
        String version = getJpaVersion().get()
        String currentTaskName = getName()
        boolean shouldFail = getFailOnError().get()
        boolean suppressWarnings = getIgnoreWarnings().get()
        Set<String> activeRules = getIncludedRules().getOrElse([] as Set<String>)
        Set<String> suppressedRules = getExcludedRules().getOrElse([] as Set<String>)
        List<String> entities = getDiscoveredEntityClasses().getOrElse([])
        Map<String, Object> providerSettings = getSettings().getOrElse([:])
        File reportOutput = getLintReportFile().get().asFile
        File sarifOutput = getSarifReportFile().get().asFile
        Map<String, String> overrides = getSeverityOverrides().getOrElse([:])
        Map<String, String> sources = getSourceUris().get()

        def workQueue = JPMSWorkerSupport.createWorkQueue(
            getWorkerExecutor(),
            EntityModelLintWorker,
            version,
            getClassesDir().get().asFile,
            getClasspath().getFiles()
        )

        workQueue.submit(EntityModelLintWorker) { EntityModelLintParameters params ->
            params.taskName.set(currentTaskName)
            params.jpaVersion.set(version)
            params.failOnError.set(shouldFail)
            params.ignoreWarnings.set(suppressWarnings)
            params.includedRules.set(activeRules)
            params.excludedRules.set(suppressedRules)
            params.discoveredEntityClasses.set(entities)
            params.settings.set(providerSettings)
            params.lintReportFile.set(reportOutput)
            params.sarifReportFile.set(sarifOutput)
            params.severityOverrides.set(overrides)
            params.sourceUris.set(sources)
        }
    }

}
