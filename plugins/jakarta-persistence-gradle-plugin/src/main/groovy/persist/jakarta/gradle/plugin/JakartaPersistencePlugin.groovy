package persist.jakarta.gradle.plugin

import groovy.xml.XmlParser
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentSelector
import org.gradle.api.artifacts.result.DependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.CopySpec
import org.gradle.api.file.FileTree
import org.gradle.api.file.FileTreeElement
import org.gradle.api.plugins.JavaLibraryPlugin
import org.gradle.api.provider.Provider
import org.gradle.language.base.plugins.LifecycleBasePlugin
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.language.jvm.tasks.ProcessResources
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import persist.jakarta.gradle.extension.DDLActionSpec
import persist.jakarta.gradle.extension.PersistenceExtension
import persist.jakarta.gradle.task.GenerateJPAGraalVMMetadata
import persist.jakarta.gradle.task.GeneratePersistenceDDL
import persist.jakarta.gradle.task.LintEntityModel
import persist.jakarta.gradle.task.LintNamedQueries
import persist.jakarta.gradle.task.ProcessPersistenceDescriptor
import persist.jakarta.gradle.task.ValidatePersistenceSchema
import persistence.tools.SchemaExporter

import java.util.jar.JarEntry
import java.util.jar.JarFile

/**
 * Gradle plugin that manages Jakarta Persistence (JPA) descriptor generation.
 * <p>
 * Registered with plugin id {@code io.github.jpersist.jpa}, this plugin:
 * </p>
 * <ol>
 *     <li>Applies the {@link org.gradle.api.plugins.JavaPlugin}.</li>
 *     <li>Creates a {@code jpa} dependency configuration for propagating
 *         platform/BOM version constraints into Java compilation and annotation processing
 *         configurations ({@code compileOnly} or {@code compileOnlyApi} when
 *         {@link org.gradle.api.plugins.JavaLibraryPlugin} is applied,
 *         {@code annotationProcessor}).</li>
 *     <li>Registers a global, non-resolvable {@code modelgenProcessor} configuration
 *         container that centralizes modelgen annotation processor dependencies.
 *         Each source set's {@code annotationProcessor} configuration lazily extends
 *         from this unified root via {@code extendsFrom}, so that provider-specific
 *         plugins (e.g.&nbsp;Hibernate or EclipseLink) only need to target the single
 *         {@code modelgenProcessor} configuration.</li>
 *     <li>Registers the {@code persistence}
 *         {@link org.gradle.api.NamedDomainObjectContainer} of
 *         {@link persist.jakarta.gradle.extension.PersistenceExtension} as the
 *         top-level DSL extension.</li>
 *     <li>For each Java source set (e.g.&nbsp;{@code main}, {@code test})
 *         whose {@code java.srcDirs} or {@code resources.srcDirs} contain at
 *         least one directory that physically exists on disk:
 *         <ul>
 *             <li>Creates a {@code jarFile} (or {@code <sourceSet>JarFile})
 *                 dependency configuration for declaring module JARs to be
 *                 injected as {@code <jar-file>} entries. The {@code jarFile}
 *                 configuration extends {@code implementation} (or {@code api}
 *                 when the {@code java-library} plugin is present).</li>
 *             <li>Automatically initializes a
 *                 {@link persist.jakarta.gradle.extension.PersistenceExtension}
 *                 instance in the container, keyed by the source set name.</li>
 *             <li>Automatically parses any existing {@code persistence.xml}
 *                 template in the source set's resources and pre-registers
 *                 the {@code <persistence-unit>} names into the extension,
 *                 so they can be configured from the build script without
 *                 explicit re-declaration.</li>
 *             <li>Registers a {@code processPersistenceDescriptor} (or
 *                 {@code process<SourceSet>PersistenceDescriptor})
 *                 {@link ProcessPersistenceDescriptor} task that generates or
 *                 merges the final {@code persistence.xml}.</li>
 *             <li>Registers the generated resources directory into the source set
 *                 so that IDEs such as Eclipse Buildship and IntelliJ can index
 *                 the directory and resolve {@code META-INF/persistence.xml}
 *                 instantly.</li>
 *             <li>Wires the task output into the source set's
 *                 {@code processResources} so the generated descriptor ends up
 *                 in the JAR.</li>
 *             <li>Registers a {@code validatePersistenceSchema} (or
 *                 {@code validate<SourceSet>PersistenceSchema})
 *                 {@link ValidatePersistenceSchema} task that validates entity
 *                 mappings against the database schema using an isolated worker
 *                 process.</li>
 *             <li>Registers a {@code generateJPAGraalVMMetadata} (or
 *                 {@code generate<SourceSet>JPAGraalVMMetadata})
 *                 {@link GenerateJPAGraalVMMetadata} task that produces GraalVM
 *                 {@code reflect-config.json} and {@code resource-config.json} metadata
 *                 for all discovered JPA entity classes and mapping files.</li>
 *             <li>Registers a {@code lintEntityModel} (or
 *                 {@code lint<SourceSet>EntityModel})
 *                 {@link LintEntityModel} task that audits compiled JPA entities
 *                 for structural, mapping, and performance anti-patterns.</li>
 *             <li>Registers a {@code lintNamedQueries} (or
 *                 {@code lint<SourceSet>NamedQueries})
 *                 {@link LintNamedQueries} task that performs static AST verification
 *                 of named query definitions.</li>
 *             <li>Registers a {@code generatePersistenceDDL} (or
 *                 {@code generate<SourceSet>PersistenceDDL})
 *                 {@link GeneratePersistenceDDL} task that exports offline SQL DDL
 *                 scripts from compiled JPA entities.</li>
 *         </ul>
 *     </li>
 * </ol>
 * <p>
 * Individual persistence units can be skipped by setting their
 * {@link persist.jakarta.gradle.extension.PersistenceUnitExtension#getEnabled() enabled}
 * property to {@code false}. The generated XML output can be customized via
 * the {@link persist.jakarta.gradle.extension.PersistenceExtension#getOutputProperties() outputProperties}
 * map or the {@code transformer} DSL block.
 * </p>
 * <p>
 * Persistence units already declared in a user-provided {@code persistence.xml}
 * template are automatically registered into the extension at configuration time,
 * allowing build scripts to customise them (e.g.&nbsp;disable or override properties)
 * without re-declaring them.
 * </p>
 * <p>
 * When the configured JPA version is a legacy specification version ({@code 2.0},
 * {@code 2.1}, or {@code 2.2}), the plugin automatically switches annotation
 * scanning from the {@code jakarta.persistence} namespace to the
 * {@code javax.persistence} namespace, ensuring correct entity discovery for
 * projects that still target the older Java Persistence API.
 * </p>
 * <p>
 * <b>Since 1.7.0:</b> Per-source-set task and configuration registration is
 * conditional — the plugin inspects {@code sourceSet.java.srcDirs} and
 * {@code sourceSet.resources.srcDirs} at configuration time and only creates
 * tasks and dependency configurations when at least one physical directory
 * exists on disk. This prevents clean IDE workspaces from being cluttered
 * with empty tasks (e.g.&nbsp;{@code lintTestNamedQueries}) when a target
 * source set contains no operational files.
 * </p>
 * <p>
 * This plugin replaces the deprecated {@code persistence-gradle-plugin}
 * ({@code io.github.jpersist.persistence}).
 * </p>
 *
 * @since 1.1.0
 */
