package pseudo.gen;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

/**
 * An in-process stand-in for the route service on 127.0.0.1, for offline tests of the routed trip
 * step. It serves the three endpoints the engine knows:
 * <ul>
 *   <li>{@code CreateSession}: replies {@code <code>,<sessionId>} and sets the {@code WebApiSessionID}
 *       cookie. The engine reads only the second field. The real service's success code is not
 *       known (the repository's other stubs use 0, an Antigravity mock used 1), so the code is a
 *       constructor argument and the tests use both;</li>
 *   <li>{@code GetMixedRoute}: looks the query's two end points up in {@code routes/index.csv} and
 *       replies with the canned NDJSON file it names, or with the integer no-route code it gives.
 *       A query with no row is a fixture or engine change, not a no-route answer: it is recorded and
 *       answered with HTTP 500, so the run stops. (On a non-200 the engine asks for a session
 *       refresh, which it skips while the session is younger than half the refresh interval, as it
 *       always is in a test; it then retries once with the same cookie, gets 500 again and throws.)
 *       {@link #failNext(int)} answers the next queries 500 on purpose, to exercise that retry.
 *       A query without the issued session cookie is answered 10001, which also stops the run;</li>
 *   <li>{@code GetRoadRoute}: has no caller in the engine; it is counted and answered 500.</li>
 * </ul>
 * It counts every request and keeps each GetMixedRoute query's form fields and Cookie header,
 * never a raw body. An exception inside a handler is recorded ({@link #errors()}) and answered
 * 500, so a stub fault shows in the test's failure message instead of as a bare engine error.
 * Nothing leaves the machine: it binds 127.0.0.1, and the engine allows plain http only to a
 * loopback address (RouteServiceHttp).
 */
final class LoopbackRouteServiceStub implements AutoCloseable {

	static final String SESSION_ID = "stub-session-0001";
	static final String SESSION_COOKIE = "WebApiSessionID=" + SESSION_ID;

	/** One GetMixedRoute query as the stub received it. */
	static final class Query {
		final Map<String, String> params;
		final String cookie;

		Query(Map<String, String> params, String cookie) {
			this.params = Collections.unmodifiableMap(params);
			this.cookie = cookie;
		}

		/** "startLon,startLat->goalLon,goalLat@AppTime", with the coordinates as the engine sent them. */
		String od() {
			return params.get("StartLongitude") + "," + params.get("StartLatitude") + "->"
					+ params.get("GoalLongitude") + "," + params.get("GoalLatitude") + "@" + params.get("AppTime");
		}
	}

	private static final class Answer {
		final double[] od;
		final String body;

		Answer(double[] od, String body) {
			this.od = od;
			this.body = body;
		}
	}

	private final List<Answer> answers = new ArrayList<>();
	private final HttpServer server;
	private final AtomicInteger createSessionCalls = new AtomicInteger();
	private final AtomicInteger roadRouteCalls = new AtomicInteger();
	private final List<String> loginUsers = Collections.synchronizedList(new ArrayList<>());
	private final List<Query> queries = Collections.synchronizedList(new ArrayList<>());
	private final List<String> unexpected = Collections.synchronizedList(new ArrayList<>());
	private final List<String> errors = Collections.synchronizedList(new ArrayList<>());
	private final AtomicInteger failNext = new AtomicInteger();
	private final String createSessionCode;

	/**
	 * @param routesDir         a folder with {@code index.csv} (header, then
	 *                          {@code start_lon,start_lat,goal_lon,goal_lat,answer}, where answer is
	 *                          an NDJSON file in the same folder or an integer code) and the files it
	 *                          names
	 * @param createSessionCode the first field of the CreateSession reply, which the engine ignores
	 */
	LoopbackRouteServiceStub(Path routesDir, String createSessionCode) throws IOException {
		this.createSessionCode = createSessionCode;
		List<String> rows = Files.readAllLines(routesDir.resolve("index.csv"), StandardCharsets.UTF_8);
		for (String row : rows.subList(1, rows.size())) {
			if (row.trim().isEmpty()) {
				continue;
			}
			String[] f = row.split(",");
			if (f.length != 5) {
				throw new IllegalArgumentException("routes/index.csv: expected 5 fields, got: " + row);
			}
			double[] od = new double[4];
			for (int i = 0; i < 4; i++) {
				od[i] = Double.parseDouble(f[i]);
			}
			String answer = f[4].trim();
			String body = answer.matches("[0-9]+") ? answer + "\r\n"
					: new String(Files.readAllBytes(routesDir.resolve(answer)), StandardCharsets.UTF_8);
			answers.add(new Answer(od, body));
		}
		// 127.0.0.1 explicitly: getLoopbackAddress() is ::1 under -Djava.net.preferIPv6Addresses=true.
		server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		server.createContext("/webapi/CreateSession", guarded(this::createSession));
		server.createContext("/webapi/GetMixedRoute", guarded(this::mixedRoute));
		server.createContext("/webapi/GetRoadRoute", guarded(ex -> {
			roadRouteCalls.incrementAndGet();
			reply(ex, 500, "stub: GetRoadRoute has no caller in the engine", null);
		}));
		server.start();
	}

