/*
 * Assumed contract for the comment and attachment HTTP API and schema (T057, T060, T062). The service
 * types, repositories, ObjectStorage port and validation rules are stated in the header of
 * com.example.tasks.attachments.AttachmentServiceTest; this file adds what PostgreSQL and HTTP expose.
 *
 * Schema (V<next>__comments_attachments.sql, owned by task_owner, used by task_app)
 * - task.comment(id bigint identity, task_id -> task.task, author_id uuid, text, created_at timestamptz);
 *   append-only; index (task_id, created_at, id).
 * - task.attachment(id bigint identity, task_id -> task.task, uploader_id uuid, original_filename,
 *   content_type, size_bytes, object_key, checksum, state staging|ready|failed, created_at, finalized_at,
 *   upload_operation_id uuid unique); content_type, size_bytes (1..10,000,000), checksum and finalized_at
 *   are required when ready and may be null while staging/failed; index (task_id, created_at, id).
 * - task.activity_event accepts the types comment_added and attachment_added; comment_id and attachment_id
 *   gain foreign keys.
 * - task.task_outbox (V2, extended by V4 in T087; task creation also writes its own task_assigned row): event_id bigint identity, task_id, event_type,
 *   schema_version (1), actor_id uuid, recipient_ids uuid[], created_at, available_at, state (default
 *   'pending'), attempt_count (default 0). Rows hold no comment text, filename or object key.
 * - A comment's row, its history event, its outbox event and its Idempotency-Key receipt commit in one
 *   transaction; so do an attachment's ready update, history event and outbox event.
 *
 * HTTP (TaskContentController)
 * - POST /api/v1/tasks/{id}/comments {"text"} with Idempotency-Key, no If-Match -> 201 Comment
 *   {id, taskId, author{id,displayName,email}, text, createdAt}; replay -> same response; same key with
 *   another body -> 409 IDEMPOTENCY_CONFLICT; invalid text -> 422 with fieldErrors[].field "text".
 * - GET /api/v1/tasks/{id}/comments?limit&cursor -> {items, nextCursor}, (createdAt, id) order.
 * - POST /api/v1/tasks/{id}/attachments multipart "file" with Idempotency-Key (= upload_operation_id)
 *   -> 201 Attachment {id, taskId, name, contentType, sizeBytes, uploader, createdAt}, never objectKey,
 *   checksum, state or operation ID; 413 PAYLOAD_TOO_LARGE, 415 UNSUPPORTED_CONTENT.
 * - GET /api/v1/tasks/{id}/attachments -> ready attachments only, same page shape.
 * - GET /api/v1/tasks/{id}/attachments/{attachmentId}/content: access rechecked on every request;
 *   streamed through the API from ObjectStorage (never a redirect or Location); 200, or 206 with
 *   Content-Range "bytes first-last/size" for one satisfiable Range, 416 with "bytes * /size" (no space)
 *   for an unsatisfiable one; Content-Type the stored detected type, Content-Length, Accept-Ranges: bytes,
 *   Cache-Control containing no-store, X-Content-Type-Options: nosniff, Content-Disposition "attachment"
 *   with the sanitized name. Unknown, staging, failed, other-task and inaccessible IDs -> 404 NOT_FOUND,
 *   also when a Range header is present.
 * - The task version (ETag) is not changed by comments or uploads.
 * - The ObjectStorage bean is replaced here by an in-memory fake through @TestBean.
 */
package com.example.tasks.api;

import static com.example.tasks.api.TaskApiIntegrationTest.ADMIN;
import static com.example.tasks.api.TaskApiIntegrationTest.APP_PASSWORD;
import static com.example.tasks.api.TaskApiIntegrationTest.ASSIGNEE;
import static com.example.tasks.api.TaskApiIntegrationTest.CREATOR;
import static com.example.tasks.api.TaskApiIntegrationTest.JDBC_URL;
import static com.example.tasks.api.TaskApiIntegrationTest.OUTSIDER;
import static com.example.tasks.api.TaskApiIntegrationTest.REPLACEMENT;
import static com.example.tasks.api.TaskApiIntegrationTest.as;
import static com.example.tasks.api.TaskApiIntegrationTest.expectFieldError;
import static com.example.tasks.api.TaskApiIntegrationTest.expectNotFound;
import static com.example.tasks.api.TaskApiIntegrationTest.expectProblem;
import static com.example.tasks.api.TaskApiIntegrationTest.mutate;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.tasks.attachments.ObjectStorage;
import com.jayway.jsonpath.JsonPath;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

