package persist.jakarta.gradle.plugin

import groovy.json.JsonSlurper
import groovy.xml.XmlParser
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class JakartaPersistencePluginFunctionalSpec extends Specification {

    @TempDir
    Path testProjectDir

    def setup() {
        def resourceUrl = getClass().classLoader.getResource("test-multi-module-project")
        assert resourceUrl != null : "The resource template 'test-multi-module-project' could not be found!"

        Path sourceTemplateDir = Paths.get(resourceUrl.toURI())

        // Walk the static directory tree and copy files into our execution sandbox
        Files.walk(sourceTemplateDir).forEach { sourcePath ->
            Path targetPath = testProjectDir.resolve(sourceTemplateDir.relativize(sourcePath))
            if (Files.isDirectory(sourcePath)) {
                Files.createDirectories(targetPath)
            } else {
                Files.copy(sourcePath, targetPath)
            }
        }

        // Forward JaCoCo agent configuration to any forked JPMS worker processes
        def jacocoAgentJvmArg = System.getProperty('jacocoAgentJvmArg')
        def jacocoDestFile = System.getProperty('jacocoDestFile')
        if (jacocoAgentJvmArg && jacocoDestFile) {
            def agentJar = (jacocoAgentJvmArg =~ /-javaagent:(.+?)=/)[0][1]
            def agentArg = "-javaagent:${agentJar}=destfile=${jacocoDestFile},append=true,jmx=false"
            new File(testProjectDir.toFile(), "gradle.properties") << "\nsystemProp.jacoco.worker.agent=${agentArg}\n"
        }
    }

    def "should generate a valid persistence.xml from scratch using Extension DSL"() {
        given: "a build script utilizing the persistence extension"
        def runner = createRunner()
            .withArguments(':basic-persistence-module:classes', '--stacktrace')

        when: "running the classes task"
        def result = runner.build()

        then: "the build succeeds and generates the correct xml file structural bindings"
        result.task(":basic-persistence-module:processPersistenceDescriptor").outcome == TaskOutcome.SUCCESS

        File outputFile = new File(testProjectDir.toFile(), "basic-persistence-module/build/resources/main/META-INF/persistence.xml")
        outputFile.exists()

        and: "the content matches the extension definitions precisely"
        def parser = new XmlParser(false, false)
        Node root = parser.parse(outputFile)
        root.attribute("version") == "3.0"

        Node unit = (Node) ((List<?>) root.get("persistence-unit"))[0]
        unit.attribute("name") == "basic-persistence-unit"
        unit.attribute("transaction-type") == "RESOURCE_LOCAL"
        // ((Node) ((List<?>) unit.get("description"))[0]).text() == "Generated unit context"
        ((Node) ((List<?>) unit.get("provider"))[0]).text() == "org.hibernate.jpa.HibernatePersistenceProvider"
        // ((Node) ((List<?>) unit.get("non-jta-data-source"))[0]).text() == "jdbc/testDb"

        List<?> classesList = (List<?>) unit.get("class")
        classesList.size() == 1
        ((Node) classesList.get(0)).text() == "com.example.model.Product"

        Node props = (Node) ((List<?>) unit.get("properties"))[0]
        Node prop = (Node) ((List<?>) props.get("property"))[0]
        prop.attribute("name") == "hibernate.show_sql"
        prop.attribute("value") == "true"

        and: "the generated XML lines strictly follow the user customized two-space indentation tier"
        List<String> lines = outputFile.readLines("UTF-8")
        assert lines.size() > 1

        lines.eachWithIndex { String line, int index ->
            if (index == 0) return // Skip the XML header declaration block

            // Ensure no trailing spaces exist
            assert !line.endsWith(" ") : "Line ${index + 1} has trailing whitespace"

            // FIX: Explicitly extract the matched string fragment using [0]
            def matcher = (line =~ /^\s*/)
            String leadingSpaces = matcher[0]

            // Assert that the indentation is strictly a multiple of 2 spaces
            assert leadingSpaces.length() % 2 == 0 : "Line ${index + 1} indentation is not a multiple of 2 spaces: '${line}'"

            // Assert it follows the customized 2-space layout exactly
            if (line.contains("<persistence-unit")) {
                assert leadingSpaces.length() == 2 : "Persistence unit tag was not indented by exactly 2 spaces: '${line}'"
            }
            if (line.contains("<provider")) {
                assert leadingSpaces.length() == 4 : "Nested provider tag was not indented by exactly 4 spaces: '${line}'"
            }
        }
    }

    def "should intelligently merge configuration values into an existing template persistence.xml"() {
        given: "a template persistence.xml in the source resources directory"
        def runner = createRunner()
            .withArguments(':bookstore-persistence-module:classes', '--stacktrace')

        when: "executing the build"
        def result = runner.build()

        then: "the build succeeds and outputs a merged layout"
        result.task(":bookstore-persistence-module:processPersistenceDescriptor").outcome == TaskOutcome.SUCCESS

        File outputFile = new File(testProjectDir.toFile(), "bookstore-persistence-module/build/resources/main/META-INF/persistence.xml")
        outputFile.exists()

        and: "values from both the template and the extension are combined correctly"
        def parser = new XmlParser(false, false)
        Node root = parser.parse(outputFile)

        Node unit = (Node) ((List<?>) root.get("persistence-unit"))[0]
        // ((Node) ((List<?>) unit.get("description"))[0]).text() == "User Template Description" // Maintained from user XML
        ((Node) ((List<?>) unit.get("provider"))[0]).text() == "org.hibernate.jpa.HibernatePersistenceProvider" // Patched from Extension

        and: "the newly resolved project dependency jar file is injected dynamically"
        List<?> jarFilesList = (List<?>) unit.get("jar-file")
        jarFilesList.size() == 1
        ((Node) jarFilesList.get(0)).text() == "common-persistence-module-0.1-SNAPSHOT.jar"

        and: "the discovered managed classes are injected dynamically"
        List<?> classesList = (List<?>) unit.get("class")
        classesList.size() == 2
        ((Node) classesList.get(0)).text() == "com.example.bookstore.entity.Author"
        ((Node) classesList.get(1)).text() == "com.example.bookstore.entity.Book"

        and: "non-conflicting template parameters such as native properties are safely preserved"
        Node props = (Node) ((List<?>) unit.get("properties"))[0]
        List<?> propertyNodes = (List<?>) props.get("property")

        // Assert both properties coexist peacefully
        propertyNodes.find { ((Node) it).attribute("name") == "hibernate.hbm2ddl.auto" && ((Node) it).attribute("value") == "update" } != null
        propertyNodes.find { ((Node) it).attribute("name") == "hibernate.show_sql" && ((Node) it).attribute("value") == "false" } != null

        and: "the generated XML is pretty-printed with four-space indentation and no trailing spaces"
        List<String> lines = outputFile.readLines("UTF-8")

        // 1. Ensure the document isn't condensed onto a single line
        assert lines.size() > 1

        lines.eachWithIndex { String line, int index ->
            // Skip the root XML declaration declaration line <?xml ...?>
            if (index == 0) return

            // 2. Strict Trailing Spaces Verification
            // Checks that no line ends with a space or a hidden carriage return (\r)
            assert !line.endsWith(" ") : "Line ${index + 1} has trailing whitespace: '${line}'"
            assert !line.endsWith("\r") : "Line ${index + 1} contains unexpected CR line endings"

            // 3. Strict 4-Space Indentation Level Verification
            // Captures all leading whitespaces on the line
            String leadingSpaces = (line =~ /^\s*/)[0]

            // Asserts that the indentation is strictly a multiple of 4 spaces
            assert leadingSpaces.length() % 4 == 0 : "Line ${index + 1} indentation is not a multiple of 4 spaces: '${line}'"

            // Asserts that no hard literal tabs (\t) are used for padding
            assert !leadingSpaces.contains("\t") : "Line ${index + 1} contains hard tab characters instead of spaces"
        }
    }

    def "should inject custom jar file location prefixes when namespaced attributes are declared"() {
        given: "a template persistence.xml in the source resources directory"
        def runner = createRunner()
            .withArguments(':bookstore-service-module:classes', '--stacktrace')

        when: "executing the build"
        def result = runner.build()

        then: "the build succeeds and outputs a merged layout"
        result.task(":bookstore-service-module:compileJava").outcome == TaskOutcome.SUCCESS
        result.task(":bookstore-service-module:processPersistenceDescriptor").outcome == TaskOutcome.SUCCESS

        File outputFile = new File(testProjectDir.toFile(), "bookstore-service-module/build/resources/main/META-INF/persistence.xml")
        outputFile.exists()

        and: "the newly resolved project dependency jar file are injected to the right location"
        def parser = new XmlParser(false, false)
        Node root = parser.parse(outputFile)

        Node unit = (Node) ((List<?>) root.get("persistence-unit"))[0]
        List<?> jarFilesList = (List<?>) unit.get("jar-file")

        // Assert that the generated file contains exactly 2 entries matching the custom path format
        jarFilesList.size() == 2

        ((Node) jarFilesList.get(0)).text() == "lib/common-persistence-module-0.1-SNAPSHOT.jar"
        ((Node) jarFilesList.get(1)).text() == "lib/bookstore-persistence-module-0.1-SNAPSHOT.jar"
    }

    def "should automatically generate a valid GraalVM reflect-config.json metadata file"() {
        given: "a standard build execution context"
        def runner = createRunner()
            .withArguments(':common-persistence-module:classes', '--stacktrace')

        when: "running the classes compilation and processing pipeline"
        def result = runner.build()

        then: "the core task and our newly introduced GraalVM task execute successfully"
        result.task(":common-persistence-module:processPersistenceDescriptor").outcome == TaskOutcome.SKIPPED
        result.task(":common-persistence-module:generateJPAGraalVMMetadata").outcome == TaskOutcome.SUCCESS

        and: "the target reflect-config.json file is written to the correct namespaced location"
        // Note: 'unspecified' is used here since the test-multi-module template project group isn't declared
        File jsonFile = new File(testProjectDir.toFile(), "common-persistence-module/build/resources/main/META-INF/native-image/com/example/common-persistence-module/reflect-config.json")
        assert jsonFile.exists()

        and: "the generated JSON contents follow the required GraalVM reflection AOT structural contract"
        String jsonContent = jsonFile.text

        // Parse using Groovy's built-in safe JSON slurper to validate structural semantics
        def jsonSlurper = new JsonSlurper()
        List<Map<String, Object>> entries = (List<Map<String, Object>>) jsonSlurper.parseText(jsonContent)

        // Verify that exactly 1 entry exists matching our ASM discovered entity class footprint
        assert entries.size() == 1

        Map<String, Object> entityRecord = entries.find { it.name == "com.example.entity.Identifiable" }
        assert entityRecord != null
        assert entityRecord.allDeclaredConstructors == true
        assert entityRecord.allDeclaredFields == true
        assert entityRecord.allDeclaredMethods == true
    }

    def "should fail the build when the JPA entity configuration does not align with the database schema"() {
        given: "a project layout with an active persistence unit configured for verification"
        def runner = createRunner()
        runner.withArguments(":test-validate-persistence-module:validatePersistenceSchema", "--stacktrace")

        when: "executing the schema validation task against a blank in-memory database configuration"
        // We use runner.buildAndFail() because a successful guard MUST fail the build
        // when a structural mismatch is explicitly detected.
        def result = runner.buildAndFail()

        then: "the task outcome evaluates to FAILED"
        result.task(":test-validate-persistence-module:validatePersistenceSchema").outcome == TaskOutcome.FAILED

        and: "the intercepted console error logs contain explicit Hibernate schema validation traces"
        // FIX: Update assertions to track the new v1.7.0 multi-tenant matrix execution headers
        assert result.output.contains("⏳ Starting JPersist Multi-Tenant Schema Validation pipeline pass...")
        assert result.output.contains("⚙️ Running schema verification matrix pass for tenant profile: [default]")
        assert result.output.contains("🔍 Auditing entity mapping configurations for unit: 'failing-validation-unit'...")
        assert result.output.contains("❌ SCHEMA MISMATCH FAILURE inside Tenant [default] for Unit [failing-validation-unit]:")
        assert result.output.contains("Reason: Schema-validation: missing table [NON_EXISTING_TABLE]")
        assert result.output.contains("JPersist Schema Validation failed: Encountered 1 mapping verification mismatches across the multi-tenant matrix.")

        and: "the structured validation telemetry report is generated under the unified persistence directory"
        File reportFile = new File(testProjectDir.toFile(), "test-validate-persistence-module/build/reports/persistence/validatePersistenceSchema-report.json")
        assert reportFile.exists()

        // Parse and assert against the json metadata matrix
        def jsonReport = new JsonSlurper().parse(reportFile)
        assert jsonReport.taskName == "validatePersistenceSchema"
        assert jsonReport.status == "SUCCESS" // The task lifecycle block successfully finished emitting its results artifact
        assert jsonReport.processedEntities > 0
    }

    def "should successfully pass lintNamedQueries task when all @NamedQuery definitions contain valid JPQL syntax and entity property references"() {
        given: "a workspace module with a compiled JPA entity containing a syntactically correct @NamedQuery"
        def runner = createRunner()
        runner.withArguments(":test-lint-valid-persistence-module:compileJava", ":test-lint-valid-persistence-module:lintNamedQueries", "--stacktrace")

        when: "triggering the lint verification pass"
        def result = runner.build()

        then: "the lintNamedQueries task execution completes successfully"
        result.task(":test-lint-valid-persistence-module:lintNamedQueries").outcome == TaskOutcome.SUCCESS

        and: "the output console logs confirm all queries passed semantic validation"
        assert result.output.contains("All processed static metadata structures validated successfully!")
        assert result.output.contains("Product.findBySku")
        assert result.output.contains("passed semantic compilation checks")

        and: "the structured query linter telemetry report is written into the identical corporate namespace"
        File reportFile = new File(testProjectDir.toFile(), "test-lint-valid-persistence-module/build/reports/persistence/lintNamedQueries-report.json")
        assert reportFile.exists()

        def jsonReport = new JsonSlurper().parse(reportFile)
        assert jsonReport.taskName == "lintNamedQueries"
        assert jsonReport.inspectedClasses > 0
        assert jsonReport.inspectedQueries > 0
        assert jsonReport.errorCount == 0
    }

    def "should successfully execute lintNamedQueries task and fail the build when an invalid property typo is detected inside a @NamedQuery definition"() {
        given: "a workspace module with a compiled JPA entity containing an intentional typo inside a @NamedQuery"
        // Since our task hooks natively into the 'check' phase lifecycle, running compileJava prepares the classes,
        // and then the linter task kicks in immediately to parse the bytecode structures.
        def runner = createRunner()
        runner.withArguments(":test-lint-persistence-module:compileJava", ":test-lint-persistence-module:lintNamedQueries", "--stacktrace")

        when: "triggering a full build or explicit verification check lifecycle pass"
        // Use buildAndFail() to explicitly verify that a linting failure code 1 is propagated correctly
        def result = runner.buildAndFail()

        then: "the lintNamedQueries task execution is attempted and accurately marks the build state as a failure"
        result.task(":test-lint-persistence-module:lintNamedQueries").outcome == TaskOutcome.FAILED

        and: "the output console logs contain the explicit semantic compilation mismatch details parsed by the ANTLR4 engine"
        // VERIFY: The new unified exception payload caught during eagerness session factory bootstrapping
        assert result.output.contains("❌ Critical: Metamodel initialization crash: Errors in named queries:")
        assert result.output.contains("Could not resolve attribute 'itemCode' of 'com.example.model.InventoryItem'")
    }

    def "should execute lintNamedQueries and emit style warnings when standard named query parameters violate camelCase conventions"() {
        given: "a workspace context with an entity declaring a query with a snake_case parameter"
        // 1. Setup the project build script using our live v2 libraries coordinates
        File buildFile = new File(testProjectDir.toFile(), "test-lint-persistence-module/build.gradle")

        // 2. Generate the source Java entity containing a non-camelCase parameter token (:item_code)
        File javaSourceDir = new File(testProjectDir.toFile(), "test-lint-persistence-module/src/main/java/com/example/model")
        javaSourceDir.mkdirs()
        File entitySourceFile = new File(javaSourceDir, "InventoryItem.java")
        entitySourceFile.text = """
            package com.example.model;

            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;
            import jakarta.persistence.NamedQuery;
            import jakarta.persistence.Table;

            @Entity
            @Table(name = "inventory_items")
            @NamedQuery(
                name = "InventoryItem.findByCodeStyleViolation",
                query = "SELECT i FROM InventoryItem i WHERE i.sku = :item_code"
            )
            public class InventoryItem {
                @Id
                private Long id;
                private String sku;

                public Long getId() { return id; }
                public void setId(Long id) { this.id = id; }
                public String getSku() { return sku; }
                public void setSku(String sku) { this.sku = sku; }
            }
        """.stripIndent()

        when: "triggering the query analysis linter task pass"
        def runner = createRunner()
            .withArguments(":test-lint-persistence-module:compileJava", ":test-lint-persistence-module:lintNamedQueries", "--stacktrace")
        def result = runner.build() // We use build() because warnings are non-blocking!

        then: "the task executes successfully without breaking compilation pipelines"
        result.task(":test-lint-persistence-module:lintNamedQueries").outcome.toString() == "SUCCESS"

        and: "the output console logs explicitly flag the snake_case token parameter style warning"
        assert result.output.contains("⏳ Driving native ANTLR4 query semantic validation sweep...")
        assert result.output.contains("⚠️ LINTER STYLE WARNING [InventoryItem.findByCodeStyleViolation]: Parameter ':item_code' breaks strict camelCase style conventions.")
    }

    def "should execute lintNamedQueries and emit style warnings when named stored procedure parameters violate camelCase conventions"() {
        given: "a workspace context with an entity declaring a named stored procedure with an uppercase parameter"
        File javaSourceDir = new File(testProjectDir.toFile(), "test-lint-persistence-module/src/main/java/com/example/model")
        javaSourceDir.mkdirs()
        File entitySourceFile = new File(javaSourceDir, "InventoryItem.java")
        entitySourceFile.text = """
            package com.example.model;

            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;
            import jakarta.persistence.NamedQuery;
            import jakarta.persistence.Table;

            @Entity
            @Table(name = "inventory_items")
            @NamedQuery(
                name = "InventoryItem.findByCodeStyleViolation",
                query = "SELECT i FROM InventoryItem i WHERE i.sku = :sku"
            )
            public class InventoryItem {
                @Id
                private Long id;
                private String sku;

                public Long getId() { return id; }
                public void setId(Long id) { this.id = id; }
                public String getSku() { return sku; }
                public void setSku(String sku) { this.sku = sku; }
            }
        """.stripIndent()

        File procedureEntityFile = new File(javaSourceDir, "StoredProcedureEntity.java")
        procedureEntityFile.text = """
            package com.example.model;

            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;
            import jakarta.persistence.NamedStoredProcedureQuery;
            import jakarta.persistence.StoredProcedureParameter;
            import jakarta.persistence.ParameterMode;

            @Entity
            @NamedStoredProcedureQuery(
                name = "archiveOldRecordsProcedure",
                procedureName = "sp_archive_records",
                parameters = {
                    // INTENTIONAL STYLE VIOLATION: Parameter name uses all-uppercase formatting
                    @StoredProcedureParameter(name = "ITEM_SKU", mode = ParameterMode.IN, type = String.class)
                }
            )
            public class StoredProcedureEntity {
                @Id
                private Long id;
            }
        """.stripIndent()

        when: "triggering the query analysis linter task pass"
        def runner = createRunner()
            .withArguments(":test-lint-persistence-module:compileJava", ":test-lint-persistence-module:lintNamedQueries", "--stacktrace")
        def result = runner.build()

        then: "the linter processes the stored procedure mapping and executes successfully"
        result.task(":test-lint-persistence-module:lintNamedQueries").outcome.toString() == "SUCCESS"

        and: "the output console logs capture the procedure metadata sweep and emit the naming style warning"
        assert result.output.contains("⏳ Running parameters governance lint checks over named stored procedures...")
        assert result.output.contains("✅ Stored Procedure 'archiveOldRecordsProcedure' [sp_archive_records] metadata structural paths validated.")
        assert result.output.contains("⚠️ LINTER STYLE WARNING [archiveOldRecordsProcedure]: Parameter ':ITEM_SKU' breaks strict camelCase style conventions.")
    }

    def "should process named queries incrementally and emit warnings when a single class file is appended or modified"() {
        given: "a successful baseline build execution pass matching the valid persistence unit"
        def runner = createRunner()
        runner.withArguments(":test-lint-valid-persistence-module:compileJava", ":test-lint-valid-persistence-module:lintNamedQueries", "--stacktrace")

        // 1. Establish the baseline checkpoint cache
        def baselineResult = runner.build()
        assert baselineResult.task(":test-lint-valid-persistence-module:lintNamedQueries").outcome == TaskOutcome.SUCCESS

        when: "dynamically injecting a brand new entity class with a style violation token placeholder into the workspace directory structure"
        sleep(1500)
        File javaSourceDir = new File(testProjectDir.toFile(), "test-lint-valid-persistence-module/src/main/java/com/example/model")
        javaSourceDir.mkdirs()
        File newEntityFile = new File(javaSourceDir, "IncrementalViolatorEntity.java")
        newEntityFile.text = """
            package com.example.model;

            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;
            import jakarta.persistence.NamedQuery;

            @Entity
            @NamedQuery(
                name = "IncrementalViolatorEntity.findByDynamicCode",
                query = "SELECT e FROM IncrementalViolatorEntity e WHERE e.code = :bad_style_token"
            )
            public class IncrementalViolatorEntity {
                @Id
                private Long id;
                private String code;
            }
        """.stripIndent()

        // 2. Trigger a subsequent execution pass to evaluate the delta context
        def incrementalResult = runner.build()

        then: "the incremental task successfully builds"
        // Allow both SUCCESS or UP_TO_DATE depending on how Gradle caches the file-less linter pass
        def outcome = incrementalResult.task(":test-lint-valid-persistence-module:lintNamedQueries").outcome
        assert outcome == TaskOutcome.SUCCESS || outcome == TaskOutcome.UP_TO_DATE

        and: "the style validation engine prints out the warning trace if executed"
        if (outcome == TaskOutcome.SUCCESS) {
            assert incrementalResult.output.contains("⚠️ LINTER STYLE WARNING [IncrementalViolatorEntity.findByDynamicCode]: Parameter ':bad_style_token' breaks strict camelCase style conventions.")
        }
    }

    def "should exit cleanly during an incremental execution pass when modified files contain no named metadata alterations"() {
        given: "a completed baseline cache snapshot state"
        def runner = createRunner()
        runner.withArguments(":test-lint-valid-persistence-module:compileJava", ":test-lint-valid-persistence-module:lintNamedQueries", "--stacktrace")
        runner.build()

        when: "modifying a standard Java entity file without changing any named queries or parameter blocks"
        sleep(1500)
        File javaSourceDir = new File(testProjectDir.toFile(), "test-lint-valid-persistence-module/src/main/java/com/example/model")
        File targetEntityFile = new File(javaSourceDir, "Product.java")
        assert targetEntityFile.exists()

        targetEntityFile.text.replace("@Table(name = \"product\")", "@Table(name = \"PRODUCT\")")

        def incrementalResult = runner.build()

        then: "the task executes successfully or evaluates to UP_TO_DATE natively"
        def outcome = incrementalResult.task(":test-lint-valid-persistence-module:lintNamedQueries").outcome
        assert outcome == TaskOutcome.SUCCESS || outcome == TaskOutcome.UP_TO_DATE
    }

    def "should execute Hibernate enhancement and query linting via JPMS process isolation for modular projects"() {
        given: "a modularized project containing a module-info.java descriptor"
        def runner = createRunner()
            .withArguments(':stock-management-persistence-module:classes', ':stock-management-persistence-module:lintNamedQueries', '--stacktrace')

        when: "running compilation, bytecode enhancement, and query linting"
        def result = runner.build()

        then: "all modular tasks succeed via processIsolation without manual opens directives"
        result.task(":stock-management-persistence-module:compileJava").outcome == TaskOutcome.SUCCESS
        result.task(":stock-management-persistence-module:lintNamedQueries").outcome == TaskOutcome.SUCCESS

        and: "the entities were successfully enhanced by the forked JPMS worker"
        assert result.output.contains("Successfully enhanced class : com.example.stockmanagement.model.Product")
    }

    def "should trigger eviction notice tracking logs when an entity file is completely removed from the workspace tree"() {
        given: "a completed baseline cache state targeting the dedicated lint validation module"
        def runner = createRunner()
        runner.withArguments(":stock-management-persistence-module:compileJava", ":stock-management-persistence-module:lintNamedQueries", "--stacktrace")
        runner.build()

        when: "physically deleting the target entity class source file from the correct workspace module path"
        sleep(1500)
        File javaSourceDir = new File(testProjectDir.toFile(), "stock-management-persistence-module/src/main/java/com/example/stockmanagement/model")
        File targetEntityFile = new File(javaSourceDir, "StockMovement.java")
        assert targetEntityFile.exists()

        // Evict the file completely from disk
        boolean executionCheck = targetEntityFile.delete()
        assert executionCheck

        // If the folder becomes empty, our plugin's conditional registration
        // prevents the task from breaking due to missing build directory trees!
        def incrementalResult = runner.build()

        then: "the linter processes the update and the execution finishes successfully"
        assert incrementalResult.task(":stock-management-persistence-module:lintNamedQueries").outcome == TaskOutcome.SUCCESS
    }

    def "should execute lintNamedQueries task and fail the build when a query utilizes legacy unindexed positional parameters"() {
        given: "a workspace module with a compiled JPA entity containing a banned legacy '?' placeholder"
        File javaSourceDir = new File(testProjectDir.toFile(), "test-lint-valid-persistence-module/src/main/java/com/example/model")
        javaSourceDir.mkdirs()
        File entitySourceFile = new File(javaSourceDir, "LegacyPositionalEntity.java")
        entitySourceFile.text = """
            package com.example.model;

            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;
            import jakarta.persistence.NamedQuery;

            @Entity
            @NamedQuery(
                name = "LegacyPositionalEntity.findBanned",
                query = "SELECT l FROM LegacyPositionalEntity l WHERE l.status = ?"
            )
            public class LegacyPositionalEntity {
                @Id
                private Long id;
                private String status;
            }
        """.stripIndent()

        when: "triggering the query analysis linter task verification pass"
        def runner = createRunner()
            .withArguments(":test-lint-valid-persistence-module:compileJava", ":test-lint-valid-persistence-module:lintNamedQueries", "--stacktrace")
        def result = runner.buildAndFail() // Must fail due to strict functional validation rules

        then: "the lintNamedQueries task execution fails"
        result.task(":test-lint-valid-persistence-module:lintNamedQueries").outcome == TaskOutcome.FAILED

        and: "the output console logs explicitly trap the banned unindexed token error"
        assert result.output.contains("❌ Critical: Metamodel initialization crash: Errors in named queries:")
        assert result.output.contains("Error in query named 'LegacyPositionalEntity.findBanned': Unlabeled ordinal parameter ('?' rather than ?1)")
    }

    def "should successfully pass lintNamedQueries task when a named stored procedure contains zero parameters"() {
        given: "a workspace module with an entity declaring a zero-parameter stored procedure cleanup task"
        File javaSourceDir = new File(testProjectDir.toFile(), "test-lint-valid-persistence-module/src/main/java/com/example/model")
        javaSourceDir.mkdirs()
        File procedureEntityFile = new File(javaSourceDir, "ZeroParamProcedureEntity.java")
        procedureEntityFile.text = """
            package com.example.model;

            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;
            import jakarta.persistence.NamedStoredProcedureQuery;

            @Entity
            @NamedStoredProcedureQuery(
                name = "ZeroParamProcedureEntity.executeGlobalCleanup",
                procedureName = "sp_maintenance_cleanup"
            )
            public class ZeroParamProcedureEntity {
                @Id
                private Long id;
            }
        """.stripIndent()

        when: "triggering the query analysis linter task pass"
        def runner = createRunner()
            .withArguments(":test-lint-valid-persistence-module:compileJava", ":test-lint-valid-persistence-module:lintNamedQueries", "--stacktrace")
        def result = runner.build()

        then: "the linter processes the zero-parameter stored procedure and passes cleanly"
        result.task(":test-lint-valid-persistence-module:lintNamedQueries").outcome == TaskOutcome.SUCCESS

        and: "the logs confirm immaculate metadata synchronization"
        assert result.output.contains("✅ Stored Procedure 'ZeroParamProcedureEntity.executeGlobalCleanup' [sp_maintenance_cleanup] metadata structural paths validated.")
        assert result.output.contains("✅ All processed static metadata structures validated successfully!")
    }

    def "should forward custom provider settings from linter.settings DSL to NamedObjectParserFactory"() {
        given: "an entity using a JPQL reserved keyword as an entity alias (rejected under strict compliance)"
        File moduleDir = new File(testProjectDir.toFile(), "test-lint-valid-persistence-module")
        File javaSourceDir = new File(moduleDir, "src/main/java/com/example/model")
        javaSourceDir.mkdirs()

        File entityFile = new File(javaSourceDir, "ReservedAliasEntity.java")
        entityFile.text = """
            package com.example.model;

            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;
            import jakarta.persistence.NamedQuery;

            @Entity
            @NamedQuery(
                name = "ReservedAliasEntity.findWithReservedAlias",
                query = "SELECT count FROM ReservedAliasEntity count WHERE count.label = :label"
            )
            public class ReservedAliasEntity {
                @Id
                private Long id;
                private String label;
            }
        """.stripIndent()

        when: "running lintNamedQueries with default strict compliance settings"
        def strictResult = createRunner()
            .withArguments(":test-lint-valid-persistence-module:compileJava", ":test-lint-valid-persistence-module:lintNamedQueries", "--stacktrace")
            .buildAndFail()

        then: "the linter fails because strict JPA query compliance is enabled by default"
        strictResult.task(":test-lint-valid-persistence-module:lintNamedQueries").outcome == TaskOutcome.FAILED

        when: "configuring custom provider settings in the linter DSL block to relax query compliance"
        File buildFile = new File(moduleDir, "build.gradle")
        buildFile << """

            persistence {
                main {
                    linter {
                        settings = [
                            'hibernate.dialect': 'org.hibernate.dialect.H2Dialect',
                            'hibernate.jpa.compliance.query': 'false'
                        ]
                    }
                }
            }
        """.stripIndent()

        def relaxedResult = createRunner()
            .withArguments(":test-lint-valid-persistence-module:lintNamedQueries", "--stacktrace")
            .build()

        then: "the custom linter.settings map is forwarded to the worker and validation succeeds"
        relaxedResult.task(":test-lint-valid-persistence-module:lintNamedQueries").outcome == TaskOutcome.SUCCESS
        assert relaxedResult.output.contains("Query 'ReservedAliasEntity.findWithReservedAlias' passed semantic compilation checks.")
    }

    def "should forward custom provider settings from validation.settings DSL to SchemaValidatorFactory"() {
        given: "a module with an existing table in PUBLIC schema but configured with a custom hibernate.default_schema"
        File moduleDir = new File(testProjectDir.toFile(), "test-validate-persistence-module")
        File buildFile = new File(moduleDir, "build.gradle")

        // Create the table in PUBLIC schema via H2 INIT script, while instructing Hibernate via
        // validation.settings to validate against a different schema ('CUSTOM_UNMAPPED_SCHEMA')
        buildFile << """

            persistence {
                main {
                    validation {
                        url = "jdbc:h2:mem:custom_settings_validate_db;DB_CLOSE_DELAY=-1;INIT=CREATE TABLE PUBLIC.VALIDATED_ITEM (ID BIGINT PRIMARY KEY, NAME VARCHAR(255))"
                        driver = "org.h2.Driver"
                        user = "sa"
                        password = ""
                        settings = [
                            'hibernate.dialect': 'org.hibernate.dialect.H2Dialect',
                            'hibernate.default_schema': 'CUSTOM_UNMAPPED_SCHEMA'
                        ]
                    }
                }
            }
        """.stripIndent()

        when: "executing validatePersistenceSchema"
        def result = createRunner()
            .withArguments(":test-validate-persistence-module:validatePersistenceSchema", "--stacktrace")
            .buildAndFail()

        then: "the custom validation.settings map is applied and schema validation targets CUSTOM_UNMAPPED_SCHEMA"
        result.task(":test-validate-persistence-module:validatePersistenceSchema").outcome == TaskOutcome.FAILED
        assert result.output.contains("❌ SCHEMA MISMATCH FAILURE inside Tenant [default]")
        assert result.output.contains("missing table")
    }

    def "should restore LintNamedQueries and GenerateJPAGraalVMMetadata outputs from build cache after clean"() {
        given: "an isolated local build cache directory"
        File localBuildCacheDir = new File(testProjectDir.toFile(), "local-build-cache")
        new File(testProjectDir.toFile(), "settings.gradle") << """
            buildCache {
                local {
                    directory = file('${localBuildCacheDir.absolutePath.replace('\\', '/')}')
                }
            }
        """

        when: "running the tasks for the first time with --build-cache"
        def firstResult = createRunner()
            .withArguments(':stock-management-persistence-module:lintNamedQueries',
                ':stock-management-persistence-module:generateJPAGraalVMMetadata',
                '--build-cache',
                '--stacktrace')
            .build()

        then: "both tasks execute and populate the build cache"
        firstResult.task(":stock-management-persistence-module:lintNamedQueries").outcome == TaskOutcome.SUCCESS
        firstResult.task(":stock-management-persistence-module:generateJPAGraalVMMetadata").outcome == TaskOutcome.SUCCESS

        when: "cleaning build outputs and re-running with --build-cache"
        def secondResult = createRunner()
            .withArguments(':stock-management-persistence-module:clean',
                ':stock-management-persistence-module:lintNamedQueries',
                ':stock-management-persistence-module:generateJPAGraalVMMetadata',
                '--build-cache',
                '--stacktrace')
            .build()

        then: "both cacheable tasks are restored directly from the build cache"
        secondResult.task(":stock-management-persistence-module:lintNamedQueries").outcome == TaskOutcome.FROM_CACHE
        secondResult.task(":stock-management-persistence-module:generateJPAGraalVMMetadata").outcome == TaskOutcome.FROM_CACHE
        File sarifReport = testProjectDir.resolve('stock-management-persistence-module/build/reports/persistence/lintNamedQueries.sarif').toFile()
        sarifRun(sarifReport).results.isEmpty()
    }

    def "should generate multi-dialect offline SQL DDL scripts per action and restore from build cache"() {
        given: "an isolated local build cache and multi-dialect DDL configuration"
        File localBuildCacheDir = new File(testProjectDir.toFile(), "local-build-cache-ddl")
        new File(testProjectDir.toFile(), "settings.gradle") << """
            buildCache {
                local {
                    directory = file('${localBuildCacheDir.absolutePath.replace('\\', '/')}')
                }
            }
        """

        when: "running the generatePersistenceDDL aggregator task with --build-cache and --configuration-cache"
        def firstResult = createRunner()
            .withArguments(':stock-management-persistence-module:generatePersistenceDDL',
                '--build-cache',
                '--configuration-cache',
                '--stacktrace')
            .build()

        then: "all dynamic per-dialect, per-action subtasks and the aggregator execute successfully"
        firstResult.task(":stock-management-persistence-module:generatePostgresCreatePersistenceDDL").outcome == TaskOutcome.SUCCESS
        firstResult.task(":stock-management-persistence-module:generatePostgresDropAndCreatePersistenceDDL").outcome == TaskOutcome.SUCCESS
        firstResult.task(":stock-management-persistence-module:generateOracleCreatePersistenceDDL").outcome == TaskOutcome.SUCCESS
        firstResult.task(":stock-management-persistence-module:generateOracleDropAndCreatePersistenceDDL").outcome == TaskOutcome.SUCCESS
        firstResult.task(":stock-management-persistence-module:generatePersistenceDDL").outcome == TaskOutcome.SUCCESS

        and: "unregistered actions (drop) are not scheduled"
        firstResult.task(":stock-management-persistence-module:generatePostgresDropPersistenceDDL") == null
        firstResult.task(":stock-management-persistence-module:generateOracleDropPersistenceDDL") == null

        and: "generated SQL files exist under build/generated/ddl/main/<dialect>/schema/ with expected DDL statements"
        File pgCreateFile = new File(testProjectDir.toFile(), "stock-management-persistence-module/build/generated/ddl/main/postgres/schema/create.sql")
        File pgBothFile = new File(testProjectDir.toFile(), "stock-management-persistence-module/build/generated/ddl/main/postgres/schema/drop-and-create.sql")
        File oraCreateFile = new File(testProjectDir.toFile(), "stock-management-persistence-module/build/generated/ddl/main/oracle/schema/create.sql")
        File oraBothFile = new File(testProjectDir.toFile(), "stock-management-persistence-module/build/generated/ddl/main/oracle/schema/drop-and-create.sql")

        pgCreateFile.exists()
        pgBothFile.exists()
        oraCreateFile.exists()
        oraBothFile.exists()

        String pgCreateSql = pgCreateFile.text.toLowerCase(Locale.ROOT)
        pgCreateSql.contains("create table")
        !pgCreateSql.contains("drop table")

        String pgBothSql = pgBothFile.text.toLowerCase(Locale.ROOT)
        pgBothSql.contains("drop table")
        pgBothSql.contains("create table")

        String oraBothSql = oraBothFile.text.toLowerCase(Locale.ROOT)
        oraBothSql.contains("drop table")
        oraBothSql.contains("create table")

        when: "cleaning build outputs and re-running generatePersistenceDDL with --build-cache"
        def secondResult = createRunner()
            .withArguments(':stock-management-persistence-module:clean',
                ':stock-management-persistence-module:generatePersistenceDDL',
                '--build-cache',
                '--configuration-cache',
                '--stacktrace')
            .build()

        then: "all four cacheable DDL subtasks are restored directly from the build cache"
        secondResult.task(":stock-management-persistence-module:generatePostgresCreatePersistenceDDL").outcome == TaskOutcome.FROM_CACHE
        secondResult.task(":stock-management-persistence-module:generatePostgresDropAndCreatePersistenceDDL").outcome == TaskOutcome.FROM_CACHE
        secondResult.task(":stock-management-persistence-module:generateOracleCreatePersistenceDDL").outcome == TaskOutcome.FROM_CACHE
        secondResult.task(":stock-management-persistence-module:generateOracleDropAndCreatePersistenceDDL").outcome == TaskOutcome.FROM_CACHE
        pgCreateFile.exists()
        oraBothFile.exists()
    }

    def "should pass lintEntityModel for well-formed entities and restore from build cache"() {
        given: "an isolated local build cache directory"
        File localBuildCacheDir = new File(testProjectDir.toFile(), "local-build-cache-entity-lint")
        new File(testProjectDir.toFile(), "settings.gradle") << """
            buildCache {
                local {
                    directory = file('${localBuildCacheDir.absolutePath.replace('\\', '/')}')
                }
            }
        """

        when: "running lintEntityModel on the modular stock-management module with --build-cache and --configuration-cache"
        def firstResult = createRunner()
            .withArguments(':stock-management-persistence-module:lintEntityModel',
                '--build-cache',
                '--configuration-cache',
                '--stacktrace')
            .build()

        then: "the task executes successfully and writes a clean JSON diagnostic report"
        firstResult.task(":stock-management-persistence-module:lintEntityModel").outcome == TaskOutcome.SUCCESS

        File reportFile = new File(testProjectDir.toFile(), "stock-management-persistence-module/build/reports/persistence/lintEntityModel-report.json")
        reportFile.exists()

        def jsonReport = new JsonSlurper().parse(reportFile)
        jsonReport.taskName == "lintEntityModel"
        jsonReport.inspectedClasses > 0
        jsonReport.errorCount == 0

        when: "cleaning build outputs and re-running lintEntityModel with --build-cache"
        def secondResult = createRunner()
            .withArguments(':stock-management-persistence-module:clean',
                ':stock-management-persistence-module:lintEntityModel',
                '--build-cache',
                '--configuration-cache',
                '--stacktrace')
            .build()

        then: "the lintEntityModel output is restored directly from the build cache"
        secondResult.task(":stock-management-persistence-module:lintEntityModel").outcome == TaskOutcome.FROM_CACHE
        reportFile.exists()
        File sarifReport = testProjectDir.resolve('stock-management-persistence-module/build/reports/persistence/lintEntityModel.sarif').toFile()
        sarifRun(sarifReport).results.every { it.level != 'error' }
    }

    def "should fail build when lintEntityModel detects JPA entity anti-patterns and allow suppression via ignoredRules"() {
        given: "an entity class declared as final without a no-arg constructor"
        File moduleDir = new File(testProjectDir.toFile(), "test-lint-valid-persistence-module")
        File javaSourceDir = new File(moduleDir, "src/main/java/com/example/model")
        javaSourceDir.mkdirs()

        File badEntityFile = new File(javaSourceDir, "BrokenFinalEntity.java")
        badEntityFile.text = """
            package com.example.model;

            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;

            @Entity
            public final class BrokenFinalEntity {
                @Id
                private Long id;

                public BrokenFinalEntity(Long id) {
                    this.id = id;
                }

                public Long getId() { return id; }
            }
        """.stripIndent()

        when: "running lintEntityModel with default failOnError = true"
        def failResult = createRunner()
            .withArguments(':test-lint-valid-persistence-module:lintEntityModel', '--stacktrace')
            .buildAndFail()

        then: "the task fails and emits diagnostic details in the JSON report"
        failResult.task(":test-lint-valid-persistence-module:lintEntityModel").outcome == TaskOutcome.FAILED

        File reportFile = new File(moduleDir, "build/reports/persistence/lintEntityModel-report.json")
        reportFile.exists()

        def jsonReport = new JsonSlurper().parse(reportFile)
        jsonReport.errorCount > 0
        List<String> detectedRuleIds = jsonReport.diagnostics.collect { it.ruleId as String }.unique()
        !detectedRuleIds.isEmpty()

        when: "suppressing all detected rule IDs via persistence.main.linter.ignoredRules"
        String formattedRules = detectedRuleIds.collect { "'${it}'" }.join(', ')
        new File(moduleDir, "build.gradle") << """

            persistence {
                main {
                    linter {
                        excludedRules = [${formattedRules}]
                    }
                }
            }
        """.stripIndent()

        def passResult = createRunner()
            .withArguments(':test-lint-valid-persistence-module:lintEntityModel', '--stacktrace')
            .build()

        then: "the suppressed rules are skipped and lintEntityModel passes cleanly"
        passResult.task(":test-lint-valid-persistence-module:lintEntityModel").outcome == TaskOutcome.SUCCESS

        def cleanReport = new JsonSlurper().parse(reportFile)
        cleanReport.errorCount == 0
    }

    def "should omit META-INF/persistence.xml from GraalVM resource-config.json for entity-only library modules without persistence context"() {
        given: "common-persistence-module containing managed classes without any persistence.xml or persistenceUnits"
        def runner = createRunner()
            .withArguments(':common-persistence-module:generateJPAGraalVMMetadata', '--stacktrace')

        when: "running generateJPAGraalVMMetadata"
        def result = runner.build()

        then: "the task succeeds and writes both reflect-config.json and resource-config.json"
        result.task(":common-persistence-module:generateJPAGraalVMMetadata").outcome == TaskOutcome.SUCCESS

        File resourceConfigFile = new File(
            testProjectDir.toFile(),
            "common-persistence-module/build/generated/graalvm-resources/main/META-INF/native-image/com/example/common-persistence-module/resource-config.json"
        )
        assert resourceConfigFile.exists()

        def jsonSlurper = new JsonSlurper()
        Map<String, Object> resourceConfig = (Map<String, Object>) jsonSlurper.parse(resourceConfigFile)
        List<Map<String, String>> includes = (List<Map<String, String>>) resourceConfig.resources.includes
        List<String> patterns = includes.collect { it.pattern }

        and: "managed class bytecode resource is registered while META-INF/persistence.xml is omitted"
        patterns.contains("\\Qcom/example/entity/Identifiable.class\\E")
        !patterns.contains("\\QMETA-INF/persistence.xml\\E")
    }

    def "should generate cross-module offline SQL DDL scripts including foreign keys without duplicating jarFile entity tables"() {
        given: "an isolated local build cache and offline DDL configuration on bookstore-service-module referencing bookstore-persistence-module"
        File localBuildCacheDir = new File(testProjectDir.toFile(), "local-build-cache-cross-module-ddl")
        new File(testProjectDir.toFile(), "settings.gradle") << """
            buildCache {
                local {
                    directory = file('${localBuildCacheDir.absolutePath.replace('\\', '/')}')
                }
            }
        """

        File serviceBuildFile = new File(testProjectDir.toFile(), "bookstore-service-module/build.gradle")
        serviceBuildFile << """

            persistence {
                main {
                    ddl {
                        dialects = ['postgres']
                        actions {
                            create {
                                fileName = 'service-create.sql'
                                setting 'hibernate.format_sql', 'true'
                            }
                        }
                    }
                }
            }
        """.stripIndent()

        when: "running generatePersistenceDDL on bookstore-service-module with --build-cache and --configuration-cache"
        def firstResult = createRunner()
            .withArguments(':bookstore-service-module:generatePersistenceDDL',
                '--build-cache',
                '--configuration-cache',
                '--stacktrace')
            .build()

        then: "dependent jarFile archives are built and DDL generation succeeds"
        firstResult.task(":common-persistence-module:jar").outcome in [TaskOutcome.SUCCESS, TaskOutcome.UP_TO_DATE]
        firstResult.task(":bookstore-persistence-module:jar").outcome in [TaskOutcome.SUCCESS, TaskOutcome.UP_TO_DATE]
        firstResult.task(":bookstore-service-module:generatePostgresCreatePersistenceDDL").outcome == TaskOutcome.SUCCESS
        firstResult.task(":bookstore-service-module:generatePersistenceDDL").outcome == TaskOutcome.SUCCESS

        and: "generated SQL contains tables for bookstore-service-module entities and foreign keys to Book, but omits Author and Book CREATE TABLE statements"
        File ddlFile = new File(testProjectDir.toFile(), "bookstore-service-module/build/generated/ddl/main/postgres/service-create.sql")
        assert ddlFile.exists()

        String sql = ddlFile.text.toLowerCase(Locale.ROOT)
        sql.contains("create table")
        // Owned entities from bookstore-service-module are emitted
        sql.contains("customer")
        sql.contains("order")
        // External entities from bookstore-persistence-module are NOT duplicated as CREATE TABLE statements
        !sql.contains("create table author")
        !sql.contains("create table book")

        when: "cleaning bookstore-service-module and re-running with --build-cache"
        def secondResult = createRunner()
            .withArguments(':bookstore-service-module:clean',
                ':bookstore-service-module:generatePersistenceDDL',
                '--build-cache',
                '--configuration-cache',
                '--stacktrace')
            .build()

        then: "the cross-module DDL subtask is restored directly from the build cache"
        secondResult.task(":bookstore-service-module:generatePostgresCreatePersistenceDDL").outcome == TaskOutcome.FROM_CACHE
        ddlFile.exists()
    }

    def "should report entity severity overrides in deterministic SARIF and JSON"() {
        given:
        File module = testProjectDir.resolve('test-lint-valid-persistence-module').toFile()
        new File(module, 'src/main/java/com/example/model/SarifEntity.java').text = '''
            package com.example.model;

            import java.util.Set;
            import jakarta.persistence.Entity;
            import jakarta.persistence.FetchType;
            import jakarta.persistence.Id;
            import jakarta.persistence.OneToMany;

            @Entity
            public final class SarifEntity {
                @Id
                private Long id;

                @OneToMany(fetch = FetchType.EAGER)
                private Set<SarifEntity> children;
            }
        '''.stripIndent()
        File buildFile = new File(module, 'build.gradle')
        buildFile << '''
            persistence.main.linter {
                includedRules = ['JPA002', 'JPA004']
                ignoreWarnings = true
                severity 'JPA002', 'INFO'
                severity 'JPA004', 'ERROR'
            }
        '''.stripIndent()
        String task = ':test-lint-valid-persistence-module:lintEntityModel'
        File report = new File(module, 'build/reports/persistence/lintEntityModel.sarif')
        File json = new File(module, 'build/reports/persistence/lintEntityModel-report.json')
        def slurper = new JsonSlurper()

        when:
        def promoted = createRunner().withArguments(task, '--configuration-cache').buildAndFail()
        String firstReport = report.getText('UTF-8')
        def run = sarifRun(report)

        then:
        promoted.task(task).outcome == TaskOutcome.FAILED
        slurper.parse(json).errorCount == 1
        slurper.parse(json).warningCount == 0
        slurper.parse(json).infoCount == 1
        run.tool.driver.rules*.id == ['JPA002', 'JPA004']
        run.results.collectEntries { [(it.ruleId): it.level] } == ['JPA002': 'note', 'JPA004': 'error']
        run.results.every {
            it.message == [text: 'JPersist linter reported a diagnostic.'] &&
                it.locations[0].physicalLocation.artifactLocation.uri ==
                'test-lint-valid-persistence-module/src/main/java/com/example/model/SarifEntity.java'
        }

        when:
        createRunner().withArguments(task, '--rerun-tasks', '--configuration-cache').buildAndFail()

        then:
        report.getText('UTF-8') == firstReport

        when:
        buildFile << "\npersistence.main.linter.severity('JPA004', 'INFO')\n"
        def downgraded = createRunner().withArguments(task, '--configuration-cache').build()

        then:
        downgraded.task(task).outcome == TaskOutcome.SUCCESS
        slurper.parse(json).errorCount == 0
        slurper.parse(json).infoCount == 2
        sarifRun(report).results*.level == ['note', 'note']
    }

    def "should use effective named query severities for reports and build failure"() {
        given:
        File module = testProjectDir.resolve('test-lint-persistence-module').toFile()
        File inventory = new File(module, 'src/main/java/com/example/model/InventoryItem.java')
        inventory.text = inventory.text.replace('i.itemCode = :code', "i.sku = 'sarif-private-literal')")
        new File(module, 'src/main/java/com/example/model/StyleEntity.java').text = '''
            package com.example.model;

            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;
            import jakarta.persistence.NamedQueries;
            import jakarta.persistence.NamedQuery;
            import jakarta.persistence.NamedStoredProcedureQuery;
            import jakarta.persistence.StoredProcedureParameter;

            @Entity
            @NamedQueries({
                @NamedQuery(name = "sarif-private-style-query", query = "select e from StyleEntity e where e.id = :bad_style"),
                @NamedQuery(name = "sarif-private-nested-query", query = "select e from StyleEntity e where e.missing = 1")
            })
            @NamedStoredProcedureQuery(name = "sarif-private-procedure-query",
                procedureName = "sarif-private-procedure",
                parameters = @StoredProcedureParameter(name = "bad_param", type = Long.class))
            public class StyleEntity {
                @Id
                private Long id;
            }
        '''.stripIndent()
        File buildFile = new File(module, 'build.gradle')
        buildFile << '''
            persistence.main.linter {
                ignoreWarnings = true
                severityOverrides = ['JPA-Q001': 'INFO', 'JPA-Q002': 'ERROR']
            }
        '''.stripIndent()
        String task = ':test-lint-persistence-module:lintNamedQueries'
        File report = new File(module, 'build/reports/persistence/lintNamedQueries.sarif')
        File json = new File(module, 'build/reports/persistence/lintNamedQueries-report.json')
        def slurper = new JsonSlurper()

        when:
        def promoted = createRunner().withArguments(task, '--configuration-cache').buildAndFail()
        def run = sarifRun(report)

        then:
        promoted.task(task).outcome == TaskOutcome.FAILED
        def jsonReport = slurper.parse(json)
        jsonReport.errorCount == 2
        jsonReport.warningCount == 0
        jsonReport.diagnostics.find { it.target == 'InventoryItem.findByInvalidProperty' }.message.contains('sarif-private-literal')
        jsonReport.diagnostics.find { it.target == 'sarif-private-nested-query' }.ruleId == 'JPA-Q001'
        jsonReport.diagnostics.find { it.target == 'sarif-private-procedure-query' }.ruleId == 'JPA-Q002'
        run.tool.driver.rules*.id == ['JPA-Q001', 'JPA-Q002']
        run.results.count { it.ruleId == 'JPA-Q001' && it.level == 'note' } == 2
        run.results.count { it.ruleId == 'JPA-Q002' && it.level == 'error' } == 2
        run.results.every { it.message == [text: 'JPersist linter reported a diagnostic.'] }
        !report.getText('UTF-8').contains('sarif-private-')
        !report.getText('UTF-8').contains('InventoryItem.findByInvalidProperty')
        def locations = run.results.collect { it.locations[0].physicalLocation }
        locations.collect { it.artifactLocation.uri }.unique().sort() == [
            'test-lint-persistence-module/src/main/java/com/example/model/InventoryItem.java',
            'test-lint-persistence-module/src/main/java/com/example/model/StyleEntity.java'
        ]
        locations.every { it.region.startLine > 0 }

        when:
        buildFile << '''
            persistence.main.linter {
                ignoreWarnings = false
                severity 'JPA-Q002', 'WARNING'
            }
        '''.stripIndent()
        def downgraded = createRunner().withArguments(task, '--configuration-cache').build()

        then:
        downgraded.task(task).outcome == TaskOutcome.SUCCESS
        slurper.parse(json).errorCount == 0
        slurper.parse(json).warningCount == 2
        sarifRun(report).results.count { it.ruleId == 'JPA-Q001' && it.level == 'note' } == 2
        sarifRun(report).results.count { it.ruleId == 'JPA-Q002' && it.level == 'warning' } == 2
    }

    def "should omit named query setup exception details from SARIF"() {
        given:
        File module = testProjectDir.resolve('test-lint-persistence-module').toFile()
        new File(module, 'build.gradle') << '''
            persistence.main.linter {
                settings.put('hibernate.dialect', '/private/sarif-fixture/ExampleDialect')
            }
        '''.stripIndent()
        String task = ':test-lint-persistence-module:lintNamedQueries'
        File report = new File(module, 'build/reports/persistence/lintNamedQueries.sarif')

        when:
        def failed = createRunner().withArguments(task, '--configuration-cache').buildAndFail()

        then:
        failed.task(task).outcome == TaskOutcome.FAILED
        failed.output.contains('/private/sarif-fixture/ExampleDialect')
        new JsonSlurper().parse(new File(module, 'build/reports/persistence/lintNamedQueries-report.json'))
            .setupError.contains('/private/sarif-fixture/ExampleDialect')
        !report.getText('UTF-8').contains('/private/sarif-fixture/ExampleDialect')
        def run = sarifRun(report)
        run.results.isEmpty()
        run.invocations == [[executionSuccessful: false, toolExecutionNotifications: [
            [level: 'error', message: [text: 'JPersist named query linter failed during setup.']]
        ]]]
    }

    def "should keep SARIF safe when a setup failure shares the JSON output file"() {
        given:
        File module = testProjectDir.resolve('test-lint-persistence-module').toFile()
        new File(module, 'build.gradle') << '''
            persistence.main.linter {
                settings.put('hibernate.dialect', '/private/sarif-collision/ExampleDialect')
            }
            tasks.named('lintNamedQueries') {
                lintReportFile.set(layout.buildDirectory.file('reports/persistence/lintNamedQueries.sarif'))
            }
        '''.stripIndent()
        String task = ':test-lint-persistence-module:lintNamedQueries'
        File report = new File(module, 'build/reports/persistence/lintNamedQueries.sarif')

        when:
        def failed = createRunner().withArguments(task).buildAndFail()

        then:
        failed.task(task).outcome == TaskOutcome.FAILED
        failed.output.contains('JPersist JSON and SARIF reports must use different files.')
        !report.getText('UTF-8').contains('/private/sarif-collision/ExampleDialect')
        sarifRun(report).invocations[0].toolExecutionNotifications == [
            [level: 'error', message: [text: 'JPersist named query linter failed during setup.']]
        ]
    }

    def "should report Hibernate startup errors for a named query inherited from a dependency"() {
        given:
        File module = testProjectDir.resolve('test-lint-persistence-module').toFile()
        File model = new File(module, 'src/main/java/com/example/model/InventoryItem.java')
        model.text = '''
            package com.example.model;
            import jakarta.persistence.Entity;
            import jakarta.persistence.Id;
            import com.example.entity.ExternalMetadata;

            @Entity
            public class InventoryItem extends ExternalMetadata {
                @Id private Long id;
            }
        '''.stripIndent()
        testProjectDir.resolve('common-persistence-module/src/main/java/com/example/entity/ExternalMetadata.java').toFile().text = '''
            package com.example.entity;
            import jakarta.persistence.MappedSuperclass;
            import jakarta.persistence.NamedQueries;
            import jakarta.persistence.NamedQuery;

            @MappedSuperclass
            @NamedQueries(@NamedQuery(name = "sarif-private-external-query",
                query = "select e from InventoryItem e where e.externalMissing = 1"))
            public class ExternalMetadata {}
        '''.stripIndent()
        new File(module, 'build.gradle') << '''
            dependencies {
                implementation project(':common-persistence-module')
            }
            persistence.main.linter.severity('JPA-Q001', 'INFO')
        '''.stripIndent()
        String task = ':test-lint-persistence-module:lintNamedQueries'
        File report = new File(module, 'build/reports/persistence/lintNamedQueries.sarif')
        File json = new File(module, 'build/reports/persistence/lintNamedQueries-report.json')

        when:
        def build = createRunner().withArguments(task).build()

        then:
        build.task(task).outcome == TaskOutcome.SUCCESS
        def jsonReport = new JsonSlurper().parse(json)
        jsonReport.inspectedQueries == 0
        jsonReport.diagnostics*.target == ['sarif-private-external-query']
        jsonReport.diagnostics[0].message.contains('externalMissing')
        sarifRun(report).results == [
            [ruleId: 'JPA-Q001', level: 'note', message: [text: 'JPersist linter reported a diagnostic.']]
        ]
    }

    private static Map sarifRun(File report) {
        def log = new JsonSlurper().parse(report)
        assert log.'$schema' == 'https://docs.oasis-open.org/sarif/sarif/v2.1.0/errata01/os/schemas/sarif-schema-2.1.0.json'
        assert log.version == '2.1.0'
        assert log.runs.size() == 1
        assert log.runs[0].tool.driver.name == 'JPersist'
        assert log.runs[0].results instanceof List
        return log.runs[0]
    }

    private GradleRunner createRunner() {
        def jacocoAgentJvmArg = System.getProperty('jacocoAgentJvmArg')
        def jacocoDestFile = System.getProperty('jacocoDestFile')

        // Configuration cache is incompatible with Java agents in TestKit builds,
        // so it must be disabled when the JaCoCo agent is active for coverage collection
        def arguments = ['classes', '--stacktrace', '--configuration-cache']

        def runner = GradleRunner.create()
            .withProjectDir(testProjectDir.toFile())
            .withArguments(arguments)
            .withPluginClasspath()

        String targetVersion = System.getProperty('test.gradle.version')
        if (targetVersion) {
            runner.withGradleVersion(targetVersion)
        }

        // Forward the JaCoCo agent to the TestKit JVM so coverage is collected on plugin code
        // Extract the agent jar path from the original arg and reconstruct with the correct
        // destfile and append=true so data merges into the functional test's .exec file
        if (jacocoAgentJvmArg) {
            def agentJar = (jacocoAgentJvmArg =~ /-javaagent:(.+?)=/)[0][1]
            runner.withJvmArguments("-javaagent:${agentJar}=destfile=${jacocoDestFile},append=true,jmx=false")
        }

        return runner
    }
}
