package com.example.tasks.attachments;

import com.example.tasks.domain.Attachment;
import com.example.tasks.persistence.AttachmentRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Removes abandoned staged uploads (plan.md: bounded cleanup with visible errors). Each run takes
 * at most {@link #BATCH_SIZE} STAGING rows older than {@link AttachmentService#STAGING_TIMEOUT},
 * oldest first, deletes each object and then marks the row FAILED. A storage error leaves the row
 * STAGING for the next run and is counted in {@code task.attachments.staging.cleanup.errors}.
 */
@Component
public class StagingCleanupJob {

    public static final int BATCH_SIZE = 100;

    private static final Logger log = LoggerFactory.getLogger(StagingCleanupJob.class);

    private final AttachmentRepository attachments;
    private final ObjectStorage storage;
    private final Clock clock;
    private final Counter cleanedCounter;
    private final Counter errorCounter;

    public StagingCleanupJob(AttachmentRepository attachments, ObjectStorage storage, MeterRegistry meters, Clock clock) {
        this.attachments = attachments;
        this.storage = storage;
        this.clock = clock;
        this.cleanedCounter = Counter.builder("task.attachments.staging.cleaned")
                .description("Abandoned staged uploads removed")
                .register(meters);
        this.errorCounter = Counter.builder("task.attachments.staging.cleanup.errors")
                .description("Abandoned staged uploads that could not be removed this run")
                .register(meters);
    }

    @Scheduled(initialDelayString = "${tasks.attachments.cleanup-initial-delay:PT1M}",
            fixedDelayString = "${tasks.attachments.cleanup-interval:PT5M}")
    void scheduledRun() {
        try {
            CleanupResult result = runOnce();
            if (result.cleaned() > 0 || result.failed() > 0) {
                log.info("staging cleanup removed {} abandoned uploads, {} failed", result.cleaned(), result.failed());
            }
        } catch (RuntimeException e) {
            // The run is retried at the next interval; the error stays visible in logs and metrics.
            errorCounter.increment();
            log.error("staging cleanup run failed: {}", e.getClass().getSimpleName());
        }
    }

    public CleanupResult runOnce() {
        Instant cutoff = clock.instant().minus(AttachmentService.STAGING_TIMEOUT);
        List<Attachment> abandoned = attachments.findStagedBefore(cutoff, BATCH_SIZE);
        int cleaned = 0;
        int failed = 0;
        for (Attachment attachment : abandoned) {
            try {
                storage.delete(attachment.objectKey());
                attachments.markFailed(attachment);
                cleaned++;
                cleanedCounter.increment();
            } catch (IOException | RuntimeException e) {
                failed++;
                errorCounter.increment();
                log.warn("could not clean up staged attachment {}: {}", attachment.id(), e.getClass().getSimpleName());
            }
        }
        return new CleanupResult(cleaned, failed);
    }

    /** Rows cleaned in a run, and rows left STAGING because cleanup failed. */
    public record CleanupResult(int cleaned, int failed) {
    }
}
