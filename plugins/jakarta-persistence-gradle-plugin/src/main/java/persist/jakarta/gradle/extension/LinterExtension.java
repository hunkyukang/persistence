package persist.jakarta.gradle.extension;

import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Optional;

/**
 * Named DSL extension for managing static compile-time query and entity model verification linters.
 *
 * @since 1.6.0
 */
public interface LinterExtension {

    /**
     * Toggles whether the static @NamedQuery and entity model analysis tasks should execute.
     * <p>Defaults to {@code true}.</p>
     *
     * @return The lazy property tracking the linter activation state.
     */
    @Input
    Property<Boolean> getEnabled();

    /**
     * Toggles whether discovering a query syntax error or entity model anti-pattern
     * should immediately fail the Gradle build execution pass.
     * <p>Defaults to {@code true}. When set to {@code false}, errors are logged as warnings.</p>
     *
     * @return The lazy property tracking the build failure strategy on errors.
     */
    @Input
    Property<Boolean> getFailOnError();

    /**
     * Toggles whether sub-critical semantic validation warnings should be muted.
     * <p>Defaults to {@code false}.</p>
     *
     * @return The lazy property tracking the warning suppression strategy.
     */
    @Input
    Property<Boolean> getIgnoreWarnings();

    /**
     * Optional allow-list of specific entity model rule IDs to enforce
     * (e.g., {@code ['JPA001', 'JPA002', 'JPA005']}). When empty, all rules are active.
     *
     * @return The lazy set property tracking included entity model lint rule IDs.
     * @since 1.10.0
     */
    @Input
    @Optional
    SetProperty<String> getIncludedRules();

    /**
     * Optional set of rule IDs to suppress during entity model linting
     * (e.g., {@code ['JPA003', 'JPA007']}).
     *
     * @return The lazy set property tracking excluded entity model lint rule IDs.
     * @since 1.10.0
     */
    @Input
    @Optional
    SetProperty<String> getExcludedRules();

    /**
     * Vendor-specific configuration settings forwarded to underlying
     * {@link persistence.tools.spi.NamedObjectParserFactory} and
     * {@link persistence.tools.spi.EntityModelLinterFactory} (e.g.&nbsp;
     * {@code hibernate.dialect}, {@code hibernate.jpa.compliance.query}).
     * <p>Defaults to an empty map.</p>
     *
     * @return The lazy map property tracking custom linter provider settings.
     * @since 1.9.0
     */
    @Input
    @Optional
    MapProperty<String, Object> getSettings();

    /** Overrides individual entity or named query rules with ERROR, WARNING, or INFO. */
    @Input
    @Optional
    MapProperty<String, String> getSeverityOverrides();

    /** Sets the severity for a rule, for example {@code severity("JPA001", "WARNING")}. */
    default void severity(String ruleId, String level) {
        getSeverityOverrides().put(ruleId, level);
    }

}
