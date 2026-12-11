package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockMultipartFile;

/**
 * Deep test plan T6, files, through the RFQ document upload (every other upload path stores through the same
 * {@code DocumentStore}). An empty file, a name that tries to leave its folder, a name with control characters or quotes
 * (a header injection when downloaded), a name of 255 and of 256 characters, types the allowlist does not hold, and the
 * same file twice. Whatever is stored is served only as a download with a type taken from the allowlist, never from the
 * file or the name.
 */
class FileRulesSweepTests extends WorldSupport {

	private int upload(long rfq, String name, byte[] bytes) throws Exception {
		return mvc.perform(multipart("/api/rfqs/{id}/documents", rfq)
			.file(new MockMultipartFile("file", name, "application/octet-stream", bytes))
			.header(HttpHeaders.AUTHORIZATION, ergoRfq.bearer())).andReturn().getResponse().getStatus();
	}

	private static byte[] bytes(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	@Test
	void namesSizesAndTypesAreCheckedAndStoredNamesAreSafe() throws Exception {
		long rfq = reviewedRfq(buyer, "FILE-" + System.nanoTime());
		List<String> problems = new ArrayList<>();

		// refused: nothing stored
		long before = jdbc.queryForObject("SELECT count(*) FROM documents", Long.class);
		record Refused(String label, String name, byte[] content) {
		}
		for (Refused r : List.of(new Refused("empty file", "empty.pdf", new byte[0]),
				new Refused("an executable", "setup.exe", bytes("MZ")), new Refused("html page", "page.html", bytes("<script>")),
				new Refused("svg with script", "logo.svg", bytes("<svg onload=alert(1)>")),
				new Refused("javascript", "run.js", bytes("alert(1)")), new Refused("php", "shell.php", bytes("<?php")),
				new Refused("no extension", "README", bytes("x")), new Refused("only a dot", "file.", bytes("x")),
				new Refused("hidden file", ".htaccess", bytes("x")), new Refused("empty name", "", bytes("x")),
				new Refused("blank name", "   ", bytes("x")), new Refused("256 characters", "a".repeat(252) + ".pdf", bytes("x")),
				new Refused("a double extension that ends unsafely", "invoice.pdf.exe", bytes("x")),
				new Refused("trailing space after the extension is not an escape", "x.exe ", bytes("x")))) {
			int status = upload(rfq, r.name(), r.content());
			if (status / 100 != 4) {
				problems.add(r.label() + " (" + r.name() + ") answered " + status + " instead of a 4xx refusal");
			}
		}
		assertThat(jdbc.queryForObject("SELECT count(*) FROM documents", Long.class)).as("nothing stored by the refusals")
			.isEqualTo(before);

		// accepted: stored under a safe name
		record Accepted(String label, String name, String stored) {
		}
		for (Accepted a : List.of(new Accepted("folder escape", "../../etc/passwd.pdf", "passwd.pdf"),
				new Accepted("windows folder escape", "..\\..\\windows\\evil.pdf", "evil.pdf"),
				new Accepted("absolute path", "/var/www/shell.pdf", "shell.pdf"),
				new Accepted("quote and line breaks in the name", "a\"b\r\nX-Injected: 1.pdf", "abX-Injected: 1.pdf"),
				new Accepted("control characters", "n\u0000u\u0007l.pdf", "nul.pdf"),
				new Accepted("unicode name", "图纸-éè-ملف.pdf", "图纸-éè-ملف.pdf"),
				new Accepted("emoji name", "😀.pdf", "😀.pdf"),
				new Accepted("upper case extension", "DRAWING.PDF", "DRAWING.PDF"),
				new Accepted("255 characters", "a".repeat(251) + ".pdf", "a".repeat(251) + ".pdf"),
				new Accepted("spaces inside", "my drawing v2.pdf", "my drawing v2.pdf"))) {
			int status = upload(rfq, a.name(), bytes("%PDF-1.4 test"));
			if (status != 200 && status != 201) {
				problems.add(a.label() + " (" + a.name().replace('\u0000', '?') + ") answered " + status + " instead of being stored");
				continue;
			}
			String stored = jdbc.queryForObject(
					"SELECT file_name FROM documents WHERE linked_module = 'rfq' AND linked_record_id = ? ORDER BY document_id DESC LIMIT 1",
					String.class, rfq);
			if (!a.stored().equals(stored)) {
				problems.add(a.label() + ": stored as '" + stored.replace('\u0000', '?') + "' instead of '" + a.stored() + "'");
			}
			if (stored.contains("/") || stored.contains("\\") || stored.contains("\"") || stored.chars().anyMatch(Character::isISOControl)) {
				problems.add(a.label() + ": the stored name still holds a path, quote or control character");
			}
		}

		// the same file twice: both accepted, two documents, no failure
		int first = upload(rfq, "twice.pdf", bytes("%PDF same"));
		int second = upload(rfq, "twice.pdf", bytes("%PDF same"));
		assertThat(first).isIn(200, 201);
		assertThat(second).as("the same file again").isIn(200, 201);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM documents WHERE linked_module = 'rfq' AND linked_record_id = ? AND file_name = 'twice.pdf'",
				Long.class, rfq)).isEqualTo(2L);

		// downloads: always an attachment with an allowlisted type and no sniffing
		List<Number> ids = jdbc.queryForList("SELECT document_id FROM documents WHERE linked_module = 'rfq' AND linked_record_id = ?",
				Number.class, rfq);
		int served = 0;
		for (Number id : ids) {
			var response = mvc.perform(get("/api/documents/{id}/content", id.longValue()).header(HttpHeaders.AUTHORIZATION, ergoRfq.bearer()))
				.andReturn()
				.getResponse();
			if (response.getStatus() != 200) {
				continue;
			}
			served++;
			String disposition = String.valueOf(response.getHeader("Content-Disposition"));
			if (!disposition.startsWith("attachment")) {
				problems.add("document " + id + " is not served as an attachment: " + disposition);
			}
			if (disposition.contains("\n") || disposition.contains("\r")) {
				problems.add("document " + id + " has a line break in its download header");
			}
			if (String.valueOf(response.getContentType()).contains("html")) {
				problems.add("document " + id + " is served as " + response.getContentType());
			}
			if (!"nosniff".equals(response.getHeader("X-Content-Type-Options"))) {
				problems.add("document " + id + " is served without X-Content-Type-Options: nosniff");
			}
		}
		assertThat(served).as("documents really downloaded and checked").isGreaterThan(10);
		assertThat(problems).as("upload rules that did not hold").isEmpty();
	}

	/**
	 * Known gap, kept as a test so it cannot change unnoticed (finding DT-006): the type is taken from the name only, so
	 * a program renamed to .pdf is stored. Malware scanning is off by client decision; the file is served only as a
	 * download. If a content check is added, change this to expect a refusal.
	 */
	@Test
	void aFileWhoseContentDoesNotMatchItsExtensionIsCurrentlyStored() throws Exception {
		long rfq = reviewedRfq(buyer, "MISMATCH-" + System.nanoTime());
		assertThat(upload(rfq, "drawing.pdf", bytes("MZ\u0090\u0000 this is a Windows program"))).isIn(200, 201);
	}

}
