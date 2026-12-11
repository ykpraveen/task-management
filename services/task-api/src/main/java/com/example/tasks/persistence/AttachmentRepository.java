package com.example.tasks.persistence;

import com.example.tasks.domain.Attachment;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Attachment rows in {@code task.attachment}; only READY rows are ever listed or read for users. */
public interface AttachmentRepository {

    /** Inserts a staging row without an ID; a reused upload operation ID is a {@code DuplicateKeyException}. */
    Attachment insert(Attachment staging);

    Optional<Attachment> findByOperation(UUID uploadOperationId);

    /** Rewrites the mutable columns of a row that is not READY. */
    void update(Attachment attachment);

    /**
     * Marks this staging attempt FAILED after its object was deleted, unless the row has since
     * moved on (finalized, or restarted with another object key). Returns whether it was marked.
     */
    default boolean markFailed(Attachment attempt) {
        update(attempt.failed());
        return true;
    }

    Optional<Attachment> findReady(long taskId, long attachmentId);

    /** READY attachments of a task strictly after {@code after} (null = from the start) in {@code (createdAt, id)} order. */
    List<Attachment> listReady(long taskId, AttachmentPosition after, int limit);

    /** STAGING rows created before {@code cutoff}, oldest first. */
    List<Attachment> findStagedBefore(Instant cutoff, int limit);

    /** Keyset position of the last attachment on a page. */
    record AttachmentPosition(Instant createdAt, long id) {
    }
}
