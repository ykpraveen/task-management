/*
 * Assumed contract for comments and attachments (T057–T062), shared with
 * com.example.tasks.api.TaskContentIntegrationTest. Nothing here exists yet; this test drives it.
 *
 * domain
 * - record Comment(Long id, Long taskId, UUID authorId, String text, Instant createdAt);
 *   Comment.TEXT_MAX = 10_000 (code points, like Task.length); withId(long).
 * - enum AttachmentState { STAGING, READY, FAILED } (wire/db values staging|ready|failed).
 * - record Attachment(Long id, Long taskId, UUID uploaderId, String originalFilename, String contentType,
 *       Long sizeBytes, String objectKey, String checksum, AttachmentState state, Instant createdAt,
 *       Instant finalizedAt, UUID uploadOperationId); withId(long). contentType, sizeBytes, checksum and
 *   finalizedAt are null while STAGING and set when READY. originalFilename is the sanitized display name.
 *   objectKey is opaque (derived from neither filename nor task). Invariant: FAILED means the staged object
 *   has been deleted; a STAGING row may still have an object in storage.
 * - ActivityEvent gains types COMMENT_ADDED = "comment_added" and ATTACHMENT_ADDED = "attachment_added"
 *   and the nullable components/accessors Long commentId() and Long attachmentId(). These events carry
 *   empty changes; the comment or attachment is referenced by ID only.
 * - record OutboxEvent(Long eventId, Long taskId, String eventType, int schemaVersion, UUID actorId,
 *       List<UUID> recipientIds, Instant createdAt, Instant availableAt); withEventId(long).
 *   eventType reuses the activity type ("comment_added", "attachment_added"); schemaVersion 1; recipients
 *   are the current participants other than the actor. No comment text, filename or object key.
 *
 * persistence (JDBC implementations in T057–T060; in-memory fakes below)
 * - interface CommentRepository { Comment insert(Comment); List<Comment> listByTask(long taskId,
 *       CommentPosition after, int limit); record CommentPosition(Instant createdAt, long id) }
 *   listByTask returns comments strictly after `after` (null = from the start) ordered by (createdAt, id).
 * - interface AttachmentRepository {
 *       Attachment insert(Attachment staging);          // DuplicateKeyException on a reused uploadOperationId
 *       Optional<Attachment> findByOperation(UUID uploadOperationId);
 *       void update(Attachment attachment);             // rewrites the mutable columns of that id
 *       Optional<Attachment> findReady(long taskId, long attachmentId);
 *       List<Attachment> listReady(long taskId, AttachmentPosition after, int limit);   // (createdAt, id)
 *       List<Attachment> findStagedBefore(Instant cutoff, int limit);  // STAGING only, oldest first
 *       record AttachmentPosition(Instant createdAt, long id) }
 * - interface TaskOutboxRepository { OutboxEvent insert(OutboxEvent event); }  (table task.task_outbox)
 *
 * attachments
 * - interface ObjectStorage (private bucket port; no URL-producing method):
 *       void put(String objectKey, InputStream content) throws IOException;  // may leave a partial object
 *       InputStream open(String objectKey, long offset, long length) throws IOException;
 *       void delete(String objectKey) throws IOException;                     // missing object is not an error
 * - AttachmentValidationService(): ValidatedFile validate(String filename, String declaredContentType,
 *       InputStream content) throws IOException (IOException only for a failing stream);
 *   static String sanitizeFilename(String); record ValidatedFile(String filename, String contentType,
 *       long sizeBytes, String checksum) with checksum "sha256:<64 hex>".
 *   Constants MAX_BYTES = 10_000_000, MAX_ARCHIVE_ENTRIES = 1_000,
 *   MAX_ARCHIVE_UNCOMPRESSED_BYTES = 100_000_000, MAX_ENTRY_PATH_DEPTH = 16.
 *   Formats by extension (case-insensitive) and sniffed content, which must agree:
 *   .pdf application/pdf (%PDF-), .png image/png (signature), .jpg/.jpeg image/jpeg (FF D8 FF),
 *   .txt text/plain (strict UTF-8, optional BOM, no control characters but TAB/LF/CR/FF, and not sniffed as
 *   another format), .docx/.xlsx the OOXML types ([Content_Types].xml declaring the wordprocessingml /
 *   spreadsheetml main part, word/document.xml / xl/workbook.xml present). The stored type is the detected
 *   one; a declared multipart type other than null, application/octet-stream or the detected type is a
 *   mismatch. Archive inspection counts actually inflated bytes (never declared sizes), stops at the limits,
 *   rejects traversal/absolute/too-deep entry names, does not recurse into nested archives and parses XML
 *   without DTDs or external entities.
 *   Failures: unsupported, mismatched or malformed content -> ApiException UNSUPPORTED_CONTENT (415);
 *   more than MAX_BYTES -> PAYLOAD_TOO_LARGE (413) without reading the rest of the stream;
 *   empty file -> VALIDATION_FAILED (422) on field "file".
 * - AttachmentService(TaskRepository, AttachmentRepository, ActivityEventRepository, TaskOutboxRepository,
 *       ObjectStorage, AttachmentValidationService, PlatformTransactionManager, Clock);
 *   STAGING_TIMEOUT = Duration.ofMinutes(15).
 *   Attachment upload(UUID actor, long taskId, UUID uploadOperationId, String filename,
 *       String declaredContentType, InputStream content):
 *     current participant or NOT_FOUND before anything is staged; a short transaction records the STAGING
 *     row; content streams to storage and is validated with no transaction open; finalization rechecks
 *     access (NOT_FOUND) and, in one transaction, marks the row READY and appends the attachment_added
 *     history and outbox event. The task version does not change. Any failure deletes the staged object
 *     and marks the row FAILED (or leaves it STAGING for cleanup when the delete fails); an interrupted
 *     client stream is VALIDATION_FAILED on "file" with error code "UPLOAD_INCOMPLETE"; a storage failure is
 *     DEPENDENCY_UNAVAILABLE.
 *     Retrying uploadOperationId (the request's Idempotency-Key): READY -> the same attachment after an
 *     access recheck, without a new object, provided filename and checksum match, else IDEMPOTENCY_CONFLICT;
 *     STAGING younger than STAGING_TIMEOUT -> OPERATION_IN_PROGRESS (409); an older STAGING or a FAILED
 *     row -> restarts staging on the same row. Never a second row, history entry or outbox event.
 *   Attachment get(UUID actor, long taskId, long attachmentId) and List<Attachment> list(UUID actor,
 *     long taskId, AttachmentPosition after, int limit): READY only, current participants only, else
 *     NOT_FOUND.
 * - StagingCleanupJob(AttachmentRepository, ObjectStorage, MeterRegistry, Clock); BATCH_SIZE = 100;
 *   CleanupResult runOnce() with record CleanupResult(int cleaned, int failed): at most BATCH_SIZE STAGING
 *   rows created before now - STAGING_TIMEOUT; deletes each object then marks the row FAILED; a storage
 *   error leaves the row STAGING for the next run. Counters "task.attachments.staging.cleaned" and
 *   "task.attachments.staging.cleanup.errors".
 *
 * service
 * - CommentService(TaskRepository, CommentRepository, ActivityEventRepository, TaskOutboxRepository, Clock):
 *   Comment add(UUID actor, long taskId, String text): locks the task, current participant or NOT_FOUND
 *   (any status, including Done and Cancelled); text trimmed, 1..10,000 code points, no control characters
 *   except TAB/LF/CR, else VALIDATION_FAILED on "text"; markup is stored verbatim as plain text; createdAt
 *   from the clock; appends comment_added history and outbox in the same transaction; task version unchanged.
 *   List<Comment> list(UUID actor, long taskId, CommentPosition after, int limit): current participants,
 *   chronological (createdAt, id), including comments from before their assignment.
 */
package com.example.tasks.attachments;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.example.tasks.attachments.AttachmentValidationService.ValidatedFile;
import com.example.tasks.domain.ActivityEvent;
import com.example.tasks.domain.Attachment;
import com.example.tasks.domain.AttachmentState;
import com.example.tasks.domain.Comment;
import com.example.tasks.domain.OutboxEvent;
import com.example.tasks.domain.Priority;
import com.example.tasks.domain.Task;
import com.example.tasks.domain.TaskStatus;
import com.example.tasks.operations.ApiException;
import com.example.tasks.operations.ProblemCode;
import com.example.tasks.persistence.ActivityEventRepository;
import com.example.tasks.persistence.AttachmentRepository;
import com.example.tasks.persistence.AttachmentRepository.AttachmentPosition;
import com.example.tasks.persistence.CommentRepository;
import com.example.tasks.persistence.CommentRepository.CommentPosition;
import com.example.tasks.persistence.TaskOutboxRepository;
import com.example.tasks.persistence.TaskRepository;
import com.example.tasks.service.CommentService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * Comment and attachment rules without a database (data-model.md Comment and Attachment,
 * contracts/http-api.md comments/attachments, FR-027, FR-028): comment validation and order, upload
 * idempotency, format and content mismatches, the 10,000,000-byte limit, bounded DOCX/XLSX archive
 * inspection including zip bombs, interrupted staging, cleanup of abandoned stages and the access
 * recheck at finalization. All fixture bytes are generated here.
 *
 * <p>Transactions are simulated by {@link FakeTransactions}: every fake repository records the
 * transaction it was written in and is restored on rollback, and the fake storage counts calls made
 * while a transaction is open, so "no transaction while streaming" and "one transaction for ready
 * metadata, history and outbox" are observable.
 */
