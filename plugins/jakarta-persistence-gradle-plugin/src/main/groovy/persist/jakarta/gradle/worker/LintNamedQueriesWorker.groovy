package persist.jakarta.gradle.worker

import groovy.io.FileType
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logger
import org.gradle.api.logging.Logging
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import persist.jakarta.gradle.util.PersistenceServiceResolver
import persistence.tools.LintSeverity
import persistence.tools.NamedObjectDescriptor
import persistence.tools.NamedObjectParser
import persistence.tools.spi.NamedObjectParserFactory

/**
 * Parameters required by the {@link LintNamedQueriesWorker}.
 * <p>
 * Carries the calling task name, compiled classes directory, JPA version,
 * linter behaviour options, and report output destination into the isolated
 * worker process.
 * </p>
 *
 * @since 1.6.0
 */
interface LintNamedQueriesParameters extends WorkParameters {

    /**
     * The name of the calling Gradle task.
     *
     * @return The property tracking the task name.
     */
    Property<String> getTaskName()

    /**
     * The JPA specification version for annotation namespace resolution.
     *
     * @return The property tracking the JPA specification version.
     */
    Property<String> getJpaVersion()

    /**
     * Whether errors should fail the build ({@code true}) or be logged as warnings.
     *
     * @return The property tracking the build failure strategy on errors.
     */
    Property<Boolean> getFailOnError()

    /**
     * Whether sub-critical style warnings should be suppressed.
     *
     * @return The property tracking the warning suppression strategy.
     */
    Property<Boolean> getIgnoreWarnings()

    /**
     * Vendor-specific configuration settings forwarded to {@link NamedObjectParserFactory}.
     *
     * @return The map property tracking custom linter provider settings.
     */
    MapProperty<String, Object> getSettings()

    /**
     * The directory containing compiled {@code .class} files to scan.
     *
     * @return The directory property tracking the compiled classes folder.
     */
    DirectoryProperty getCompiledClassesDir()

    /**
     * The destination file where the structured JSON diagnostic report is written.
     *
     * @return The file property tracking the JSON report output location.
     */
    RegularFileProperty getLintReportFile()

    RegularFileProperty getSarifReportFile()

    MapProperty<String, String> getSeverityOverrides()

    MapProperty<String, String> getSourceUris()

}

/**
 * An isolated Worker Action that performs bytecode sweeping and query AST
 * validation inside an isolated worker process.
 * <p>
 * The worker scans all {@code .class} files in the compiled output directory
 * using ASM to discover {@code @NamedQuery} and
 * {@code @NamedStoredProcedureQuery} annotations. Discovered queries are then
 * validated using an ANTLR4-based parser loaded via the
 * {@link persistence.tools.spi.NamedObjectParserFactory} SPI contract.
 * Parameter naming conventions are checked against strict camelCase rules.
 * </p>
 *
 * @since 1.6.0
 * @see persist.jakarta.gradle.task.LintNamedQueries
 */
abstract class LintNamedQueriesWorker implements WorkAction<LintNamedQueriesParameters> {

    /** Logger instance used to report query linting progress and diagnostics. */
    private final Logger logger = Logging.getLogger(LintNamedQueriesWorker)

