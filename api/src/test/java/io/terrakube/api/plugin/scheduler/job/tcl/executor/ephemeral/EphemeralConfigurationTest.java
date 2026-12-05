package io.terrakube.api.plugin.scheduler.job.tcl.executor.ephemeral;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.ConfigurationPropertiesBindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.NestedExceptionUtils;

/**
 * Exercises the real Spring property-binding path (not the plain setters) to prove that
 * the empty `${EnvVar:}` placeholder defaults used for the optional fields in
 * application.properties bind to null rather than failing conversion at startup.
 */
public class EphemeralConfigurationTest {

    private EphemeralConfiguration bind(Map<String, String> properties) {
        MapConfigurationPropertySource source = new MapConfigurationPropertySource(properties);
        Binder binder = new Binder(source);
        return binder.bind("io.terrakube.executor.ephemeral", Bindable.of(EphemeralConfiguration.class))
                .orElseGet(EphemeralConfiguration::new);
    }

    @Test
    public void emptyStringDefaultsBindToNull() {
        Map<String, String> properties = new LinkedHashMap<>();
        // Mirrors what ${ExecutorEphemeralActiveDeadlineSeconds:} and ${ExecutorEphemeralBackoffLimit:}
        // resolve to in application.properties when the env var is unset: an empty string.
        properties.put("io.terrakube.executor.ephemeral.activeDeadlineSeconds", "");
        properties.put("io.terrakube.executor.ephemeral.backoffLimit", "");
        properties.put("io.terrakube.executor.ephemeral.ttlSecondsAfterFinished", "30");

        EphemeralConfiguration config = bind(properties);

        assertNull(config.getActiveDeadlineSeconds());
        assertNull(config.getBackoffLimit());
        assertEquals(30, config.getTtlSecondsAfterFinished());
    }

    @Test
    public void emptyStringKeepsTheFieldDefaultWhereOneExists() {
        // A value that renders to "" (e.g. a Helm value ExecutorEphemeralTtlSecondsAfterFinished="")
        // must not become withTtlSecondsAfterFinished(null), which would leave finished Jobs uncollected.
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("io.terrakube.executor.ephemeral.ttlSecondsAfterFinished", "");
        properties.put("io.terrakube.executor.ephemeral.terminationGracePeriodSeconds", "");

        EphemeralConfiguration config = bind(properties);

        assertEquals(30, config.getTtlSecondsAfterFinished());
        assertEquals(60L, config.getTerminationGracePeriodSeconds());
    }

    @Test
    public void unboundTerminationGracePeriodDefaultsToSixty() {
        EphemeralConfiguration config = bind(new LinkedHashMap<>());

        assertEquals(60L, config.getTerminationGracePeriodSeconds());
    }

    @Test
    public void populatedValuesBindCorrectly() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("io.terrakube.executor.ephemeral.activeDeadlineSeconds", "3600");
        properties.put("io.terrakube.executor.ephemeral.backoffLimit", "2");
        properties.put("io.terrakube.executor.ephemeral.ttlSecondsAfterFinished", "60");
        properties.put("io.terrakube.executor.ephemeral.terminationGracePeriodSeconds", "90");

        EphemeralConfiguration config = bind(properties);

        assertEquals(3600L, config.getActiveDeadlineSeconds());
        assertEquals(2, config.getBackoffLimit());
        assertEquals(60, config.getTtlSecondsAfterFinished());
        assertEquals(90L, config.getTerminationGracePeriodSeconds());
    }

    /**
     * Boots the bean the way Spring does, so these prove @Validated is actually wired in -
     * asserting against a hand-built Validator would still pass if @Validated were removed.
     */
    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner().withUserConfiguration(EnableEphemeralConfiguration.class);

    @EnableConfigurationProperties(EphemeralConfiguration.class)
    static class EnableEphemeralConfiguration {
    }

    @Test
    public void startsWhenNoOptionalControlIsConfigured() {
        contextRunner.run(context -> assertNull(context.getStartupFailure()));
    }

    @Test
    public void refusesToStartOnANegativeValue() {
        contextRunner
                .withPropertyValues("io.terrakube.executor.ephemeral.terminationGracePeriodSeconds=-1")
                .run(context -> assertInstanceOf(ConfigurationPropertiesBindException.class, context.getStartupFailure()));
    }

    @Test
    public void refusesToStartOnADeadlineOfZero() {
        // Kubernetes requires activeDeadlineSeconds > 0. Zero is legal for the other three controls,
        // so this context must fail only because of the deadline.
        contextRunner
                .withPropertyValues(
                        "io.terrakube.executor.ephemeral.activeDeadlineSeconds=0",
                        "io.terrakube.executor.ephemeral.backoffLimit=0",
                        "io.terrakube.executor.ephemeral.ttlSecondsAfterFinished=0",
                        "io.terrakube.executor.ephemeral.terminationGracePeriodSeconds=0")
                .run(context -> {
                    assertInstanceOf(ConfigurationPropertiesBindException.class, context.getStartupFailure());
                    assertTrue(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure())
                            .getMessage().contains("activeDeadlineSeconds"));
                });
    }

    @Test
    public void startsWhenEveryControlIsZeroExceptTheDeadline() {
        contextRunner
                .withPropertyValues(
                        "io.terrakube.executor.ephemeral.backoffLimit=0",
                        "io.terrakube.executor.ephemeral.ttlSecondsAfterFinished=0",
                        "io.terrakube.executor.ephemeral.terminationGracePeriodSeconds=0")
                .run(context -> assertNull(context.getStartupFailure()));
    }

    /**
     * The settings an operator names in the deployment, such as ExecutorEphemeralCpuRequest, reach
     * the configuration through application.properties, and the ones left unset add nothing.
     */
    @Test
    public void readsResourcesFromTheOperatorsSettings() {
        contextRunner
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withSystemProperties("ExecutorEphemeralCpuRequest=4", "ExecutorEphemeralMemoryLimit=8Gi")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    EphemeralConfiguration config = context.getBean(EphemeralConfiguration.class);
                    assertEquals(Map.of("cpu", "4"), config.requests());
                    assertEquals(Map.of("memory", "8Gi"), config.limits());
                });
    }

    /**
     * A resource value Kubernetes would reject fails startup rather than every job the API
     * dispatches afterwards.
     */
    @Test
    public void refusesToStartOnAResourceKubernetesWouldReject() {
        for (String rejected : List.of(
                "io.terrakube.executor.ephemeral.cpuRequest=four",
                "io.terrakube.executor.ephemeral.memoryLimit=-1Gi",
                "io.terrakube.executor.ephemeral.memoryLimit=8Qi")) {
            contextRunner.withPropertyValues(rejected).run(context -> assertNotNull(context.getStartupFailure(), rejected));
        }
    }

    /** Kubernetes rejects a container whose request exceeds its limit, so the API must not start with one. */
    @Test
    public void refusesToStartWhenARequestExceedsItsLimit() {
        contextRunner
                .withPropertyValues(
                        "io.terrakube.executor.ephemeral.cpuRequest=4",
                        "io.terrakube.executor.ephemeral.cpuLimit=3500m")
                .run(context -> assertTrue(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure())
                        .getMessage().contains("cpu request exceeds its limit")));
    }

    /** A request equal to its limit, the usual way to size a runner, is valid. */
    @Test
    public void startsWhenARequestEqualsItsLimit() {
        contextRunner
                .withPropertyValues(
                        "io.terrakube.executor.ephemeral.cpuRequest=4",
                        "io.terrakube.executor.ephemeral.cpuLimit=4000m")
                .run(context -> assertNull(context.getStartupFailure()));
    }
}
