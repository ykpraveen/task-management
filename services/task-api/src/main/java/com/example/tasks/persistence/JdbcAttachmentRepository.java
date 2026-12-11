package com.example.tasks.persistence;

import static com.example.tasks.persistence.JdbcTaskRepository.instant;
import static com.example.tasks.persistence.JdbcTaskRepository.single;
import static com.example.tasks.persistence.JdbcTaskRepository.timestamp;

import com.example.tasks.domain.Attachment;
import com.example.tasks.domain.AttachmentState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.IncorrectUpdateSemanticsDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * JDBC access to {@code task.attachment}. Ready rows are immutable (also enforced by
 * task.attachment_guard_update); user-facing reads only ever see {@code state = 'ready'}.
 */
@Repository
public class JdbcAttachmentRepository implements AttachmentRepository {

    private static final String COLUMNS = """
            id, task_id, uploader_id, original_filename, content_type, size_bytes, object_key, checksum, state,
            created_at, finalized_at, upload_operation_id""";

    private final JdbcTemplate jdbc;

    public JdbcAttachmentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Attachment insert(Attachment staging) {
        if (staging.id() != null) {
            throw new IllegalArgumentException("a new attachment has no ID");
        }
        Long id = jdbc.queryForObject("""
                insert into task.attachment (task_id, uploader_id, original_filename, content_type, size_bytes,
                    object_key, checksum, state, created_at, finalized_at, upload_operation_id)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                returning id
                """, Long.class,
                staging.taskId(), staging.uploaderId(), staging.originalFilename(), staging.contentType(),
                staging.sizeBytes(), staging.objectKey(), staging.checksum(), staging.state().wireValue(),
                timestamp(staging.createdAt()), timestamp(staging.finalizedAt()), staging.uploadOperationId());
        return staging.withId(id);
    }

    @Override
    public Optional<Attachment> findByOperation(UUID uploadOperationId) {
        return single(jdbc.query("select " + COLUMNS + " from task.attachment where upload_operation_id = ?",
                JdbcAttachmentRepository::map, uploadOperationId));
    }

    @Override
    public void update(Attachment attachment) {
        int rows = jdbc.update("""
                update task.attachment
                set original_filename = ?, content_type = ?, size_bytes = ?, object_key = ?, checksum = ?, state = ?,
                    created_at = ?, finalized_at = ?
                where id = ? and upload_operation_id = ? and state <> 'ready'
                """,
                attachment.originalFilename(), attachment.contentType(), attachment.sizeBytes(), attachment.objectKey(),
                attachment.checksum(), attachment.state().wireValue(), timestamp(attachment.createdAt()),
                timestamp(attachment.finalizedAt()), attachment.id(), attachment.uploadOperationId());
        if (rows != 1) {
            throw new IncorrectUpdateSemanticsDataAccessException(
                    "attachment " + attachment.id() + " is missing or already ready");
        }
    }

    @Override
    public boolean markFailed(Attachment attempt) {
        return jdbc.update("""
                update task.attachment
                set state = 'failed', content_type = null, size_bytes = null, checksum = null, finalized_at = null
                where id = ? and state = 'staging' and object_key = ? and created_at = ?
                """, attempt.id(), attempt.objectKey(), timestamp(attempt.createdAt())) == 1;
    }

    @Override
    public Optional<Attachment> findReady(long taskId, long attachmentId) {
        return single(jdbc.query("select " + COLUMNS
                        + " from task.attachment where id = ? and task_id = ? and state = 'ready'",
                JdbcAttachmentRepository::map, attachmentId, taskId));
    }

    @Override
    public List<Attachment> listReady(long taskId, AttachmentPosition after, int limit) {
        String select = "select " + COLUMNS + " from task.attachment where task_id = ? and state = 'ready'";
        String order = " order by created_at, id limit ?";
        if (after == null) {
            return jdbc.query(select + order, JdbcAttachmentRepository::map, taskId, limit);
        }
        return jdbc.query(select + " and (created_at, id) > (?, ?)" + order, JdbcAttachmentRepository::map,
                taskId, timestamp(after.createdAt()), after.id(), limit);
    }

    @Override
    public List<Attachment> findStagedBefore(Instant cutoff, int limit) {
        return jdbc.query("select " + COLUMNS
                        + " from task.attachment where state = 'staging' and created_at < ? order by created_at, id limit ?",
                JdbcAttachmentRepository::map, timestamp(cutoff), limit);
    }

    static Attachment map(ResultSet rs, int row) throws SQLException {
        return new Attachment(
                rs.getLong("id"),
                rs.getLong("task_id"),
                rs.getObject("uploader_id", UUID.class),
                rs.getString("original_filename"),
                rs.getString("content_type"),
                rs.getObject("size_bytes", Long.class),
                rs.getString("object_key"),
                rs.getString("checksum"),
                AttachmentState.fromWire(rs.getString("state")),
                instant(rs, "created_at"),
                instant(rs, "finalized_at"),
                rs.getObject("upload_operation_id", UUID.class));
    }
}
