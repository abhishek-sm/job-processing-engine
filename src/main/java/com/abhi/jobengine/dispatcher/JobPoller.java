package com.abhi.jobengine.dispatcher;

import com.abhi.jobengine.config.JobEngineProperties;
import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.repository.ClaimCandidate;
import com.abhi.jobengine.repository.JobLifecycleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * Periodically claims runnable jobs and hands them to the {@link JobDispatcher}. A poll only
 * reads candidates and runs one short claim transaction per job; execution always happens on a
 * worker thread. It claims at most {@code min(max-jobs-per-poll, free workers)} jobs, so jobs
 * beyond this instance's capacity stay unclaimed in the database.
 */
@Slf4j
@Component
public class JobPoller {

    private final JobLifecycleRepository jobs;
    private final JobExecutionCoordinator coordinator;
    private final JobDispatcher dispatcher;
    private final JobEngineLifecycle lifecycle;
    private final int maxJobsPerPoll;

    public JobPoller(JobLifecycleRepository jobs, JobExecutionCoordinator coordinator, JobDispatcher dispatcher,
                     JobEngineLifecycle lifecycle, JobEngineProperties properties) {
        this.jobs = jobs;
        this.coordinator = coordinator;
        this.dispatcher = dispatcher;
        this.lifecycle = lifecycle;
        this.maxJobsPerPoll = properties.getMaxJobsPerPoll();
    }

    @Scheduled(fixedDelayString = "${job-engine.polling-interval-ms:30000}",
            initialDelayString = "${job-engine.initial-delay-ms:5000}")
    public void scheduledPoll() {
        if (!lifecycle.isRunning()) {
            return;
        }
        try {
            pollOnce();
        } catch (RuntimeException ex) {
            log.error("Job poll failed; retrying at the next interval", ex);
        }
    }

    /** One poll. Returns the number of jobs dispatched. Public so tests can drive polling. */
    public int pollOnce() {
        int limit = Math.min(maxJobsPerPoll, dispatcher.availableCapacity());
        if (limit == 0) {
            log.debug("Poll skipped: all workers busy");
            return 0;
        }
        List<ClaimCandidate> candidates = jobs.findClaimCandidates(limit);
        int dispatched = 0;
        for (ClaimCandidate candidate : candidates) {
            if (!dispatcher.tryReserve()) {
                break;
            }
            Optional<ClaimedJob> claimed;
            try {
                claimed = coordinator.tryClaim(candidate);
            } catch (RuntimeException ex) {
                dispatcher.cancelReservation();
                log.error("Claim failed: jobId={} tenantId={} workerId={}",
                        candidate.jobId(), candidate.tenantId(), coordinator.worker().id(), ex);
                continue;
            }
            if (claimed.isEmpty()) {
                dispatcher.cancelReservation();
                continue;
            }
            // The claim transaction has committed: only now is the job handed to a worker.
            if (dispatcher.dispatch(claimed.get())) {
                dispatched++;
            }
        }
        if (!candidates.isEmpty()) {
            log.debug("Poll finished: candidates={} dispatched={}", candidates.size(), dispatched);
        }
        return dispatched;
    }
}