class AttachmentServiceTest {

    static final Instant NOW = Instant.parse("2026-11-20T09:00:00Z");

    static final UUID CREATOR = UUID.fromString("00000000-0000-4000-8000-00000000000c");
    static final UUID ASSIGNEE = UUID.fromString("00000000-0000-4000-8000-00000000000a");
    static final UUID REPLACEMENT = UUID.fromString("00000000-0000-4000-8000-00000000000b");
    static final UUID OUTSIDER = UUID.fromString("00000000-0000-4000-8000-00000000000e");

    static final long MAX = AttachmentValidationService.MAX_BYTES;
    static final String DOCX_TYPE = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    static final String XLSX_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    MutableClock clock;
    FakeTransactions transactions;
    InMemoryTasks tasks;
    InMemoryActivity activity;
    InMemoryComments comments;
    InMemoryAttachments attachments;
    InMemoryOutbox outbox;
    InMemoryStorage storage;
    SimpleMeterRegistry meters;
    AttachmentValidationService validation;
    AttachmentService service;
    CommentService commentService;
    StagingCleanupJob cleanup;

    Task task;

    @BeforeEach
    void wire() {
        clock = new MutableClock(NOW);
        transactions = new FakeTransactions();
        tasks = transactions.join(new InMemoryTasks());
        activity = transactions.join(new InMemoryActivity(transactions));
        comments = transactions.join(new InMemoryComments());
        attachments = transactions.join(new InMemoryAttachments(transactions));
        outbox = transactions.join(new InMemoryOutbox(transactions));
        storage = new InMemoryStorage(transactions);
        meters = new SimpleMeterRegistry();

        validation = new AttachmentValidationService();
        service = new AttachmentService(tasks, attachments, activity, outbox, storage, validation, transactions, clock);
        commentService = new CommentService(tasks, comments, activity, outbox, clock);
        cleanup = new StagingCleanupJob(attachments, storage, meters, clock);

        task = openTask(CREATOR, ASSIGNEE);
    }

    // ------------------------------------------------------------------ comments

    @Nested
    class Comments {

        @Test
        void eitherParticipantCommentsWithTrimmedTextHistoryAndOutbox() {
            Comment fromAssignee = commentService.add(ASSIGNEE, task.id(), "  First draft is ready \n");
            clock.advance(Duration.ofMinutes(1));
            Comment fromCreator = commentService.add(CREATOR, task.id(), "Thanks");

            assertThat(fromAssignee.id()).isPositive();
            assertThat(fromAssignee.text()).isEqualTo("First draft is ready");
            assertThat(fromAssignee.authorId()).isEqualTo(ASSIGNEE);
            assertThat(fromAssignee.taskId()).isEqualTo(task.id());
            assertThat(fromAssignee.createdAt()).isEqualTo(NOW);
            assertThat(fromCreator.createdAt()).isEqualTo(NOW.plus(Duration.ofMinutes(1)));

            assertThat(activity.rows).extracting(ActivityEvent::type).containsExactly("comment_added", "comment_added");
            assertThat(activity.rows).extracting(ActivityEvent::commentId).containsExactly(fromAssignee.id(), fromCreator.id());
            assertThat(activity.rows).extracting(ActivityEvent::actorId).containsExactly(ASSIGNEE, CREATOR);
            assertThat(activity.rows).allSatisfy(event -> {
                assertThat(event.changes()).as("comment text is referenced, not copied").isEmpty();
                assertThat(event.attachmentId()).isNull();
            });

            assertThat(outbox.rows).extracting(OutboxEvent::eventType).containsExactly("comment_added", "comment_added");
            assertThat(outbox.rows.get(0).recipientIds()).as("the actor is not notified").containsExactly(CREATOR);
            assertThat(outbox.rows.get(1).recipientIds()).containsExactly(ASSIGNEE);
            assertThat(outbox.rows).allSatisfy(event -> assertThat(event.schemaVersion()).isEqualTo(1));

            assertThat(tasks.byId(task.id()).version()).as("comments do not change task fields").isEqualTo(task.version());
        }

        @Test
        void commentsAreAllowedOnDoneAndCancelledTasks() {
            Task done = tasks.insert(new Task(null, CREATOR, ASSIGNEE, "Done", "", Priority.NORMAL, TaskStatus.DONE,
                    null, null, null, NOW, NOW, NOW, 1));
            Task cancelled = tasks.insert(new Task(null, CREATOR, ASSIGNEE, "Cancelled", "", Priority.NORMAL,
                    TaskStatus.CANCELLED, null, null, "No longer needed", NOW, NOW, null, 1));

            assertThat(commentService.add(ASSIGNEE, done.id(), "Follow-up after completion").id()).isPositive();
            assertThat(commentService.add(CREATOR, done.id(), "Noted").id()).isPositive();
            assertThat(commentService.add(ASSIGNEE, cancelled.id(), "Why was this cancelled?").id()).isPositive();
            assertThat(commentService.add(CREATOR, cancelled.id(), "Budget").id()).isPositive();
        }

        @ParameterizedTest
        @ValueSource(strings = {"", " ", "   \n\t  "})
        void rejectsBlankText(String text) {
            assertValidation(() -> commentService.add(ASSIGNEE, task.id(), text), "text");
            assertThat(comments.rows).isEmpty();
            assertThat(activity.rows).isEmpty();
            assertThat(outbox.rows).isEmpty();
        }

        @Test
        void rejectsMissingText() {
            assertValidation(() -> commentService.add(ASSIGNEE, task.id(), null), "text");
        }

        @Test
        void acceptsTenThousandCharactersCountedAsCodePointsAfterTrimming() {
            String emoji = "\uD83D\uDCDD"; // one code point, two UTF-16 units
            assertThat(commentService.add(ASSIGNEE, task.id(), emoji.repeat(Comment.TEXT_MAX)).text())
                    .hasSize(2 * Comment.TEXT_MAX);
            assertThat(commentService.add(ASSIGNEE, task.id(), "  " + "c".repeat(Comment.TEXT_MAX) + "  ").text())
                    .hasSize(Comment.TEXT_MAX);

            assertValidation(() -> commentService.add(ASSIGNEE, task.id(), "c".repeat(Comment.TEXT_MAX + 1)), "text");
            assertValidation(() -> commentService.add(ASSIGNEE, task.id(), emoji.repeat(Comment.TEXT_MAX + 1)), "text");
            assertThat(comments.rows).hasSize(2);
        }

        @ParameterizedTest
        @ValueSource(strings = {"nul\u0000byte", "bell\u0007", "escape\u001b[31m", "delete\u007f"})
        void rejectsControlCharacters(String text) {
            assertValidation(() -> commentService.add(ASSIGNEE, task.id(), text), "text");
        }

        @Test
        void keepsLineBreaksAndTabsAndStoresMarkupAsPlainText() {
            Comment multiline = commentService.add(ASSIGNEE, task.id(), "Line one\r\nLine two\n\tindented");
            Comment markup = commentService.add(ASSIGNEE, task.id(), "<b>bold</b> <script>alert(1)</script> &amp;");

            assertThat(multiline.text()).isEqualTo("Line one\r\nLine two\n\tindented");
            assertThat(markup.text()).as("stored verbatim; rendering escapes it")
                    .isEqualTo("<b>bold</b> <script>alert(1)</script> &amp;");
        }

        @Test
        void listsChronologicallyWithAnIdTieBreakAcrossPages() {
            Comment first = commentService.add(ASSIGNEE, task.id(), "first");
            Comment sameInstant = commentService.add(CREATOR, task.id(), "same instant, later id");
            clock.advance(Duration.ofSeconds(1));
            Comment last = commentService.add(ASSIGNEE, task.id(), "last");
            assertThat(first.createdAt()).isEqualTo(sameInstant.createdAt());

            assertThat(commentService.list(CREATOR, task.id(), null, 25)).extracting(Comment::id)
                    .containsExactly(first.id(), sameInstant.id(), last.id());
            assertThat(commentService.list(ASSIGNEE, task.id(), null, 2)).extracting(Comment::id)
                    .containsExactly(first.id(), sameInstant.id());
            assertThat(commentService.list(ASSIGNEE, task.id(),
                    new CommentPosition(sameInstant.createdAt(), sameInstant.id()), 2))
                    .extracting(Comment::id).containsExactly(last.id());
        }