class JakartaPersistencePlugin implements Plugin<Project> {

    /** Pre-Jakarta JPA specification versions that use the {@code javax.persistence} namespace. */
    private static final List<String> LEGACY_JPA_VERSIONS = ['2.0', '2.1', '2.2']

    /**
     * Custom Gradle variant attribute used to override the relative path of a
     * JAR file inside the generated {@code persistence.xml} {@code <jar-file>}
     * entries.
     */
    static final Attribute<String> JAR_LOCATION_ATTRIBUTE = Attribute.of('io.github.jpersist.jpa.location', String)

    /**
     * Applies the Jakarta Persistence plugin configuration to the target project.
     * <p>
     * Registers the {@code jpa} and {@code modelgenProcessor} configurations, the
     * {@code persistence} extension container, and per-source-set task registrations
     * for descriptor processing, GraalVM metadata generation, schema validation,
     * entity model linting, named query linting, and offline DDL script generation.
     * </p>
     *
     * @param project The target Gradle project.
     */
    @Override
    void apply(Project project) {
        project.plugins.apply(JavaPlugin)

        def jpaProvider = project.configurations.register('jpa') { config ->
            config.canBeConsumed = false
            config.canBeResolved = false
        }

        // Register the unified global modelgenProcessor configuration container
        def modelgenProcessorProvider = project.configurations.register('modelgenProcessor') { config ->
            config.canBeConsumed = false
            config.canBeResolved = false
        }

        // 1. Create a NamedDomainObjectContainer using Gradle's ObjectFactory
        def container = project.objects.domainObjectContainer(PersistenceExtension)

        // 2. Expose the container as the top-level 'persistence' extension block
        project.extensions.add('persistence', container)

        project.extensions.getByType(SourceSetContainer).configureEach { sourceSet ->
            // Check if the source set has configured Java or resource folders that actually exist on disk
            boolean hasSources = sourceSet.java.srcDirs.any { it.exists() } ||
                sourceSet.resources.srcDirs.any { it.exists() }

            // 1. Create native dependency configuration
            def jarFileConfigName = sourceSet.name == 'main' ? "jarFile" : "${sourceSet.name}JarFile"
            def jarFileConfigProvider = project.configurations.register(jarFileConfigName) { config ->
                config.canBeConsumed = false
                config.canBeResolved = true
            }

            // 2. Register Extension API DSL
            // Automatically initialize a configuration instance inside the container matching the source set name
            // (e.g., this instantly builds 'persistence.main' and 'persistence.test')
            def extension = container.maybeCreate(sourceSet.name)

            // Automatically make all source set annotation processors extend from the global configuration
            project.configurations.named(sourceSet.annotationProcessorConfigurationName).configure { config ->
                config.extendsFrom(modelgenProcessorProvider.get())
            }

            // Auto-register persistence units already declared in the user's persistence.xml file
            autoRegisterExistingUnits(project, sourceSet, extension)

            // Propagate platform version constraints into all Java compile and annotation processor configurations
            if (project.plugins.hasPlugin(JavaLibraryPlugin)) {
                extendProjectConfigurations(project, jpaProvider,
                    sourceSet.compileOnlyApiConfigurationName,
                    sourceSet.annotationProcessorConfigurationName
                )

                extendProjectConfigurations(project, jarFileConfigProvider, sourceSet.apiConfigurationName)
            } else {
                extendProjectConfigurations(project, jpaProvider,
                    sourceSet.compileOnlyConfigurationName,
                    sourceSet.annotationProcessorConfigurationName
                )

                extendProjectConfigurations(project, jarFileConfigProvider, sourceSet.implementationConfigurationName)
            }

            if (hasSources) {
                // Capture pure FileTree of sourceSet.java.srcDirs (excludes generated annotationProcessor folders in buildDir)
                def buildDirPath = project.layout.buildDirectory.get().asFile.absolutePath
                def activeSourceFiles = project.files(sourceSet.java.srcDirs).asFileTree.matching {
                    include '**/*.java'
                    exclude { FileTreeElement element ->
                        element.file.absolutePath.replace('\\', '/').contains(buildDirPath.replace('\\', '/'))
                    }
                }

                // Fully lazy & Configuration Cache-safe discovery provider (captures no Project or SourceSet)
                def discoveredClassesProvider = extension.version.map { activeVersion ->
                    def namespacePrefix = isLegacyJpaVersion(activeVersion) ? 'javax' : 'jakarta'
                    discoverJpaClassesFromSources(activeSourceFiles, namespacePrefix)
                }

                // Lazy persistence tools configuration resolution from the persistence extension JPA version
                def persistenceToolsFilesProvider = extension.version.map { jpaVersion ->
                    resolvePersistenceToolsFiles(project, jpaVersion)
                }

                configureProcessPersistenceDescriptorTask(project, sourceSet, extension, discoveredClassesProvider, jarFileConfigProvider)

                configureGenerateJPAGraalVMMetadataTask(project, sourceSet, extension, discoveredClassesProvider)

                configureLintEntityModelTask(project, sourceSet, extension, discoveredClassesProvider, persistenceToolsFilesProvider)

                configureLintNamedQueriesTask(project, sourceSet, extension, discoveredClassesProvider, persistenceToolsFilesProvider)

                configureGeneratePersistenceDDLTask(project, sourceSet, extension, discoveredClassesProvider, jarFileConfigProvider, persistenceToolsFilesProvider)

                configureValidatePersistenceSchemaTask(project, sourceSet, extension, discoveredClassesProvider, persistenceToolsFilesProvider)
            }
        }
    }

