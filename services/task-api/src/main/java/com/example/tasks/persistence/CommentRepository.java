package com.example.tasks.persistence;

import com.example.tasks.domain.Comment;
import java.time.Instant;
import java.util.List;

/** Append-only comments in {@code task.comment}. */
public interface CommentRepository {

    /** Inserts a comment without an ID and returns it with the generated ID. */
    Comment insert(Comment comment);

    /** Comments of a task strictly after {@code after} (null = from the start) in {@code (createdAt, id)} order. */
    List<Comment> listByTask(long taskId, CommentPosition after, int limit);

    /** Keyset position of the last comment on a page. */
    record CommentPosition(Instant createdAt, long id) {
    }
}
