package com.example.tasks.api;

import com.example.tasks.api.TaskDtoMapper.AttachmentDto;
import com.example.tasks.api.TaskDtoMapper.CommentDto;
import com.example.tasks.api.TaskDtoMapper.Page;
import com.example.tasks.attachments.AttachmentService;
import com.example.tasks.attachments.ObjectStorage;
import com.example.tasks.domain.Attachment;
import com.example.tasks.domain.Comment;
import com.example.tasks.operations.ApiException;
import com.example.tasks.operations.ProblemCode;
import com.example.tasks.persistence.AttachmentRepository.AttachmentPosition;
import com.example.tasks.persistence.CommentRepository.CommentPosition;
import com.example.tasks.security.CurrentUser;
import com.example.tasks.service.CommentService;
import com.example.tasks.service.TaskMutationTransaction;
import com.example.tasks.service.TaskMutationTransaction.Outcome;
import com.example.tasks.service.TaskMutationTransaction.Result;
import com.example.tasks.service.TaskService;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

/**
 * The US2 content API (contracts/http-api.md): comments, attachment metadata and attachment
 * downloads. Only current participants reach any of it; everyone else, and every unknown, staging,
 * failed or other-task attachment, gets 404.
 *
 * <p>Downloads recheck access on every request, plain or Range, and stream the bytes from private
 * storage through this service: there is no redirect and no reusable storage URL, so a copied
 * content link stops working the moment its holder stops being a participant. Responses carry
 * {@code Cache-Control: no-store}, {@code X-Content-Type-Options: nosniff}, a sandboxing CSP and
 * an {@code attachment} Content-Disposition built from the sanitized file name.
 */
@RestController
@RequestMapping("/api/v1")
public class TaskContentController {

    private static final Logger log = LoggerFactory.getLogger(TaskContentController.class);

    /** One {@code bytes=first-last}, {@code bytes=first-} or {@code bytes=-suffix} range. */
    private static final Pattern SINGLE_RANGE = Pattern.compile("bytes=(\\d{0,19})-(\\d{0,19})");

    private final TaskService tasks;
    private final CommentService comments;
    private final AttachmentService attachments;
    private final ObjectStorage storage;
    private final TaskMutationTransaction mutations;
    private final TaskDtoMapper mapper;

    public TaskContentController(TaskService tasks, CommentService comments, AttachmentService attachments,
            ObjectStorage storage, TaskMutationTransaction mutations, TaskDtoMapper mapper) {
        this.tasks = tasks;
        this.comments = comments;
        this.attachments = attachments;
        this.storage = storage;
        this.mutations = mutations;
        this.mapper = mapper;
    }

    // ------------------------------------------------------------------ comments

    @GetMapping("/tasks/{id}/comments")
    Page<CommentDto> listComments(@PathVariable String id, @RequestParam(required = false) String limit,
            @RequestParam(required = false) String cursor) {
        UUID actor = CurrentUser.require().id();
        long taskId = RequestValues.id(id, "id");
        int size = RequestValues.limit(limit);
        String scope = "comments:" + taskId;
        CommentPosition after = position(cursor, scope, CommentPosition::new);

        List<Comment> found = comments.list(actor, taskId, after, size + 1);
        List<Comment> page = found.subList(0, Math.min(size, found.size()));
        String next = found.size() > size
                ? RequestValues.cursor(scope, page.getLast().createdAt().toString(), page.getLast().id().toString())
                : null;
        return new Page<>(mapper.comments(page), next);
    }

    /**
     * Adds a comment. It needs an Idempotency-Key but no If-Match, because it cannot overwrite task
     * fields; the comment, its history entry, its outbox event and the receipt commit together.
     */
    @PostMapping("/tasks/{id}/comments")
    ResponseEntity<String> addComment(@PathVariable String id,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @RequestBody CommentBody body) {
        UUID actor = CurrentUser.require().id();
        long taskId = RequestValues.id(id, "id");
        UUID idempotencyKey = RequestValues.idempotencyKey(key);
        CommentBody request = body == null ? new CommentBody(null) : body;

        TaskMutationTransaction.Request receipt = new TaskMutationTransaction.Request(actor, "add_comment", idempotencyKey,
                mutations.hash("add_comment", id, null, request));
        Outcome outcome = mutations.execute(receipt, task -> tasks.get(actor, task), () -> {
            Comment comment = comments.add(actor, taskId, request.text());
            return new Result(HttpStatus.CREATED.value(), mapper.comment(comment), tasks.get(actor, taskId));
        });
        return ResponseEntity.status(outcome.status()).contentType(MediaType.APPLICATION_JSON).body(outcome.body());
    }

