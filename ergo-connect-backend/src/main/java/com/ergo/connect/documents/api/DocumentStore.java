package com.ergo.connect.documents.api;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ergo.connect.common.audit.AuditLogService;
import com.ergo.connect.common.exception.ApiException;
import com.ergo.connect.common.security.CurrentUser;
import com.ergo.connect.common.security.ModuleSwitch;
import com.ergo.connect.documents.domain.DocumentStorage;
import com.ergo.connect.documents.domain.InfectedFileException;
import com.ergo.connect.documents.domain.VirusScanException;
import com.ergo.connect.documents.domain.VirusScanner;

/**
 * Stores files attached to records (SRS §13.7.1, basic). This module does not decide access: the module that owns the
 * record checks that the caller may see it, then filters by {@link Visibility}. Every change is audited here.
 * <p>
 * Metadata (this class, raw JDBC) and bytes ({@link DocumentStorage}) are deliberately separate so the byte store can
 * be swapped later (Phase 8: Azure Blob + virus scanning) without touching this class or its 4 callers (RfqService,
 * QuoteService, OrderService, NcrService) - ARCHITECTURE.md §8, 2026-10-02 Phase 6a. The {@code documents} table also
 * grew Phase 6a's category/version/lock/approval columns (V20 migration); this class still only ever INSERTs plain
 * rows (version 1, unlocked, pending) exactly as before - the new columns are read here (so the 4 existing callers
 * and the new {@code documents.domain.DocumentService} agree on one row's state) and written only by
 * {@code DocumentService}.
 * <p>
 * Phase 8i: every upload is scanned by {@link VirusScanner} right after the type/empty-content checks, before
 * anything reaches storage - this is the one place all 6 upload endpoints (grepped, not assumed: {@code
 * DocumentController}, {@code CommentController}, {@code OrderController}, {@code NcrController}, {@code
 * QuoteController}, {@code RfqController}) converge, so gating here covers every one of them with no per-module
 * change.
 */
@Service
@Transactional
public class DocumentStore {

	/** Who besides ERGO may see a file. The uploading company always sees its own uploads. */
	public enum Visibility {
		INTERNAL, CUSTOMER, SUPPLIER, ALL
	}

	public record DocumentInfo(long id, String fileName, String contentType, long size, Visibility visibility,
			long uploadedByUserId, long uploadedByCompanyId, Instant createdAt, LockStatus lockStatus,
			ApprovalStatus approvalStatus, Long supersedesDocumentId) {
	}