    /**
     * Executes the named query lint analysis inside the isolated worker process.
     * <p>
     * Scans compiled class files using ASM to discover {@code @NamedQuery} and
     * {@code @NamedStoredProcedureQuery} annotations, then validates query syntax
     * via the SPI-loaded ANTLR4 parser and checks parameter naming conventions.
     * Supports both full sweep and incremental delta passes.
     * </p>
     */
    @Override
    void execute() {
        def log = logger

        String taskName = parameters.taskName.get()
        File classesDir = parameters.compiledClassesDir.get().asFile
        String jpaVersion = parameters.jpaVersion.get()
        boolean failOnError = parameters.failOnError.get()
        boolean ignoreWarnings = parameters.ignoreWarnings.get()
        Map<String, Object> providerSettings = new LinkedHashMap<>(parameters.settings.getOrElse([:]))
        Map<String, LintSeverity> overrides = LintReports.severityOverrides(parameters.severityOverrides.get())
        Map<String, String> sourceUris = parameters.sourceUris.get()
        File reportFile = parameters.lintReportFile.get().asFile
        File sarifFile = parameters.sarifReportFile.get().asFile

        Map<String, String> discoveredQueries = [:]
        Map<String, Map<String, Set<String>>> discoveredProcedures = [:]
        List<String> discoveredClasses = []
        Map<List<String>, String> declaringClasses = [:]
        Map<String, Integer> sourceLines = [:]
        List<Map> diagnostics = []

        log.lifecycle("⏳ Performing complete structural sweep linter pass over: ${classesDir.name}...")
        classesDir.traverse(type: FileType.FILES, nameFilter: ~/.*\.class$/, sort: { it.name }) { File classFile ->
            Helper.sweepClassFile(log, classFile, discoveredQueries, discoveredProcedures, discoveredClasses, declaringClasses, sourceLines)
        }

        int totalObjects = discoveredQueries.size() + discoveredProcedures.size()
        Exception setupFailure = null
        if (totalObjects == 0 && (!overrides.containsKey('JPA-Q001') || discoveredClasses.isEmpty())) {
            log.lifecycle("✅ No named metadata configurations declared in this source set. Pass complete.")
        } else {
            log.lifecycle("📊 Discovered ${totalObjects} static structural items to validate.")
            try {
                def factory = Helper.resolveParserFactory(jpaVersion)
                Helper.openParser(factory, discoveredClasses, providerSettings, overrides.containsKey('JPA-Q001'),
                    diagnostics).withCloseable { NamedObjectParser parser ->
                    log.lifecycle("✅ In-memory verification metamodel generated successfully.")
                    Helper.validateDiscoveredQueries(log, parser, discoveredQueries, diagnostics)
                    Helper.validateDiscoveredStoredProcedures(log, parser, discoveredProcedures, diagnostics)
                }
            } catch (Exception e) {
                setupFailure = e
                log.error("❌ Critical: Metamodel initialization crash: " + e.getMessage())
            }
        }

        diagnostics.each { Map diagnostic ->
            String ruleId = diagnostic.ruleId
            if (overrides.containsKey(ruleId)) {
                diagnostic.severity = overrides[ruleId].name()
            }
        }
        if (ignoreWarnings) {
            diagnostics = diagnostics.findAll { it.severity != 'WARNING' }
        }

        int errorCount = diagnostics.count { it.severity == 'ERROR' } + (setupFailure == null ? 0 : 1)
        int warningCount = diagnostics.count { it.severity == 'WARNING' }
        diagnostics.each { Map diagnostic ->
            String location = "${diagnostic.kind} [${diagnostic.target}]"
            switch (diagnostic.severity) {
                case 'ERROR':
                    log.error("   ❌ LINT ERROR in ${location}: ${diagnostic.message}")
                    break
                case 'WARNING':
                    String label = diagnostic.ruleId == 'JPA-Q002' ? "LINTER STYLE WARNING [${diagnostic.target}]" : location
                    log.warn("      ⚠️ ${label}: ${diagnostic.message}")
                    break
                case 'INFO':
                    log.info("   ℹ️ ${location}: ${diagnostic.message}")
                    break
            }
        }

        Map report = [
            taskName           : taskName,
            inspectedClasses   : discoveredClasses.size(),
            inspectedQueries   : discoveredQueries.size(),
            inspectedProcedures: discoveredProcedures.size(),
            errorCount         : errorCount,
            warningCount       : warningCount,
            diagnostics        : diagnostics.collect { it.findAll { key, value -> key != 'kind' } }
        ]
        if (setupFailure != null) {
            report.setupError = setupFailure.message ?: setupFailure.toString()
        }
        List<Map> results = diagnostics.collect { Map diagnostic ->
            String className = declaringClasses[[diagnostic.kind, diagnostic.target]]
            LintReports.result(diagnostic, className, sourceUris, sourceLines[className])
        }
        LintReports.write(reportFile, sarifFile, report, results, setupFailure != null)

        if (setupFailure != null) {
            if (failOnError) {
                throw new GradleException("JPersist Linter failed on setup configuration.", setupFailure)
            }
            return
        }

        if (errorCount > 0) {
            String summary = "JPersist Static Linter found ${errorCount} structural metadata error(s) and ${warningCount} warning(s)."
            if (failOnError) {
                throw new GradleException(summary)
            }
            log.warn("⚠️ ${summary} (failOnError=false)")
        } else if (totalObjects > 0) {
            log.lifecycle("✅ All processed static metadata structures validated successfully!")
        }
    }