        @Test
        void outsidersAndFormerAssigneesCanNeitherCommentNorRead() {
            commentService.add(ASSIGNEE, task.id(), "Before reassignment");
            reassign(task, REPLACEMENT);

            assertProblem(() -> commentService.add(OUTSIDER, task.id(), "Hello"), ProblemCode.NOT_FOUND);
            assertProblem(() -> commentService.add(ASSIGNEE, task.id(), "Still here?"), ProblemCode.NOT_FOUND);
            assertProblem(() -> commentService.list(ASSIGNEE, task.id(), null, 25), ProblemCode.NOT_FOUND);
            assertProblem(() -> commentService.list(OUTSIDER, task.id(), null, 25), ProblemCode.NOT_FOUND);
            assertProblem(() -> commentService.add(CREATOR, task.id() + 1, "Guessed"), ProblemCode.NOT_FOUND);
            assertThat(comments.rows).hasSize(1);

            assertThat(commentService.list(REPLACEMENT, task.id(), null, 25))
                    .as("current participants read comments from before their assignment")
                    .extracting(Comment::text).containsExactly("Before reassignment");
        }
    }

    // ------------------------------------------------------------------ formats and content matching

    @Nested
    class Formats {

        @Test
        void acceptsEverySupportedFormatAndReportsTheDetectedType() throws IOException {
            assertThat(validate("report.pdf", pdf()).contentType()).isEqualTo("application/pdf");
            assertThat(validate("chart.png", png()).contentType()).isEqualTo("image/png");
            assertThat(validate("photo.jpg", jpeg()).contentType()).isEqualTo("image/jpeg");
            assertThat(validate("photo.jpeg", jpeg()).contentType()).isEqualTo("image/jpeg");
            assertThat(validate("notes.txt", "Plain notes\nÜmlauts ok – ✓\n".getBytes(UTF_8)).contentType())
                    .startsWith("text/plain");
            assertThat(validate("brief.docx", docx()).contentType()).isEqualTo(DOCX_TYPE);
            assertThat(validate("budget.xlsx", xlsx()).contentType()).isEqualTo(XLSX_TYPE);
        }

        @Test
        void extensionsAreCaseInsensitive() throws IOException {
            assertThat(validate("REPORT.PDF", pdf()).contentType()).isEqualTo("application/pdf");
            assertThat(validate("Budget.XlSx", xlsx()).contentType()).isEqualTo(XLSX_TYPE);
        }

        @Test
        void reportsSizeAndSha256Checksum() throws IOException {
            byte[] bytes = pdf();
            ValidatedFile file = validate("report.pdf", bytes);

            assertThat(file.sizeBytes()).isEqualTo(bytes.length);
            assertThat(file.checksum()).isEqualTo(sha256(bytes)).matches("sha256:[0-9a-f]{64}");
        }

        @ParameterizedTest
        @ValueSource(strings = {"payload.exe", "page.html", "image.svg", "archive.zip", "script.js", "noextension",
                "trailingdot.", "double.pdf.exe"})
        void rejectsUnsupportedExtensionsWhateverTheContent(String filename) {
            assertUnsupported(() -> validate(filename, "harmless text".getBytes(UTF_8)));
            assertUnsupported(() -> validate(filename, pdf()));
        }

        @Test
        void rejectsContentThatDoesNotMatchTheExtension() {
            assertUnsupported(() -> validate("report.pdf", png()));
            assertUnsupported(() -> validate("chart.png", pdf()));
            assertUnsupported(() -> validate("photo.jpg", png()));
            assertUnsupported(() -> validate("brief.docx", jpeg()));
            assertUnsupported(() -> validate("brief.docx", xlsx()));
            assertUnsupported(() -> validate("budget.xlsx", docx()));
            assertUnsupported(() -> validate("report.pdf", "just text, not a PDF".getBytes(UTF_8)));
        }

        @Test
        void textFilesMustNotBeAnotherFormatInDisguise() {
            assertUnsupported(() -> validate("notes.txt", png()));
            assertUnsupported(() -> validate("notes.txt", jpeg()));
            assertUnsupported(() -> validate("notes.txt", docx()));
            assertUnsupported(() -> validate("notes.txt", "%PDF-1.7\nlooks like text\n%%EOF\n".getBytes(UTF_8)));
        }

        @Test
        void textFilesMustBeValidUtf8WithoutControlCharacters() throws IOException {
            assertUnsupported(() -> validate("notes.txt", new byte[] {'o', 'k', (byte) 0xC3, (byte) 0x28}));
            assertUnsupported(() -> validate("notes.txt", new byte[] {'o', 'v', (byte) 0xC0, (byte) 0xAF}));
            assertUnsupported(() -> validate("notes.txt", "nul\u0000inside".getBytes(UTF_8)));
            assertUnsupported(() -> validate("notes.txt", "escape\u001b[2J".getBytes(UTF_8)));

            byte[] withBom = concat(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, "BOM\r\n\ttab".getBytes(UTF_8));
            assertThat(validate("notes.txt", withBom).sizeBytes()).isEqualTo(withBom.length);
        }

        @Test
        void aDeclaredContentTypeMustAgreeWithTheDetectedType() throws IOException {
            assertThat(validation.validate("report.pdf", "application/pdf", new ByteArrayInputStream(pdf())).contentType())
                    .isEqualTo("application/pdf");
            assertThat(validation.validate("report.pdf", "application/octet-stream", new ByteArrayInputStream(pdf()))
                    .contentType()).isEqualTo("application/pdf");

            assertUnsupported(() -> validation.validate("report.pdf", "text/html", new ByteArrayInputStream(pdf())));
            assertUnsupported(() -> validation.validate("chart.png", "image/svg+xml", new ByteArrayInputStream(png())));
        }

        @Test
        void anEmptyFileIsAValidationError() {
            ApiException thrown = catchThrowableOfType(ApiException.class, () -> validate("empty.txt", new byte[0]));
            assertThat(thrown).isNotNull();
            assertThat(thrown.code()).isEqualTo(ProblemCode.VALIDATION_FAILED);
            assertThat(thrown.fieldErrors()).extracting(ApiException.FieldError::field).contains("file");
        }

        @Test
        void sanitizesDisplayFilenames() throws IOException {
            assertThat(AttachmentValidationService.sanitizeFilename("../../etc/passwd.txt")).isEqualTo("passwd.txt");
            assertThat(AttachmentValidationService.sanitizeFilename("C:\\Users\\me\\report.pdf")).isEqualTo("report.pdf");

            String hostile = AttachmentValidationService.sanitizeFilename("q \"report\"\r\nX-Injected: yes\u0000.pdf");
            assertThat(hostile).endsWith(".pdf").doesNotContain("\"", "\r", "\n", "\u0000", "/", "\\");

            String longName = AttachmentValidationService.sanitizeFilename("n".repeat(1_000) + ".docx");
            assertThat(longName.codePointCount(0, longName.length())).isLessThanOrEqualTo(255);
            assertThat(longName).endsWith(".docx");

            assertThat(validate("../../secret/report.pdf", pdf()).filename()).isEqualTo("report.pdf");
        }
    }

    // ------------------------------------------------------------------ size limit

    @Nested
    class SizeLimit {

        @Test
        void exactlyTenMillionBytesIsAccepted() {
            Attachment stored = service.upload(ASSIGNEE, task.id(), UUID.randomUUID(), "big.txt", null,
                    new GeneratedStream(MAX, (byte) 'a'));

            assertThat(stored.state()).isEqualTo(AttachmentState.READY);
            assertThat(stored.sizeBytes()).isEqualTo(MAX);
            assertThat(storage.objects.get(stored.objectKey())).hasSize((int) MAX);
        }

        @Test
        void oneByteOverIsRejectedWithoutReadingTheRestOfTheStream() {
            GeneratedStream huge = new GeneratedStream(50_000_000L, (byte) 'a');
            UUID key = UUID.randomUUID();

            assertProblem(() -> service.upload(ASSIGNEE, task.id(), key, "big.txt", null, huge), ProblemCode.PAYLOAD_TOO_LARGE);

            assertThat(huge.read).as("streaming stops just past the limit").isLessThanOrEqualTo(MAX + 1_048_576);
            assertThat(storage.objects).as("the partial object is deleted").isEmpty();
            assertThat(attachments.findByOperation(key)).get().extracting(Attachment::state).isEqualTo(AttachmentState.FAILED);
            assertThat(service.list(CREATOR, task.id(), null, 25)).isEmpty();
            assertThat(activity.rows).isEmpty();
            assertThat(outbox.rows).isEmpty();
        }