    /**
     * Registers and configures a {@link ProcessPersistenceDescriptor} task for the
     * given source set, wiring it into the build lifecycle before Java compilation so that
     * annotation processors can consume the generated descriptor.
     *
     * @param project                   The Gradle project.
     * @param sourceSet                 The source set to configure.
     * @param extension                 The persistence extension providing DSL configuration.
     * @param discoveredClassesProvider Lazy provider for discovered JPA entity class names.
     * @param jarFileConfigProvider     Lazy provider for the jar-file dependency configuration.
     */
    private static void configureProcessPersistenceDescriptorTask(Project project,
                                                                  SourceSet sourceSet,
                                                                  PersistenceExtension extension,
                                                                  Provider<List<String>> discoveredClassesProvider,
                                                                  Provider<Configuration> jarFileConfigProvider) {
        // Register standard descriptors processor task
        def processTaskName = sourceSet.getTaskName('process', 'PersistenceDescriptor')
        def processTaskProvider = project.tasks.register(processTaskName, ProcessPersistenceDescriptor) { task ->
            task.group = LifecycleBasePlugin.BUILD_GROUP
            task.description = "Merges or generates from scratch the persistence.xml for the ${sourceSet.name} source set."

            task.xmlVersion.set(extension.version)

            // Connect transformer properties configuration securely
            task.transformerSettings.set(extension.outputProperties)

            // Lazily filter out disabled units or clear out the list if the root extension is disabled
            task.units.set(extension.persistenceUnits.matching { it.enabled.getOrElse(true)})

            // Natively skip task execution when the units collection list evaluates to empty
            task.onlyIf {
                // Safe lazy getter call evaluated exactly at execution time
                !task.units.get().isEmpty()
            }

            // Dynamically fetch annotated class names lazily at execution time
            task.includedClasses.set(discoveredClassesProvider)

            // Resolve first level declared jars
            task.jarFileNames.set(jarFileConfigProvider.map { config ->
                resolveFirstLevelJarFileNames(config, task)
            })

            // Safe input lookup tracking direct source files — only set when the file exists
            // so that @Optional @InputFile allows the task to run in generate-from-scratch mode
            def sourcePath = "src/${sourceSet.name}/resources/META-INF/persistence.xml"
            def sourceFile = project.file(sourcePath)
            if (sourceFile.exists()) {
                task.sourceFile.set(project.layout.projectDirectory.file(sourcePath))
            }

            def destinationDirectory = project.layout.buildDirectory.dir("generated/resources/${sourceSet.name}")

            // Direct output tracking safely to resources destination
            task.destinationDirectory.set(destinationDirectory)

            // Register the root of our generated resources folder into the Gradle SourceSet.
            // This tells Eclipse Buildship and IntelliJ to index the directory and resolve META-INF/persistence.xml instantly.
            sourceSet.resources.srcDir(destinationDirectory)
        }

        // 4. Feed output securely back to resource processor as an input source!
        project.tasks.named(sourceSet.processResourcesTaskName, ProcessResources).configure { resourcesTask ->
            // Prevent duplicate/conflict matching by excluding the un-patched original file
            resourcesTask.exclude("META-INF/persistence.xml")

            // Place the generated file into META-INF/ within the resources output
            resourcesTask.from(processTaskProvider.flatMap { it.destinationFile }) { CopySpec spec ->
                spec.into("META-INF")
            }
        }

        // Ensure persistence.xml is generated BEFORE compileJava runs so annotation processors
        // (such as EclipseLink's CanonicalModelProcessor) can read it during compilation
        project.tasks.named(sourceSet.compileJavaTaskName).configure { compileTask ->
            compileTask.dependsOn(processTaskProvider)
        }
    }

    /**
     * Registers and configures a {@link GenerateJPAGraalVMMetadata} task for the
     * given source set, wiring the discovered entity class names and XML mapping files
     * into the GraalVM {@code reflect-config.json} and {@code resource-config.json}
     * metadata generation pipeline.
     *
     * @param project                   The Gradle project.
     * @param sourceSet                 The source set to configure.
     * @param extension                 The persistence extension providing DSL configuration.
     * @param discoveredClassesProvider Lazy provider for discovered JPA entity class names.
     */
    private static void configureGenerateJPAGraalVMMetadataTask(Project project,
                                                                SourceSet sourceSet,
                                                                PersistenceExtension extension,
                                                                Provider<List<String>> discoveredClassesProvider) {
        // Register GraalVM Native Image Metadata Generation Task
        def graalVMTaskName = sourceSet.getTaskName('generate', 'JPAGraalVMMetadata')

        // Capture sourceSet resource directories at configuration time (no Project/SourceSet reference inside closure)
        Set<File> resourceSrcDirs = new LinkedHashSet<>(sourceSet.resources.srcDirs)
        def units = extension.persistenceUnits

        def graalVMTaskProvider = project.tasks.register(graalVMTaskName, GenerateJPAGraalVMMetadata) { task ->
            task.group = LifecycleBasePlugin.BUILD_GROUP
            task.description = "Generates GraalVM reflect-config.json and resource-config.json metadata for source set ${sourceSet.name}"

            // Natively hook into your existing high-speed lazy ASM bytecode scanner!
            task.includedClasses.set(discoveredClassesProvider)

            // Use the group and name parameters to isolate the target path perfectly following GraalVM spec standards
            String groupPath = project.group ? project.group.toString().replace('.', '/') : 'unspecified'
            String basePath = "generated/graalvm-resources/${sourceSet.name}/META-INF/native-image/${groupPath}/${project.name}"

            task.reflectConfigFile.set(project.layout.buildDirectory.file("${basePath}/reflect-config.json"))
            task.resourceConfigFile.set(project.layout.buildDirectory.file("${basePath}/resource-config.json"))

            task.resourceFiles.set(project.providers.provider {
                Set<String> files = new LinkedHashSet<>()

                // Auto-detect JPA descriptor file (META-INF/persistence.xml) if physically present
                boolean hasPersistenceXml = !units.matching { it.enabled.getOrElse(true) }.isEmpty() || resourceSrcDirs.any { File resDir ->
                    new File(resDir, "META-INF/persistence.xml").exists()
                }

                if (hasPersistenceXml) {
                    files.add("META-INF/persistence.xml")

                    // Auto-detect implicit JPA default mapping file (META-INF/orm.xml) if physically present
                    boolean hasDefaultOrmXml = resourceSrcDirs.any { File resDir ->
                        new File(resDir, "META-INF/orm.xml").exists()
                    }

                    if (hasDefaultOrmXml) {
                        files.add("META-INF/orm.xml")
                    }

                    // Append any explicit <mapping-file> paths declared on enabled persistence units
                    units.matching { it.enabled.getOrElse(true) }.each { unit ->
                        files.addAll(unit.mappingFiles.getOrElse([]))
                    }
                }

                return files
            })

            // Natively skip task execution when the discovered JPA classes list evaluates to empty
            task.onlyIf { !discoveredClassesProvider.get().isEmpty() }
        }

        // Wire the generated GraalVM output directory straight back as an active resource path!
        // This ensures the JSON is automatically indexed by IDEs and packaged into the final JAR distribution.
        project.layout.buildDirectory.dir("generated/graalvm-resources/${sourceSet.name}").tap { generatedGraalVMDir ->
            sourceSet.resources.srcDir(generatedGraalVMDir)
        }

        // Ensure our sibling processing resource task executes in the correct logical sequence
        project.tasks.named(sourceSet.processResourcesTaskName, ProcessResources).configure { resourceTask ->
            resourceTask.dependsOn(graalVMTaskProvider)
        }
    }