/**
 * Comments and attachments end to end against real PostgreSQL, on the database, roles, users and
 * token stub of {@link TaskApiIntegrationTest}; only private object storage is an in-memory fake.
 *
 * <p>Covers T054: comments and files commit atomically with their history and an outbox event that
 * is ready for delivery (FR-028), current participants read content that predates their assignment
 * (FR-027), and a former assignee is denied every new download, plain or Range, including on a
 * copied content URL that worked before the reassignment (SC-013).
 */
@SpringBootTest(properties = {
        "management.server.port=",
        "internal.callers.notifications.token=notifications-token-0123456789",
        "internal.callers.operator.token=operator-token-0123456789",
        "storage.secret-key=test-storage-secret"})
@AutoConfigureMockMvc
class TaskContentIntegrationTest {

    static final InMemoryObjectStorage STORAGE = new InMemoryObjectStorage();

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> JDBC_URL);
        registry.add("spring.datasource.username", () -> "task_app");
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
        registry.add("tasks.default-time-zone", () -> "Europe/Berlin");
    }

    @Autowired
    MockMvc mvc;

    @MockitoBean
    JwtDecoder jwtDecoder;

    @TestBean
    ObjectStorage storage;

    static ObjectStorage storage() {
        return STORAGE;
    }

    @BeforeEach
    void reset() {
        ADMIN.execute("drop trigger if exists test_fail_outbox on task.task_outbox");
        ADMIN.execute("truncate task.task_outbox, task.comment, task.attachment, task.mutation_receipt, "
                + "task.activity_event, task.deadline_request, task.task cascade");
        ADMIN.update("update auth.users set banned_until = null, deleted_at = null");
        STORAGE.objects.clear();
        when(jwtDecoder.decode(anyString())).thenAnswer(invocation -> {
            String token = invocation.getArgument(0);
            if (!token.startsWith("user.")) {
                throw new BadJwtException("invalid");
            }
            return Jwt.withTokenValue(token).header("alg", "ES256").subject(token.substring("user.".length()))
                    .claim("role", "authenticated").audience(List.of("authenticated"))
                    .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600)).build();
        });
    }

    // ------------------------------------------------------------------ comments

    @Nested
    class Comments {

        @Test
        void bothParticipantsCommentAndReadTheThreadInOrder() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Discuss");

            mvc.perform(mutate(ASSIGNEE, post("/api/v1/tasks/" + id + "/comments"), null, "{\"text\":\"  Draft is up  \"}"))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.id").isString())
                    .andExpect(jsonPath("$.taskId").value(id))
                    .andExpect(jsonPath("$.text").value("Draft is up"))
                    .andExpect(jsonPath("$.author.id").value(ASSIGNEE.toString()))
                    .andExpect(jsonPath("$.author.displayName").value("Avery Assignee"))
                    .andExpect(jsonPath("$.createdAt").isString());
            comment(CREATOR, id, "Looks good");

            mvc.perform(as(CREATOR, get("/api/v1/tasks/" + id + "/comments")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[*].text").value(contains("Draft is up", "Looks good")))
                    .andExpect(jsonPath("$.items[*].author.id")
                            .value(contains(ASSIGNEE.toString(), CREATOR.toString())))
                    .andExpect(jsonPath("$.nextCursor").value(nullValue()));
            assertThat(etag(id)).as("comments do not change the task version").isEqualTo("\"1\"");
        }

        @Test
        void orderIsCreatedAtThenIdAcrossPages() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Ordering");
            long later = insertComment(id, ASSIGNEE, "later instant, first id", "2026-11-20T10:00:01Z");
            long tieFirst = insertComment(id, CREATOR, "tie, lower id", "2026-11-20T10:00:00Z");
            long tieSecond = insertComment(id, ASSIGNEE, "tie, higher id", "2026-11-20T10:00:00Z");

            MvcResult first = mvc.perform(as(ASSIGNEE, get("/api/v1/tasks/" + id + "/comments").param("limit", "2")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[*].id")
                            .value(contains(String.valueOf(tieFirst), String.valueOf(tieSecond))))
                    .andExpect(jsonPath("$.nextCursor").isString())
                    .andReturn();
            String cursor = JsonPath.read(first.getResponse().getContentAsString(), "$.nextCursor");

            mvc.perform(as(ASSIGNEE, get("/api/v1/tasks/" + id + "/comments").param("limit", "2").param("cursor", cursor)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[*].id").value(contains(String.valueOf(later))))
                    .andExpect(jsonPath("$.nextCursor").value(nullValue()));
        }

        @Test
        void aCommentCommitsWithItsHistoryOutboxEventAndReceipt() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Atomic comment");
            String key = UUID.randomUUID().toString();

            String commentId = JsonPath.read(mvc.perform(mutate(ASSIGNEE, post("/api/v1/tasks/" + id + "/comments"), null,
                            "{\"text\":\"Private remark about salaries\"}", key))
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.id");

            String commentTx = ADMIN.queryForObject("select xmin::text from task.comment where id = ?", String.class,
                    Long.parseLong(commentId));
            assertThat(ADMIN.queryForObject("select xmin::text from task.activity_event where comment_id = ? "
                    + "and type = 'comment_added'", String.class, Long.parseLong(commentId))).isEqualTo(commentTx);
            assertThat(ADMIN.queryForObject("select xmin::text from task.task_outbox where task_id = ? "
                    + "and event_type = 'comment_added'", String.class, Long.parseLong(id))).isEqualTo(commentTx);
            assertThat(ADMIN.queryForObject("select xmin::text from task.mutation_receipt where actor_id = ? "
                    + "and idempotency_key = ?", String.class, ASSIGNEE, UUID.fromString(key))).isEqualTo(commentTx);

            assertReadyOutboxEvent(id, "comment_added", ASSIGNEE, CREATOR);
            assertOutboxHoldsNo(id, "salaries");

            mvc.perform(as(CREATOR, get("/api/v1/tasks/" + id + "/history")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[?(@.type == 'comment_added')].commentId", hasItem(commentId)))
                    .andExpect(jsonPath("$.items[?(@.type == 'comment_added')].actor.id", hasItem(ASSIGNEE.toString())));
        }

        @Test
        void aCommentThatCannotBeHandedOffIsNotSavedAtAll() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Outbox down");
            failOutboxWrites();

            mvc.perform(mutate(ASSIGNEE, post("/api/v1/tasks/" + id + "/comments"), null, "{\"text\":\"Lost?\"}"))
                    .andExpect(status().is5xxServerError())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.id").doesNotExist());

            assertThat(count("select count(*) from task.comment where task_id = ?", id)).isZero();
            assertThat(count("select count(*) from task.activity_event where task_id = ? and type = 'comment_added'", id)).isZero();
            assertThat(count("select count(*) from task.mutation_receipt where actor_id = ?", ASSIGNEE)).isZero();
        }

        @Test
        void replayingACommentKeyCreatesOneComment() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Replay");
            String key = UUID.randomUUID().toString();
            String body = "{\"text\":\"Only once\"}";

            String first = mvc.perform(mutate(ASSIGNEE, post("/api/v1/tasks/" + id + "/comments"), null, body, key))
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
            mvc.perform(mutate(ASSIGNEE, post("/api/v1/tasks/" + id + "/comments"), null, body, key))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.id").value((String) JsonPath.read(first, "$.id")));
            expectProblem(mvc.perform(mutate(ASSIGNEE, post("/api/v1/tasks/" + id + "/comments"), null,
                    "{\"text\":\"Changed\"}", key)), 409, "IDEMPOTENCY_CONFLICT");

            assertThat(count("select count(*) from task.comment where task_id = ?", id)).isEqualTo(1);
            assertThat(count("select count(*) from task.activity_event where task_id = ? and type = 'comment_added'", id)).isEqualTo(1);
            assertThat(count("select count(*) from task.task_outbox where task_id = ? and event_type = 'comment_added'", id)).isEqualTo(1);
        }

        @Test
        void commentsAreAllowedOnCancelledTasks() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Cancelled but discussed");
            mvc.perform(mutate(CREATOR, post("/api/v1/tasks/" + id + "/cancel"), "1", "{\"reason\":\"Budget cut\"}"))
                    .andExpect(status().isOk());

            comment(ASSIGNEE, id, "Understood");
            comment(CREATOR, id, "Thanks");
        }

        @Test
        void invalidTextIsAFieldError() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Validation");

            expectFieldError(mvc.perform(mutate(ASSIGNEE, post("/api/v1/tasks/" + id + "/comments"), null,
                    "{\"text\":\"   \"}")), "text");
            expectFieldError(mvc.perform(mutate(ASSIGNEE, post("/api/v1/tasks/" + id + "/comments"), null,
                    "{\"text\":\"" + "x".repeat(10_001) + "\"}")), "text");
            assertThat(count("select count(*) from task.comment where task_id = ?", id)).isZero();
        }

        @Test
        void outsidersGet404() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Private thread");
            comment(ASSIGNEE, id, "Secret");

            expectNotFound(mvc.perform(as(OUTSIDER, get("/api/v1/tasks/" + id + "/comments"))));
            expectNotFound(mvc.perform(mutate(OUTSIDER, post("/api/v1/tasks/" + id + "/comments"), null, "{\"text\":\"Hi\"}")));
            assertThat(count("select count(*) from task.comment where task_id = ?", id)).isEqualTo(1);
        }
    }

    // ------------------------------------------------------------------ attachments

    @Nested
    class Attachments {

        @Test
        void anUploadFinalizesReadyMetadataHistoryAndOutboxInOneTransaction() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Atomic file");
            byte[] bytes = pdf(2_000);

            String body = mvc.perform(upload(ASSIGNEE, id, "salary-review.pdf", bytes, UUID.randomUUID().toString()))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.id").isString())
                    .andExpect(jsonPath("$.taskId").value(id))
                    .andExpect(jsonPath("$.name").value("salary-review.pdf"))
                    .andExpect(jsonPath("$.contentType").value("application/pdf"))
                    .andExpect(jsonPath("$.sizeBytes").value(2_000))
                    .andExpect(jsonPath("$.uploader.id").value(ASSIGNEE.toString()))
                    .andExpect(jsonPath("$.createdAt").isString())
                    .andExpect(jsonPath("$.objectKey").doesNotExist())
                    .andExpect(jsonPath("$.checksum").doesNotExist())
                    .andExpect(jsonPath("$.state").doesNotExist())
                    .andExpect(jsonPath("$.uploadOperationId").doesNotExist())
                    .andReturn().getResponse().getContentAsString();
            long attachmentId = Long.parseLong(JsonPath.read(body, "$.id"));

            Map<String, Object> row = ADMIN.queryForMap("""
                    select xmin::text as tx, state, size_bytes, content_type, finalized_at, object_key
                    from task.attachment where id = ?
                    """, attachmentId);
            assertThat(row.get("state")).isEqualTo("ready");
            assertThat(((Number) row.get("size_bytes")).longValue()).isEqualTo(2_000);
            assertThat(row.get("finalized_at")).isNotNull();
            assertThat((String) row.get("object_key")).doesNotContain("salary");
            assertThat(STORAGE.objects).containsOnlyKeys((String) row.get("object_key"));

            assertThat(ADMIN.queryForObject("select xmin::text from task.activity_event where attachment_id = ? "
                    + "and type = 'attachment_added'", String.class, attachmentId)).isEqualTo(row.get("tx"));
            assertThat(ADMIN.queryForObject("select xmin::text from task.task_outbox where task_id = ? "
                    + "and event_type = 'attachment_added'", String.class, Long.parseLong(id))).isEqualTo(row.get("tx"));

            assertReadyOutboxEvent(id, "attachment_added", ASSIGNEE, CREATOR);
            assertOutboxHoldsNo(id, "salary");
            assertOutboxHoldsNo(id, (String) row.get("object_key"));

            mvc.perform(as(CREATOR, get("/api/v1/tasks/" + id + "/history")))
                    .andExpect(jsonPath("$.items[?(@.type == 'attachment_added')].attachmentId",
                            hasItem(String.valueOf(attachmentId))));
            mvc.perform(as(CREATOR, get("/api/v1/tasks/" + id + "/attachments")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[*].id").value(contains(String.valueOf(attachmentId))));
            assertThat(etag(id)).as("uploads do not change the task version").isEqualTo("\"1\"");
        }

        @Test
        void anUploadThatCannotBeHandedOffNeverBecomesVisible() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Outbox down");
            failOutboxWrites();

            mvc.perform(upload(ASSIGNEE, id, "report.pdf", pdf(500), UUID.randomUUID().toString()))
                    .andExpect(status().is5xxServerError())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

            assertThat(count("select count(*) from task.attachment where task_id = ? and state = 'ready'", id)).isZero();
            assertThat(count("select count(*) from task.activity_event where task_id = ? and type = 'attachment_added'", id))
                    .isZero();
            mvc.perform(as(CREATOR, get("/api/v1/tasks/" + id + "/attachments")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        }

        @Test
        void replayingAnUploadKeyReturnsTheSameAttachment() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Replay upload");
            String key = UUID.randomUUID().toString();

            String first = mvc.perform(upload(ASSIGNEE, id, "report.pdf", pdf(700), key))
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
            mvc.perform(upload(ASSIGNEE, id, "report.pdf", pdf(700), key))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.id").value((String) JsonPath.read(first, "$.id")));

            assertThat(count("select count(*) from task.attachment where task_id = ?", id)).isEqualTo(1);
            assertThat(count("select count(*) from task.activity_event where task_id = ? and type = 'attachment_added'", id))
                    .isEqualTo(1);
            assertThat(count("select count(*) from task.task_outbox where task_id = ? and event_type = 'attachment_added'", id)).isEqualTo(1);
            assertThat(STORAGE.objects).hasSize(1);
        }

        @Test
        void rejectedFilesUseTheirProblemStatusesAndLeaveNothingVisible() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Rejections");
            byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};
            byte[] oversized = new byte[10_000_001];
            Arrays.fill(oversized, (byte) 'a');

            expectProblem(mvc.perform(upload(ASSIGNEE, id, "payload.exe", "MZ".getBytes(UTF_8), UUID.randomUUID().toString())),
                    415, "UNSUPPORTED_CONTENT");
            expectProblem(mvc.perform(upload(ASSIGNEE, id, "disguised.pdf", png, UUID.randomUUID().toString())),
                    415, "UNSUPPORTED_CONTENT");
            expectProblem(mvc.perform(upload(ASSIGNEE, id, "huge.txt", oversized, UUID.randomUUID().toString())),
                    413, "PAYLOAD_TOO_LARGE");

            assertThat(count("select count(*) from task.attachment where task_id = ? and state = 'ready'", id)).isZero();
            assertThat(count("select count(*) from task.task_outbox where task_id = ? and event_type = 'attachment_added'", id)).isZero();
            assertThat(STORAGE.objects).as("staged objects of rejected files are deleted").isEmpty();
        }

        @Test
        void stagingAndFailedRowsAreNeverListedOrDownloadable() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Half uploaded");
            long staging = insertAttachment(id, "staging");
            long failed = insertAttachment(id, "failed");
            STORAGE.objects.put("staging/raw-" + staging, pdf(100));

            mvc.perform(as(CREATOR, get("/api/v1/tasks/" + id + "/attachments")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
            expectNotFound(mvc.perform(as(CREATOR, get(contentUrl(id, staging)))));
            expectNotFound(mvc.perform(as(CREATOR, get(contentUrl(id, failed)))));
        }

        @Test
        void outsidersGet404OnEveryAttachmentOperation() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Private files");
            long attachmentId = uploaded(ASSIGNEE, id, "report.pdf", pdf(300));

            expectNotFound(mvc.perform(as(OUTSIDER, get("/api/v1/tasks/" + id + "/attachments"))));
            expectNotFound(mvc.perform(upload(OUTSIDER, id, "mine.pdf", pdf(300), UUID.randomUUID().toString())));
            expectNotFound(mvc.perform(as(OUTSIDER, get(contentUrl(id, attachmentId)))));
            expectNotFound(mvc.perform(as(OUTSIDER, get(contentUrl(id, attachmentId))).header(HttpHeaders.RANGE, "bytes=0-9")));
            assertThat(count("select count(*) from task.attachment where task_id = ?", id)).isEqualTo(1);
        }

        @Test
        void attachmentsAreOnlyReachableThroughTheirOwnTask() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Owner task");
            String other = createTask(CREATOR, ASSIGNEE, "Other task");
            long attachmentId = uploaded(ASSIGNEE, id, "report.pdf", pdf(300));

            expectNotFound(mvc.perform(as(CREATOR, get(contentUrl(other, attachmentId)))));
            expectNotFound(mvc.perform(as(CREATOR, get(contentUrl(id, attachmentId + 1)))));
        }
    }

    // ------------------------------------------------------------------ downloads

    @Nested
    class Downloads {

        @Test
        void aParticipantDownloadsTheFullFileThroughTheApiWithSafeHeaders() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Download");
            byte[] bytes = pdf(2_000);
            long attachmentId = uploaded(ASSIGNEE, id, "report.pdf", bytes);

            MockHttpServletResponse response = mvc.perform(as(CREATOR, get(contentUrl(id, attachmentId))))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "application/pdf"))
                    .andExpect(header().string(HttpHeaders.CONTENT_LENGTH, "2000"))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(header().string(HttpHeaders.ACCEPT_RANGES, "bytes"))
                    .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                    .andReturn().getResponse();

            assertThat(response.getContentAsByteArray()).isEqualTo(bytes);
            ContentDisposition disposition = ContentDisposition.parse(response.getHeader(HttpHeaders.CONTENT_DISPOSITION));
            assertThat(disposition.isAttachment()).isTrue();
            assertThat(disposition.getFilename()).isEqualTo("report.pdf");
        }

        @Test
        void aHostileFilenameCannotInjectHeaders() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Injection");
            long attachmentId = uploaded(ASSIGNEE, id, "q \"report\"\r\nX-Injected: yes.pdf", pdf(300));

            MockHttpServletResponse response = mvc.perform(as(CREATOR, get(contentUrl(id, attachmentId))))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist("X-Injected"))
                    .andReturn().getResponse();

            String header = response.getHeader(HttpHeaders.CONTENT_DISPOSITION);
            assertThat(header).startsWith("attachment").doesNotContain("\r", "\n");
            String filename = ContentDisposition.parse(header).getFilename();
            assertThat(filename).endsWith(".pdf").doesNotContain("\"", "\r", "\n", "/", "\\");

            mvc.perform(as(CREATOR, get("/api/v1/tasks/" + id + "/attachments")))
                    .andExpect(jsonPath("$.items[0].name").value(filename));
        }

        @Test
        void rangeRequestsReturnPartialContent() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Ranges");
            byte[] bytes = pdf(2_000);
            long attachmentId = uploaded(ASSIGNEE, id, "report.pdf", bytes);

            expectPartial(range(CREATOR, id, attachmentId, "bytes=0-9"), bytes, 0, 9);
            expectPartial(range(CREATOR, id, attachmentId, "bytes=100-199"), bytes, 100, 199);
            expectPartial(range(CREATOR, id, attachmentId, "bytes=1990-"), bytes, 1_990, 1_999);
            expectPartial(range(CREATOR, id, attachmentId, "bytes=-6"), bytes, 1_994, 1_999);
            assertThat(new String(Arrays.copyOfRange(bytes, 1_994, 2_000), ISO_8859_1)).isEqualTo("%%EOF\n");

            range(CREATOR, id, attachmentId, "bytes=5000-6000")
                    .andExpect(status().is(416))
                    .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes */2000"));
        }

        @Test
        void aFormerAssigneeIsDeniedNewPlainAndRangeRequestsOnACopiedUrl() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Revocation");
            byte[] bytes = pdf(2_000);
            long attachmentId = uploaded(ASSIGNEE, id, "report.pdf", bytes);
            String copiedUrl = contentUrl(id, attachmentId);

            mvc.perform(as(ASSIGNEE, get(copiedUrl))).andExpect(status().isOk());
            expectPartial(range(ASSIGNEE, id, attachmentId, "bytes=0-99"), bytes, 0, 99);

            reassign(id, REPLACEMENT);

            expectNotFound(mvc.perform(as(ASSIGNEE, get(copiedUrl))))
                    .andExpect(header().doesNotExist(HttpHeaders.CONTENT_RANGE))
                    .andExpect(header().string(HttpHeaders.CONTENT_TYPE, not(containsString("pdf"))));
            expectNotFound(mvc.perform(as(ASSIGNEE, get(copiedUrl)).header(HttpHeaders.RANGE, "bytes=100-199")))
                    .andExpect(header().doesNotExist(HttpHeaders.CONTENT_RANGE));
            expectNotFound(mvc.perform(as(ASSIGNEE, get(copiedUrl)).header(HttpHeaders.RANGE, "bytes=-6")));
            expectNotFound(mvc.perform(as(ASSIGNEE, get(copiedUrl)).header(HttpHeaders.RANGE, "bytes=5000-6000")));
            expectNotFound(mvc.perform(as(ASSIGNEE, get("/api/v1/tasks/" + id + "/attachments"))));

            expectPartial(range(REPLACEMENT, id, attachmentId, "bytes=100-199"), bytes, 100, 199);
            mvc.perform(as(CREATOR, get(copiedUrl))).andExpect(status().isOk());
        }
    }

    // ------------------------------------------------------------------ historical content

    @Nested
    class HistoricalContent {

        @Test
        void aNewAssigneeReadsCommentsFilesAndHistoryFromBeforeTheirAssignment() throws Exception {
            String id = createTask(CREATOR, ASSIGNEE, "Handover");
            comment(ASSIGNEE, id, "Draft attached");
            byte[] bytes = pdf(1_200);
            long attachmentId = uploaded(ASSIGNEE, id, "draft.pdf", bytes);
            comment(CREATOR, id, "Please finish it");

            reassign(id, REPLACEMENT);

            mvc.perform(as(REPLACEMENT, get("/api/v1/tasks/" + id + "/comments")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[*].text")
                            .value(contains("Draft attached", "Please finish it")))
                    .andExpect(jsonPath("$.items[0].author.id").value(ASSIGNEE.toString()));
            mvc.perform(as(REPLACEMENT, get("/api/v1/tasks/" + id + "/attachments")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].id").value(String.valueOf(attachmentId)))
                    .andExpect(jsonPath("$.items[0].uploader.id").value(ASSIGNEE.toString()));
            assertThat(mvc.perform(as(REPLACEMENT, get(contentUrl(id, attachmentId))))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).isEqualTo(bytes);
            mvc.perform(as(REPLACEMENT, get("/api/v1/tasks/" + id + "/history")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[*].type", hasItem("comment_added")))
                    .andExpect(jsonPath("$.items[*].type", hasItem("attachment_added")));

            comment(REPLACEMENT, id, "On it");

            expectNotFound(mvc.perform(as(ASSIGNEE, get("/api/v1/tasks/" + id + "/comments"))));
            expectNotFound(mvc.perform(mutate(ASSIGNEE, post("/api/v1/tasks/" + id + "/comments"), null,
                    "{\"text\":\"Still here\"}")));
            expectNotFound(mvc.perform(upload(ASSIGNEE, id, "late.pdf", pdf(300), UUID.randomUUID().toString())));
        }
    }

    // ------------------------------------------------------------------ helpers

    String createTask(UUID creator, UUID assignee, String title) throws Exception {
        MvcResult result = mvc.perform(mutate(creator, post("/api/v1/tasks"), null,
                        "{\"title\":\"%s\",\"assigneeId\":\"%s\"}".formatted(title, assignee)))
                .andExpect(status().isCreated()).andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    String etag(String taskId) throws Exception {
        return mvc.perform(as(CREATOR, get("/api/v1/tasks/" + taskId))).andExpect(status().isOk())
                .andReturn().getResponse().getHeader(HttpHeaders.ETAG);
    }

    void reassign(String taskId, UUID newAssignee) throws Exception {
        String version = etag(taskId).replace("\"", "");
        mvc.perform(mutate(CREATOR, patch("/api/v1/tasks/" + taskId), version,
                        "{\"assigneeId\":\"%s\"}".formatted(newAssignee)))
                .andExpect(status().isOk());
    }

    String comment(UUID author, String taskId, String text) throws Exception {
        MvcResult result = mvc.perform(mutate(author, post("/api/v1/tasks/" + taskId + "/comments"), null,
                        "{\"text\":\"%s\"}".formatted(text)))
                .andExpect(status().isCreated()).andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    static MockMultipartHttpServletRequestBuilder upload(UUID user, String taskId, String filename, byte[] bytes,
            String idempotencyKey) {
        return multipart("/api/v1/tasks/" + taskId + "/attachments")
                .file(new MockMultipartFile("file", filename, MediaType.APPLICATION_OCTET_STREAM_VALUE, bytes))
                .header(HttpHeaders.AUTHORIZATION, "Bearer user." + user)
                .header("Idempotency-Key", idempotencyKey);
    }

    long uploaded(UUID user, String taskId, String filename, byte[] bytes) throws Exception {
        MvcResult result = mvc.perform(upload(user, taskId, filename, bytes, UUID.randomUUID().toString()))
                .andExpect(status().isCreated()).andReturn();
        return Long.parseLong(JsonPath.read(result.getResponse().getContentAsString(), "$.id"));
    }

    static String contentUrl(String taskId, long attachmentId) {
        return "/api/v1/tasks/" + taskId + "/attachments/" + attachmentId + "/content";
    }

    ResultActions range(UUID user, String taskId, long attachmentId, String range) throws Exception {
        MockHttpServletRequestBuilder request = as(user, get(contentUrl(taskId, attachmentId))).header(HttpHeaders.RANGE, range);
        return mvc.perform(request);
    }

    static void expectPartial(ResultActions actions, byte[] bytes, int first, int last) throws Exception {
        MockHttpServletResponse response = actions
                .andExpect(status().isPartialContent())
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes %d-%d/%d".formatted(first, last, bytes.length)))
                .andExpect(header().string(HttpHeaders.CONTENT_LENGTH, String.valueOf(last - first + 1)))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andReturn().getResponse();
        assertThat(response.getContentAsByteArray()).isEqualTo(Arrays.copyOfRange(bytes, first, last + 1));
    }

    static void assertReadyOutboxEvent(String taskId, String eventType, UUID actor, UUID recipient) {
        Map<String, Object> event = ADMIN.queryForMap("""
                select schema_version, actor_id, array_to_string(recipient_ids, ',') as recipients, state,
                       -- The app stamps available_at with the JVM clock; allow for VM/container clock skew.
                       attempt_count, available_at <= now() + interval '1 second' as available
                from task.task_outbox where task_id = ? and event_type = ?
                """, Long.parseLong(taskId), eventType);
        assertThat(((Number) event.get("schema_version")).intValue()).isEqualTo(1);
        assertThat(event.get("actor_id")).isEqualTo(actor);
        assertThat(event.get("recipients")).as("the actor is excluded").isEqualTo(recipient.toString());
        assertThat(event.get("state")).isEqualTo("pending");
        assertThat(((Number) event.get("attempt_count")).intValue()).isZero();
        assertThat(event.get("available")).isEqualTo(true);
    }

    static void assertOutboxHoldsNo(String taskId, String text) {
        assertThat(ADMIN.queryForObject("select count(*) from task.task_outbox o where o.task_id = ? and o::text like ?",
                Long.class, Long.parseLong(taskId), "%" + text + "%")).as("outbox rows never copy %s", text).isZero();
    }

    /** Makes every outbox insert fail until the next {@link #reset()}. */
    static void failOutboxWrites() {
        ADMIN.execute("""
                create or replace function public.test_fail_outbox() returns trigger language plpgsql as $$
                begin
                    raise exception 'outbox unavailable (test)';
                end
                $$;
                create trigger test_fail_outbox before insert on task.task_outbox
                    for each row execute function public.test_fail_outbox();
                """);
    }

    static long count(String sql, Object id) {
        Object parameter = id instanceof String text ? Long.parseLong(text) : id;
        return ADMIN.queryForObject(sql, Long.class, parameter);
    }

    static long insertComment(String taskId, UUID author, String text, String createdAt) {
        return ADMIN.queryForObject("""
                insert into task.comment (task_id, author_id, text, created_at)
                values (?, ?, ?, ?::timestamptz) returning id
                """, Long.class, Long.parseLong(taskId), author, text, createdAt);
    }

    static long insertAttachment(String taskId, String state) {
        long id = ADMIN.queryForObject("""
                insert into task.attachment (task_id, uploader_id, original_filename, object_key, state, created_at,
                    upload_operation_id)
                values (?, ?, 'partial.pdf', 'staging/pending', ?, now(), ?) returning id
                """, Long.class, Long.parseLong(taskId), ASSIGNEE, state, UUID.randomUUID());
        ADMIN.update("update task.attachment set object_key = ? where id = ?", "staging/raw-" + id, id);
        return id;
    }

    static byte[] pdf(int size) {
        byte[] head = "%PDF-1.7\n%âãÏÓ\n".getBytes(ISO_8859_1);
        byte[] tail = "%%EOF\n".getBytes(ISO_8859_1);
        byte[] out = new byte[size];
        Arrays.fill(out, (byte) ' ');
        System.arraycopy(head, 0, out, 0, head.length);
        out[head.length] = '%';
        out[size - tail.length - 1] = '\n';
        System.arraycopy(tail, 0, out, size - tail.length, tail.length);
        return out;
    }

    /** Private storage stand-in; the API must stream from it rather than hand out its locations. */
    static final class InMemoryObjectStorage implements ObjectStorage {
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();

        @Override
        public void put(String objectKey, InputStream content) throws IOException {
            ByteArrayOutputStream written = new ByteArrayOutputStream();
            try {
                content.transferTo(written);
            } finally {
                objects.put(objectKey, written.toByteArray());
            }
        }

        @Override
        public InputStream open(String objectKey, long offset, long length) throws IOException {
            byte[] bytes = objects.get(objectKey);
            if (bytes == null) {
                throw new FileNotFoundException(objectKey);
            }
            int from = (int) Math.min(offset, bytes.length);
            int count = (int) Math.min(length, bytes.length - from);
            return new ByteArrayInputStream(bytes, from, count);
        }

        @Override
        public void delete(String objectKey) {
            objects.remove(objectKey);
        }
    }
}
