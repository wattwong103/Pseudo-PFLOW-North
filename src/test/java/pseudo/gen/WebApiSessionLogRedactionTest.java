package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * The route-service session secrets (session id, cookie values, the login, response bodies) never
 * reach stdout, stderr or an exception message, while the session diagnostics stay: that a session
 * was created or refreshed, its age, the refresh count, the HTTP status of a failed call, cookie
 * names and attributes, and a fingerprint that tells one session from the next.
 *
 * A stub HTTP server on 127.0.0.1 plays the route service; the login comes from an injected map,
 * never from the real environment. No call leaves the machine.
 */
class WebApiSessionLogRedactionTest {

	// Obviously fake secrets, one per channel. Their tails use letters outside 0-9a-f, so no
	// 8-character window of them can equal a hex fingerprint by chance.
	private static final String SID_1 = "FAKE-SID-ONE-qwzkxvlmnpgh";
	private static final String SID_2 = "FAKE-SID-TWO-rtyuiopjklzx";
	private static final String COOKIE_1 = "FAKE-COOKIE-ONE-mnbvxzqwrt";
	private static final String COOKIE_2 = "FAKE-COOKIE-TWO-plokmijnuh";
	private static final String COOKIE_3 = "FAKE-COOKIE-THREE-ygvtrxzqw";
	private static final String USER = "fake-user-zxqvk";
	private static final String PASSWORD = "FAKE-PASS-hjklmnpqrstvw";
	private static final String FAIL_BODY = "FAKE-ERRBODY-zxqvwkyjgh";
	private static final String MIXED_500_BODY = "FAKE-500BODY-qzxvkwpjyr";

	private static final List<String> SECRETS = Collections.unmodifiableList(Arrays.asList(
			SID_1, SID_2, COOKIE_1, COOKIE_2, COOKIE_3, PASSWORD, FAIL_BODY, MIXED_500_BODY));

	private static final Pattern FP = Pattern.compile("fp:([0-9a-f]{8})");

	/** One canned reply of the stub. */
	private static final class Reply {
		final int status;
		final String body;
		final List<String> setCookies;

		Reply(int status, String body, String... setCookies) {
			this.status = status;
			this.body = body;
			this.setCookies = Arrays.asList(setCookies);
		}
	}

	private HttpServer server;
	private String baseUrl;
	// Filled on the test thread, polled on the stub server's thread.
	private final Queue<Reply> createReplies = new ConcurrentLinkedQueue<>();
	private final Queue<Reply> mixedReplies = new ConcurrentLinkedQueue<>();
	private final Queue<Reply> roadReplies = new ConcurrentLinkedQueue<>();
	private final AtomicInteger createHits = new AtomicInteger();
	private final AtomicInteger mixedHits = new AtomicInteger();
	private final List<String> cookiesReceived = Collections.synchronizedList(new ArrayList<>());

	private Properties savedProp;
	private int savedMixedRouteCallCount;
	private PrintStream savedOut;
	private PrintStream savedErr;
	private ByteArrayOutputStream captured;

	@BeforeEach
	void startStub() throws IOException {
		// 127.0.0.1 explicitly: getLoopbackAddress() is ::1 under -Djava.net.preferIPv6Addresses=true.
		server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		server.createContext("/webapi/CreateSession", ex -> {
			createHits.incrementAndGet();
			reply(ex, createReplies.poll());
		});
		server.createContext("/webapi/GetMixedRoute", ex -> {
			mixedHits.incrementAndGet();
			cookiesReceived.add(ex.getRequestHeaders().getFirst("Cookie"));
			reply(ex, mixedReplies.poll());
		});
		server.createContext("/webapi/GetRoadRoute", ex -> reply(ex, roadReplies.poll()));
		server.start();
		baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/webapi/";

		savedProp = TripGenerator_WebAPI_refactor.prop;
		Properties prop = new Properties();
		prop.setProperty("api.createSessionURL", baseUrl + "CreateSession");
		prop.setProperty("api.getMixedRouteURL", baseUrl + "GetMixedRoute");
		prop.setProperty("api.getRoadRouteURL", baseUrl + "GetRoadRoute");
		// 0 minutes: refreshSession never skips as "recently refreshed by another thread".
		prop.setProperty("api.sessionRefreshMinutes", "0");
		TripGenerator_WebAPI_refactor.prop = prop;
		savedMixedRouteCallCount = TripGenerator_WebAPI_refactor.mixedRouteCallCount.getAndSet(0);
	}

