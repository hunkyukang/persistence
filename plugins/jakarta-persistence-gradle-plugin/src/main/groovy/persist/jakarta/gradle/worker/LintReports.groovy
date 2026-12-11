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

import groovy.json.JsonOutput
import org.gradle.api.GradleException
import persistence.tools.LintSeverity

/** Shared severity resolution and report output for both lint workers. */
final class LintReports {

    static Map<String, LintSeverity> severityOverrides(Map<String, String> overrides) {
        overrides.collectEntries { String ruleId, String level ->
            try {
                [(normalizeRuleId(ruleId)): LintSeverity.valueOf(level.trim().toUpperCase(Locale.ROOT))]
            } catch (IllegalArgumentException e) {
                throw new GradleException("Invalid linter severity '${level}' for rule '${ruleId}'. Use ERROR, WARNING, or INFO.", e)
            }
        }
    }

    static String normalizeRuleId(String ruleId) {
        ruleId?.trim()?.toUpperCase(Locale.ROOT)
    }

    static void write(File jsonFile, File sarifFile, Map report, List<Map> results, String failure = null) {
        writeJson(jsonFile, report)

        List<String> ruleIds = results.collect { it.ruleId }.findAll().toSorted().unique()
        Map run = [
            tool: [driver: [name: 'JPersist', rules: ruleIds.collect { [id: it] }]],
            results: results.toSorted { Map result -> JsonOutput.toJson(result) }
        ]
        if (failure != null) {
            run.invocations = [[executionSuccessful: false, toolExecutionNotifications: [
                [level: 'error', message: [text: failure]]
            ]]]
        }
        writeJson(sarifFile, [
            '$schema': 'https://docs.oasis-open.org/sarif/sarif/v2.1.0/errata01/os/schemas/sarif-schema-2.1.0.json',
            version: '2.1.0',
            runs: [run]
        ])
    }

    static Map result(Map diagnostic, String className, Map<String, String> sourceUris) {
        String level = diagnostic.severity == 'INFO' ? 'note' : diagnostic.severity.toLowerCase(Locale.ROOT)
        String member = diagnostic.attributeName ?: diagnostic.target
        String label = member && className ? "${className}#${member}" : (member ?: className)
        String message = label ? "${label}: ${diagnostic.message}" : diagnostic.message
        Map result = [level: level, message: [text: message]]
        if (diagnostic.ruleId) {
            result.ruleId = diagnostic.ruleId
        }
        if (className) {
            Map location = [logicalLocations: [[fullyQualifiedName: label]]]
            String sourceName = className.split('\\$', 2)[0].replace('.', '/') + '.java'
            String uri = sourceUris[sourceName]
            if (uri) {
                location.physicalLocation = [artifactLocation: [uri: uri]]
            }
            result.locations = [location]
        }
        return result
    }

    private static void writeJson(File file, Map payload) {
        file.parentFile?.mkdirs()
        file.setText(JsonOutput.prettyPrint(JsonOutput.toJson(payload)), 'UTF-8')
    }
}
