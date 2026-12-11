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

package persist.jakarta.gradle.worker

import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logger
import org.gradle.api.logging.Logging
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import persist.jakarta.gradle.util.PersistenceServiceResolver
import persistence.tools.EntityModelLinter
import persistence.tools.LintDiagnostic
import persistence.tools.LintSeverity
import persistence.tools.spi.EntityModelLinterFactory

/**
 * Parameters passed to {@link EntityModelLintWorker}.
 *
 * @since 1.10.0
 */
interface EntityModelLintParameters extends WorkParameters {

    /**
     * The name of the calling Gradle task.
     *
     * @return The property tracking the task name.
     */
    Property<String> getTaskName()

    /**
     * The active JPA specification version string (e.g., {@code "2.2"} or {@code "3.1"}).
     *
     * @return The property tracking the JPA specification version.
     */
    Property<String> getJpaVersion()

    /**
     * Whether discovering an entity model anti-pattern error should immediately fail the Gradle build.
     *
     * @return The property tracking the build failure strategy on errors.
     */
    Property<Boolean> getFailOnError()

    /**
     * Whether sub-critical semantic validation warnings should be muted.
     *
     * @return The property tracking the warning suppression strategy.
     */
    Property<Boolean> getIgnoreWarnings()

    /**
     * Optional allow-list of specific entity model rule IDs to enforce.
     *
     * @return The set property tracking included entity model lint rule IDs.
     */
    SetProperty<String> getIncludedRules()

    /**
     * Optional set of rule IDs to suppress during entity model linting.
     *
     * @return The set property tracking excluded entity model lint rule IDs.
     */
    SetProperty<String> getExcludedRules()

    /**
     * The list of discovered JPA entity class names to inspect.
     *
     * @return The list property tracking discovered entity class names.
     */
    ListProperty<String> getDiscoveredEntityClasses()

    /**
     * Vendor-specific configuration settings forwarded to the underlying
     * {@link persistence.tools.spi.EntityModelLinterFactory}.
     *
     * @return The map property tracking vendor-specific linter settings.
     */
    MapProperty<String, Object> getSettings()

    /**
     * The destination file where the structured JSON diagnostic report is written.
     *
     * @return The file property tracking the JSON report destination.
     */
    RegularFileProperty getLintReportFile()

    RegularFileProperty getSarifReportFile()

    MapProperty<String, String> getSeverityOverrides()

    MapProperty<String, String> getSourceUris()

}

/**
 * Gradle {@link WorkAction} that executes {@link EntityModelLinter} rules inside an
 * isolated ClassLoader or JPMS worker process and writes a structured JSON diagnostic report.
 *
 * @since 1.10.0
 */
abstract class EntityModelLintWorker implements WorkAction<EntityModelLintParameters> {

    /** Logger instance for entity model lint diagnostics. */
    private final Logger logger = Logging.getLogger(EntityModelLintWorker)