	@AfterEach
	void stopStub() {
		stopCapture();
		TripGenerator_WebAPI_refactor.prop = savedProp;
		TripGenerator_WebAPI_refactor.mixedRouteCallCount.set(savedMixedRouteCallCount);
		if (server != null) {
			server.stop(0);
		}
	}

	private static void reply(HttpExchange ex, Reply r) throws IOException {
		if (r == null) {
			r = new Reply(599, "stub has no reply queued");
		}
		for (String c : r.setCookies) {
			ex.getResponseHeaders().add("Set-Cookie", c);
		}
		byte[] bytes = r.body.getBytes(StandardCharsets.UTF_8);
		ex.sendResponseHeaders(r.status, bytes.length == 0 ? -1 : bytes.length);
		try (OutputStream os = ex.getResponseBody()) {
			os.write(bytes);
		}
	}

	private void startCapture() {
		savedOut = System.out;
		savedErr = System.err;
		captured = new ByteArrayOutputStream();
		PrintStream ps = new PrintStream(captured, true, StandardCharsets.UTF_8);
		System.setOut(ps);
		System.setErr(ps);
	}

	/** Restores stdout/stderr and returns what was printed meanwhile. */
	private String stopCapture() {
		if (savedOut != null) {
			System.setOut(savedOut);
			System.setErr(savedErr);
			savedOut = null;
			savedErr = null;
		}
		return captured == null ? "" : captured.toString(StandardCharsets.UTF_8);
	}

	/** Logs a caught failure the way the trip task does ("[WebAPI TripTask n] failed: " + t), causes included. */
	private static void logFailure(Throwable t) {
		System.err.println("[WebAPI TripTask 0] failed: " + t);
		for (Throwable c = t.getCause(); c != null; c = c.getCause()) {
			System.err.println("  caused by: " + c);
		}
	}

	private TripGenerator_WebAPI_refactor offlineGenerator() throws Exception {
		TripGenerator_WebAPI_refactor gen = new TripGenerator_WebAPI_refactor(null, null, null, null, false);
		Map<String, String> login = new HashMap<>();
		login.put("PFLOW_API_USER", USER);
		login.put("PFLOW_API_PASS", PASSWORD);
		gen.env = login::get;
		return gen;
	}

	private static Reply sessionReply(String sid, String... setCookies) {
		return new Reply(200, "0," + sid + "\r\n", setCookies);
	}

	/** Fails if a secret, or any 8-character piece of one (a prefix, a suffix, a middle), is in the text. */
	private static void assertNoSecrets(String text) {
		for (String secret : SECRETS) {
			for (int i = 0; i + 8 <= secret.length(); i++) {
				String piece = secret.substring(i, i + 8);
				if (text.contains(piece)) {
					fail("output carries '" + piece + "' from a secret:\n" + text);
				}
			}
		}
	}

	private static List<String> fingerprintsAfter(String text, String label) {
		List<String> out = new ArrayList<>();
		Matcher line = Pattern.compile(Pattern.quote(label) + "([^\\r\\n]*)").matcher(text);
		while (line.find()) {
			Matcher fp = FP.matcher(line.group(1));
			assertTrue(fp.find(), "no fingerprint after '" + label + "' in: " + line.group(0));
			out.add(fp.group(1));
		}
		return out;
	}

	// ------------------------------------------------------------------ tests