    /**
     * Registers and configures a {@link ValidatePersistenceSchema} task for the
     * given source set, wiring multi-tenant connection profiles, discovered entity
     * classes, and an isolated classpath carrying the JPA provider and H2 driver.
     *
     * @param project                       The Gradle project.
     * @param sourceSet                     The source set to configure.
     * @param extension                     The persistence extension providing DSL configuration.
     * @param discoveredClassesProvider     Lazy provider for discovered JPA entity class names.
     * @param persistenceToolsFilesProvider Lazy provider emitting the resolved Persistence Tools classpath.
     */
    private static void configureValidatePersistenceSchemaTask(Project project,
                                                               SourceSet sourceSet,
                                                               PersistenceExtension extension,
                                                               Provider<List<String>> discoveredClassesProvider,
                                                               Provider<Configuration> persistenceToolsFilesProvider) {
        def processTaskName = sourceSet.getTaskName('process', 'PersistenceDescriptor')
        def processTask = project.tasks.named(processTaskName, ProcessPersistenceDescriptor)

        // Register a single base validation driver task per SourceSet
        def validationTaskName = sourceSet.getTaskName('validate', 'PersistenceSchema')

        def objects = project.objects

        project.tasks.register(validationTaskName, ValidatePersistenceSchema) { task ->
            task.group = LifecycleBasePlugin.VERIFICATION_GROUP
            task.description = "Validates the JPA schema alignment for all active units in the ${sourceSet.name} source set against an in-memory database snapshot."

            // Natively skip task execution when the unit names string payload evaluates to empty
            // This prevents the task from running if no active units are declared or enabled!
            task.onlyIf {
                String units = task.persistenceUnitNames.getOrElse("")
                return !units.trim().isEmpty()
            }

            task.dependsOn(sourceSet.classesTaskName)

            // Pass the active spec version string from the top-level extension configuration block
            task.jpaVersion.set(extension.version)

            // Lazily pull the active names list from the processor task at execution time
            task.persistenceUnitNames.set(project.provider {
                // Collect names of all enabled units managed by the processor task
                List<String> unitNames = processTask.get().units.get().collect { it.name }
                // Join names with a comma to pass them into our main worker process safely
                return unitNames.join(',')
            })

            // Wire the lazy ASM class discovery provider straight to the task!
            task.discoveredEntityClasses.set(discoveredClassesProvider)

            // Lazily put validation extension to the validation task
            task.validation.set(extension.validation)

            // Target the sourceSet's standard compiled classes output directory (post-weaving/enhancement)
            task.getClassesDir().set(sourceSet.java.destinationDirectory)

            // FIX: Enforce an explicit dependency rule on the processResources task instance.
            // This guarantees the directory is physically present before validation triggers!
            def processResourcesProvider = project.tasks.named(sourceSet.processResourcesTaskName, ProcessResources)
            def processResourcesDestinationDir = processResourcesProvider.flatMap { processResources ->
                objects.directoryProperty().fileValue(processResources.destinationDir)
            }
            task.getResourcesDir().set(processResourcesDestinationDir)
            task.dependsOn(processResourcesProvider)

            // 1. Add pure compiled java entity classes directories ONLY (No resources included)
            task.getClasspath().from(sourceSet.output.classesDirs)

            // 2. Add external framework dependencies from runtimeClasspath configuration
            // runtimeClasspath contains Hibernate/EclipseLink but does NOT track processResources outputs!
            task.getClasspath().from(project.configurations.named(sourceSet.compileClasspathConfigurationName))
            task.getClasspath().from(project.configurations.named(sourceSet.runtimeClasspathConfigurationName))

            // 3. 🌟 OPTIMIZED TOOLSET EXTRACTION: Direct extraction from active Plugin ClassLoader
            task.getClasspath().from(persistenceToolsFilesProvider)

            // 4. Route the JSON schema verification report path natively into the build reports tree layout
            task.getValidationReportFile().set(project.layout.buildDirectory.file("reports/persistence/${validationTaskName}-report.json"))
        }
    }