    /**
     * ASM {@link ClassVisitor} that scans compiled class files for JPA annotation
     * metadata, collecting {@code @NamedQuery} and {@code @NamedStoredProcedureQuery}
     * definitions along with entity class names.
     */
    private static class ComprehensiveMetadataScanner extends ClassVisitor {

        private static final Set<String> JPA_CLASS_ANNOTATIONS = [
            'Ljakarta/persistence/Entity;',
            'Ljakarta/persistence/Embeddable;',
            'Ljakarta/persistence/MappedSuperclass;',
            'Ljakarta/persistence/Converter;',
            'Ljavax/persistence/Entity;',
            'Ljavax/persistence/Embeddable;',
            'Ljavax/persistence/MappedSuperclass;',
            'Ljavax/persistence/Converter;'
        ] as Set<String>

        /** Collected named query definitions keyed by query name. */
        private final Map<String, String> queries

        /** Collected stored procedure definitions keyed by procedure annotation name. */
        private final Map<String, Map<String, Set<String>>> procedures

        /** Collected fully qualified entity class names discovered during the scan. */
        private final List<String> classes
        private final Map<List<String>, String> declaringClasses
        private final Map<String, Integer> sourceLines

        private String currentClassName

        /**
         * Creates a new scanner targeting ASM API version {@link Opcodes#ASM9}.
         *
         * @param queries    The mutable map to populate with discovered named queries.
         * @param procedures The mutable map to populate with discovered stored procedures.
         * @param classes    The mutable list to populate with discovered class names.
         * @param declaringClasses The class declaring each named query or procedure.
         * @param sourceLines The first source line available from each compiled class.
         */
        ComprehensiveMetadataScanner(Map<String, String> queries,
                                     Map<String, Map<String, Set<String>>> procedures,
                                     List<String> classes,
                                     Map<List<String>, String> declaringClasses,
                                     Map<String, Integer> sourceLines) {
            super(Opcodes.ASM9)
            this.queries = queries
            this.procedures = procedures
            this.classes = classes
            this.declaringClasses = declaringClasses
            this.sourceLines = sourceLines
        }

        /** {@inheritDoc} */
        @Override
        void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            this.currentClassName = name ? name.replace('/', '.') : null
            super.visit(version, access, name, signature, superName, interfaces)
        }