	/** Engineering and office formats only; files are always served as downloads, never rendered inline. */
	private static final Map<String, String> TYPES = Map.ofEntries(Map.entry("pdf", "application/pdf"),
			Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
			Map.entry("tif", "image/tiff"), Map.entry("tiff", "image/tiff"), Map.entry("dwg", "image/vnd.dwg"),
			Map.entry("dxf", "image/vnd.dxf"), Map.entry("step", "model/step"), Map.entry("stp", "model/step"),
			Map.entry("igs", "model/iges"), Map.entry("iges", "model/iges"), Map.entry("stl", "model/stl"),
			Map.entry("x_t", "application/octet-stream"), Map.entry("xlsx",
					"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
			Map.entry("xls", "application/vnd.ms-excel"), Map.entry("csv", "text/csv"),
			Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
			Map.entry("doc", "application/msword"), Map.entry("txt", "text/plain"),
			Map.entry("zip", "application/zip"));

	private static final byte[] PDF = { '%', 'P', 'D', 'F', '-' };

	private static final byte[] JPEG = { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF };

	private static final byte[] ZIP = { 'P', 'K', 3, 4 };

	/** A password-protected docx or xlsx is an OLE2 container, like the old doc and xls. */
	private static final byte[] OLE2 = { (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1 };

	/**
	 * DT-006: the types with a fixed signature must start with it, so a program or a web page renamed to .pdf is refused.
	 * CAD (dwg, step, stl...), text and the old Office types have no signature to rely on and are judged by the name only.
	 */
	private static final Map<String, List<byte[]>> SIGNATURES = Map.of("pdf", List.of(PDF),
			"png", List.of(new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n' }), "jpg", List.of(JPEG),
			"jpeg", List.of(JPEG), "zip", List.of(ZIP, new byte[] { 'P', 'K', 5, 6 }), "docx", List.of(ZIP, OLE2),
			"xlsx", List.of(ZIP, OLE2));

	private static final String MODULE = "documents";

	private static final Logger log = LoggerFactory.getLogger(DocumentStore.class);

	private static final RowMapper<DocumentInfo> INFO = (rs, n) -> new DocumentInfo(rs.getLong("document_id"),
			rs.getString("file_name"), rs.getString("content_type"), rs.getLong("file_size"),
			Visibility.valueOf(rs.getString("visibility")), rs.getLong("uploaded_by_user_id"),
			rs.getLong("uploaded_by_company_id"), rs.getObject("created_at", OffsetDateTime.class).toInstant(),
			LockStatus.valueOf(rs.getString("lock_status")), ApprovalStatus.valueOf(rs.getString("approval_status")),
			rs.getObject("supersedes_document_id", Long.class));

	private final JdbcTemplate jdbc;

	private final AuditLogService audit;

	private final DocumentStorage storage;

	private final VirusScanner scanner;

	DocumentStore(JdbcTemplate jdbc, AuditLogService audit, DocumentStorage storage, VirusScanner scanner) {
		this.jdbc = jdbc;
		this.audit = audit;
		this.storage = storage;
		this.scanner = scanner;
	}

	public DocumentInfo store(String module, long recordId, String fileName, byte[] content, Visibility visibility) {
		requireWritable(module);
		CurrentUser me = CurrentUser.get();
		String name = cleanName(fileName);
		String extension = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
		String contentType = TYPES.get(extension);
		if (contentType == null) {
			throw ApiException.unprocessable("File type ." + extension + " is not accepted. Allowed: "
					+ String.join(", ", TYPES.keySet().stream().sorted().toList()));
		}
		if (content.length == 0) {
			throw ApiException.unprocessable("The file is empty");
		}
		try {
			scanner.scan(content);
		}
		catch (InfectedFileException e) {
			log.warn("Rejected infected upload: module={} recordId={} file={} user={} signature={}", module, recordId,
					name, me.userId(), e.signature());
			throw ApiException.unprocessable("This file was rejected by malware scanning and was not saved");
		}
		catch (VirusScanException e) {
			log.error("Malware scan failed, rejecting upload (fail closed): module={} recordId={} file={} - {}", module,
					recordId, name, e.getMessage());
			throw ApiException.serviceUnavailable("Malware scanning is temporarily unavailable - please try again shortly");
		}
		if (!contentMatches(extension, content)) {
			log.warn("Rejected upload whose content is not .{}: module={} recordId={} file={} user={}", extension, module,
					recordId, name, me.userId());
			throw ApiException.unprocessable("The content of " + name + " is not a ." + extension
					+ " file, so it was not saved. Check that the file was saved in that format, not only renamed");
		}
		Long id = jdbc.queryForObject("""
				INSERT INTO documents (linked_module, linked_record_id, file_name, content_type, file_size, sha256,
				                       visibility, uploaded_by_user_id, uploaded_by_company_id)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING document_id""", Long.class, module, recordId, name,
				contentType, content.length, sha256(content), visibility.name(), me.userId(), me.companyId());
		storage.put(id, content);
		audit.record(MODULE, "Document", id, "CREATE", "file", null,
				module + " " + recordId + ": " + name + " (" + visibility + ")");
		return find(module, recordId, id).orElseThrow();
	}

	@Transactional(readOnly = true)
	public List<DocumentInfo> list(String module, long recordId) {
		if (hidden(module)) {
			return List.of();
		}
		return jdbc.query("SELECT * FROM documents WHERE linked_module = ? AND linked_record_id = ? ORDER BY created_at",
				INFO, module, recordId);
	}

	@Transactional(readOnly = true)
	public Optional<DocumentInfo> find(String module, long recordId, long documentId) {
		if (hidden(module)) {
			return Optional.empty();
		}
		return jdbc.query("""
				SELECT * FROM documents WHERE document_id = ? AND linked_module = ? AND linked_record_id = ?""", INFO,
				documentId, module, recordId).stream().findFirst();
	}

	@Transactional(readOnly = true)
	public byte[] content(DocumentInfo document) {
		return storage.get(document.id());
	}

	public void setVisibility(DocumentInfo document, Visibility visibility) {
		requireWritable(linkedModuleOf(document));
		// Second security review N2: a locked/approved document is final for every role (client decision M7), and the
		// raw update must still bump row_version so it cannot silently race the Library's optimistic lock (H5).
		if (document.lockStatus() == LockStatus.LOCKED || document.approvalStatus() == ApprovalStatus.APPROVED) {
			throw ApiException.conflict("This document is locked or approved and can no longer be changed");
		}
		jdbc.update("UPDATE documents SET visibility = ?, row_version = row_version + 1 WHERE document_id = ?",
				visibility.name(), document.id());
		audit.record(MODULE, "Document", document.id(), "UPDATE", "visibility", document.visibility().name(),
				visibility.name());
	}

	/**
	 * Hard delete - the "oops, wrong file" self-correction window only (client decision, ARCHITECTURE.md §8
	 * 2026-10-02): blocked once the document is locked, approved, or has a later version, since Phase 6a treats every
	 * document as never-hard-deletable past that point (versioning supersedes instead - see {@code
	 * documents.domain.DocumentService#replace}). The 4 existing callers (RfqService, QuoteService) already only ever
	 * call this on a document their own module's rules already judged deletable (SRS §11.2); this is the second,
	 * module-independent gate on top of that, so a document already shared/approved/superseded can't be erased
	 * through any module's own delete path either.
	 */
	public void delete(DocumentInfo document) {
		requireWritable(linkedModuleOf(document));
		if (document.lockStatus() == LockStatus.LOCKED || document.approvalStatus() == ApprovalStatus.APPROVED
				|| document.supersedesDocumentId() != null || hasLaterVersion(document.id())) {
			throw ApiException.conflict("This document can no longer be deleted; it has been locked, approved, or "
					+ "superseded by a newer version - upload a new version instead");
		}
		storage.delete(document.id());
		jdbc.update("DELETE FROM documents WHERE document_id = ?", document.id());
		audit.record(MODULE, "Document", document.id(), "DELETE", "file", document.fileName(), null);
	}

	/**
	 * Module switches: every file written, re-shared or deleted through here belongs to a record of RFQ, Quotation, OFP
	 * or Quality, so it is refused (409) while that module is read-only or hidden, whoever calls and from whatever
	 * path. (Comment attachments are checked by the communication module against the comment's own record.)
	 */
	private static void requireWritable(String linkedModule) {
		ModuleSwitch.ownerOf(linkedModule).ifPresent(ModuleSwitch::requireWritable);
	}

	/** A hidden module's files are not found by that module's own lookups either. */
	private static boolean hidden(String linkedModule) {
		return ModuleSwitch.ownerOf(linkedModule).map(m -> !ModuleSwitch.readable(m)).orElse(false);
	}

	private String linkedModuleOf(DocumentInfo document) {
		return jdbc.query("SELECT linked_module FROM documents WHERE document_id = ?", rs -> rs.next() ? rs.getString(1) : null,
				document.id());
	}

	private boolean hasLaterVersion(long documentId) {
		Integer count = jdbc.queryForObject("SELECT count(*) FROM documents WHERE supersedes_document_id = ?",
				Integer.class, documentId);
		return count != null && count > 0;
	}

	/** PDF readers accept the header anywhere in the first 1024 bytes; the other signatures must be at the start. */
	static boolean contentMatches(String extension, byte[] content) {
		List<byte[]> signatures = SIGNATURES.get(extension);
		if (signatures == null) {
			return true;
		}
		int starts = "pdf".equals(extension) ? 1024 : 1;
		for (byte[] s : signatures) {
			for (int at = 0; at < starts && at + s.length <= content.length; at++) {
				if (Arrays.equals(content, at, at + s.length, s, 0, s.length)) {
					return true;
				}
			}
		}
		return false;
	}

	/** Keeps only the file name part and characters that are safe in a download header. */
	private static String cleanName(String fileName) {
		String name = fileName == null ? "" : fileName.replace('\\', '/');
		name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}\"]", "").trim();
		if (name.isEmpty() || name.length() > 255) {
			throw ApiException.unprocessable("The file name must be 1 to 255 characters");
		}
		return name;
	}

	private static String sha256(byte[] content) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

}