        @Test
        void theValidatorAloneEnforcesTheLimitToo() {
            assertProblem(() -> validation.validate("big.txt", null, new GeneratedStream(MAX + 1, (byte) 'a')),
                    ProblemCode.PAYLOAD_TOO_LARGE);
            assertProblem(() -> validation.validate("big.pdf", null,
                    new SequenceStream(pdf(), new GeneratedStream(MAX, (byte) ' '))), ProblemCode.PAYLOAD_TOO_LARGE);
        }
    }

    // ------------------------------------------------------------------ bounded DOCX/XLSX inspection

    @Nested
    class Archives {

        @Test
        void wellFormedMinimalDocxAndXlsxPass() throws IOException {
            assertThat(validate("brief.docx", docx()).contentType()).isEqualTo(DOCX_TYPE);
            assertThat(validate("budget.xlsx", xlsx()).contentType()).isEqualTo(XLSX_TYPE);
        }

        @Test
        void rejectsAZipBombWhoseEntryExpandsBeyondTheBound() {
            byte[] bomb = docxWithLargeEntry("word/media/padding.bin",
                    AttachmentValidationService.MAX_ARCHIVE_UNCOMPRESSED_BYTES + 1_048_576);
            assertThat(bomb.length).as("small on the wire").isLessThan(1_000_000);

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertUnsupported(() -> validate("bomb.docx", bomb)));
        }

