package io.terrakube.api.plugin.hardened;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import com.yahoo.elide.core.security.ChangeSpec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.terrakube.api.rs.job.step.DeliveryState;
import io.terrakube.api.plugin.security.token.RunnerToken;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import lombok.extern.slf4j.Slf4j;

import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

@Slf4j
@Component
@ConditionalOnProperty(prefix = "io.terrakube.hardened", name = "enabled", havingValue = "true")
public class RunnerChangePolicy {

    private static final Set<JobStatus> JOB_STATUS_WRITES = EnumSet.of(JobStatus.running, JobStatus.pending,
            JobStatus.completed, JobStatus.failed, JobStatus.waitingApproval, JobStatus.noChanges);
    private static final Set<JobStatus> STEP_STATUS_WRITES = EnumSet.of(JobStatus.running, JobStatus.completed, JobStatus.failed);

    private final RunnerJobGuard guard;
    private final String hostname;

    public RunnerChangePolicy(RunnerJobGuard guard, @Value("${io.terrakube.hostname}") String hostname) {
        this.guard = guard;
        this.hostname = hostname;
    }

    public boolean canRead(Map<String, Object> claims) {
        return guard.jobActive(claims);
    }

    public boolean canChangeJob(Map<String, Object> claims, Job job, Optional<ChangeSpec> change) {
        if (!guard.stepReporting(claims)) {
            log.warn("Runner report refused by stepReporting for job {} step {}", claims.get(RunnerToken.CLAIM_JOB_ID), claims.get(RunnerToken.CLAIM_STEP_ID));
            return false;
        }
        if (change.isEmpty()) {
            return true;
        }
        Object original = change.get().getOriginal();
        Object modified = change.get().getModified();
        String organizationId = RunnerToken.claim(claims, RunnerToken.CLAIM_ORGANIZATION_ID);
        String workspaceId = RunnerToken.claim(claims, RunnerToken.CLAIM_WORKSPACE_ID);
        String jobId = RunnerToken.claim(claims, RunnerToken.CLAIM_JOB_ID);
        boolean allowed = switch (change.get().getFieldName()) {
            case "status" -> modified instanceof JobStatus status && JOB_STATUS_WRITES.contains(status)
                    && original != JobStatus.waitingApproval;
            case "commitId" -> original == null || Objects.equals(original, modified);
            case "planChanges" -> true;
            case "output" -> Objects.equals(modified, (original == null ? "" : original) + " Step "
                    + RunnerToken.claim(claims, RunnerToken.CLAIM_STEP_ID) + " completed\n");
            case "terraformPlan" -> modified == null || modified.toString().isEmpty() || modified.toString().startsWith(
                    String.format("https://%s/tfstate/v1/organization/%s/workspace/%s/jobId/%s/step/", hostname, organizationId, workspaceId, jobId));
            default -> false;
        };
        if (!allowed) {
            log.warn("Runner report refused for job {} step {} field {} type {}", claims.get(RunnerToken.CLAIM_JOB_ID),
                    claims.get(RunnerToken.CLAIM_STEP_ID), change.get().getFieldName(),
                    modified == null ? "null" : modified.getClass().getSimpleName());
        }
        return allowed;
    }

    private static String phase(Map<String, Object> claims) {
        return switch (RunnerToken.claim(claims, RunnerToken.CLAIM_FLOW)) {
            case "terraformPlan", "terraformPlanDestroy" -> "plan";
            case "terraformApply", "terraformDestroy" -> "apply";
            case null, default -> "";
        };
    }

    public boolean canPatchContext(Map<String, Object> claims, int jobId, ObjectNode set) {
        String step = RunnerToken.claim(claims, RunnerToken.CLAIM_STEP_ID);
        String phase = phase(claims);
        return Integer.toString(jobId).equals(RunnerToken.claim(claims, RunnerToken.CLAIM_JOB_ID))
                && step != null && !phase.isEmpty() && guard.stepRunning(claims)
                && set.properties().stream().allMatch(entry ->
                        reportEntry(step, phase, entry.getKey(), entry.getValue(), set));
    }

    private static boolean reportEntry(String step, String phase, String key, JsonNode value, ObjectNode set) {
        boolean plan = phase.equals("plan");
        String results = (plan ? "planStructuredOutput/" : "applyStructuredOutput/") + step;
        if (key.equals(results) || key.equals("jobDiagnostics/" + step)) {
            return value.isArray();
        }
        if (key.equals("structuredOutputStatus")) {
            return set.path(results).isArray() && value.isObject() && value.size() == 5
                    && "PERSISTED".equals(value.path("state").textValue())
                    && step.equals(value.path("stepId").textValue()) && phase.equals(value.path("phase").textValue())
                    && value.path("updatedAtEpochMs").isIntegralNumber() && value.path("finalSnapshot").isBoolean();
        }
        if (!plan) {
            return key.equals("terraformOutputs/" + step) && value.isArray();
        }
        if (key.equals("noChangePlan")) {
            return set.path(results).isArray() && (value.isNull() || (value.isObject() && value.size() == 1
                    && step.equals(value.path("planStepId").textValue())));
        }
        if (key.equals("terrakubeUI/" + step)) {
            return "<div data-terrakube-structured-plan=\"true\"></div>".equals(value.textValue());
        }
        return key.equals("planRenderedText/" + step) && value.isTextual();
    }

    public boolean canChangeStep(Map<String, Object> claims, Step step, Optional<ChangeSpec> change) {
        if (!guard.stepStartingOrRunning(claims)) {
            log.warn("Runner report refused by stepStartingOrRunning for job {} step {}", claims.get(RunnerToken.CLAIM_JOB_ID), claims.get(RunnerToken.CLAIM_STEP_ID));
            return false;
        }
        if (change.isEmpty()) {
            return true;
        }
        Object modified = change.get().getModified();
        boolean allowed = switch (change.get().getFieldName()) {
            case "status" -> modified instanceof JobStatus status && STEP_STATUS_WRITES.contains(status);
            case "executionPhase" -> !phase(claims).isEmpty() && phase(claims).equals(modified);
            case "executionDurationMs", "deliveryRevision", "deliveryTimestamp" ->
                    !phase(claims).isEmpty() && modified instanceof Long value && value >= 0;
            case "deliveryState" -> !phase(claims).isEmpty() && (modified == DeliveryState.ACKED
                    || modified == DeliveryState.SPOOLED || modified == DeliveryState.NOT_DURABLE);
            case "output" -> modified == null || modified.toString().equals(String.format(
                    "https://%s/tfoutput/v1/organization/%s/job/%s/step/%s", hostname,
                    RunnerToken.claim(claims, RunnerToken.CLAIM_ORGANIZATION_ID),
                    RunnerToken.claim(claims, RunnerToken.CLAIM_JOB_ID), step.getId()));
            default -> false;
        };
        if (!allowed) {
            log.warn("Runner report refused for job {} step {} field {} type {}", claims.get(RunnerToken.CLAIM_JOB_ID),
                    claims.get(RunnerToken.CLAIM_STEP_ID), change.get().getFieldName(),
                    modified == null ? "null" : modified.getClass().getSimpleName());
        }
        return allowed;
    }
}