	/** Answer the next {@code n} GetMixedRoute queries with HTTP 500 (each is still recorded). */
	void failNext(int n) {
		failNext.set(n);
	}

	/** "http://127.0.0.1:&lt;port&gt;/webapi/" */
	String baseUrl() {
		return "http://127.0.0.1:" + server.getAddress().getPort() + "/webapi/";
	}

	int createSessionCalls() {
		return createSessionCalls.get();
	}

	int roadRouteCalls() {
		return roadRouteCalls.get();
	}

	/** The UserID field of every CreateSession call (the password is not kept). */
	List<String> loginUsers() {
		synchronized (loginUsers) {
			return new ArrayList<>(loginUsers);
		}
	}

	/** Every GetMixedRoute query, in arrival order. */
	List<Query> queries() {
		synchronized (queries) {
			return new ArrayList<>(queries);
		}
	}

	/** Queries that had no row in routes/index.csv. */
	List<String> unexpected() {
		synchronized (unexpected) {
			return new ArrayList<>(unexpected);
		}
	}

	/** Exceptions thrown inside a handler, as "path: exception". */
	List<String> errors() {
		synchronized (errors) {
			return new ArrayList<>(errors);
		}
	}

	@Override
	public void close() {
		server.stop(0);
	}

	/** Record a handler's exception and answer 500 (if the reply has not started) instead of dropping it. */
	private HttpHandler guarded(HttpHandler handler) {
		return ex -> {
			try {
				handler.handle(ex);
			} catch (Throwable e) { // an Error too: an unanswered exchange would leave the engine waiting
				errors.add(ex.getRequestURI().getPath() + ": " + e);
				try {
					reply(ex, 500, "stub: handler failed: " + e, null);
				} catch (IOException | RuntimeException ignored) {
					// the reply had already started; the error is recorded above
				} finally {
					ex.close();
				}
			}
		};
	}

	private void createSession(HttpExchange ex) throws IOException {
		createSessionCalls.incrementAndGet();
		Map<String, String> form = readForm(ex);
		loginUsers.add(form.get("UserID"));
		reply(ex, 200, createSessionCode + "," + SESSION_ID + "\r\n", SESSION_COOKIE + "; Path=/webapi; HttpOnly");
	}

	private void mixedRoute(HttpExchange ex) throws IOException {
		Map<String, String> form = readForm(ex);
		String cookie = ex.getRequestHeaders().getFirst("Cookie");
		Query q = new Query(form, cookie);
		queries.add(q);
		if (failNext.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
			reply(ex, 500, "stub: failNext", null); // the engine retries once (see the class comment)
			return;
		}
		if (!SESSION_COOKIE.equals(cookie)) {
			reply(ex, 200, "10001\r\n", null); // session not recognised: the engine stops the run
			return;
		}
		String body = lookup(form);
		if (body == null) {
			unexpected.add(q.od());
			reply(ex, 500, "stub: no canned answer for " + q.od(), null);
			return;
		}
		reply(ex, 200, body, null);
	}

	private String lookup(Map<String, String> form) {
		double[] q;
		try {
			q = new double[] {
				Double.parseDouble(form.get("StartLongitude")), Double.parseDouble(form.get("StartLatitude")),
				Double.parseDouble(form.get("GoalLongitude")), Double.parseDouble(form.get("GoalLatitude"))};
		} catch (NullPointerException | NumberFormatException e) {
			return null;
		}
		for (Answer a : answers) {
			boolean match = true;
			for (int i = 0; i < 4; i++) {
				match &= Math.abs(a.od[i] - q[i]) < 1e-9;
			}
			if (match) {
				return a.body;
			}
		}
		return null;
	}

	private static Map<String, String> readForm(HttpExchange ex) throws IOException {
		ByteArrayOutputStream buf = new ByteArrayOutputStream();
		try (InputStream in = ex.getRequestBody()) {
			in.transferTo(buf);
		}
		Map<String, String> form = new LinkedHashMap<>();
		String body = buf.toString(StandardCharsets.UTF_8);
		for (String pair : body.split("&")) {
			if (pair.isEmpty()) {
				continue;
			}
			int eq = pair.indexOf('=');
			String key = eq < 0 ? pair : pair.substring(0, eq);
			String value = eq < 0 ? "" : pair.substring(eq + 1);
			form.put(URLDecoder.decode(key, StandardCharsets.UTF_8), URLDecoder.decode(value, StandardCharsets.UTF_8));
		}
		return form;
	}

	private static void reply(HttpExchange ex, int status, String body, String setCookie) throws IOException {
		if (setCookie != null) {
			ex.getResponseHeaders().add("Set-Cookie", setCookie);
		}
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
		try (OutputStream os = ex.getResponseBody()) {
			os.write(bytes);
		}
	}
}
