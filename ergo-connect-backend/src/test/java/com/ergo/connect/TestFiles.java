package com.ergo.connect;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/** Test file contents that pass the upload content check (DT-006): the extension's signature, then the given body. */
public final class TestFiles {

	private static final Map<String, byte[]> HEADERS = Map.of("pdf", "%PDF-1.4\n".getBytes(StandardCharsets.US_ASCII),
			"png", new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n' }, "jpg",
			new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0 }, "jpeg",
			new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0 }, "zip", new byte[] { 'P', 'K', 3, 4 },
			"docx", new byte[] { 'P', 'K', 3, 4 }, "xlsx", new byte[] { 'P', 'K', 3, 4 });

	private TestFiles() {
	}

	public static byte[] content(String fileName, String body) {
		String name = fileName.strip();
		String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
		byte[] header = HEADERS.getOrDefault(extension, new byte[0]);
		byte[] text = body.getBytes(StandardCharsets.UTF_8);
		byte[] all = new byte[header.length + text.length];
		System.arraycopy(header, 0, all, 0, header.length);
		System.arraycopy(text, 0, all, header.length, text.length);
		return all;
	}

}
