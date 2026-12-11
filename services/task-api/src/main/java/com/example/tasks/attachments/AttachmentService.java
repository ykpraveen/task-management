package com.example.tasks.attachments;

import com.example.tasks.attachments.AttachmentValidationService.ValidatedFile;
import com.example.tasks.domain.ActivityEvent;
import com.example.tasks.domain.Attachment;
import com.example.tasks.domain.OutboxEvent;
import com.example.tasks.domain.Task;
import com.example.tasks.operations.ApiException;
import com.example.tasks.operations.ProblemCode;
import com.example.tasks.persistence.ActivityEventRepository;
import com.example.tasks.persistence.AttachmentRepository;
import com.example.tasks.persistence.AttachmentRepository.AttachmentPosition;
import com.example.tasks.persistence.TaskOutboxRepository;
import com.example.tasks.persistence.TaskRepository;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Private, idempotent attachment uploads (data-model.md, Attachment; plan.md, staged upload
 * workflow; FR-026..FR-028). PostgreSQL and object storage are not one transaction, so an upload
 * is a staged workflow:
 * <ol>
 *   <li>Only a current participant may upload (404 otherwise), checked before anything is staged.</li>
 *   <li>A short transaction records a STAGING row under the task lock, keyed by the upload
 *       operation ID (the request's Idempotency-Key), with a fresh opaque object key.</li>
 *   <li>The content streams to storage with no transaction open, bounded at
 *       {@link AttachmentValidationService#MAX_BYTES}; the stored object is then validated.</li>
 *   <li>Finalization rechecks access under the task lock and, in one transaction, marks the row
 *       READY and appends the {@code attachment_added} history and outbox event. The task's
 *       fields and version do not change.</li>
 * </ol>
 * Any failure deletes the staged object and marks the row FAILED; when the delete fails the row
 * stays STAGING and {@link StagingCleanupJob} removes the object later.
 *
 * <p>Retrying an operation ID: READY returns the same attachment after an access recheck when
 * the file name and checksum match (otherwise {@code IDEMPOTENCY_CONFLICT}); STAGING younger than
 * {@link #STAGING_TIMEOUT} is {@code OPERATION_IN_PROGRESS}; an older STAGING or a FAILED row
 * restarts staging on the same row. There is never a second row, history entry or outbox event.
 */
@Service
public class AttachmentService {

    public static final Duration STAGING_TIMEOUT = Duration.ofMinutes(15);

    private static final Logger log = LoggerFactory.getLogger(AttachmentService.class);

    private final TaskRepository tasks;
    private final AttachmentRepository attachments;
    private final ActivityEventRepository activity;
    private final TaskOutboxRepository outbox;
    private final ObjectStorage storage;
    private final AttachmentValidationService validation;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public AttachmentService(TaskRepository tasks, AttachmentRepository attachments, ActivityEventRepository activity,
            TaskOutboxRepository outbox, ObjectStorage storage, AttachmentValidationService validation,
            PlatformTransactionManager transactionManager, Clock clock) {
        this.tasks = tasks;
        this.attachments = attachments;
        this.activity = activity;
        this.outbox = outbox;
        this.storage = storage;
        this.validation = validation;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public Attachment upload(UUID actor, long taskId, UUID uploadOperationId, String filename,
            String declaredContentType, InputStream content) {
        Objects.requireNonNull(uploadOperationId, "uploadOperationId");
        String name = AttachmentValidationService.sanitizeFilename(filename);
        requireParticipant(actor, taskId);

        Optional<Attachment> previous = attachments.findByOperation(uploadOperationId);
        if (previous.isPresent()) {
            Attachment existing = previous.get();
            requireSameOperation(existing, actor, taskId);
            switch (existing.state()) {
                case READY -> {
                    return replay(existing, name, content);
                }
                case STAGING -> {
                    if (!isAbandoned(existing)) {
                        throw inProgress();
                    }
                    // A crashed attempt may have left a partial object; remove it before restarting.
                    deleteObject(existing.objectKey());
                }
                case FAILED -> {
                    // The staged object is already gone; restart on the same row.
                }
            }
        }
        validation.requireSupported(name, declaredContentType);

        Attachment staged = stage(actor, taskId, uploadOperationId, name, previous.orElse(null));
        ValidatedFile file = streamAndValidate(staged, declaredContentType, content);
        return finalizeUpload(actor, staged, file);
    }

    /** A READY attachment of the task, for current participants only. */
    public Attachment get(UUID actor, long taskId, long attachmentId) {
        requireParticipant(actor, taskId);
        return attachments.findReady(taskId, attachmentId).orElseThrow(ApiException::notFound);
    }

    /** READY attachments in {@code (createdAt, id)} order, including those added before the caller's assignment. */
    public List<Attachment> list(UUID actor, long taskId, AttachmentPosition after, int limit) {
        requireParticipant(actor, taskId);
        return attachments.listReady(taskId, after, limit);
    }

    // ------------------------------------------------------------------ staging

    private Attachment stage(UUID actor, long taskId, UUID operation, String name, Attachment previous) {
        try {
            return transaction.execute(status -> {
                lockForParticipant(actor, taskId);
                Optional<Attachment> current = attachments.findByOperation(operation);
                Instant now = now();
                String objectKey = newObjectKey();
                if (previous == null) {
                    if (current.isPresent()) {
                        requireSameOperation(current.get(), actor, taskId);
                        throw inProgress();
                    }
                    return attachments.insert(Attachment.staging(taskId, actor, name, objectKey, now, operation));
                }
                // Restart only the attempt we inspected; anything else means a concurrent retry won.
                if (current.isEmpty() || !sameAttempt(current.get(), previous)) {
                    throw inProgress();
                }
                Attachment restaged = previous.restaged(name, objectKey, now);
                attachments.update(restaged);
                return restaged;
            });
        } catch (DuplicateKeyException e) {
            // A concurrent first attempt inserted the row after our check.
            attachments.findByOperation(operation).ifPresent(row -> requireSameOperation(row, actor, taskId));
            throw inProgress();
        }
    }

    private ValidatedFile streamAndValidate(Attachment staged, String declaredContentType, InputStream content) {
        MeteredInputStream received = new MeteredInputStream(content, AttachmentValidationService.MAX_BYTES);
        try {
            storage.put(staged.objectKey(), received);
        } catch (IOException | RuntimeException e) {
            ApiException failure;
            if (received.exceeded()) {
                failure = AttachmentValidationService.tooLarge();
            } else if (received.sourceFailure() != null) {
                failure = ApiException.validation("file", "UPLOAD_INCOMPLETE",
                        "The upload was interrupted before the whole file arrived. Try again.");
            } else {
                log.warn("attachment staging failed for attachment {}: {}", staged.id(), e.getClass().getSimpleName());
                failure = storageUnavailable();
            }
            abandon(staged);
            throw failure;
        }

        ValidatedFile file;
        try (InputStream stored = storage.open(staged.objectKey(), 0, received.count())) {
            file = validation.validate(staged.originalFilename(), declaredContentType, stored);
        } catch (ApiException e) {
            abandon(staged);
            throw e;
        } catch (IOException | RuntimeException e) {
            log.warn("attachment validation read failed for attachment {}: {}", staged.id(), e.getClass().getSimpleName());
            abandon(staged);
            throw storageUnavailable();
        }
        // The validated bytes must be exactly the bytes we received.
        if (file.sizeBytes() != received.count() || !file.checksum().equals(received.checksum())) {
            log.warn("stored object of attachment {} differs from the received content", staged.id());
            abandon(staged);
            throw storageUnavailable();
        }
        return file;
    }

    private Attachment finalizeUpload(UUID actor, Attachment staged, ValidatedFile file) {
        try {
            return transaction.execute(status -> {
                Task task = lockForParticipant(actor, staged.taskId());
                Attachment current = attachments.findByOperation(staged.uploadOperationId())
                        .filter(row -> sameAttempt(row, staged))
                        .orElseThrow(() -> ApiException.validation("file", "UPLOAD_INCOMPLETE",
                                "The upload took too long and was discarded. Try again."));
                Instant now = now();
                Attachment ready = current.ready(file.contentType(), file.sizeBytes(), file.checksum(), now);
                attachments.update(ready);
                activity.append(ActivityEvent.attachmentAdded(task.id(), actor, now, ready.id()));
                outbox.insert(OutboxEvent.forParticipants(task, actor, ActivityEvent.ATTACHMENT_ADDED, now));
                return ready;
            });
        } catch (RuntimeException e) {
            abandon(staged);
            throw e;
        }
    }

    /** Deletes the staged object, then marks the attempt FAILED; leaves it STAGING when the delete fails. */
    private void abandon(Attachment staged) {
        try {
            storage.delete(staged.objectKey());
        } catch (IOException | RuntimeException e) {
            log.warn("could not delete staged object of attachment {}; left for cleanup: {}", staged.id(),
                    e.getClass().getSimpleName());
            return;
        }
        try {
            attachments.markFailed(staged);
        } catch (RuntimeException e) {
            log.warn("could not mark attachment {} failed; cleanup will retry: {}", staged.id(),
                    e.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ replay

    private Attachment replay(Attachment existing, String name, InputStream content) {
        MeteredInputStream received = new MeteredInputStream(content, AttachmentValidationService.MAX_BYTES);
        try {
            received.drain();
        } catch (IOException e) {
            if (received.sourceFailure() != null) {
                throw ApiException.validation("file", "UPLOAD_INCOMPLETE",
                        "The upload was interrupted before the whole file arrived. Try again.");
            }
            throw idempotencyConflict();
        }
        if (!existing.originalFilename().equals(name) || !existing.checksum().equals(received.checksum())) {
            throw idempotencyConflict();
        }
        return existing;
    }

    // ------------------------------------------------------------------ helpers

    private Task requireParticipant(UUID actor, long taskId) {
        return tasks.find(taskId).filter(task -> task.isParticipant(actor)).orElseThrow(ApiException::notFound);
    }

    private Task lockForParticipant(UUID actor, long taskId) {
        return tasks.findForUpdate(taskId).filter(task -> task.isParticipant(actor)).orElseThrow(ApiException::notFound);
    }

    private static void requireSameOperation(Attachment row, UUID actor, long taskId) {
        if (!row.uploaderId().equals(actor) || row.taskId() != taskId) {
            throw idempotencyConflict();
        }
    }

    private boolean isAbandoned(Attachment staging) {
        return staging.createdAt().isBefore(now().minus(STAGING_TIMEOUT));
    }

    private static boolean sameAttempt(Attachment row, Attachment attempt) {
        return row.id().equals(attempt.id()) && row.state() == attempt.state()
                && row.objectKey().equals(attempt.objectKey()) && row.createdAt().equals(attempt.createdAt());
    }

    private void deleteObject(String objectKey) {
        try {
            storage.delete(objectKey);
        } catch (IOException | RuntimeException e) {
            log.warn("could not delete an abandoned staged object: {}", e.getClass().getSimpleName());
            throw storageUnavailable();
        }
    }

    /** Opaque and random: derived from neither the file name nor the task. */
    private static String newObjectKey() {
        return "attachments/" + UUID.randomUUID();
    }

    /** PostgreSQL keeps microseconds; truncating keeps returned values equal to stored ones. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException inProgress() {
        return new ApiException(ProblemCode.OPERATION_IN_PROGRESS,
                "This upload is still in progress. Try again in a few minutes.");
    }

    private static ApiException idempotencyConflict() {
        return new ApiException(ProblemCode.IDEMPOTENCY_CONFLICT,
                "This upload key was already used for a different file.");
    }

    private static ApiException storageUnavailable() {
        return new ApiException(ProblemCode.DEPENDENCY_UNAVAILABLE, "File storage is unavailable. Try again later.");
    }
}
