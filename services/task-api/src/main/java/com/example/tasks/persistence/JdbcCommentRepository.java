package com.example.tasks.persistence;

import static com.example.tasks.persistence.JdbcTaskRepository.instant;
import static com.example.tasks.persistence.JdbcTaskRepository.timestamp;

import com.example.tasks.domain.Comment;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** JDBC access to {@code task.comment}; rows are never updated or deleted. */
@Repository
public class JdbcCommentRepository implements CommentRepository {

    private static final String COLUMNS = "id, task_id, author_id, text, created_at";

    private final JdbcTemplate jdbc;

    public JdbcCommentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Comment insert(Comment comment) {
        if (comment.id() != null) {
            throw new IllegalArgumentException("a new comment has no ID");
        }
        Long id = jdbc.queryForObject("""
                insert into task.comment (task_id, author_id, text, created_at)
                values (?, ?, ?, ?)
                returning id
                """, Long.class, comment.taskId(), comment.authorId(), comment.text(), timestamp(comment.createdAt()));
        return comment.withId(id);
    }

    @Override
    public List<Comment> listByTask(long taskId, CommentPosition after, int limit) {
        String select = "select " + COLUMNS + " from task.comment where task_id = ?";
        String order = " order by created_at, id limit ?";
        if (after == null) {
            return jdbc.query(select + order, JdbcCommentRepository::map, taskId, limit);
        }
        return jdbc.query(select + " and (created_at, id) > (?, ?)" + order, JdbcCommentRepository::map,
                taskId, timestamp(after.createdAt()), after.id(), limit);
    }

    static Comment map(ResultSet rs, int row) throws SQLException {
        return new Comment(rs.getLong("id"), rs.getLong("task_id"), rs.getObject("author_id", UUID.class),
                rs.getString("text"), instant(rs, "created_at"));
    }
}