    // ------------------------------------------------------------------ attachments

    @GetMapping("/tasks/{id}/attachments")
    Page<AttachmentDto> listAttachments(@PathVariable String id, @RequestParam(required = false) String limit,
            @RequestParam(required = false) String cursor) {
        UUID actor = CurrentUser.require().id();
        long taskId = RequestValues.id(id, "id");
        int size = RequestValues.limit(limit);
        String scope = "attachments:" + taskId;
        AttachmentPosition after = position(cursor, scope, AttachmentPosition::new);

        List<Attachment> found = attachments.list(actor, taskId, after, size + 1);
        List<Attachment> page = found.subList(0, Math.min(size, found.size()));
        String next = found.size() > size
                ? RequestValues.cursor(scope, page.getLast().createdAt().toString(), page.getLast().id().toString())
                : null;
        return new Page<>(mapper.attachments(page), next);
    }

    /**
     * Uploads exactly one multipart part named {@code file}. The Idempotency-Key is the upload
     * operation ID: a retry returns the same attachment and never adds a second file or event.
     * Returns 201 only once the file is validated and READY.
     */
    @PostMapping(path = "/tasks/{id}/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<AttachmentDto> upload(@PathVariable String id,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, MultipartHttpServletRequest request) {
        UUID actor = CurrentUser.require().id();
        long taskId = RequestValues.id(id, "id");
        UUID operation = RequestValues.idempotencyKey(key);
        MultipartFile file = singleFile(request.getMultiFileMap());

        Attachment ready;
        try (InputStream content = file.getInputStream()) {
            ready = attachments.upload(actor, taskId, operation, file.getOriginalFilename(), file.getContentType(), content);
        } catch (IOException e) {
            throw ApiException.validation("file", "UPLOAD_INCOMPLETE",
                    "The upload was interrupted before the whole file arrived. Try again.");
        }
        return ResponseEntity.created(URI.create("/api/v1/tasks/" + taskId + "/attachments/" + ready.id() + "/content"))
                .body(mapper.attachment(ready));
    }

    /**
     * Streams a READY attachment, or one byte range of it, after checking the caller's current
     * access. Authorization is decided before any header is written, so a denied request never
     * reveals the type, size or range of the file.
     */
    @GetMapping("/tasks/{id}/attachments/{attachmentId}/content")
    void download(@PathVariable String id, @PathVariable String attachmentId,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String range,
            @RequestHeader(value = HttpHeaders.IF_RANGE, required = false) String ifRange,
            HttpServletResponse response) throws IOException {
        UUID actor = CurrentUser.require().id();
        long taskId = RequestValues.id(id, "id");
        long fileId = RequestValues.id(attachmentId, "attachmentId");
        Attachment attachment = attachments.get(actor, taskId, fileId);
        long size = attachment.sizeBytes();

        // There is no validator to compare an If-Range against, so a conditional range gets the whole file.
        ByteRange requested = ifRange == null ? ByteRange.parse(range, size) : ByteRange.FULL;
        if (requested == ByteRange.UNSATISFIABLE) {
            safeHeaders(response);
            response.setStatus(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value());
            response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + size);
            response.setContentLength(0);
            return;
        }
        long first = requested == ByteRange.FULL ? 0 : requested.first();
        long length = requested == ByteRange.FULL ? size : requested.last() - first + 1;

        // Open before writing headers, so a storage failure is still a clean 503 problem.
        InputStream content;
        try {
            content = storage.open(attachment.objectKey(), first, length);
        } catch (IOException | RuntimeException e) {
            log.warn("attachment {} could not be opened: {}", attachment.id(), e.getClass().getSimpleName());
            throw new ApiException(ProblemCode.DEPENDENCY_UNAVAILABLE, "File storage is unavailable. Try again later.");
        }