        /** {@inheritDoc} */
        @Override
        AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            if (JPA_CLASS_ANNOTATIONS.contains(descriptor) && currentClassName) {
                classes.add(currentClassName)
            }
            if (descriptor in ['Ljakarta/persistence/NamedQuery;', 'Ljavax/persistence/NamedQuery;']) {
                return namedQueryExtractor()
            }
            if (descriptor in ['Ljakarta/persistence/NamedQueries;', 'Ljavax/persistence/NamedQueries;']) {
                return new AnnotationVisitor(Opcodes.ASM9) {
                    @Override
                    AnnotationVisitor visitArray(String attribute) {
                        if (attribute != 'value') {
                            return null
                        }
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            AnnotationVisitor visitAnnotation(String name, String nestedDescriptor) {
                                return namedQueryExtractor()
                            }
                        }
                    }
                }
            }
            if (descriptor in ['Ljakarta/persistence/NamedStoredProcedureQuery;', 'Ljavax/persistence/NamedStoredProcedureQuery;']) {
                return new StoredProcedureDataExtractor({ String name, Map<String, Set<String>> procedure ->
                    procedures[name] = procedure
                    declaringClasses[['Stored Procedure', name]] = currentClassName
                })
            }
            return null
        }

        private AnnotationVisitor namedQueryExtractor() {
            return new NamedQueryDataExtractor({ String name, String query ->
                queries[name] = query
                declaringClasses[['Query', name]] = currentClassName
            })
        }

        @Override
        MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            return new MethodVisitor(Opcodes.ASM9) {
                @Override
                void visitLineNumber(int line, Label start) {
                    if (line > 0) {
                        sourceLines.merge(currentClassName, line) { previous, current -> Math.min(previous, current) }
                    }
                }
            }
        }

    }

    /**
     * ASM {@link AnnotationVisitor} that extracts the {@code name} and {@code query}
     * attributes from a single {@code @NamedQuery} annotation instance.
     */
    private static class NamedQueryDataExtractor extends AnnotationVisitor {

        /** The target map where the extracted query name and JPQL string are stored. */
        private final Closure register

        /** The annotation's {@code name} attribute value. */
        private String name = ""

        /** The annotation's {@code query} attribute value (JPQL/HQL string). */
        private String query = ""

        /**
         * Creates a new extractor writing results into the given registry map.
         *
         * @param register Receives the query name and JPQL string.
         */
        NamedQueryDataExtractor(Closure register) {
            super(Opcodes.ASM9)
            this.register = register
        }

        /** {@inheritDoc} */
        @Override
        void visit(String name, Object value) {
            if (name == "name") this.name = value.toString()
            else if (name == "query") this.query = value.toString()
        }

        /** {@inheritDoc} */
        @Override
        void visitEnd() {
            if (name && query) register.call(name, query)
        }

    }

    /**
     * ASM {@link AnnotationVisitor} that extracts the {@code name}, {@code procedureName},
     * and nested {@code parameters[].name} attributes from a single
     * {@code @NamedStoredProcedureQuery} annotation instance.
     */
    private static class StoredProcedureDataExtractor extends AnnotationVisitor {

        /** The target map where extracted procedure metadata is stored. */
        private final Closure register

        /** The annotation's {@code name} attribute value. */
        private String name = ""

        /** The annotation's {@code procedureName} attribute value. */
        private String procedureName = ""

        /** Ordered set of parameter names extracted from the nested {@code parameters} array. */
        private Set<String> parameterNames = new TreeSet<>()

        /**
         * Creates a new extractor writing results into the given registry map.
         *
         * @param register Receives the annotation name and procedure metadata.
         */
        StoredProcedureDataExtractor(Closure register) {
            super(Opcodes.ASM9)
            this.register = register
        }

        /** {@inheritDoc} */
        @Override
        void visit(String name, Object value) {
            if (name == "name") this.name = value.toString()
            else if (name == "procedureName") this.procedureName = value.toString()
        }

        /** {@inheritDoc} */
        @Override
        AnnotationVisitor visitArray(String name) {
            if (name == "parameters") {
                return new AnnotationVisitor(Opcodes.ASM9) {
                    @Override
                    AnnotationVisitor visitAnnotation(String unnamed, String descriptor) {
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            void visit(String pName, Object pValue) {
                                if (pName == "name" && pValue) parameterNames.add(pValue.toString())
                            }
                        }
                    }
                }
            }
            return null
        }

        /** {@inheritDoc} */
        @Override
        void visitEnd() {
            if (name && procedureName) {
                register.call(name, [(procedureName): parameterNames])
            }
        }

    }

    /**
     * Static helper that encapsulates ASM bytecode scanning and SPI-based
     * query/procedure validation logic.
     */
    private static class Helper {

        /**
         * Resolves the {@link NamedObjectParserFactory} SPI for the given JPA specification version.
         *
         * @param jpaVersion The JPA specification version string (e.g. {@code "3.0"}).
         * @return The resolved {@link NamedObjectParserFactory} instance.
         */
        private static NamedObjectParserFactory resolveParserFactory(String jpaVersion) {
            return PersistenceServiceResolver.resolvePersistenceServiceProvider(jpaVersion, NamedObjectParserFactory)
        }

        private static NamedObjectParser openParser(NamedObjectParserFactory factory,
                                                    List<String> discoveredClasses,
                                                    Map<String, Object> settings,
                                                    boolean overrideQueryErrors,
                                                    List<Map> diagnostics) {
            try {
                return factory.newNamedObjectParser(discoveredClasses, settings)
            } catch (Exception e) {
                if (!overrideQueryErrors) {
                    throw e
                }
                if (e.class.name == 'org.hibernate.query.NamedQueryValidationException') {
                    e.errors.each { String name, Throwable cause ->
                        diagnostics.add(queryError(name, cause))
                    }
                } else if (e.class.name == 'org.hibernate.HibernateException' && e.message?.startsWith('Errors in named queries: ')) {
                    // Hibernate 5 supplies one aggregate for the full registry, with no structured error map.
                    diagnostics.add(queryError(null, e))
                } else {
                    throw e
                }
                // Startup already checked Hibernate's full registry. Retry to inspect local metadata
                // for parameter diagnostics after the first session factory failed to open.
                return factory.newNamedObjectParser(discoveredClasses, settings + ['hibernate.query.startup_check': false])
            }
        }

        private static Map queryError(String name, Throwable cause) {
            return [severity: 'ERROR', ruleId: 'JPA-Q001', kind: 'Query', target: name, parameter: null,
                    message: cause.message ?: cause.toString()]
        }

        private static void validateDiscoveredQueries(Logger log,
                                                      NamedObjectParser parser,
                                                      Map<String, String> discoveredQueries,
                                                      List<Map> diagnostics) {
            if (discoveredQueries.isEmpty()) {
                return
            }

            Set<String> reported = diagnostics.findAll { it.ruleId == 'JPA-Q001' }*.target as Set
            log.lifecycle("⏳ Driving native ANTLR4 query semantic validation sweep...")
            discoveredQueries.each { String name, String queryString ->
                if (reported.contains(name)) {
                    return
                }
                try {
                    NamedObjectDescriptor descriptor = parser.parseQuery(name, queryString)
                    log.lifecycle("   ✅ Query '${name}' passed semantic compilation checks.")
                    checkParameterNames(diagnostics, 'Query', name, descriptor.namedParameters())
                } catch (Exception e) {
                    diagnostics.add(queryError(name, e.cause ?: e))
                }
            }
        }

        private static void validateDiscoveredStoredProcedures(Logger log,
                                                               NamedObjectParser parser,
                                                               Map<String, Map<String, Set<String>>> discoveredProcedures,
                                                               List<Map> diagnostics) {
            if (discoveredProcedures.isEmpty()) {
                return
            }

            log.lifecycle("⏳ Running parameters governance lint checks over named stored procedures...")
            discoveredProcedures.each { String name, Map<String, Set<String>> procedureMap ->
                procedureMap.each { String procedureName, Set<String> params ->
                    try {
                        parser.parseStoredProcedure(name, procedureName, params)
                        log.lifecycle("   ✅ Stored Procedure '${name}' [${procedureName}] metadata structural paths validated.")
                        checkParameterNames(diagnostics, 'Stored Procedure', name, params)
                    } catch (Exception e) {
                        diagnostics.add([severity: 'ERROR', ruleId: 'JPA-Q001', kind: 'Stored Procedure',
                                         target: name, parameter: null, message: e.message ?: e.toString()])
                    }
                }
            }
        }

        private static void checkParameterNames(List<Map> diagnostics, String kind, String name, Set<String> params) {
            params?.each { String param ->
                if (!isCamelCase(param)) {
                    diagnostics.add([severity: 'WARNING', ruleId: 'JPA-Q002', kind: kind,
                                     target: name, parameter: param,
                                     message: "Parameter ':${param}' breaks strict camelCase style conventions."])
                }
            }
        }

        /**
         * Scans a single compiled class file using ASM, collecting named query
         * and stored procedure annotations plus the class name.
         *
         * @param log        The Gradle logger instance for reporting warnings.
         * @param classFile  The {@code .class} file to scan.
         * @param queries    The mutable map to populate with discovered named queries.
         * @param procedures The mutable map to populate with discovered stored procedures.
         * @param classes    The mutable list to populate with discovered class names.
         */
        private static void sweepClassFile(Logger log,
                                           File classFile,
                                           Map<String, String> queries,
                                           Map<String, Map<String, Set<String>>> procedures,
                                           List<String> classes,
                                           Map<List<String>, String> declaringClasses,
                                           Map<String, Integer> sourceLines) {
            classFile.withInputStream { is ->
                try {
                    ClassReader reader = new ClassReader(is)
                    reader.accept(new ComprehensiveMetadataScanner(queries, procedures, classes, declaringClasses, sourceLines),
                        ClassReader.SKIP_FRAMES)
                } catch (Exception e) {
                    log.warn("⚠️ Warning: Failed to sweep class file metrics for ${classFile.name}: ${e.message}")
                }
            }
        }

        /**
         * Checks whether a parameter name conforms to strict camelCase conventions.
         *
         * @param paramName The parameter token string to validate.
         * @return {@code true} if the parameter name matches camelCase; {@code false} otherwise.
         */
        private static boolean isCamelCase(String paramName) {
            return paramName ==~ /^[a-z][a-zA-Z0-9]*$/
        }

    }

}