    /**
     * Registers and configures a {@link LintNamedQueries} task for the given source
     * set, wiring incremental source file tracking, discovered entity classes,
     * the linter classpath, and the JSON execution report output.
     *
     * @param project                       The Gradle project.
     * @param sourceSet                     The source set to configure.
     * @param extension                     The persistence extension providing linter DSL configuration.
     * @param discoveredClassesProvider     Lazy provider for discovered JPA entity class names.
     * @param persistenceToolsFilesProvider Lazy provider emitting the resolved Persistence Tools classpath.
     */
    private static void configureLintNamedQueriesTask(Project project,
                                                      SourceSet sourceSet,
                                                      PersistenceExtension extension,
                                                      Provider<List<String>> discoveredClassesProvider,
                                                      Provider<Configuration> persistenceToolsFilesProvider) {
        // Enforce a strict named convention pattern (e.g., lintNamedQueries or lintTestNamedQueries)
        String linterTaskName = sourceSet.getTaskName('lint', 'NamedQueries')

        project.tasks.register(linterTaskName, LintNamedQueries) { task ->
            task.group = LifecycleBasePlugin.VERIFICATION_GROUP
            task.description = "Lints and validates static JPQL/HQL strings inside @NamedQuery definitions for the ${sourceSet.name} source set."

            // Only run if the user hasn't explicitly disabled the linter configuration
            // or discovered JPA classes list is not empty
            task.onlyIf {
                return extension.linter.enabled.getOrElse(true) && !discoveredClassesProvider.get().isEmpty()
            }

            task.dependsOn(sourceSet.classesTaskName)

            // Pass the active spec version string from the top-level extension configuration block
            task.jpaVersion.set(extension.version)

            // Sync structural configuration boundaries from our new LinterExtension block
            task.failOnError.set(extension.linter.failOnError)
            task.ignoreWarnings.set(extension.linter.ignoreWarnings)
            task.severityOverrides.set(extension.linter.severityOverrides)
            task.settings.set(extension.linter.settings)

            // Target the sourceSet's standard compiled classes output directory (post-weaving/enhancement)
            task.compiledClassesDir.set(sourceSet.java.destinationDirectory)

            // Feed compilation runtime configurations safely using execution views
            task.classpath.from(sourceSet.output.classesDirs)
            task.classpath.from(project.configurations.named(sourceSet.compileClasspathConfigurationName))
            task.classpath.from(project.configurations.named(sourceSet.runtimeClasspathConfigurationName))

            // Ensure the plugin's own compiled files directory is attached to locate the worker classes
            task.classpath.from(persistenceToolsFilesProvider)

            // Automatically routes the JSON report file output to the standard build reports layout
            task.lintReportFile.set(project.layout.buildDirectory.file("reports/persistence/${linterTaskName}-report.json"))
            task.sarifReportFile.set(project.layout.buildDirectory.file("reports/persistence/${linterTaskName}.sarif".toString()))
            task.sourceUris.set(lintSourceUris(project, sourceSet))
        }

        // Link the linter task straight into Gradle's native check lifecycle
        project.tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) { checkTask ->
            checkTask.dependsOn(linterTaskName)
        }
    }

    private static Provider<Map<String, String>> lintSourceUris(Project project, SourceSet sourceSet) {
        def rootDir = project.rootProject.layout.projectDirectory.asFile.toPath()
        def buildDir = project.layout.buildDirectory.get().asFile.toPath()
        def javaSources = sourceSet.java
        project.providers.provider {
            Map<String, String> uris = new TreeMap<>()
            javaSources.visit { details ->
                def source = details.file.toPath()
                if (!details.directory && source.startsWith(rootDir) && !source.startsWith(buildDir)) {
                    String relativePath = rootDir.relativize(source).toString().replace(File.separator, '/')
                    String uri = new URI(null, null, relativePath, null).toASCIIString()
                    String sourceName = details.relativePath.pathString
                    uris.merge(sourceName, uri) { left, right -> [left, right].min() }
                }
            }
            return uris
        }
    }

    /**
     * Registers and configures the offline SQL DDL generation task hierarchy for the
     * given source set.
     * <p>
     * Registers a lifecycle aggregator task ({@code generatePersistenceDDL} for {@code main},
     * or {@code generate<SourceSet>PersistenceDDL} for secondary source sets) upfront, and
     * dynamically creates one cacheable {@link GeneratePersistenceDDL} subtask per configured
     * dialect and registered action ({@code generate<Dialect><Action>PersistenceDDL}) once the
     * {@code persistence.<sourceSet>.ddl} block has been evaluated.
     * </p>
     *
     * @param project                       The target Gradle project.
     * @param sourceSet                     The Java source set being configured.
     * @param extension                     The persistence extension holding the {@code ddl} configuration.
     * @param discoveredClassesProvider     Lazy provider emitting discovered JPA entity class names.
     * @param jarFileConfigProvider         Lazy provider for the jar-file dependency configuration.
     * @param persistenceToolsFilesProvider Lazy provider emitting the resolved Persistence Tools classpath.
     * @since 1.10.0
     */
    private static void configureGeneratePersistenceDDLTask(
        Project project,
        SourceSet sourceSet,
        PersistenceExtension extension,
        Provider<List<String>> discoveredClassesProvider,
        Provider<Configuration> jarFileConfigProvider,
        Provider<Configuration> persistenceToolsFilesProvider
    ) {
        String aggregatorTaskName = sourceSet.getTaskName('generate', 'PersistenceDDL')

        // Establish default root output folder: build/generated/ddl/<sourceSet>
        def defaultOutputDir = project.layout.buildDirectory.dir("generated/ddl/${sourceSet.name}")
        extension.ddl.outputDir.convention(defaultOutputDir)

        def dialectsProp = extension.ddl.dialects
        def registeredSpecs = extension.ddl.actions.registeredSpecs

        // 1. Register the top-level lifecycle aggregator task upfront so it is always visible
        //    in './gradlew tasks' and can be wired into custom build pipelines before afterEvaluate.
        def aggregatorProvider = project.tasks.register(aggregatorTaskName) { task ->
            task.group = 'jakarta persistence'
            task.description = "Generates offline SQL DDL scripts across all configured dialects and actions for '${sourceSet.name}'."

            // Skip aggregator execution cleanly when no dialects, actions, or entities exist
            task.onlyIf {
                !dialectsProp.getOrElse([] as Set).isEmpty() &&
                !registeredSpecs.isEmpty() &&
                !discoveredClassesProvider.getOrElse([]).isEmpty()
            }
        }

        // 2. Defer per-dialect / per-action subtask creation until afterEvaluate so all user
        //    DSL declarations inside persistence.<sourceSet>.ddl { dialects = ...; actions { ... } } are populated.
        project.afterEvaluate {
            Set<String> configuredDialects = dialectsProp.getOrElse([] as Set<String>)
            Map<String, DDLActionSpec> actionSpecs = extension.ddl.actions.registeredSpecs

            // Short-circuit task registration if the user did not configure both dialects and actions
            if (configuredDialects.isEmpty() || actionSpecs.isEmpty()) {
                return
            }

            configuredDialects.each { String dialectToken ->
                // Derive clean PascalCase task segment (e.g., 'postgres' -> 'Postgres') and
                // lowercase folder name (e.g., 'postgres' or 'PostgreSQLDialect' -> 'postgresqldialect').
                String dialectTaskSegment = toTaskSegment(dialectToken)
                String dialectFolder = dialectToken.contains('.')
                    ? dialectToken.substring(dialectToken.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)
                    : dialectToken.toLowerCase(Locale.ROOT)

                actionSpecs.each { String actionKey, DDLActionSpec actionSpec ->
                    // Map action enum to task name segment: CREATE -> 'Create', DROP -> 'Drop', BOTH -> 'DropAndCreate'
                    String actionTaskSegment = toActionTaskSegment(actionSpec.exportAction)
                    String subTaskName = sourceSet.getTaskName('generate', "${dialectTaskSegment}${actionTaskSegment}PersistenceDDL")

                    // Build the Configuration Cache-safe output file path:
                    // <outputDir>/<dialectFolder>/[<baseDir>/]<fileName>
                    // Note: Mapping directly off fileNameProp avoids capturing Project in a closure.
                    def baseDirProp = extension.ddl.baseDir
                    def fileNameProp = actionSpec.fileName
                    def relativeFilePathProvider = fileNameProp.map { String fileName ->
                        def subDir = baseDirProp.orNull?.trim()
                        def relativeFilePath = subDir ? "${dialectFolder}/${subDir}/${fileName}" : "${dialectFolder}/${fileName}"
                        return relativeFilePath
                    }
                    def outputFileProvider = extension.ddl.outputDir.file(relativeFilePathProvider)

                    // Merge provider settings in strict precedence order:
                    // 1. Inferred 'hibernate.dialect' from the target dialect token
                    // 2. Global settings from persistence.<sourceSet>.ddl.settings
                    // 3. Per-action overrides from persistence.<sourceSet>.ddl.actions.<action>.settings
                    def versionProp = extension.version
                    def globalSettingsProp = extension.ddl.settings
                    def actionSettingsProp = actionSpec.settings
                    def mergedSettingsProvider = versionProp.zip(globalSettingsProp) { activeVersion, globalMap ->
                        Map<String, Object> base = new LinkedHashMap<>()

                        // 1. Disable live JDBC metadata probing by default for offline DDL export
                        String jdbcMetadataKey = isLegacyJpaVersion(activeVersion)
                            ? 'hibernate.temp.use_jdbc_metadata_defaults'
                            : 'hibernate.boot.allow_jdbc_metadata_access'
                        base.put(jdbcMetadataKey, 'false')

                        // 2. Resolve shorthand vendor aliases (e.g., 'postgres' -> 'org.hibernate.dialect.PostgreSQLDialect')
                        //    while preserving explicit custom dialect FQCNs verbatim.
                        String resolvedDialect = resolveHibernateDialectClass(dialectToken, activeVersion)
                        base.put('hibernate.dialect', resolvedDialect)

                        // 3. Apply global DDL settings (can override defaults above)
                        base.putAll(globalMap)
                        return base
                    }.zip(actionSettingsProp) { combined, actionMap ->
                        // 4. Apply per-action overrides
                        combined.putAll(actionMap)
                        return combined
                    }

                    // 3. Register the dedicated cacheable subtask for this (dialect, action) pair
                    def subTaskProvider = project.tasks.register(subTaskName, GeneratePersistenceDDL) { task ->
                        task.group = 'jakarta persistence'
                        task.description = "Generates ${actionKey} SQL DDL script for dialect '${dialectToken}' (${sourceSet.name})."

                        task.onlyIf {
                            !discoveredClassesProvider.getOrElse([]).isEmpty()
                        }

                        // Ensure compiled (and enhanced/woven) entity classes exist before SchemaExporter loads them
                        task.dependsOn(sourceSet.classesTaskName)

                        task.jpaVersion.set(extension.version)
                        task.action.set(actionSpec.exportAction)
                        task.discoveredEntityClasses.set(discoveredClassesProvider)
                        task.settings.set(mergedSettingsProvider)
                        task.classesDir.set(sourceSet.java.destinationDirectory)
                        task.outputFile.set(outputFileProvider)

                        // Provide compiled entity classes, compileOnly/runtime dependencies, and Persistence Tools SPI
                        task.classpath.from(sourceSet.output.classesDirs)
                        task.classpath.from(project.configurations.named(sourceSet.compileClasspathConfigurationName))
                        task.classpath.from(project.configurations.named(sourceSet.runtimeClasspathConfigurationName))
                        task.classpath.from(persistenceToolsFilesProvider)

                        task.jarFiles.from(jarFileConfigProvider)
                    }

                    // 4. Wire the subtask into the lifecycle aggregator task
                    aggregatorProvider.configure { agg ->
                        agg.dependsOn(subTaskProvider)
                    }
                }
            }
        }
    }

    /**
     * Registers and configures the {@link LintEntityModel} task for a specific source set.
     * <p>
     * Audits compiled entity classes for mapping and performance anti-patterns using
     * worker-isolated {@link persistence.tools.EntityModelLinter} execution, outputs a JSON
     * diagnostic report, and attaches the task to Gradle's {@code check} lifecycle.
     * </p>
     *
     * @param project                       The Gradle project being configured.
     * @param sourceSet                     The source set whose entities are being linted.
     * @param extension                     The persistence extension associated with the source set.
     * @param discoveredClassesProvider     Lazy provider emitting discovered JPA entity class names.
     * @param persistenceToolsFilesProvider Lazy provider emitting the resolved Persistence Tools classpath.
     * @since 1.10.0
     */
    private static void configureLintEntityModelTask(
        Project project,
        SourceSet sourceSet,
        PersistenceExtension extension,
        Provider<List<String>> discoveredClassesProvider,
        Provider<Configuration> persistenceToolsFilesProvider
    ) {
        String taskName = sourceSet.getTaskName('lint', 'EntityModel')

        def linterEnabled = extension.linter.enabled

        project.tasks.register(taskName, LintEntityModel) { task ->
            task.group = LifecycleBasePlugin.VERIFICATION_GROUP
            task.description = "Audits compiled JPA entities for structural and mapping anti-patterns in '${sourceSet.name}'."

            task.onlyIf {
                linterEnabled.getOrElse(true) && !discoveredClassesProvider.getOrElse([]).isEmpty()
            }

            task.dependsOn(sourceSet.classesTaskName)

            task.jpaVersion.set(extension.version)
            task.failOnError.set(extension.linter.failOnError)
            task.ignoreWarnings.set(extension.linter.ignoreWarnings)
            task.severityOverrides.set(extension.linter.severityOverrides)
            task.includedRules.set(extension.linter.includedRules)
            task.excludedRules.set(extension.linter.excludedRules)
            task.discoveredEntityClasses.set(discoveredClassesProvider)
            task.settings.set(extension.linter.settings)
            task.classesDir.set(sourceSet.java.destinationDirectory)
            task.lintReportFile.set(project.layout.buildDirectory.file("reports/persistence/${taskName}-report.json"))
            task.sarifReportFile.set(project.layout.buildDirectory.file("reports/persistence/${taskName}.sarif".toString()))
            task.sourceUris.set(lintSourceUris(project, sourceSet))

            task.classpath.from(sourceSet.output.classesDirs)
            task.classpath.from(project.configurations.named(sourceSet.compileClasspathConfigurationName))
            task.classpath.from(project.configurations.named(sourceSet.runtimeClasspathConfigurationName))
            task.classpath.from(persistenceToolsFilesProvider)
        }

        // Hook into Gradle's standard check lifecycle alongside lintNamedQueries
        project.tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) { checkTask ->
            checkTask.dependsOn(taskName)
        }
    }

    /**
     * Resolves the required persistence tools implementation JARs for the given JPA
     * specification version by reading the tools version from the embedded
     * {@code persistence-plugin-info.properties} resource and constructing a
     * detached dependency configuration against Maven coordinates.
     * <p>
     * The JPA version drives artefact selection: legacy versions (prior to 3.0) resolve
     * {@code hibernate-persistence-tools}, while 3.0 and later resolve
     * {@code hibernate-orm-persistence-tools}, alongside the H2 database driver.
     * The tools version itself is read from the {@code persistence-tools.version} property
     * baked into the plugin JAR at build time.
     * </p>
     *
     * @param project    The Gradle project used to create the detached configuration.
     * @param jpaVersion The active JPA specification version string
     *                   (e.g.&nbsp;{@code "2.2"} or {@code "3.1"}).
     * @return A {@link Configuration} containing the resolved persistence
     *         tools provider JAR and its transitive dependencies.
     *
     * @since 1.8.0
     */
    static Configuration resolvePersistenceToolsFiles(Project project, String jpaVersion) {
        def isLegacy = isLegacyJpaVersion(jpaVersion)
        def providerArtifact = isLegacy ? "hibernate-persistence-tools" : "hibernate-orm-persistence-tools"

        // Resolution priority:
        // 1. Gradle property (-Pjpersist.tools.version=... or gradle.properties)
        // 2. JVM system property (-Djpersist.tools.version=...)
        // 3. Embedded persistence-plugin-info.properties baked into the plugin JAR
        def toolsVersion = project.providers.gradleProperty("jpersist.persistence.tools.version")
            .orElse(project.providers.systemProperty("jpersist.persistence.tools.version"))
            .orElse(project.providers.provider {
                def props = new Properties()
                def resourceStream = JakartaPersistencePlugin.class.classLoader.getResourceAsStream("persistence-plugin-info.properties")
                if (resourceStream == null) {
                    throw new IllegalStateException("Embedded resource 'persistence-plugin-info.properties' could not be found in plugin classpath.")
                }
                resourceStream.withCloseable { props.load(it) }
                def resolvedVersion = props.getProperty("persistence-tools.version")
                if (resolvedVersion == null || resolvedVersion.trim().isEmpty()) {
                    throw new IllegalStateException("Property 'persistence-tools.version' is missing or empty in 'persistence-plugin-info.properties'.")
                }
                return resolvedVersion.trim()
            })

        return project.configurations.detachedConfiguration(
            project.dependencies.platform("io.github.jpersist.tools:persistence-tools-bom:${toolsVersion.get()}"),
            project.dependencies.create("io.github.jpersist.tools:${providerArtifact}"),
            project.dependencies.create("com.h2database:h2:2.2.224")
        )
    }

    /**
     * Parses the source {@code persistence.xml} (if it exists) and automatically
     * pre-populates the {@link PersistenceExtension#getPersistenceUnits() persistenceUnits}
     * container with the {@code <persistence-unit>} names found inside.
     * <p>
     * This allows users to configure (e.g.&nbsp;enable/disable, override properties)
     * persistence units that are already declared in their template descriptor
     * without having to re-declare them in the build script. A non-validating,
     * namespace-unaware parse is used so that temporarily malformed XML does not
     * break Gradle configuration sync.
     * </p>
     *
     * @param project   The Gradle project used to resolve the source file path.
     * @param sourceSet The source set whose resources directory is inspected.
     * @param extension The persistence extension whose unit container is populated.
     */
    private static void autoRegisterExistingUnits(Project project, SourceSet sourceSet, PersistenceExtension extension) {
        def sourceFile = project.file("src/${sourceSet.name}/resources/META-INF/persistence.xml")

        if (sourceFile.exists()) {
            try {
                // Defensive, non-validating parse just to extract the names block during configuration phase
                def xmlParser = new XmlParser(false, false)
                def rootNode = xmlParser.parse(sourceFile)

                // Extract the root version attribute from the <persistence> tag
                String xmlVersionAttr = (String) rootNode.attribute("version")
                if (xmlVersionAttr && !xmlVersionAttr.trim().isEmpty()) {
                    // Update the extension's version convention to match the physical XML version seamlessly
                    extension.version.convention(xmlVersionAttr.trim())
                }

                // Process the unit elements as before
                List<?> unitNodes = (List<?>) rootNode.get("persistence-unit")
                unitNodes.each { Object unitObj ->
                    String unitName = (String) ((Node) unitObj).attribute("name")
                    if (unitName && !unitName.trim().isEmpty()) {
                        // Automatically register the unit in the extension container if it isn't already there
                        extension.persistenceUnits.maybeCreate(unitName)
                    }
                }
            } catch (Exception ignored) {
                // Fail-safe skip to avoid crashing Gradle configuration sync if the user's working XML is temporarily malformed
            }
        }
    }

    /**
     * Scans the physical Java source directories of a source set (excluding build output folders)
     * and returns sorted, fully qualified class names annotated with JPA persistence annotations.
     * <p>
     * Parses Java source files for {@code @Entity}, {@code @Embeddable}, {@code @MappedSuperclass},
     * and {@code @Converter} annotations matching either the {@code jakarta.persistence} or
     * {@code javax.persistence} namespace depending on the configured version.
     * </p>
     *
     * @param sourceFiles     The filtered tree of Java source files to scan.
     * @param namespacePrefix The persistence namespace prefix ({@code "jakarta"} or {@code "javax"}).
     * @return A list of unique, sorted fully qualified class names of discovered JPA entities.
     * @since 1.9.0
     */
    private static List<String> discoverJpaClassesFromSources(FileTree sourceFiles, String namespacePrefix) {
        Set<String> targetSimpleAnnotations = ['Entity', 'Embeddable', 'MappedSuperclass', 'Converter'] as Set<String>
        Set<String> discoveredClasses = new TreeSet<>()

        // Strip block comments /* ... */ and line comments // ... before matching
        def commentPattern = ~/(?s)\/\*.*?\*\/|\/\/[^\r\n]*/
        def packagePattern = ~/^\s*package\s+([\w.]+)\s*;/
        def importPattern = ~/^\s*import\s+([\w.*]+)\s*;/
        def typePattern = ~/(?:public|protected|private|abstract|final|sealed|non-sealed|\s)*\b(?:class|record)\s+([A-Za-z_$][\w$]*)/

        sourceFiles.each { File file ->
            if (!file.name.endsWith('.java')) return

            String cleanSource = file.getText('UTF-8').replaceAll(commentPattern, ' ')

            // Check quick annotation presence first
            boolean hasCandidateAnnotation = targetSimpleAnnotations.any { ann ->
                cleanSource.contains("@${ann}") || cleanSource.contains("@${namespacePrefix}.persistence.${ann}")
            }
            if (!hasCandidateAnnotation) return

            // Verify import or FQN matches the target JPA namespace (jakarta.persistence vs javax.persistence)
            boolean importsTargetNamespace = false
            String packageName = ""

            cleanSource.eachLine { String line ->
                def pkgMatcher = (line =~ packagePattern)
                if (pkgMatcher.find()) {
                    packageName = pkgMatcher.group(1)
                }
                def impMatcher = (line =~ importPattern)
                if (impMatcher.find()) {
                    String imp = impMatcher.group(1)
                    if (imp == "${namespacePrefix}.persistence.*" ||
                        targetSimpleAnnotations.any { ann -> imp == "${namespacePrefix}.persistence.${ann}" }) {
                        importsTargetNamespace = true
                    }
                }
            }

            boolean usesFqn = targetSimpleAnnotations.any { ann ->
                cleanSource.contains("@${namespacePrefix}.persistence.${ann}")
            }

            if (importsTargetNamespace || usesFqn) {
                def typeMatcher = (cleanSource =~ typePattern)
                if (typeMatcher.find()) {
                    String simpleClassName = typeMatcher.group(1)
                    String fqcn = packageName.isEmpty() ? simpleClassName : "${packageName}.${simpleClassName}"
                    discoveredClasses.add(fqcn)
                }
            }
        }

        return new ArrayList<>(discoveredClasses)
    }

    /**
     * Scans all resolved {@code .jar} archives in the given file set via ASM bytecode
     * inspection and returns sorted, unique fully qualified class names annotated with
     * JPA managed-type annotations ({@code @Entity}, {@code @Embeddable},
     * {@code @MappedSuperclass}, {@code @Converter}) matching the active JPA namespace.
     *
     * @param jarFiles        The set of resolved {@code jarFile} archive files to inspect.
     * @param namespacePrefix The persistence namespace prefix ({@code "jakarta"} or {@code "javax"}).
     * @return A sorted list of discovered external JPA managed class names.
     * @since 1.11.0
     */
    static List<String> discoverJpaClassesFromJars(Set<File> jarFiles, String namespacePrefix) {
        if (jarFiles == null || jarFiles.isEmpty()) {
            return []
        }

        Set<String> targetDescriptors = [
            "L${namespacePrefix}/persistence/Entity;",
            "L${namespacePrefix}/persistence/Embeddable;",
            "L${namespacePrefix}/persistence/MappedSuperclass;",
            "L${namespacePrefix}/persistence/Converter;"
        ].collect { it.toString() } as Set<String>

        Set<String> discovered = new TreeSet<>()
        jarFiles.each { File file ->
            if (file.isFile() && file.name.endsWith('.jar')) {
                new JarFile(file).withCloseable { JarFile jar ->
                    jar.stream().forEach { JarEntry entry ->
                        if (!entry.directory && entry.name.endsWith('.class') && entry.name != 'module-info.class') {
                            jar.getInputStream(entry).withCloseable { InputStream is ->
                                inspectClassBytecode(is, targetDescriptors, discovered)
                            }
                        }
                    }
                }
            }
        }
        return new ArrayList<>(discovered)
    }

    /**
     * Inspects a single compiled {@code .class} stream via ASM and adds its fully
     * qualified class name to {@code discovered} if any class-level annotation matches
     * {@code targetDescriptors}.
     *
     * @param is                The input stream of the {@code .class} bytecode entry.
     * @param targetDescriptors The set of JVM type descriptors for target JPA annotations.
     * @param discovered        The mutable target set accumulating discovered class names.
     */
    private static void inspectClassBytecode(InputStream is, Set<String> targetDescriptors, Set<String> discovered) {
        ClassReader reader = new ClassReader(is)
        String binaryName = reader.className
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                if (targetDescriptors.contains(desc)) {
                    discovered.add(Type.getObjectType(binaryName).className)
                }
                return null
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES)
    }

    /**
     * Resolves the first-level JAR file dependency names from the given
     * configuration, applying custom location overrides from both the
     * {@link #JAR_LOCATION_ATTRIBUTE} variant attribute and the per-unit
     * {@link persist.jakarta.gradle.extension.PersistenceUnitExtension#getJarFileMappings() jarFileMappings} DSL map.
     *
     * @param jarFileConfig The jar-file dependency configuration.
     * @param processTask   The descriptor processor task carrying unit configurations.
     * @return A list of resolved JAR file name strings (possibly with custom path prefixes).
     */
    private static List<String> resolveFirstLevelJarFileNames(Configuration jarFileConfig,
                                                              ProcessPersistenceDescriptor processTask) {
        if (jarFileConfig.isEmpty()) return []

        // 1. Build a robust path map using the unified component selection graph
        Map<String, String> dependencyLocationOverrides = [:]

        // ResolutionResult captures both Project and Module attributes accurately
        jarFileConfig.incoming.resolutionResult.allDependencies.each { depResult ->
            if (depResult instanceof DependencyResult) {
                def requested = depResult.requested

                // Extract the attribute directly from the requested builder notation metadata
                String declaredLocation = requested.attributes.getAttribute(JAR_LOCATION_ATTRIBUTE)

                if (declaredLocation) {
                    if (requested instanceof ProjectComponentSelector) {
                        // Extract via requested.projectPath and strip the leading colons to get the pure module name
                        String path = requested.projectPath
                        String cleanProjectName = path.contains(':') ? path.substring(path.lastIndexOf(':') + 1) : path
                        dependencyLocationOverrides.put(cleanProjectName, declaredLocation)
                    } else if (requested instanceof ModuleComponentSelector) {
                        // Key format for external groups: "group:name"
                        String artifactId = "${requested.group}:${requested.module}"
                        dependencyLocationOverrides.put(artifactId, declaredLocation)
                    }
                }
            }
        }

        // Aggregate unique mappings across all active persistence units configured for the task
        Map<String, String> customJarFileMappings = [:]
        processTask.units.get().each { unit ->
            customJarFileMappings.putAll(unit.jarFileMappings.getOrElse([:]))
        }

        // 2. Loop over resolved artifacts and apply matching path configurations
        jarFileConfig.resolvedConfiguration.firstLevelModuleDependencies.collectMany { dep ->
            dep.moduleArtifacts.collect { artifact ->
                String jarName = artifact.file.name

                // Determine the clean project path coordinate if it is a local module dependency
                String projectPath = artifact.id.componentIdentifier instanceof ProjectComponentIdentifier
                    ? ((ProjectComponentIdentifier) artifact.id.componentIdentifier).projectPath
                    : null

                // 1. HIGHEST PRIORITY: Check for a direct explicit mapping override in the new DSL map
                String directOverride = customJarFileMappings.get(projectPath)
                    ?: customJarFileMappings.get("${dep.moduleGroup}:${dep.moduleName}")

                if (directOverride) {
                    return directOverride
                }

                // 2. FALLBACK: Use standard Namespaced Location Attribute routing from v1.4.1
                // Match using full coordinate string first, then fall back to the simple submodule name
                String customLocation = dependencyLocationOverrides.get("${dep.moduleGroup}:${dep.moduleName}")
                    ?: dependencyLocationOverrides.get(dep.moduleName)

                if (customLocation && !customLocation.trim().isEmpty()) {
                    // Normalize trailing slashes elegantly
                    String cleanLocation = customLocation.endsWith('/') ? customLocation : "${customLocation}/"
                    return "${cleanLocation}${jarName}"
                }

                return jarName // Default fallback path if no layout attribute was specified
            }
        }
    }

    /**
     * Makes each of the named configurations extend from the given parent
     * configuration, so that dependency constraints declared in the parent
     * propagate automatically.
     * <p>
     * Only configurations that are actually registered in the project are
     * matched, making this safe to call with names that may not yet exist
     * (e.g.&nbsp;{@code api} before the {@code java-library} plugin is applied).
     * </p>
     *
     * @param project The Gradle project whose configurations are extended.
     * @param parent  A lazy provider for the parent configuration.
     * @param names   The names of the configurations to extend.
     */
    private static void extendProjectConfigurations(Project project, Provider<Configuration> parent, String... names) {
        Set<String> targetConfigNames = names as Set
        // Safely match only the configurations that are actually registered
        project.configurations.matching { config ->
            targetConfigNames.contains(config.name)
        }.configureEach { config ->
            config.extendsFrom(parent.get())
        }
    }

    /**
     * Returns {@code true} if the given JPA version string designates a legacy
     * (pre-Jakarta) specification version, i.e.&nbsp;one of {@code 2.0}, {@code 2.1},
     * or {@code 2.2}.
     *
     * @param version the JPA specification version to check.
     * @return {@code true} when the version is a legacy {@code javax.persistence} version.
     *
     * @since 1.5.3
     */
    static boolean isLegacyJpaVersion(String version) {
        return LEGACY_JPA_VERSIONS.contains(version)
    }

    /**
     * Map of shorthand dialect alias names to fully-qualified Hibernate 6 dialect class names.
     */
    private static final Map<String, String> HIBERNATE_6_DIALECT_ALIASES = [
        postgres  : 'org.hibernate.dialect.PostgreSQLDialect',
        postgresql: 'org.hibernate.dialect.PostgreSQLDialect',
        oracle    : 'org.hibernate.dialect.OracleDialect',
        h2        : 'org.hibernate.dialect.H2Dialect',
        mysql     : 'org.hibernate.dialect.MySQLDialect',
        mariadb   : 'org.hibernate.dialect.MariaDBDialect',
        sqlserver : 'org.hibernate.dialect.SQLServerDialect',
        db2       : 'org.hibernate.dialect.DB2Dialect',
        hsqldb    : 'org.hibernate.dialect.HSQLDialect',
        derby     : 'org.hibernate.dialect.DerbyDialect'
    ]

    /**
     * Map of shorthand dialect alias names to fully-qualified Hibernate 5 legacy dialect class names.
     */
    private static final Map<String, String> HIBERNATE_5_DIALECT_ALIASES = [
        postgres  : 'org.hibernate.dialect.PostgreSQL10Dialect',
        postgresql: 'org.hibernate.dialect.PostgreSQL10Dialect',
        oracle    : 'org.hibernate.dialect.Oracle12cDialect',
        h2        : 'org.hibernate.dialect.H2Dialect',
        mysql     : 'org.hibernate.dialect.MySQL8Dialect',
        mariadb   : 'org.hibernate.dialect.MariaDB103Dialect',
        sqlserver : 'org.hibernate.dialect.SQLServer2012Dialect',
        db2       : 'org.hibernate.dialect.DB2Dialect',
        hsqldb    : 'org.hibernate.dialect.HSQLDialect',
        derby     : 'org.hibernate.dialect.DerbyTenSevenDialect'
    ]

    /**
     * Resolves a shorthand dialect token or custom dialect class name against the active JPA version's
     * dialect alias mapping table.
     *
     * @param dialectToken The user-supplied dialect token or alias.
     * @param jpaVersion   The active JPA specification version string.
     * @return The resolved fully-qualified Hibernate dialect class name.
     */
    private static String resolveHibernateDialectClass(String dialectToken, String jpaVersion) {
        String trimmed = dialectToken.trim()
        if (trimmed.contains('.')) {
            return trimmed
        }
        def aliases = isLegacyJpaVersion(jpaVersion) ? HIBERNATE_5_DIALECT_ALIASES : HIBERNATE_6_DIALECT_ALIASES
        return aliases.get(trimmed.toLowerCase(Locale.ROOT), trimmed)
    }

    /**
     * Converts a dialect name token or class name into a sanitized PascalCase segment suitable
     * for inclusion in a Gradle task name.
     *
     * @param token The dialect string token.
     * @return The formatted PascalCase task name segment.
     */
    private static String toTaskSegment(String token) {
        String simple = token.contains('.') ? token.substring(token.lastIndexOf('.') + 1) : token
        return simple.split(/[^A-Za-z0-9]+/)
            .findAll { !it.isEmpty() }
            .collect { it.capitalize() }
            .join('')
    }

    /**
     * Converts a schema export action enum value into a PascalCase task name segment.
     *
     * @param action The schema export action enum value.
     * @return The formatted action task name segment (e.g., {@code "Create"}, {@code "Drop"}, or {@code "DropAndCreate"}).
     */
    private static String toActionTaskSegment(SchemaExporter.Action action) {
        switch (action) {
            case SchemaExporter.Action.CREATE: return 'Create'
            case SchemaExporter.Action.DROP:   return 'Drop'
            case SchemaExporter.Action.BOTH:   return 'DropAndCreate'
        }
        return action.name().capitalize()
    }

}
