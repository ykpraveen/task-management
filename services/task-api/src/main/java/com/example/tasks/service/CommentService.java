package com.example.tasks.service;

import com.example.tasks.domain.ActivityEvent;
import com.example.tasks.domain.Comment;
import com.example.tasks.domain.OutboxEvent;
import com.example.tasks.domain.Task;
import com.example.tasks.operations.ApiException;
import com.example.tasks.persistence.ActivityEventRepository;
import com.example.tasks.persistence.CommentRepository;
import com.example.tasks.persistence.CommentRepository.CommentPosition;
import com.example.tasks.persistence.TaskOutboxRepository;
import com.example.tasks.persistence.TaskRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Append-only task comments (data-model.md, Comment; FR-027, FR-028). Only current participants
 * may add or read comments, on a task in any status including Done and Cancelled; everyone else
 * gets 404. A comment, its {@code comment_added} history and its outbox event commit together
 * without changing the task's fields or version.
 */
@Service
@Transactional
public class CommentService {

    private final TaskRepository tasks;
    private final CommentRepository comments;
    private final ActivityEventRepository activity;
    private final TaskOutboxRepository outbox;
    private final Clock clock;

    public CommentService(TaskRepository tasks, CommentRepository comments, ActivityEventRepository activity,
            TaskOutboxRepository outbox, Clock clock) {
        this.tasks = tasks;
        this.comments = comments;
        this.activity = activity;
        this.outbox = outbox;
        this.clock = clock;
    }

    /**
     * Adds a plain-text comment. The text is trimmed and must be 1..10,000 characters without
     * control characters other than TAB, LF and CR; markup is stored verbatim and escaped on display.
     */
    public Comment add(UUID actor, long taskId, String text) {
        // Lock the task first, like every task mutation, so a concurrent reassignment cannot
        // interleave between the access check and the insert.
        Task task = tasks.findForUpdate(taskId).filter(t -> t.isParticipant(actor)).orElseThrow(ApiException::notFound);
        String normalized = validText(text);

        Instant now = clock.instant();
        Comment comment = comments.insert(new Comment(null, task.id(), actor, normalized, now));
        activity.append(ActivityEvent.commentAdded(task.id(), actor, now, comment.id()));
        outbox.insert(OutboxEvent.forParticipants(task, actor, ActivityEvent.COMMENT_ADDED, now));
        return comment;
    }

    /** Comments in {@code (createdAt, id)} order, including those written before the caller's assignment. */
    @Transactional(readOnly = true)
    public List<Comment> list(UUID actor, long taskId, CommentPosition after, int limit) {
        tasks.find(taskId).filter(t -> t.isParticipant(actor)).orElseThrow(ApiException::notFound);
        return comments.listByTask(taskId, after, limit);
    }

    static String validText(String value) {
        String text = value == null ? "" : value.strip();
        if (text.isEmpty()) {
            throw ApiException.validation("text", "REQUIRED", "Enter a comment.");
        }
        if (Task.length(text) > Comment.TEXT_MAX) {
            throw ApiException.validation("text", "TOO_LONG", "A comment can be at most 10,000 characters.");
        }
        if (text.codePoints().anyMatch(CommentService::isDisallowedControl)) {
            throw ApiException.validation("text", "INVALID_CHARACTERS",
                    "A comment cannot contain control characters other than tabs and line breaks.");
        }
        return text;
    }

    private static boolean isDisallowedControl(int codePoint) {
        return Character.isISOControl(codePoint) && codePoint != '\t' && codePoint != '\n' && codePoint != '\r';
    }
}
