package com.example.tasks.attachments;

import com.example.tasks.operations.ApiException;
import com.example.tasks.operations.ProblemCode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Single-pass, bounded validation of an uploaded file (data-model.md, Attachment; FR-026).
 *
 * <p>The extension (case-insensitive) selects one of PDF, PNG, JPEG, TXT, DOCX or XLSX, and the
 * content must be that format: a signature check for PDF/PNG/JPEG, strict UTF-8 text without
 * control characters (except TAB, LF, CR, FF) that is not another format in disguise for TXT,
 * and a bounded inspection of the OOXML package for DOCX/XLSX. The stored content type is the
 * detected one; a declared type other than none, {@code application/octet-stream} or the
 * detected type is a mismatch.
 *
 * <p>Archive inspection counts bytes it actually inflates (never declared sizes), stops at
 * {@link #MAX_ARCHIVE_ENTRIES} entries or {@link #MAX_ARCHIVE_UNCOMPRESSED_BYTES} bytes, rejects
 * traversal, absolute, duplicate and too-deep entry names, does not open nested archives, and
 * parses package XML without DTDs or external entities.
 *
 * <p>Failures: unsupported, mismatched or malformed content is {@code UNSUPPORTED_CONTENT} (415);
 * more than {@link #MAX_BYTES} is {@code PAYLOAD_TOO_LARGE} (413) without reading the rest; an
 * empty file is {@code VALIDATION_FAILED} on {@code file}. An {@link IOException} means the
 * source stream itself failed.
 */
@Component
public class AttachmentValidationService {

    public static final long MAX_BYTES = 10_000_000L;
    public static final int MAX_ARCHIVE_ENTRIES = 1_000;
    public static final long MAX_ARCHIVE_UNCOMPRESSED_BYTES = 100_000_000L;
    public static final int MAX_ENTRY_PATH_DEPTH = 16;

    static final int MAX_FILENAME_LENGTH = 255;
    static final int MAX_EXTENSION_LENGTH = 16;
    static final int MAX_PACKAGE_XML_BYTES = 1_048_576;
    /** End-of-central-directory record (22 bytes) plus the longest possible archive comment. */
    static final int ZIP_TRAILER_WINDOW = 22 + 0xFFFF;

    private static final String CONTENT_TYPES_PART = "[Content_Types].xml";
    private static final String CONTENT_TYPES_NAMESPACE = "http://schemas.openxmlformats.org/package/2006/content-types";

    /** A validated file: sanitized display name, detected type, size and {@code sha256:<hex>} checksum. */
    public record ValidatedFile(String filename, String contentType, long sizeBytes, String checksum) {
    }

    enum Format {
        PDF("application/pdf", null),
        PNG("image/png", null),
        JPEG("image/jpeg", null),
        TXT("text/plain; charset=utf-8", null),
        DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"),
        XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml");

        final String contentType;
        final String mainPartType;

        Format(String contentType, String mainPartType) {
            this.contentType = contentType;
            this.mainPartType = mainPartType;
        }

        String baseType() {
            return baseType(contentType);
        }

        static String baseType(String contentType) {
            int semicolon = contentType.indexOf(';');
            return (semicolon < 0 ? contentType : contentType.substring(0, semicolon)).strip().toLowerCase(Locale.ROOT);
        }
    }

    private static final Map<String, Format> EXTENSIONS = Map.of(
            "pdf", Format.PDF,
            "png", Format.PNG,
            "jpg", Format.JPEG,
            "jpeg", Format.JPEG,
            "txt", Format.TXT,
            "docx", Format.DOCX,
            "xlsx", Format.XLSX);

    private static final byte[] PDF_SIGNATURE = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final byte[] JPEG_SIGNATURE = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] ZIP_LOCAL_HEADER = {'P', 'K', 3, 4};
    private static final byte[] ZIP_EMPTY_ARCHIVE = {'P', 'K', 5, 6};
    private static final byte[] ZIP_SPANNED_ARCHIVE = {'P', 'K', 7, 8};
    private static final int HEAD_BYTES = 8;

    /**
     * Rejects, before any content is read, a name whose extension is not supported or a declared
     * type that cannot match it.
     */
    public void requireSupported(String filename, String declaredContentType) {
        checkDeclaredType(formatOf(sanitizeFilename(filename)), declaredContentType);
    }

    public ValidatedFile validate(String filename, String declaredContentType, InputStream content) throws IOException {
        String name = sanitizeFilename(filename);
        Format format = formatOf(name);
        checkDeclaredType(format, declaredContentType);

        boolean archive = format == Format.DOCX || format == Format.XLSX;
        MeteredInputStream in = new MeteredInputStream(content, MAX_BYTES, archive ? ZIP_TRAILER_WINDOW : 0);
        try {
            byte[] head = in.readNBytes(HEAD_BYTES);
            if (head.length == 0) {
                throw ApiException.validation("file", "EMPTY", "The file is empty.");
            }
            switch (format) {
                case PDF -> requireSignature(head, PDF_SIGNATURE);
                case PNG -> requireSignature(head, PNG_SIGNATURE);
                case JPEG -> requireSignature(head, JPEG_SIGNATURE);
                case TXT -> inspectText(head, in);
                case DOCX, XLSX -> inspectPackage(format, head, in);
            }
            in.drain();
            if (archive) {
                requireZipTrailer(in.tail());
            }
        } catch (ApiException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            if (in.sourceFailure() != null) {
                throw in.sourceFailure();
            }
            if (in.exceeded()) {
                throw tooLarge();
            }
            // Malformed archives, inflater errors and bad entry names land here.
            throw unsupported("The file content could not be read as " + format.name() + ".");
        }
        return new ValidatedFile(name, format.contentType, in.count(), in.checksum());
    }

    /**
     * A safe display name: the last path segment, without control, formatting (such as bidi
     * overrides) or header-significant characters, with collapsed whitespace, no leading dots,
     * no trailing dots or spaces, and at most 255 characters keeping the extension.
     */
    public static String sanitizeFilename(String filename) {
        if (filename == null) {
            return "file";
        }
        int slash = Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\'));
        String last = filename.substring(slash + 1);

        StringBuilder out = new StringBuilder(last.length());
        last.codePoints().forEach(cp -> {
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT
                    || Character.getType(cp) == Character.LINE_SEPARATOR
                    || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR
                    || Character.getType(cp) == Character.SURROGATE || cp == 0xFFFD) {
                return;
            }
            if ("\"*:<>?|;".indexOf(cp) >= 0) {
                out.append('_');
            } else if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                out.append(' ');
            } else {
                out.appendCodePoint(cp);
            }
        });
        String name = out.toString().replaceAll(" {2,}", " ").strip();
        name = name.replaceFirst("^[. ]+", "").replaceFirst("[. ]+$", "");
        if (name.isEmpty()) {
            return "file";
        }
        return truncate(name);
    }

    private static String truncate(String name) {
        int length = name.codePointCount(0, name.length());
        if (length <= MAX_FILENAME_LENGTH) {
            return name;
        }
        int dot = name.lastIndexOf('.');
        String extension = dot > 0 ? name.substring(dot) : "";
        int extensionLength = extension.codePointCount(0, extension.length());
        if (extensionLength > MAX_EXTENSION_LENGTH) {
            extension = "";
            extensionLength = 0;
        }
        String base = dot > 0 && !extension.isEmpty() ? name.substring(0, dot) : name;
        int keep = MAX_FILENAME_LENGTH - extensionLength;
        String truncated = base.substring(0, base.offsetByCodePoints(0, keep)).strip();
        return truncated + extension;
    }

    private static Format formatOf(String name) {
        int dot = name.lastIndexOf('.');
        Format format = dot > 0 ? EXTENSIONS.get(name.substring(dot + 1).toLowerCase(Locale.ROOT)) : null;
        if (format == null) {
            throw unsupported("Only PDF, PNG, JPEG, TXT, DOCX and XLSX files can be attached.");
        }
        return format;
    }

    private static void checkDeclaredType(Format format, String declaredContentType) {
        if (declaredContentType == null || declaredContentType.isBlank()) {
            return;
        }
        String declared = Format.baseType(declaredContentType);
        if (!declared.equals("application/octet-stream") && !declared.equals(format.baseType())) {
            throw unsupported("The file type does not match its content.");
        }
    }

    private static void requireSignature(byte[] head, byte[] signature) {
        if (!startsWith(head, signature)) {
            throw unsupported("The file content does not match its extension.");
        }
    }

    private static boolean startsWith(byte[] head, byte[] prefix) {
        return head.length >= prefix.length && Arrays.equals(head, 0, prefix.length, prefix, 0, prefix.length);
    }

    // ------------------------------------------------------------------ text

    private static void inspectText(byte[] head, MeteredInputStream in) throws IOException {
        for (byte[] signature : new byte[][] {PDF_SIGNATURE, PNG_SIGNATURE, JPEG_SIGNATURE, ZIP_LOCAL_HEADER,
                ZIP_EMPTY_ARCHIVE, ZIP_SPANNED_ARCHIVE}) {
            if (startsWith(head, signature)) {
                throw unsupported("The text file contains another file format.");
            }
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer bytes = ByteBuffer.allocate(16_384);
        CharBuffer chars = CharBuffer.allocate(16_384);
        bytes.put(head);
        boolean end = false;
        while (!end) {
            int n = in.read(bytes.array(), bytes.position(), bytes.remaining());
            if (n == -1) {
                end = true;
            } else {
                bytes.position(bytes.position() + n);
            }
            bytes.flip();
            decodeChunk(decoder, bytes, chars, end);
            bytes.compact();
        }
        chars.clear();
        if (decoder.flush(chars).isError()) {
            throw unsupported("The text file is not valid UTF-8.");
        }
        checkTextCharacters(chars);
    }

    private static void decodeChunk(CharsetDecoder decoder, ByteBuffer bytes, CharBuffer chars, boolean end) {
        CoderResult result;
        do {
            chars.clear();
            result = decoder.decode(bytes, chars, end);
            if (result.isError()) {
                throw unsupported("The text file is not valid UTF-8.");
            }
            checkTextCharacters(chars);
        } while (result.isOverflow());
    }

    private static void checkTextCharacters(CharBuffer chars) {
        chars.flip();
        while (chars.hasRemaining()) {
            char c = chars.get();
            if (Character.isISOControl(c) && c != '\t' && c != '\n' && c != '\r' && c != '\f') {
                throw unsupported("The text file contains control characters.");
            }
        }
    }

    // ------------------------------------------------------------------ OOXML packages

    private static void inspectPackage(Format format, byte[] head, MeteredInputStream in) throws IOException {
        if (!startsWith(head, ZIP_LOCAL_HEADER)) {
            throw unsupported("The file content does not match its extension.");
        }
        ZipInputStream zip = new ZipInputStream(new SequenceInputStream(new ByteArrayInputStream(head), in),
                StandardCharsets.UTF_8);
        Set<String> names = new HashSet<>();
        byte[] buffer = new byte[16_384];
        byte[] contentTypes = null;
        long inflated = 0;
        int entries = 0;

        ZipEntry entry;
        while ((entry = zip.getNextEntry()) != null) {
            if (++entries > MAX_ARCHIVE_ENTRIES) {
                throw unsupported("The document has too many parts.");
            }
            String name = entry.getName();
            requireSafeEntryName(name);
            if (!names.add(name.toLowerCase(Locale.ROOT))) {
                throw unsupported("The document contains duplicate parts.");
            }
            boolean capture = name.equals(CONTENT_TYPES_PART);
            ByteArrayOutputStream captured = capture ? new ByteArrayOutputStream() : null;
            int n;
            while ((n = zip.read(buffer, 0, buffer.length)) != -1) {
                inflated += n;
                if (inflated > MAX_ARCHIVE_UNCOMPRESSED_BYTES) {
                    throw unsupported("The document expands beyond the allowed size.");
                }
                if (captured != null) {
                    if (captured.size() + n > MAX_PACKAGE_XML_BYTES) {
                        throw unsupported("The document's content types part is too large.");
                    }
                    captured.write(buffer, 0, n);
                }
            }
            if (captured != null) {
                contentTypes = captured.toByteArray();
            }
        }
        if (entries == 0 || contentTypes == null) {
            throw unsupported("The file is not an Office document.");
        }
        String mainPart = declaredMainPart(contentTypes, format.mainPartType);
        if (mainPart == null || !names.contains(mainPart.toLowerCase(Locale.ROOT))) {
            throw unsupported("The file is not a " + format.name() + " document.");
        }
    }

    private static void requireSafeEntryName(String name) {
        if (name.isEmpty() || name.startsWith("/") || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || name.chars().anyMatch(Character::isISOControl)) {
            throw unsupported("The document contains an unsafe part name.");
        }
        String path = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        String[] segments = path.split("/", -1);
        if (segments.length > MAX_ENTRY_PATH_DEPTH) {
            throw unsupported("The document nests parts too deeply.");
        }
        for (String segment : segments) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw unsupported("The document contains an unsafe part name.");
            }
        }
    }

    /** The archive path of the part declared with {@code mainPartType}, or null. Parsed without DTDs. */
    private static String declaredMainPart(byte[] contentTypesXml, String mainPartType) {
        Document document;
        try {
            DocumentBuilder builder = secureDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler() {
                @Override
                public void error(SAXParseException e) throws SAXException {
                    throw e;
                }

                @Override
                public void fatalError(SAXParseException e) throws SAXException {
                    throw e;
                }
            });
            document = builder.parse(new ByteArrayInputStream(contentTypesXml));
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw unsupported("The document's content types could not be read.");
        }
        Element root = document.getDocumentElement();
        if (!"Types".equals(root.getLocalName()) || !CONTENT_TYPES_NAMESPACE.equals(root.getNamespaceURI())) {
            throw unsupported("The document's content types could not be read.");
        }
        NodeList overrides = root.getElementsByTagNameNS(CONTENT_TYPES_NAMESPACE, "Override");
        for (int i = 0; i < overrides.getLength(); i++) {
            Element override = (Element) overrides.item(i);
            if (mainPartType.equalsIgnoreCase(override.getAttribute("ContentType").strip())) {
                String partName = override.getAttribute("PartName").strip();
                return partName.startsWith("/") ? partName.substring(1) : null;
            }
        }
        return null;
    }

    private static DocumentBuilder secureDocumentBuilder() throws ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder();
    }

    /** Requires a well-formed end-of-central-directory record, which a truncated archive lacks. */
    private static void requireZipTrailer(byte[] tail) {
        ByteBuffer buffer = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = tail.length - 22; i >= 0; i--) {
            if (buffer.getInt(i) == 0x06054b50) {
                int commentLength = Short.toUnsignedInt(buffer.getShort(i + 20));
                if (i + 22 + commentLength == tail.length) {
                    return;
                }
            }
        }
        throw unsupported("The document is truncated.");
    }

    // ------------------------------------------------------------------ problems

    static ApiException unsupported(String detail) {
        return new ApiException(ProblemCode.UNSUPPORTED_CONTENT, detail);
    }

    static ApiException tooLarge() {
        return new ApiException(ProblemCode.PAYLOAD_TOO_LARGE, "Files can be at most 10 MB (10,000,000 bytes).");
    }
}
