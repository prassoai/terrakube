package io.terrakube.api.plugin.scheduler.job.tcl.executor.ephemeral;

import io.fabric8.kubernetes.api.model.Quantity;
import jakarta.annotation.PostConstruct;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.PropertySource;
import org.springframework.context.annotation.PropertySources;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
@Validated
@Getter
@Setter
@PropertySources({
        @PropertySource(value = "classpath:application.properties", ignoreResourceNotFound = true),
        @PropertySource(value = "classpath:application-${spring.profiles.active}.properties", ignoreResourceNotFound = true)
})
@ConfigurationProperties(prefix = "io.terrakube.executor.ephemeral")
public class EphemeralConfiguration {

    private String namespace;
    private String image;
    private List<String> secret;
    private boolean emptyDirSecret = false;
    private String initSecretImage = "busybox:1.37.0";
    private Map<String, String> nodeSelector;
    /** Kubernetes rejects a Job whose activeDeadlineSeconds is not greater than zero. */
    @Positive
    private Long activeDeadlineSeconds;
    /** Zero is meaningful here: never retry a failed pod. */
    @PositiveOrZero
    private Integer backoffLimit;
    @PositiveOrZero
    private Integer ttlSecondsAfterFinished = 30;
    /**
     * Zero is legal but means an immediate SIGKILL, leaving terraform no time to release its
     * state lock. Defaults to 60 (double the measured ~28s JVM/library shutdown budget) rather
     * than inheriting Kubernetes' 30s pod default, which leaves no margin.
     */
    @PositiveOrZero
    private Long terminationGracePeriodSeconds = 60L;

    /*
     * The executor container's resources, applied to every ephemeral Job. A Kubernetes quantity
     * such as "4", "500m" or "8Gi". Blank, which an unset ${Var:} placeholder binds, sets nothing
     * and leaves that resource to the cluster's defaults.
     */
    private String cpuRequest;
    private String cpuLimit;
    private String memoryRequest;
    private String memoryLimit;
    private String storageRequest;
    private String storageLimit;

    /** The configured requests, keyed by Kubernetes resource name. */
    Map<String, String> requests() {
        return present("cpu", cpuRequest, "memory", memoryRequest, "ephemeral-storage", storageRequest);
    }

    /** The configured limits, keyed by Kubernetes resource name. */
    Map<String, String> limits() {
        return present("cpu", cpuLimit, "memory", memoryLimit, "ephemeral-storage", storageLimit);
    }

    /**
     * Fails startup on a resource Kubernetes would reject, which would otherwise fail every job
     * the executor dispatches.
     */
    @PostConstruct
    void checkResources() {
        Map<String, BigDecimal> limits = amounts(limits());
        amounts(requests()).forEach((resource, request) -> {
            BigDecimal limit = limits.get(resource);
            if (limit != null && request.compareTo(limit) > 0) {
                throw new IllegalStateException("The ephemeral executor's " + resource + " request exceeds its limit");
            }
        });
    }

    private static Map<String, BigDecimal> amounts(Map<String, String> quantities) {
        Map<String, BigDecimal> amounts = new LinkedHashMap<>();
        quantities.forEach((resource, quantity) -> {
            BigDecimal amount;
            try {
                amount = Quantity.parse(quantity).getNumericalAmount();
            } catch (IllegalArgumentException | ArithmeticException e) {
                throw new IllegalStateException("The ephemeral executor's " + resource + " quantity \"" + quantity + "\" is not a Kubernetes quantity", e);
            }
            if (amount.signum() < 0) {
                throw new IllegalStateException("The ephemeral executor's " + resource + " quantity \"" + quantity + "\" is negative");
            }
            amounts.put(resource, amount);
        });
        return amounts;
    }

    private static Map<String, String> present(String... resourceQuantities) {
        Map<String, String> present = new LinkedHashMap<>();
        for (int i = 0; i < resourceQuantities.length; i += 2) {
            String quantity = resourceQuantities[i + 1];
            if (quantity != null && !quantity.isBlank()) {
                present.put(resourceQuantities[i], quantity.trim());
            }
        }
        return present;
    }
}