        @Test
        void countsInflatedBytesInsteadOfTrustingDeclaredSizes() {
            byte[] bomb = understateCentralDirectorySize(
                    docxWithLargeEntry("word/media/padding.bin",
                            AttachmentValidationService.MAX_ARCHIVE_UNCOMPRESSED_BYTES + 1_048_576),
                    "word/media/padding.bin", 1_000);

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertUnsupported(() -> validate("liar.docx", bomb)));
        }

        @Test
        void rejectsArchivesWithTooManyEntries() {
            Map<String, byte[]> entries = docxEntries();
            for (int i = 0; i < AttachmentValidationService.MAX_ARCHIVE_ENTRIES; i++) {
                entries.put("word/media/part" + i + ".xml", new byte[] {'x'});
            }
            byte[] numerous = zip(entries);
            assertThat(numerous.length).isLessThan((int) MAX);

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertUnsupported(() -> validate("many.docx", numerous)));
        }

        @Test
        void rejectsDeeplyNestedEntryPaths() {
            Map<String, byte[]> entries = docxEntries();
            entries.put("d/".repeat(200) + "deep.xml", "<x/>".getBytes(UTF_8));

            assertUnsupported(() -> validate("deep.docx", zip(entries)));
        }

        @ParameterizedTest
        @ValueSource(strings = {"../../escape.xml", "/absolute.xml", "word/../../escape.xml"})
        void rejectsTraversalEntryNames(String name) {
            Map<String, byte[]> entries = xlsxEntries();
            entries.put(name, "<x/>".getBytes(UTF_8));

            assertUnsupported(() -> validate("budget.xlsx", zip(entries)));
        }

        @Test
        void rejectsEntityExpansionInPackageXml() {
            Map<String, byte[]> entries = docxEntries();
            entries.put("[Content_Types].xml", """
                    <?xml version="1.0"?>
                    <!DOCTYPE Types [
                      <!ENTITY a "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa">
                      <!ENTITY b "&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;">
                      <!ENTITY c "&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;">
                      <!ENTITY d "&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;">
                      <!ENTITY e "&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;&d;">
                      <!ENTITY ext SYSTEM "file:///etc/passwd">
                    ]>
                    <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                      <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                      <Default Extension="xml" ContentType="application/xml"/>
                      <Override PartName="/word/document.xml"
                        ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                      <Default Extension="e" ContentType="&e;&ext;"/>
                    </Types>
                    """.getBytes(UTF_8));

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertUnsupported(() -> validate("laughs.docx", zip(entries))));
        }

        @Test
        void rejectsArchivesThatAreNotOfficeDocuments() {
            Map<String, byte[]> noContentTypes = docxEntries();
            noContentTypes.remove("[Content_Types].xml");
            Map<String, byte[]> noMainPart = docxEntries();
            noMainPart.remove("word/document.xml");

            assertUnsupported(() -> validate("plain.docx", zip(Map.of("readme.txt", "hi".getBytes(UTF_8)))));
            assertUnsupported(() -> validate("missing.docx", zip(noContentTypes)));
            assertUnsupported(() -> validate("hollow.docx", zip(noMainPart)));
        }

        @Test
        void rejectsTruncatedAndCorruptArchives() {
            byte[] docx = docx();
            byte[] corrupt = docx.clone();
            for (int i = 30; i < corrupt.length - 30; i += 7) {
                corrupt[i] ^= 0x5A;
            }

            assertUnsupported(() -> validate("truncated.docx", Arrays.copyOf(docx, docx.length / 2)));
            assertUnsupported(() -> validate("corrupt.docx", corrupt));
        }
    }

    // ------------------------------------------------------------------ staging, finalization and idempotency

    @Nested
    class Uploads {

        @Test
        void finalizesReadyMetadataHistoryAndOutboxInOneTransaction() {
            UUID key = UUID.randomUUID();
            byte[] bytes = pdf();

            Attachment stored = upload(ASSIGNEE, key, "Quarterly Report.PDF", bytes);

            assertThat(stored.id()).isPositive();
            assertThat(stored.state()).isEqualTo(AttachmentState.READY);
            assertThat(stored.taskId()).isEqualTo(task.id());
            assertThat(stored.uploaderId()).isEqualTo(ASSIGNEE);
            assertThat(stored.originalFilename()).isEqualTo("Quarterly Report.PDF");
            assertThat(stored.contentType()).isEqualTo("application/pdf");
            assertThat(stored.sizeBytes()).isEqualTo(bytes.length);
            assertThat(stored.checksum()).isEqualTo(sha256(bytes));
            assertThat(stored.uploadOperationId()).isEqualTo(key);
            assertThat(stored.finalizedAt()).isEqualTo(NOW);
            assertThat(stored.objectKey()).as("opaque private key").isNotBlank()
                    .doesNotContain("Quarterly", "Report", "PDF", ".pdf");
            assertThat(storage.objects).containsOnlyKeys(stored.objectKey());
            assertThat(storage.objects.get(stored.objectKey())).isEqualTo(bytes);

            assertThat(activity.rows).singleElement().satisfies(event -> {
                assertThat(event.type()).isEqualTo("attachment_added");
                assertThat(event.attachmentId()).isEqualTo(stored.id());
                assertThat(event.commentId()).isNull();
                assertThat(event.actorId()).isEqualTo(ASSIGNEE);
                assertThat(event.changes()).isEmpty();
            });
            assertThat(outbox.rows).singleElement().satisfies(event -> {
                assertThat(event.eventType()).isEqualTo("attachment_added");
                assertThat(event.taskId()).isEqualTo(task.id());
                assertThat(event.actorId()).isEqualTo(ASSIGNEE);
                assertThat(event.recipientIds()).containsExactly(CREATOR);
                assertThat(event.schemaVersion()).isEqualTo(1);
            });

            int finalization = attachments.writtenIn.get(stored.id());
            assertThat(finalization).as("ready metadata is written in a transaction").isPositive();
            assertThat(activity.writtenIn.get(activity.rows.getFirst().id())).isEqualTo(finalization);
            assertThat(outbox.writtenIn.get(outbox.rows.getFirst().eventId())).isEqualTo(finalization);

            assertThat(tasks.byId(task.id()).version()).as("uploads do not change task fields").isEqualTo(task.version());
            assertThat(service.get(CREATOR, task.id(), stored.id())).isEqualTo(stored);
            assertThat(service.list(CREATOR, task.id(), null, 25)).containsExactly(stored);
        }

        @Test
        void noTransactionIsOpenWhileStreamingOrValidating() {
            upload(ASSIGNEE, UUID.randomUUID(), "brief.docx", docx());
            service.upload(CREATOR, task.id(), UUID.randomUUID(), "big.txt", null, new GeneratedStream(MAX, (byte) 'a'));

            assertThat(storage.calls).isPositive();
            assertThat(storage.callsInsideTransaction).isZero();
            assertThat(transactions.current).isZero();
        }

        @Test
        void aFinalizationFailureCommitsNothingAndLeavesNoObjectBehind() {
            UUID key = UUID.randomUUID();
            outbox.failNextInsert = true;

            assertThatThrownBy(() -> upload(ASSIGNEE, key, "report.pdf", pdf())).isInstanceOf(RuntimeException.class);

            assertThat(attachments.findByOperation(key)).get().extracting(Attachment::state)
                    .isNotEqualTo(AttachmentState.READY);
            assertThat(service.list(CREATOR, task.id(), null, 25)).isEmpty();
            assertThat(activity.rows).as("history rolled back with the metadata").isEmpty();
            assertThat(outbox.rows).isEmpty();

            clock.advance(AttachmentService.STAGING_TIMEOUT.plusMinutes(1));
            cleanup.runOnce();
            assertThat(storage.objects).isEmpty();
        }

        @Test
        void repeatingAKeyWithTheSameFileReturnsTheExistingAttachment() {
            UUID key = UUID.randomUUID();
            Attachment first = upload(ASSIGNEE, key, "report.pdf", pdf());
            clock.advance(Duration.ofMinutes(1));

            Attachment replay = upload(ASSIGNEE, key, "report.pdf", pdf());

            assertThat(replay.id()).isEqualTo(first.id());
            assertThat(replay.objectKey()).isEqualTo(first.objectKey());
            assertThat(attachments.rows).hasSize(1);
            assertThat(storage.objects).hasSize(1);
            assertThat(activity.rows).hasSize(1);
            assertThat(outbox.rows).hasSize(1);
        }

        @Test
        void repeatingAKeyWithADifferentFileIsAConflict() {
            UUID key = UUID.randomUUID();
            upload(ASSIGNEE, key, "report.pdf", pdf());

            assertProblem(() -> upload(ASSIGNEE, key, "report.pdf", pdf(2_000)), ProblemCode.IDEMPOTENCY_CONFLICT);
            assertProblem(() -> upload(ASSIGNEE, key, "renamed.pdf", pdf()), ProblemCode.IDEMPOTENCY_CONFLICT);

            assertThat(attachments.rows).hasSize(1);
            assertThat(storage.objects).hasSize(1);
            assertThat(activity.rows).hasSize(1);
            assertThat(outbox.rows).hasSize(1);
        }

        @Test
        void repeatingAKeyWhileItIsStagingIsReportedAsInProgress() {
            UUID key = UUID.randomUUID();
            ApiException[] concurrent = new ApiException[1];
            storage.onPut = objectKey -> concurrent[0] =
                    catchThrowableOfType(ApiException.class, () -> upload(ASSIGNEE, key, "report.pdf", pdf()));

            Attachment stored = upload(ASSIGNEE, key, "report.pdf", pdf());

            assertThat(concurrent[0]).isNotNull();
            assertThat(concurrent[0].code()).isEqualTo(ProblemCode.OPERATION_IN_PROGRESS);
            assertThat(stored.state()).isEqualTo(AttachmentState.READY);
            assertThat(attachments.rows).hasSize(1);
            assertThat(activity.rows).hasSize(1);
        }

        @Test
        void aStageAbandonedByACrashIsInProgressUntilItTimesOutAndThenRestarts() throws IOException {
            UUID key = UUID.randomUUID();
            attachments.insert(new Attachment(null, task.id(), ASSIGNEE, "report.pdf", null, null, "staging/crashed",
                    null, AttachmentState.STAGING, NOW, null, key));
            storage.put("staging/crashed", new ByteArrayInputStream(Arrays.copyOf(pdf(), 10)));

            clock.advance(Duration.ofMinutes(1));
            assertProblem(() -> upload(ASSIGNEE, key, "report.pdf", pdf()), ProblemCode.OPERATION_IN_PROGRESS);

            clock.advance(AttachmentService.STAGING_TIMEOUT);
            Attachment stored = upload(ASSIGNEE, key, "report.pdf", pdf());

            assertThat(stored.state()).isEqualTo(AttachmentState.READY);
            assertThat(attachments.rows).as("one row per upload operation").hasSize(1);
            assertThat(storage.objects).as("the crashed partial object is gone").hasSize(1);
            assertThat(storage.objects.get(stored.objectKey())).isEqualTo(pdf());
            assertThat(activity.rows).hasSize(1);
            assertThat(outbox.rows).hasSize(1);
        }

        @Test
        void aRejectedFileCanBeRetriedWithTheSameKeyWithoutDuplicates() {
            UUID key = UUID.randomUUID();
            assertProblem(() -> upload(ASSIGNEE, key, "report.pdf", png()), ProblemCode.UNSUPPORTED_CONTENT);
            assertThat(attachments.findByOperation(key)).get().extracting(Attachment::state).isEqualTo(AttachmentState.FAILED);
            assertThat(storage.objects).isEmpty();

            Attachment stored = upload(ASSIGNEE, key, "report.pdf", pdf());

            assertThat(stored.state()).isEqualTo(AttachmentState.READY);
            assertThat(attachments.rows).hasSize(1);
            assertThat(activity.rows).hasSize(1);
        }

        @Test
        void separateKeysCreateSeparateAttachmentsListedInUploadOrder() {
            Attachment first = upload(ASSIGNEE, UUID.randomUUID(), "a.pdf", pdf());
            clock.advance(Duration.ofSeconds(1));
            Attachment second = upload(CREATOR, UUID.randomUUID(), "b.png", png());
            clock.advance(Duration.ofSeconds(1));
            Attachment third = upload(ASSIGNEE, UUID.randomUUID(), "c.xlsx", xlsx());

            assertThat(service.list(ASSIGNEE, task.id(), null, 25)).extracting(Attachment::id)
                    .containsExactly(first.id(), second.id(), third.id());
            assertThat(service.list(ASSIGNEE, task.id(), new AttachmentPosition(first.createdAt(), first.id()), 1))
                    .extracting(Attachment::id).containsExactly(second.id());
            assertThat(outbox.rows).extracting(OutboxEvent::recipientIds)
                    .containsExactly(List.of(CREATOR), List.of(ASSIGNEE), List.of(CREATOR));
        }
    }

    // ------------------------------------------------------------------ interrupted staging

    @Nested
    class InterruptedStaging {

        @Test
        void anInterruptedUploadLeavesNoObjectOrAttachmentAndCanBeRetried() {
            UUID key = UUID.randomUUID();
            GeneratedStream interrupted = new GeneratedStream(200_000, (byte) 'a').failingAfter(5_000);

            ApiException thrown = catchThrowableOfType(ApiException.class,
                    () -> service.upload(ASSIGNEE, task.id(), key, "notes.txt", null, interrupted));

            assertThat(thrown).isNotNull();
            assertThat(thrown.code()).isEqualTo(ProblemCode.VALIDATION_FAILED);
            assertThat(thrown.fieldErrors()).extracting(ApiException.FieldError::code).contains("UPLOAD_INCOMPLETE");
            assertThat(storage.objects).as("partial object deleted").isEmpty();
            assertThat(attachments.findByOperation(key)).get().extracting(Attachment::state).isEqualTo(AttachmentState.FAILED);
            assertThat(service.list(CREATOR, task.id(), null, 25)).isEmpty();
            assertThat(activity.rows).isEmpty();
            assertThat(outbox.rows).isEmpty();

            Attachment retried = service.upload(ASSIGNEE, task.id(), key, "notes.txt", null,
                    new GeneratedStream(200_000, (byte) 'a'));

            assertThat(retried.state()).isEqualTo(AttachmentState.READY);
            assertThat(retried.sizeBytes()).isEqualTo(200_000);
            assertThat(attachments.rows).hasSize(1);
            assertThat(storage.objects).hasSize(1);
            assertThat(activity.rows).hasSize(1);
        }

        @Test
        void aStorageFailureWhileStagingIsADependencyFailure() {
            UUID key = UUID.randomUUID();
            storage.failPuts = true;

            assertProblem(() -> upload(ASSIGNEE, key, "report.pdf", pdf()), ProblemCode.DEPENDENCY_UNAVAILABLE);

            assertThat(attachments.findByOperation(key)).get().extracting(Attachment::state)
                    .isNotEqualTo(AttachmentState.READY);
            assertThat(service.list(CREATOR, task.id(), null, 25)).isEmpty();
            assertThat(activity.rows).isEmpty();
            assertThat(outbox.rows).isEmpty();
        }

        @Test
        void aPartialObjectThatCannotBeDeletedStaysStagedForCleanup() {
            UUID key = UUID.randomUUID();
            storage.failDeletes = true;

            assertThatThrownBy(() -> service.upload(ASSIGNEE, task.id(), key, "notes.txt", null,
                    new GeneratedStream(200_000, (byte) 'a').failingAfter(5_000))).isInstanceOf(ApiException.class);

            assertThat(storage.objects).as("delete failed, the partial object remains").hasSize(1);
            assertThat(attachments.findByOperation(key)).get().extracting(Attachment::state)
                    .as("FAILED would claim the object is gone").isEqualTo(AttachmentState.STAGING);

            storage.failDeletes = false;
            clock.advance(AttachmentService.STAGING_TIMEOUT.plusMinutes(1));
            assertThat(cleanup.runOnce().cleaned()).isEqualTo(1);

            assertThat(storage.objects).isEmpty();
            assertThat(attachments.findByOperation(key)).get().extracting(Attachment::state).isEqualTo(AttachmentState.FAILED);
        }
    }

    // ------------------------------------------------------------------ authorization

    @Nested
    class Authorization {

        @Test
        void outsidersCannotStageAnything() {
            assertProblem(() -> upload(OUTSIDER, UUID.randomUUID(), "report.pdf", pdf()), ProblemCode.NOT_FOUND);
            assertProblem(() -> upload(CREATOR, UUID.randomUUID(), task.id() + 1, "report.pdf", pdf()), ProblemCode.NOT_FOUND);

            assertThat(storage.calls).isZero();
            assertThat(attachments.rows).isEmpty();
        }

        @Test
        void accessIsRecheckedAtFinalization() {
            UUID key = UUID.randomUUID();
            storage.onPut = objectKey -> reassign(task, REPLACEMENT);

            assertProblem(() -> upload(ASSIGNEE, key, "report.pdf", pdf()), ProblemCode.NOT_FOUND);

            assertThat(attachments.findByOperation(key)).get().extracting(Attachment::state).isEqualTo(AttachmentState.FAILED);
            assertThat(storage.objects).as("the staged object is deleted").isEmpty();
            assertThat(service.list(REPLACEMENT, task.id(), null, 25)).isEmpty();
            assertThat(activity.rows).isEmpty();
            assertThat(outbox.rows).isEmpty();
        }

        @Test
        void aReplayRechecksCurrentAccess() {
            UUID key = UUID.randomUUID();
            upload(ASSIGNEE, key, "report.pdf", pdf());
            reassign(task, REPLACEMENT);

            assertProblem(() -> upload(ASSIGNEE, key, "report.pdf", pdf()), ProblemCode.NOT_FOUND);
            assertThat(attachments.rows).hasSize(1);
        }

        @Test
        void currentParticipantsReadAttachmentsAddedBeforeTheirAssignmentAndFormerOnesDoNot() {
            Attachment stored = upload(ASSIGNEE, UUID.randomUUID(), "report.pdf", pdf());
            reassign(task, REPLACEMENT);

            assertThat(service.get(REPLACEMENT, task.id(), stored.id()).id()).isEqualTo(stored.id());
            assertThat(service.list(REPLACEMENT, task.id(), null, 25)).extracting(Attachment::id).containsExactly(stored.id());
            assertThat(service.get(CREATOR, task.id(), stored.id()).uploaderId()).isEqualTo(ASSIGNEE);

            assertProblem(() -> service.get(ASSIGNEE, task.id(), stored.id()), ProblemCode.NOT_FOUND);
            assertProblem(() -> service.list(ASSIGNEE, task.id(), null, 25), ProblemCode.NOT_FOUND);
            assertProblem(() -> service.get(OUTSIDER, task.id(), stored.id()), ProblemCode.NOT_FOUND);
        }

        @Test
        void attachmentsAreOnlyReachableThroughTheirOwnTask() {
            Task other = openTask(CREATOR, REPLACEMENT);
            Attachment stored = upload(ASSIGNEE, UUID.randomUUID(), "report.pdf", pdf());

            assertProblem(() -> service.get(CREATOR, other.id(), stored.id()), ProblemCode.NOT_FOUND);
            assertProblem(() -> service.get(CREATOR, task.id(), stored.id() + 1), ProblemCode.NOT_FOUND);
        }

        @Test
        void stagingAndFailedAttachmentsAreInvisible() {
            Attachment staging = attachments.insert(new Attachment(null, task.id(), ASSIGNEE, "half.pdf", null, null,
                    "staging/half", null, AttachmentState.STAGING, NOW, null, UUID.randomUUID()));
            Attachment failed = attachments.insert(new Attachment(null, task.id(), ASSIGNEE, "bad.pdf", null, null,
                    "staging/bad", null, AttachmentState.FAILED, NOW, null, UUID.randomUUID()));

            assertProblem(() -> service.get(CREATOR, task.id(), staging.id()), ProblemCode.NOT_FOUND);
            assertProblem(() -> service.get(CREATOR, task.id(), failed.id()), ProblemCode.NOT_FOUND);
            assertThat(service.list(CREATOR, task.id(), null, 25)).isEmpty();
        }
    }

    // ------------------------------------------------------------------ cleanup of abandoned stages

    @Nested
    class Cleanup {

        @Test
        void removesAbandonedStagesOnlyAfterTheTimeout() throws IOException {
            Attachment ready = upload(ASSIGNEE, UUID.randomUUID(), "kept.pdf", pdf());
            Attachment abandoned = stage("staging/abandoned", NOW);
            clock.advance(AttachmentService.STAGING_TIMEOUT.plusMinutes(1));
            Attachment fresh = stage("staging/fresh", clock.instant());

            StagingCleanupJob.CleanupResult result = cleanup.runOnce();

            assertThat(result.cleaned()).isEqualTo(1);
            assertThat(result.failed()).isZero();
            assertThat(storage.objects).containsOnlyKeys(ready.objectKey(), "staging/fresh");
            assertThat(attachments.rows.get(abandoned.id()).state()).isEqualTo(AttachmentState.FAILED);
            assertThat(attachments.rows.get(fresh.id()).state()).isEqualTo(AttachmentState.STAGING);
            assertThat(attachments.rows.get(ready.id()).state()).isEqualTo(AttachmentState.READY);
            assertThat(meters.counter("task.attachments.staging.cleaned").count()).isEqualTo(1.0);
            assertThat(meters.counter("task.attachments.staging.cleanup.errors").count()).isZero();
        }

        @Test
        void processesABoundedBatchPerRun() throws IOException {
            int total = StagingCleanupJob.BATCH_SIZE + 5;
            for (int i = 0; i < total; i++) {
                stage("staging/abandoned-" + i, NOW.plusMillis(i));
            }
            clock.advance(AttachmentService.STAGING_TIMEOUT.plusHours(1));

            assertThat(cleanup.runOnce().cleaned()).isEqualTo(StagingCleanupJob.BATCH_SIZE);
            assertThat(storage.objects).hasSize(5);
            assertThat(storage.objects).as("oldest first").containsKey("staging/abandoned-" + (total - 1));

            assertThat(cleanup.runOnce().cleaned()).isEqualTo(5);
            assertThat(storage.objects).isEmpty();
            assertThat(cleanup.runOnce().cleaned()).isZero();
        }

        @Test
        void reportsStorageErrorsVisiblyAndRetriesOnTheNextRun() throws IOException {
            Attachment abandoned = stage("staging/stuck", NOW);
            clock.advance(AttachmentService.STAGING_TIMEOUT.plusMinutes(1));
            storage.failDeletes = true;

            StagingCleanupJob.CleanupResult failedRun = cleanup.runOnce();

            assertThat(failedRun.failed()).isEqualTo(1);
            assertThat(failedRun.cleaned()).isZero();
            assertThat(meters.counter("task.attachments.staging.cleanup.errors").count()).isEqualTo(1.0);
            assertThat(attachments.rows.get(abandoned.id()).state()).isEqualTo(AttachmentState.STAGING);

            storage.failDeletes = false;
            assertThat(cleanup.runOnce().cleaned()).isEqualTo(1);
            assertThat(storage.objects).isEmpty();
            assertThat(attachments.rows.get(abandoned.id()).state()).isEqualTo(AttachmentState.FAILED);
        }

        @Test
        void anAlreadyMissingObjectCountsAsCleaned() {
            Attachment orphan = attachments.insert(new Attachment(null, task.id(), ASSIGNEE, "gone.pdf", null, null,
                    "staging/never-written", null, AttachmentState.STAGING, NOW, null, UUID.randomUUID()));
            clock.advance(AttachmentService.STAGING_TIMEOUT.plusMinutes(1));

            assertThat(cleanup.runOnce().cleaned()).isEqualTo(1);
            assertThat(attachments.rows.get(orphan.id()).state()).isEqualTo(AttachmentState.FAILED);
        }

        Attachment stage(String objectKey, Instant createdAt) throws IOException {
            storage.put(objectKey, new ByteArrayInputStream(new byte[] {'x'}));
            return attachments.insert(new Attachment(null, task.id(), ASSIGNEE, "partial.pdf", null, null, objectKey,
                    null, AttachmentState.STAGING, createdAt, null, UUID.randomUUID()));
        }
    }

    // ------------------------------------------------------------------ helpers

    Task openTask(UUID creator, UUID assignee) {
        return tasks.insert(new Task(null, creator, assignee, "Quarterly report", "", Priority.NORMAL, TaskStatus.TODO,
                null, null, null, NOW, NOW, null, 1));
    }

    void reassign(Task target, UUID newAssignee) {
        Task current = tasks.byId(target.id());
        tasks.rows.put(current.id(), current.withAssignee(newAssignee).nextVersion(clock.instant()));
    }

    Attachment upload(UUID actor, UUID key, String filename, byte[] bytes) {
        return upload(actor, key, task.id(), filename, bytes);
    }

    Attachment upload(UUID actor, UUID key, long taskId, String filename, byte[] bytes) {
        return service.upload(actor, taskId, key, filename, null, new ByteArrayInputStream(bytes));
    }

    ValidatedFile validate(String filename, byte[] bytes) throws IOException {
        return validation.validate(filename, null, new ByteArrayInputStream(bytes));
    }

    static void assertUnsupported(ThrowingCall call) {
        assertProblem(call, ProblemCode.UNSUPPORTED_CONTENT);
    }

    static void assertProblem(ThrowingCall call, ProblemCode code) {
        ApiException thrown = catchThrowableOfType(ApiException.class, () -> call.run());
        assertThat(thrown).as("expected %s", code).isNotNull();
        assertThat(thrown.code()).isEqualTo(code);
    }

    static void assertValidation(ThrowingCall call, String field) {
        ApiException thrown = catchThrowableOfType(ApiException.class, () -> call.run());
        assertThat(thrown).as("expected a validation failure on %s", field).isNotNull();
        assertThat(thrown.code()).isEqualTo(ProblemCode.VALIDATION_FAILED);
        assertThat(thrown.fieldErrors()).extracting(ApiException.FieldError::field).contains(field);
    }

    @FunctionalInterface
    interface ThrowingCall {
        void run() throws Exception;
    }

    // ------------------------------------------------------------------ generated fixtures

    static byte[] pdf() {
        return ("%PDF-1.7\n%\u00e2\u00e3\u00cf\u00d3\n1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n"
                + "2 0 obj\n<< /Type /Pages /Kids [] /Count 0 >>\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n")
                .getBytes(ISO_8859_1);
    }

    /** A PDF of exactly {@code size} bytes, padded with comment lines. */
    static byte[] pdf(int size) {
        byte[] head = "%PDF-1.7\n%\u00e2\u00e3\u00cf\u00d3\n".getBytes(ISO_8859_1);
        byte[] tail = "%%EOF\n".getBytes(ISO_8859_1);
        byte[] out = new byte[size];
        Arrays.fill(out, (byte) ' ');
        System.arraycopy(head, 0, out, 0, head.length);
        out[head.length] = '%';
        out[size - tail.length - 1] = '\n';
        System.arraycopy(tail, 0, out, size - tail.length, tail.length);
        return out;
    }

    static byte[] png() {
        ByteBuffer ihdr = ByteBuffer.allocate(13).putInt(1).putInt(1).put((byte) 8).put((byte) 6)
                .put((byte) 0).put((byte) 0).put((byte) 0);
        return concat(new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A},
                pngChunk("IHDR", ihdr.array()), pngChunk("IEND", new byte[0]));
    }

    static byte[] pngChunk(String type, byte[] data) {
        byte[] typeBytes = type.getBytes(ISO_8859_1);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        return ByteBuffer.allocate(12 + data.length).putInt(data.length).put(typeBytes).put(data)
                .putInt((int) crc.getValue()).array();
    }

    static byte[] jpeg() {
        return new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10, 'J', 'F', 'I', 'F', 0x00,
                0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, (byte) 0xFF, (byte) 0xD9};
    }

    static Map<String, byte[]> docxEntries() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("[Content_Types].xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="xml" ContentType="application/xml"/>
                  <Override PartName="/word/document.xml"
                    ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                </Types>
                """.getBytes(UTF_8));
        entries.put("_rels/.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Target="word/document.xml"
                    Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"/>
                </Relationships>
                """.getBytes(UTF_8));
        entries.put("word/document.xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body><w:p><w:r><w:t>Quarterly brief</w:t></w:r></w:p></w:body>
                </w:document>
                """.getBytes(UTF_8));
        return entries;
    }

    static Map<String, byte[]> xlsxEntries() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("[Content_Types].xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="xml" ContentType="application/xml"/>
                  <Override PartName="/xl/workbook.xml"
                    ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                  <Override PartName="/xl/worksheets/sheet1.xml"
                    ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                </Types>
                """.getBytes(UTF_8));
        entries.put("_rels/.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Target="xl/workbook.xml"
                    Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"/>
                </Relationships>
                """.getBytes(UTF_8));
        entries.put("xl/workbook.xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                    xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets>
                </workbook>
                """.getBytes(UTF_8));
        entries.put("xl/_rels/workbook.xml.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Target="worksheets/sheet1.xml"
                    Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet"/>
                </Relationships>
                """.getBytes(UTF_8));
        entries.put("xl/worksheets/sheet1.xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData><row r="1"><c r="A1" t="n"><v>42</v></c></row></sheetData>
                </worksheet>
                """.getBytes(UTF_8));
        return entries;
    }

    static byte[] docx() {
        return zip(docxEntries());
    }

    static byte[] xlsx() {
        return zip(xlsxEntries());
    }

    static byte[] zip(Map<String, byte[]> entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    /** A valid DOCX plus one highly compressible entry that inflates to {@code inflatedBytes} zeros. */
    static byte[] docxWithLargeEntry(String name, long inflatedBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.setLevel(Deflater.BEST_COMPRESSION);
            for (Map.Entry<String, byte[]> entry : docxEntries().entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry(name));
            byte[] zeros = new byte[1 << 20];
            for (long left = inflatedBytes; left > 0; left -= zeros.length) {
                zip.write(zeros, 0, (int) Math.min(zeros.length, left));
            }
            zip.closeEntry();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    /** Rewrites the central-directory uncompressed size of {@code entryName}, leaving the data intact. */
    static byte[] understateCentralDirectorySize(byte[] zip, String entryName, int declaredSize) {
        byte[] copy = zip.clone();
        ByteBuffer buffer = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN);
        int end = -1;
        for (int i = copy.length - 22; i >= 0; i--) {
            if (buffer.getInt(i) == 0x06054b50) {
                end = i;
                break;
            }
        }
        assertThat(end).as("end of central directory").isNotNegative();
        int count = Short.toUnsignedInt(buffer.getShort(end + 10));
        int offset = buffer.getInt(end + 16);
        for (int n = 0; n < count; n++) {
            assertThat(buffer.getInt(offset)).as("central directory header").isEqualTo(0x02014b50);
            int nameLength = Short.toUnsignedInt(buffer.getShort(offset + 28));
            int extraLength = Short.toUnsignedInt(buffer.getShort(offset + 30));
            int commentLength = Short.toUnsignedInt(buffer.getShort(offset + 32));
            String name = new String(copy, offset + 46, nameLength, UTF_8);
            if (name.equals(entryName)) {
                buffer.putInt(offset + 24, declaredSize);
                return copy;
            }
            offset += 46 + nameLength + extraLength + commentLength;
        }
        throw new AssertionError("no entry " + entryName);
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    static String sha256(byte[] bytes) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code size} copies of one byte without allocating them; optionally fails like a dropped connection. */
    static final class GeneratedStream extends InputStream {
        final long size;
        final byte fill;
        long failAfter = -1;
        long read;

        GeneratedStream(long size, byte fill) {
            this.size = size;
            this.fill = fill;
        }

        GeneratedStream failingAfter(long bytes) {
            failAfter = bytes;
            return this;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) == -1 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (failAfter >= 0 && read >= failAfter) {
                throw new IOException("connection reset by peer");
            }
            long end = failAfter >= 0 ? Math.min(size, failAfter) : size;
            if (read >= end) {
                return -1;
            }
            if (length == 0) {
                return 0;
            }
            int n = (int) Math.min(length, end - read);
            Arrays.fill(buffer, offset, offset + n, fill);
            read += n;
            return n;
        }
    }

    /** The bytes of {@code head} followed by {@code tail}. */
    static final class SequenceStream extends InputStream {
        final InputStream head;
        final InputStream tail;

        SequenceStream(byte[] head, InputStream tail) {
            this.head = new ByteArrayInputStream(head);
            this.tail = tail;
        }

        @Override
        public int read() throws IOException {
            int b = head.read();
            return b != -1 ? b : tail.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int n = head.read(buffer, offset, length);
            return n != -1 ? n : tail.read(buffer, offset, length);
        }
    }

    // ------------------------------------------------------------------ fakes

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** A fake repository whose state can be captured and restored on rollback. */
    interface Participant {
        /** Captures the current state and returns the action that restores it. */
        Runnable snapshot();
    }

    /**
     * Numbered transactions over the fake repositories. Joined (nested) transactions share the
     * outer number; a rollback anywhere restores every participant to the outer start.
     */
    static final class FakeTransactions implements PlatformTransactionManager {
        final List<Participant> participants = new ArrayList<>();
        int started;
        int current;
        int depth;
        boolean rollbackOnly;
        List<Runnable> restore = List.of();

        <T extends Participant> T join(T participant) {
            participants.add(participant);
            return participant;
        }

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            if (depth++ == 0) {
                current = ++started;
                rollbackOnly = false;
                restore = participants.stream().map(Participant::snapshot).toList();
                return new SimpleTransactionStatus(true);
            }
            return new SimpleTransactionStatus(false);
        }

        @Override
        public void commit(TransactionStatus status) {
            if (--depth == 0) {
                if (rollbackOnly || status.isRollbackOnly()) {
                    restore.forEach(Runnable::run);
                }
                current = 0;
            }
        }

        @Override
        public void rollback(TransactionStatus status) {
            rollbackOnly = true;
            if (--depth == 0) {
                restore.forEach(Runnable::run);
                current = 0;
            }
        }
    }

    static final class InMemoryTasks implements TaskRepository, Participant {
        final Map<Long, Task> rows = new HashMap<>();
        final AtomicLong ids = new AtomicLong(100);

        @Override
        public Task insert(Task task) {
            Task stored = task.withId(ids.incrementAndGet());
            rows.put(stored.id(), stored);
            return stored;
        }

        @Override
        public Optional<Task> find(long id) {
            return Optional.ofNullable(rows.get(id));
        }

        @Override
        public Optional<Task> findForUpdate(long id) {
            return find(id);
        }

        @Override
        public void update(Task task) {
            rows.put(task.id(), task);
        }

        Task byId(long id) {
            return rows.get(id);
        }

        @Override
        public Runnable snapshot() {
            Map<Long, Task> copy = new HashMap<>(rows);
            return () -> {
                rows.clear();
                rows.putAll(copy);
            };
        }
    }

    static final class InMemoryActivity implements ActivityEventRepository, Participant {
        final List<ActivityEvent> rows = new ArrayList<>();
        final Map<Long, Integer> writtenIn = new HashMap<>();
        final AtomicLong ids = new AtomicLong(900);
        final FakeTransactions transactions;

        InMemoryActivity(FakeTransactions transactions) {
            this.transactions = transactions;
        }

        @Override
        public ActivityEvent append(ActivityEvent event) {
            ActivityEvent stored = event.withId(ids.incrementAndGet());
            rows.add(stored);
            writtenIn.put(stored.id(), transactions.current);
            return stored;
        }

        @Override
        public Runnable snapshot() {
            List<ActivityEvent> copy = new ArrayList<>(rows);
            return () -> {
                rows.clear();
                rows.addAll(copy);
            };
        }
    }

    static final class InMemoryComments implements CommentRepository, Participant {
        final List<Comment> rows = new ArrayList<>();
        final AtomicLong ids = new AtomicLong(700);

        @Override
        public Comment insert(Comment comment) {
            assertThat(comment.id()).isNull();
            Comment stored = comment.withId(ids.incrementAndGet());
            rows.add(stored);
            return stored;
        }

        @Override
        public List<Comment> listByTask(long taskId, CommentPosition after, int limit) {
            Comparator<Comment> order = Comparator.comparing(Comment::createdAt).thenComparing(Comment::id);
            return rows.stream()
                    .filter(c -> c.taskId() == taskId)
                    .filter(c -> after == null || c.createdAt().isAfter(after.createdAt())
                            || (c.createdAt().equals(after.createdAt()) && c.id() > after.id()))
                    .sorted(order)
                    .limit(limit)
                    .toList();
        }

        @Override
        public Runnable snapshot() {
            List<Comment> copy = new ArrayList<>(rows);
            return () -> {
                rows.clear();
                rows.addAll(copy);
            };
        }
    }

    static final class InMemoryAttachments implements AttachmentRepository, Participant {
        final Map<Long, Attachment> rows = new LinkedHashMap<>();
        final Map<Long, Integer> writtenIn = new HashMap<>();
        final AtomicLong ids = new AtomicLong(300);
        final FakeTransactions transactions;

        InMemoryAttachments(FakeTransactions transactions) {
            this.transactions = transactions;
        }

        @Override
        public Attachment insert(Attachment attachment) {
            assertThat(attachment.id()).isNull();
            if (findByOperation(attachment.uploadOperationId()).isPresent()) {
                throw new DuplicateKeyException("attachment_upload_operation_id_key");
            }
            Attachment stored = attachment.withId(ids.incrementAndGet());
            rows.put(stored.id(), stored);
            writtenIn.put(stored.id(), transactions.current);
            return stored;
        }

        @Override
        public Optional<Attachment> findByOperation(UUID uploadOperationId) {
            return rows.values().stream().filter(a -> a.uploadOperationId().equals(uploadOperationId)).findFirst();
        }

        @Override
        public void update(Attachment attachment) {
            Attachment previous = rows.get(attachment.id());
            assertThat(previous).isNotNull();
            assertThat(previous.state()).as("ready attachments are immutable").isNotEqualTo(AttachmentState.READY);
            assertThat(attachment.uploadOperationId()).isEqualTo(previous.uploadOperationId());
            assertThat(attachment.taskId()).isEqualTo(previous.taskId());
            rows.put(attachment.id(), attachment);
            writtenIn.put(attachment.id(), transactions.current);
        }

        @Override
        public Optional<Attachment> findReady(long taskId, long attachmentId) {
            return Optional.ofNullable(rows.get(attachmentId))
                    .filter(a -> a.taskId() == taskId && a.state() == AttachmentState.READY);
        }

        @Override
        public List<Attachment> listReady(long taskId, AttachmentPosition after, int limit) {
            return rows.values().stream()
                    .filter(a -> a.taskId() == taskId && a.state() == AttachmentState.READY)
                    .filter(a -> after == null || a.createdAt().isAfter(after.createdAt())
                            || (a.createdAt().equals(after.createdAt()) && a.id() > after.id()))
                    .sorted(Comparator.comparing(Attachment::createdAt).thenComparing(Attachment::id))
                    .limit(limit)
                    .toList();
        }

        @Override
        public List<Attachment> findStagedBefore(Instant cutoff, int limit) {
            return rows.values().stream()
                    .filter(a -> a.state() == AttachmentState.STAGING && a.createdAt().isBefore(cutoff))
                    .sorted(Comparator.comparing(Attachment::createdAt).thenComparing(Attachment::id))
                    .limit(limit)
                    .toList();
        }

        @Override
        public Runnable snapshot() {
            Map<Long, Attachment> copy = new LinkedHashMap<>(rows);
            return () -> {
                rows.clear();
                rows.putAll(copy);
            };
        }
    }

    static final class InMemoryOutbox implements TaskOutboxRepository, Participant {
        final List<OutboxEvent> rows = new ArrayList<>();
        final Map<Long, Integer> writtenIn = new HashMap<>();
        final AtomicLong ids = new AtomicLong(5_000);
        final FakeTransactions transactions;
        boolean failNextInsert;

        InMemoryOutbox(FakeTransactions transactions) {
            this.transactions = transactions;
        }

        @Override
        public OutboxEvent insert(OutboxEvent event) {
            if (failNextInsert) {
                failNextInsert = false;
                throw new DataAccessResourceFailureException("outbox unavailable");
            }
            OutboxEvent stored = event.withEventId(ids.incrementAndGet());
            rows.add(stored);
            writtenIn.put(stored.eventId(), transactions.current);
            return stored;
        }

        @Override
        public Runnable snapshot() {
            List<OutboxEvent> copy = new ArrayList<>(rows);
            return () -> {
                rows.clear();
                rows.addAll(copy);
            };
        }
    }

    /**
     * A private in-memory bucket. A failing source stream leaves the bytes read so far behind, as
     * a real multipart upload may. Counts calls made while a transaction is open.
     */
    static final class InMemoryStorage implements ObjectStorage {
        final Map<String, byte[]> objects = new LinkedHashMap<>();
        final FakeTransactions transactions;
        int calls;
        int callsInsideTransaction;
        boolean failPuts;
        boolean failDeletes;
        Consumer<String> onPut;

        InMemoryStorage(FakeTransactions transactions) {
            this.transactions = transactions;
        }

        @Override
        public void put(String objectKey, InputStream content) throws IOException {
            record();
            if (onPut != null) {
                Consumer<String> hook = onPut;
                onPut = null;
                hook.accept(objectKey);
            }
            if (failPuts) {
                throw new IOException("storage unavailable");
            }
            ByteArrayOutputStream written = new ByteArrayOutputStream();
            try {
                content.transferTo(written);
            } catch (IOException | RuntimeException e) {
                objects.put(objectKey, written.toByteArray());
                throw e;
            }
            objects.put(objectKey, written.toByteArray());
        }

        @Override
        public InputStream open(String objectKey, long offset, long length) throws IOException {
            record();
            byte[] bytes = objects.get(objectKey);
            if (bytes == null) {
                throw new FileNotFoundException(objectKey);
            }
            int from = (int) Math.min(offset, bytes.length);
            int count = (int) Math.min(length, bytes.length - from);
            return new ByteArrayInputStream(bytes, from, count);
        }

        @Override
        public void delete(String objectKey) throws IOException {
            record();
            if (failDeletes) {
                throw new IOException("storage unavailable");
            }
            objects.remove(objectKey);
        }

        private void record() {
            calls++;
            if (transactions.current != 0) {
                callsInsideTransaction++;
            }
        }
    }
}