	@Test
	void createRefreshAndFailedCallsPrintNoSessionSecrets() throws Exception {
		createReplies.add(sessionReply(SID_1,
				"JSESSIONID=" + COOKIE_1 + "; Path=/webapi; Secure; HttpOnly",
				"AWSALB=" + COOKIE_2 + "; Path=/"));
		createReplies.add(sessionReply(SID_2, "JSESSIONID=" + COOKIE_3 + "; Path=/webapi; Secure; HttpOnly"));
		mixedReplies.add(new Reply(500, MIXED_500_BODY));
		mixedReplies.add(new Reply(200, "10001\r\n"));

		TripGenerator_WebAPI_refactor gen = offlineGenerator();
		Map<String, String> params = new HashMap<>();
		params.put("StartLon", "139.70");
		String first;
		String second;
		String text;
		try (CloseableHttpClient client = HttpClients.createDefault()) {
			startCapture();
			first = gen.createSession();
			second = gen.refreshSession("test reason");
			assertNull(TripGenerator_WebAPI_refactor.getMixedRoutes(client, second, gen.sessionCookieHeader, params),
					"HTTP 500 returns null so the caller refreshes");
			RuntimeException e = assertThrows(RuntimeException.class,
					() -> TripGenerator_WebAPI_refactor.getMixedRoutes(client, second, gen.sessionCookieHeader, params));
			logFailure(e);
		} finally {
			text = stopCapture();
		}

		// The session still works: ids parsed, refreshed cookie sent on the next call.
		assertEquals(SID_1, first);
		assertEquals(SID_2, second);
		assertEquals(2, createHits.get());
		assertEquals(2, mixedHits.get());
		assertEquals(Arrays.asList("JSESSIONID=" + COOKIE_3, "JSESSIONID=" + COOKIE_3), cookiesReceived);

		assertNoSecrets(text);
		assertFalse(text.contains(USER), "login user name printed: " + text);

		// Diagnostics that stay.
		assertTrue(text.contains("[session] CreateSession"), text);
		assertTrue(text.contains("[session] Refreshing session (test reason), age="), text);
		assertTrue(text.contains("[session] Refresh successful (total refreshes: 1)"), text);
		assertTrue(text.contains("[API] First GetMixedRoute call"), text);
		assertTrue(text.contains("[API] GetMixedRoute returned HTTP 500"), text);
		assertTrue(text.contains("error 10001"), text);
		assertTrue(Pattern.compile("Server Set-Cookie: JSESSIONID=[^\\r\\n]*Secure").matcher(text).find(),
				"cookie name and attributes stay: " + text);
		assertTrue(text.contains("Cookie header for subsequent calls: JSESSIONID="), text);

		// A fingerprint tells the two sessions apart and links each call to the session it used.
		List<String> created = fingerprintsAfter(text, "Active session ID:");
		assertEquals(2, created.size(), text);
		assertNotEquals(created.get(0), created.get(1));
		List<String> used = fingerprintsAfter(text, "(session=");
		assertEquals(Arrays.asList(created.get(1), created.get(1)), used, "first-call and HTTP 500 lines");
		assertEquals(Collections.singletonList(created.get(1)), fingerprintsAfter(text, "Session ID sent:"));
	}

	@Test
	void failedCreateSessionAndRefreshCarryNoBodyOrLogin() throws Exception {
		// A server that echoes the posted form in its error page.
		String echo = "Login failed for UserID=" + USER + "&Password=" + PASSWORD + " " + FAIL_BODY;
		createReplies.add(new Reply(403, echo));
		createReplies.add(new Reply(200, FAIL_BODY + " ,  "));  // HTTP 200, empty session id
		createReplies.add(new Reply(403, echo));

		TripGenerator_WebAPI_refactor gen = offlineGenerator();
		List<String> messages = new ArrayList<>();
		String text;
		try {
			startCapture();
			RuntimeException forbidden = assertThrows(RuntimeException.class, gen::createSession);
			logFailure(forbidden);
			messages.add(forbidden.getMessage());
			RuntimeException empty = assertThrows(RuntimeException.class, gen::createSession);
			logFailure(empty);
			messages.add(empty.getMessage());
			RuntimeException refresh = assertThrows(RuntimeException.class, () -> gen.refreshSession("test reason"));
			logFailure(refresh);
			messages.add(refresh.getMessage());
		} finally {
			text = stopCapture();
		}

		assertEquals(3, createHits.get());
		assertNoSecrets(text);
		assertNoSecrets(String.join("\n", messages));
		assertFalse(text.contains(USER), "login user name printed: " + text);
		assertTrue(messages.get(0).contains("HTTP 403"), messages.get(0));
		assertTrue(messages.get(1).contains("session ID is empty"), messages.get(1));
		assertTrue(messages.get(2).startsWith("[session] Refresh failed (test reason)"), messages.get(2));
		assertTrue(messages.get(2).contains("HTTP 403"), messages.get(2));
	}

