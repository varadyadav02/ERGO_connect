package com.ergo.connect.sweep;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.ergo.connect.TestRfq;
import com.ergo.connect.TestUsers;
import com.ergo.connect.TestUsers.Login;
import com.ergo.connect.TestcontainersConfiguration;

/**
 * Deep test plan T6, the 50 MB limit. The cap is the web server's multipart setting, which MockMvc never applies, so this
 * runs a real server and sends real bytes (streamed, so the test itself stays small): a file of exactly 50 MB is stored,
 * one byte more is refused with a 4xx and stores nothing, and a request of a hundred megabytes is cut off the same way.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class UploadSizeLimitTest {

	private static final long LIMIT = 50L * 1024 * 1024;

	@LocalServerPort
	int port;

	@Autowired
	MockMvc mvc;

	@Autowired
	JdbcTemplate jdbc;

	private static InputStream zeros(long count) {
		return new InputStream() {
			private long left = count;

			@Override
			public int read() {
				return left-- > 0 ? 'a' : -1;
			}

			@Override
			public int read(byte[] b, int off, int len) {
				if (left <= 0) {
					return -1;
				}
				int n = (int) Math.min(len, left);
				java.util.Arrays.fill(b, off, off + n, (byte) 'a');
				left -= n;
				return n;
			}
		};
	}

	private int upload(long rfq, Login who, String name, long size) throws Exception {
		String boundary = "----ergoTest" + System.nanoTime();
		String head = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + name
				+ "\"\r\nContent-Type: application/octet-stream\r\n\r\n";
		String tail = "\r\n--" + boundary + "--\r\n";
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/rfqs/" + rfq + "/documents"))
			.header("Authorization", who.bearer())
			.header("Content-Type", "multipart/form-data; boundary=" + boundary)
			.POST(BodyPublishers.concat(BodyPublishers.ofString(head, StandardCharsets.UTF_8),
					BodyPublishers.ofString("%PDF-1.4\n", StandardCharsets.US_ASCII),
					BodyPublishers.ofInputStream(() -> zeros(size - 9)), BodyPublishers.ofString(tail, StandardCharsets.UTF_8)))
			.build();
		try {
			return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
		}
		catch (java.io.IOException closed) {
			return 499; // the server closed the connection while the body was still being sent: a refusal
		}
	}

	@Test
	void theFiftyMegabyteLimitHoldsOnARealServer() throws Exception {
		TestUsers users = new TestUsers(jdbc, mvc);
		long customer = users.company("CUSTOMER");
		Login buyer = users.login(customer, "CUSTOMER_RFQ");
		long inr = users.currency("INR");
		long rfq = TestRfq.create(mvc, buyer, TestRfq.form(inr, "BIG-" + System.nanoTime()));
		String count = "SELECT count(*) FROM documents WHERE linked_module = 'rfq' AND linked_record_id = ?";

		int tooBig = upload(rfq, buyer, "toobig.pdf", LIMIT + 1);
		assertThat(tooBig).as("one byte over 50 MB").isIn(400, 413, 499);
		assertThat(jdbc.queryForObject(count, Long.class, rfq)).as("and nothing was stored").isZero();

		int hundred = upload(rfq, buyer, "huge.pdf", 100L * 1024 * 1024);
		assertThat(hundred).as("a hundred megabytes").isIn(400, 413, 499);
		assertThat(jdbc.queryForObject(count, Long.class, rfq)).isZero();

		int exact = upload(rfq, buyer, "exact.pdf", LIMIT);
		assertThat(exact).as("exactly 50 MB").isIn(200, 201);
		assertThat(jdbc.queryForObject("SELECT max(file_size) FROM documents WHERE linked_module = 'rfq' AND linked_record_id = ?",
				Long.class, rfq)).isEqualTo(LIMIT);
	}

}