        try (content) {
            safeHeaders(response);
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(attachment.originalFilename()));
            response.setContentType(attachment.contentType());
            response.setContentLengthLong(length);
            if (requested == ByteRange.FULL) {
                response.setStatus(HttpStatus.OK.value());
            } else {
                response.setStatus(HttpStatus.PARTIAL_CONTENT.value());
                response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes %d-%d/%d".formatted(first, requested.last(), size));
            }
            OutputStream out = response.getOutputStream();
            long copied = content.transferTo(out);
            out.flush();
            if (copied != length) {
                log.warn("attachment {} streamed {} of {} bytes", attachment.id(), copied, length);
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Headers every download response carries, success or 416. They replace, not add to, the
     * framework defaults so there is exactly one value of each.
     */
    private static void safeHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy", "default-src 'none'; sandbox");
        response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
    }

    /**
     * {@code attachment} with an ASCII fallback name and, when the name is not plain ASCII, an
     * RFC 5987 {@code filename*}. The stored name is already sanitized (no controls, quotes or path
     * separators); this additionally keeps the quoted fallback free of anything that could end it.
     */
    static String contentDisposition(String name) {
        StringBuilder fallback = new StringBuilder(name.length());
        boolean ascii = true;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= 0x20 && c < 0x7F && c != '"' && c != '\\') {
                fallback.append(c);
            } else {
                fallback.append('_');
                ascii = false;
            }
        }
        String header = "attachment; filename=\"" + fallback + "\"";
        return ascii ? header : header + "; filename*=UTF-8''" + percentEncode(name);
    }

    private static String percentEncode(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            boolean attrChar = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || "!#$&+-.^_`|~".indexOf(c) >= 0;
            if (attrChar) {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return out.toString();
    }

    private static MultipartFile singleFile(MultiValueMap<String, MultipartFile> parts) {
        List<MultipartFile> files = parts.get("file");
        if (parts.size() != 1 || files == null || files.size() != 1) {
            throw ApiException.validation("file", "SINGLE_FILE_REQUIRED", "Send exactly one file in the \"file\" field.");
        }
        return files.getFirst();
    }

    private static <P> P position(String cursor, String scope, BiFunction<Instant, Long, P> factory) {
        if (cursor == null) {
            return null;
        }
        List<String> parts = RequestValues.cursorParts(cursor, scope, 2);
        try {
            return factory.apply(Instant.parse(parts.get(0)), Long.parseLong(parts.get(1)));
        } catch (RuntimeException e) {
            throw ApiException.validation("cursor", "INVALID_CURSOR", "The page cursor is invalid. Load the first page again.");
        }
    }

    record CommentBody(String text) {
    }

    /**
     * The part of a file one Range header selects. A missing, malformed or multi-range header
     * selects the whole file (RFC 9110 allows ignoring Range); a well-formed range that starts at
     * or past the end is unsatisfiable.
     */
    record ByteRange(long first, long last) {

        static final ByteRange FULL = new ByteRange(-1, -1);
        static final ByteRange UNSATISFIABLE = new ByteRange(-2, -2);

        static ByteRange parse(String header, long size) {
            if (header == null) {
                return FULL;
            }
            Matcher matcher = SINGLE_RANGE.matcher(header.strip());
            if (!matcher.matches() || (matcher.group(1).isEmpty() && matcher.group(2).isEmpty())) {
                return FULL;
            }
            try {
                if (matcher.group(1).isEmpty()) {
                    long suffix = parseOrMax(matcher.group(2));
                    if (suffix == 0 || size == 0) {
                        return UNSATISFIABLE;
                    }
                    return new ByteRange(Math.max(0, size - suffix), size - 1);
                }
                long first = Long.parseLong(matcher.group(1));
                long last = matcher.group(2).isEmpty() ? size - 1 : parseOrMax(matcher.group(2));
                if (last < first) {
                    return FULL;
                }
                if (first >= size) {
                    return UNSATISFIABLE;
                }
                return new ByteRange(first, Math.min(last, size - 1));
            } catch (NumberFormatException e) {
                // A first byte beyond the 64-bit range is past the end of any 10 MB file.
                return UNSATISFIABLE;
            }
        }

        /** Digits beyond the 64-bit range mean "to the end" for a last byte or suffix length. */
        private static long parseOrMax(String digits) {
            try {
                return Long.parseLong(digits);
            } catch (NumberFormatException e) {
                return Long.MAX_VALUE;
            }
        }
    }
}