    /**
     * Resolves the {@link persistence.tools.spi.EntityModelLinterFactory} SPI provider,
     * executes entity model linting over discovered entity classes, filters diagnostics
     * based on inclusion/exclusion rules and severity, writes the JSON diagnostic report,
     * and logs error/warning/info findings.
     *
     * @throws GradleException If lint errors are detected and {@code failOnError} is {@code true},
     *                         or if an unexpected error occurs during lint execution.
     */
    @Override
    void execute() {
        def log = logger

        String taskName = parameters.taskName.get()
        String jpaVersion = parameters.jpaVersion.get()
        boolean failOnError = parameters.failOnError.get()
        boolean ignoreWarnings = parameters.ignoreWarnings.get()
        Set<String> includedRules = parameters.includedRules.getOrElse([] as Set<String>)
            .collect { it.trim().toUpperCase(Locale.ROOT) } as Set<String>
        Set<String> excludedRules = parameters.excludedRules.getOrElse([] as Set<String>)
            .collect { it.trim().toUpperCase(Locale.ROOT) } as Set<String>
        List<String> entityClasses = parameters.discoveredEntityClasses.get()
        Map<String, Object> rawSettings = parameters.settings.getOrElse([:])
        File reportFile = parameters.lintReportFile.get().asFile
        File sarifFile = parameters.sarifReportFile.get().asFile
        Map<String, LintSeverity> overrides = LintReports.severityOverrides(parameters.severityOverrides.get())
        Map<String, String> sourceUris = parameters.sourceUris.get()

        // Convert Map<String, Object> to Map<String, String> required by EntityModelLinterFactory
        Map<String, String> stringSettings = new LinkedHashMap<>()
        rawSettings.each { String k, Object v ->
            if (v != null) {
                stringSettings.put(k, v.toString())
            }
        }

        log.lifecycle("🔍 Auditing ${entityClasses.size()} JPA entity classes for mapping and performance anti-patterns...")

        List<LintDiagnostic> allDiagnostics
        try {
            EntityModelLinterFactory factory = Helper.resolveLinterFactory(jpaVersion)
            EntityModelLinter linter = factory.newEntityModelLinter(entityClasses, stringSettings)
            allDiagnostics = linter.lint()
        } catch (Exception e) {
            throw new GradleException("JPersist Entity Model Linter failed during initialization or analysis.", e)
        }

        List<LintDiagnostic> filteredDiagnostics = allDiagnostics.collect { LintDiagnostic d ->
            LintSeverity severity = overrides.getOrDefault(LintReports.normalizeRuleId(d.ruleId()), d.severity())
            new LintDiagnostic(severity, d.ruleId(), d.className(), d.attributeName(), d.message())
        }.findAll { LintDiagnostic d ->
            String normalizedRule = LintReports.normalizeRuleId(d.ruleId())
            if (!includedRules.isEmpty() && !includedRules.contains(normalizedRule)) {
                return false
            }
            if (excludedRules.contains(normalizedRule)) {
                return false
            }
            if (ignoreWarnings && d.severity() == LintSeverity.WARNING) {
                return false
            }
            return true
        }

        int errorCount = 0
        int warningCount = 0
        int infoCount = 0

        filteredDiagnostics.each { LintDiagnostic d ->
            String location = d.attributeName() ? "${d.className()}#${d.attributeName()}" : d.className()
            switch (d.severity()) {
                case LintSeverity.ERROR:
                    errorCount++
                    log.error("   ❌ [${d.ruleId()}] ${location}: ${d.message()}")
                    break
                case LintSeverity.WARNING:
                    warningCount++
                    log.warn("   ⚠️ [${d.ruleId()}] ${location}: ${d.message()}")
                    break
                case LintSeverity.INFO:
                    infoCount++
                    log.info("   ℹ️ [${d.ruleId()}] ${location}: ${d.message()}")
                    break
            }
        }

        // Write deterministic JSON report artifact
        Map<String, Object> reportPayload = [
            taskName        : taskName,
            inspectedClasses: entityClasses.size(),
            errorCount      : errorCount,
            warningCount    : warningCount,
            infoCount       : infoCount,
            diagnostics     : filteredDiagnostics.collect { LintDiagnostic d ->
                [
                    severity     : d.severity().name(),
                    ruleId       : d.ruleId(),
                    className    : d.className(),
                    attributeName: d.attributeName(),
                    message      : d.message()
                ]
            }
        ]
        LintReports.write(reportFile, sarifFile, reportPayload, reportPayload.diagnostics.collect { Map diagnostic ->
            LintReports.result(diagnostic, diagnostic.className as String, sourceUris)
        })

        if (errorCount > 0) {
            String summary = "JPersist Entity Model Linter detected ${errorCount} error(s) and ${warningCount} warning(s)."
            if (failOnError) {
                throw new GradleException(summary)
            }
            log.warn("⚠️ ${summary} (failOnError=false)")
        } else {
            log.lifecycle("✅ Entity model lint completed cleanly (${entityClasses.size()} classes inspected, ${warningCount} warning(s)).")
        }
    }

    /**
     * Internal helper to resolve the appropriate {@link EntityModelLinterFactory} SPI provider.
     */
    private static class Helper {

        /**
         * Resolves an {@link EntityModelLinterFactory} matching the given JPA version.
         *
         * @param jpaVersion The JPA specification version string.
         * @return The resolved {@link EntityModelLinterFactory} provider instance.
         */
        private static EntityModelLinterFactory resolveLinterFactory(String jpaVersion) {
            return PersistenceServiceResolver.resolvePersistenceServiceProvider(jpaVersion, EntityModelLinterFactory)
        }

    }

}
