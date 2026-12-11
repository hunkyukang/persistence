package persist.jakarta.gradle.task

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.workers.WorkerExecutor
import persist.jakarta.gradle.util.JPMSWorkerSupport
import persist.jakarta.gradle.worker.LintNamedQueriesWorker
import javax.inject.Inject

/**
 * Executes a static, compile-time AST verification loop over all @NamedQuery definitions
 * discovered inside the compiled source set output directories.
 *
 * @since 1.6.0
 */
@CacheableTask
abstract class LintNamedQueries extends DefaultTask {

    /**
     * The JPA specification version used to determine the annotation namespace
     * ({@code jakarta.persistence} vs {@code javax.persistence}) during bytecode scanning.
     * <p>Defaults to {@code "3.0"}.</p>
     *
     * @return The lazy property tracking the JPA version string.
     */
    @Input
    abstract Property<String> getJpaVersion()

    /**
     * Whether discovering a query syntax error or metamodel mismatch should
     * immediately fail the Gradle build.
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
     * Vendor-specific configuration settings forwarded to the underlying
     * {@link persistence.tools.spi.NamedObjectParserFactory}.
     * <p>Defaults to an empty map.</p>
     *
     * @return The lazy map property tracking custom linter provider settings.
     * @since 1.9.0
     */
    @Input
    @Optional
    abstract MapProperty<String, Object> getSettings()

    /** Per-rule diagnostic severity overrides. */
    @Input
    @Optional
    abstract MapProperty<String, String> getSeverityOverrides()

    /** Maps source names relative to their source roots to repository-relative URIs. */
    @Input
    abstract MapProperty<String, String> getSourceUris()

    /**
     * The input source directory holding the compiled Java class files to be scanned via ASM.
     *
     * @return The lazy directory property tracking the compiled classes directory.
     */
    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    abstract DirectoryProperty getCompiledClassesDir()

    /**
     * The complete runtime and compilation classpath containing the JPA provider binaries
     * (Hibernate/EclipseLink) used to drive the internal semantic parsing engine.
     *
     * @return The file collection managing the linter's runtime classpath.
     */
    @Classpath
    abstract ConfigurableFileCollection getClasspath()

    /**
     * The generated JSON compilation report containing metrics regarding processed and skipped files.
     * Acts as the mandatory @OutputFile checkpoint to satisfy Gradle's execution graph rules.
     *
     * @return The lazy file property tracking the JSON report output location.
     */
    @OutputFile
    abstract RegularFileProperty getLintReportFile()

    /** The SARIF diagnostic report destination. */
    @OutputFile
    abstract RegularFileProperty getSarifReportFile()

    /** The Gradle worker executor used to submit isolated linter work actions. */
    @Inject
    abstract WorkerExecutor getWorkerExecutor()

    /**
     * Executes the named query lint analysis over all compiled classes in the source set
     * to ensure complete cross-entity metamodel resolution, then writes a deterministic JSON report.
     */
    @TaskAction
    void lint() {
        File classesFolder = compiledClassesDir.get().asFile
        Set<File> runtimeClasspathFiles = classpath.getFiles()

        Map<String, Object> providerSettings = settings.getOrElse([:])
        boolean failOnValidationError = failOnError.get()
        boolean skipWarnings = ignoreWarnings.get()
        String version = jpaVersion.get()
        File reportOutput = getLintReportFile().get().asFile
        File sarifOutput = getSarifReportFile().get().asFile
        Map<String, String> overrides = getSeverityOverrides().getOrElse([:])
        Map<String, String> sources = getSourceUris().get()

        // Submit execution payload via JPMS process isolation or standard ClassLoader isolation
        def workQueue = JPMSWorkerSupport.createWorkQueue(
            workerExecutor,
            LintNamedQueriesWorker,
            version,
            classesFolder,
            runtimeClasspathFiles
        )

        workQueue.submit(LintNamedQueriesWorker) { params ->
            params.taskName.set(name)
            params.compiledClassesDir.set(classesFolder)
            params.failOnError.set(failOnValidationError)
            params.ignoreWarnings.set(skipWarnings)
            params.settings.set(providerSettings)
            params.jpaVersion.set(version)
            params.lintReportFile.set(reportOutput)
            params.sarifReportFile.set(sarifOutput)
            params.severityOverrides.set(overrides)
            params.sourceUris.set(sources)
        }
    }

}