	/**
	 * The legacy WebAPI generators are outside the Maven build, so no test runs them. This source
	 * scan is their guard: a line that prints or concatenates a session secret must pass it through
	 * SessionLogRedaction. Sending it (setHeader) is the one use allowed in the clear. A heuristic:
	 * it reads single lines (a continuation line starting with + counts as a join), so it catches the
	 * patterns these files use, not every possible leak. At 4cdc1a5 it flags all 14 leaking lines.
	 */
	@Test
	void webApiSourcesPrintNoSessionSecretUnredacted() throws IOException {
		Pattern secretVar = Pattern.compile(
				"\\b(sessionResponseBody|sessionId|sessionid|sessionCookieHeader|cookieParts|setCookies|apiUser|apiPass"
				+ "|sid|freshSid|newId|val|nameValue|cookieHeader)\\b");
		Pattern printsOrJoins = Pattern.compile("System\\.(out|err)|\"\\s*\\+|\\+\\s*\"|Exception\\(|^\\s*\\+");
		// A redaction call is fine; the same line may not also carry the raw value.
		Pattern redactionCall = Pattern.compile("SessionLogRedaction\\.\\w+\\([^()]*\\)");
		java.nio.file.Path srcDir = java.nio.file.Paths.get(System.getProperty("basedir", "."), "src", "pseudo", "gen");
		List<String> offending = new ArrayList<>();
		for (String name : Arrays.asList("TripGenerator_WebAPI", "TripGenerator_WebAPI_refactor",
				"TripGenerator_WebAPI_refactor2", "TripGenerator_WebAPI_GTFS",
				"TripGenerator_WebAPI_GTFS_OpenTripPlanner", "STInterpolatedPoints")) {
			java.nio.file.Path file = srcDir.resolve(name + ".java");
			List<String> lines = java.nio.file.Files.readAllLines(file, StandardCharsets.UTF_8);
			for (int i = 0; i < lines.size(); i++) {
				String line = lines.get(i);
				if (line.trim().startsWith("//") || line.contains("setHeader(")) {
					continue;
				}
				if (printsOrJoins.matcher(line).find()
						&& secretVar.matcher(redactionCall.matcher(line).replaceAll("")).find()) {
					offending.add(name + ".java:" + (i + 1) + ": " + line.trim());
				}
			}
		}
		assertEquals(Collections.emptyList(), offending);
	}

	@Test
	void roadRoute10001NamesNoSession() throws Exception {
		roadReplies.add(new Reply(200, "10001"));
		String text;
		try (CloseableHttpClient client = HttpClients.createDefault()) {
			startCapture();
			RuntimeException e = assertThrows(RuntimeException.class,
					() -> TripGenerator_WebAPI_refactor.getRoadRoute(client, SID_1, "JSESSIONID=" + COOKIE_1,
							new HashMap<>()));
			logFailure(e);
		} finally {
			text = stopCapture();
		}
		assertNoSecrets(text);
		assertTrue(text.contains("GetRoadRoute returned error 10001"), text);
		assertEquals(1, fingerprintsAfter(text, "Session ID sent:").size(), text);
	}
}
