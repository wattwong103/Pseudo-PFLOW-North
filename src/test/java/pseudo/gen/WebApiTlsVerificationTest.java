package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.StandardConstants;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import org.apache.http.HttpHost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;

/**
 * The route-service client checks who it talks to before it sends the login: the server
 * certificate must chain to a trusted root and name the host in the URL. Two opt-in keys cover
 * the relays without switching the check off:
 * <ul>
 *   <li>{@code api.tls.trustStore} (+ {@code api.tls.trustStorePassword}) adds certificates to the
 *       JVM's own trust, for a relay with its own certificate (relay case b);</li>
 *   <li>{@code api.connectTo=host:port} opens the socket there while the certificate is still
 *       checked against the URL's host, for an SSH or TCP tunnel (relay case c).</li>
 * </ul>
 * Plain http is allowed only to a loopback address (relay case a).
 *
 * Every server here is a stub on 127.0.0.1 with a keystore that keytool makes in a temporary
 * folder; the login is a fake injected map. No call leaves the machine. The non-loopback http
 * address is 192.0.2.1 (TEST-NET-1, RFC 5737), which the client must refuse before connecting.
 */
@Isolated // mutates the static TripGenerator_WebAPI_refactor.prop and, in one test, javax.net.ssl.* properties
class WebApiTlsVerificationTest {

	private static final String USER = "fake-user-tls-qzxv";
	private static final String PASSWORD = "FAKE-PASS-tls-kwjr";
	private static final String SID = "FAKE-SID-tls-mnbv";
	private static final String SERVER_PASS = "fake-server-pass";
	private static final String TRUST_PASS = "fake-trust-pass";
	/** A name under .test (RFC 6761) never resolves, so a connection to it can only come from api.connectTo. */
	private static final String TUNNEL_HOST = "route.test";

	@TempDir
	static Path keys;

	/** Self-signed, SAN ip:127.0.0.1 and dns:localhost: right name for a https://127.0.0.1 URL. */
	private static Path serverIp;
	/** Self-signed, SAN dns:wrong.example.invalid only: wrong name for every URL here. */
	private static Path serverWrongName;
	/** Self-signed, SAN dns:route.test: the "real" certificate behind a tunnel. */
	private static Path serverTunnel;
	private static Path trustIp;
	private static Path trustWrongName;
	private static Path trustTunnel;
	/** A keystore with only a private-key entry and no trusted-certificate entry. */
	private static Path keyOnly;
	/** A trust store whose one entry is a CA certificate (BasicConstraints CA:true). */
	private static Path trustCa;

	private HttpsServer https;
	private HttpServer http;
	private final AtomicInteger createHits = new AtomicInteger();
	private final AtomicInteger elsewhereHits = new AtomicInteger();
	private final List<String> sniSeen = Collections.synchronizedList(new ArrayList<>());
	private Properties savedProp;

	@BeforeAll
	static void makeKeystores() throws Exception {
		serverIp = serverKeystore("ip", "CN=127.0.0.1", "san=ip:127.0.0.1,dns:localhost");
		serverWrongName = serverKeystore("wrong", "CN=wrong.example.invalid", "san=dns:wrong.example.invalid");
		serverTunnel = serverKeystore("tunnel", "CN=" + TUNNEL_HOST, "san=dns:" + TUNNEL_HOST);
		trustIp = trustStoreOf("ip");
		trustWrongName = trustStoreOf("wrong");
		trustTunnel = trustStoreOf("tunnel");
		keyOnly = serverIp;
		serverKeystore("ca", "CN=Fake Private CA", "bc:c=ca:true");
		trustCa = trustStoreOf("ca");
	}

	@BeforeEach
	void saveProp() {
		savedProp = TripGenerator_WebAPI_refactor.prop;
		TripGenerator_WebAPI_refactor.prop = new Properties();
	}

	@AfterEach
	void restore() {
		TripGenerator_WebAPI_refactor.prop = savedProp;
		if (https != null) {
			https.stop(0);
		}
		if (http != null) {
			http.stop(0);
		}
	}

	// ------------------------------------------------------------------ certificate trust

	@Test
	void selfSignedCertificateIsRejectedWhenNoTrustStoreIsConfigured() throws Exception {
		int port = startHttps(serverIp);
		setCreateSessionUrl("https://127.0.0.1:" + port + "/webapi/CreateSession");

		TripGenerator_WebAPI_refactor gen = generator();
		assertThrows(SSLHandshakeException.class, gen::createSession);
		assertEquals(0, createHits.get(), "the login reached a server whose certificate is not trusted");
	}

	@Test
	void selfSignedCertificateInTheConfiguredTrustStoreIsAccepted() throws Exception {
		// Relay case b: an https relay with its own certificate, imported into api.tls.trustStore.
		int port = startHttps(serverIp);
		setCreateSessionUrl("https://127.0.0.1:" + port + "/webapi/CreateSession");
		setTrustStore(trustIp);

		assertEquals(SID, generator().createSession());
		assertEquals(1, createHits.get());
	}

	@Test
	void certificateForAnotherHostIsRejectedEvenWhenItsCertificateIsTrusted() throws Exception {
		int port = startHttps(serverWrongName);
		setCreateSessionUrl("https://127.0.0.1:" + port + "/webapi/CreateSession");
		setTrustStore(trustWrongName);

		TripGenerator_WebAPI_refactor gen = generator();
		SSLPeerUnverifiedException e = assertThrows(SSLPeerUnverifiedException.class, gen::createSession);
		assertTrue(e.getMessage().contains("wrong.example.invalid"), e.getMessage());
		assertEquals(0, createHits.get(), "the login reached a server named for another host");
	}

	@Test
	void configuredTrustStoreAddsToTheJvmTrustInsteadOfReplacingIt() throws Exception {
		// The JVM's own trust (javax.net.ssl.trustStore, cacerts by default) holds the ip certificate;
		// api.tls.trustStore holds the tunnel certificate. Both must be trusted, and nothing else.
		Map<String, String> saved = new HashMap<>();
		for (String k : Arrays.asList("javax.net.ssl.trustStore", "javax.net.ssl.trustStorePassword",
				"javax.net.ssl.trustStoreType")) {
			saved.put(k, System.getProperty(k));
		}
		try {
			System.setProperty("javax.net.ssl.trustStore", trustIp.toString());
			System.setProperty("javax.net.ssl.trustStorePassword", TRUST_PASS);
			System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");

			int port = startHttps(serverIp);
			setCreateSessionUrl("https://127.0.0.1:" + port + "/webapi/CreateSession");
			setTrustStore(trustTunnel);
			assertEquals(SID, generator().createSession(), "JVM trust was dropped");
			stopHttps();

			port = startHttps(serverTunnel);
			setCreateSessionUrl("https://" + TUNNEL_HOST + "/webapi/CreateSession");
			TripGenerator_WebAPI_refactor.prop.setProperty("api.connectTo", "127.0.0.1:" + port);
			assertEquals(SID, generator().createSession(), "api.tls.trustStore was not added");
			stopHttps();

			port = startHttps(serverWrongName);
			setCreateSessionUrl("https://127.0.0.1:" + port + "/webapi/CreateSession");
			TripGenerator_WebAPI_refactor.prop.remove("api.connectTo");
			TripGenerator_WebAPI_refactor gen = generator();
			assertThrows(SSLHandshakeException.class, gen::createSession, "a certificate in neither store was trusted");
		} finally {
			for (Map.Entry<String, String> e : saved.entrySet()) {
				if (e.getValue() == null) {
					System.clearProperty(e.getKey());
				} else {
					System.setProperty(e.getKey(), e.getValue());
				}
			}
		}
	}

	@Test
	void missingTrustStoreFileStopsTheGeneratorAndNamesTheKey() {
		TripGenerator_WebAPI_refactor.prop.setProperty("api.tls.trustStore",
				keys.resolve("no-such-truststore.p12").toString());
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, this::generator);
		assertTrue(e.getMessage().contains("api.tls.trustStore"), e.getMessage());
	}

	@Test
	void wrongTrustStorePasswordStopsTheGeneratorAndNamesTheKey() {
		TripGenerator_WebAPI_refactor.prop.setProperty("api.tls.trustStore", trustIp.toString());
		TripGenerator_WebAPI_refactor.prop.setProperty("api.tls.trustStorePassword", "not-the-password");
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, this::generator);
		assertTrue(e.getMessage().contains("api.tls.trustStore"), e.getMessage());
		assertTrue(!e.getMessage().contains("not-the-password"), "the password was printed: " + e.getMessage());
	}

	@Test
	void trustStoreWithoutTrustedCertificatesStopsTheGenerator() {
		// A server keystore (one private-key entry) given by mistake: it trusts nothing.
		TripGenerator_WebAPI_refactor.prop.setProperty("api.tls.trustStore", keyOnly.toString());
		TripGenerator_WebAPI_refactor.prop.setProperty("api.tls.trustStorePassword", SERVER_PASS);
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, this::generator);
		assertTrue(e.getMessage().contains("no trusted certificate"), e.getMessage());
	}

	@Test
	void blankTrustStorePasswordMeansNoPasswordAndTheErrorSaysToSetIt() {
		// A template line "api.tls.trustStorePassword=" left blank: the protected store opens without
		// its password, shows no certificate entry, and the message names the password key.
		TripGenerator_WebAPI_refactor.prop.setProperty("api.tls.trustStore", trustIp.toString());
		TripGenerator_WebAPI_refactor.prop.setProperty("api.tls.trustStorePassword", "");
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, this::generator);
		assertTrue(e.getMessage().contains("no trusted certificate"), e.getMessage());
		assertTrue(e.getMessage().contains("api.tls.trustStorePassword"), e.getMessage());
	}

	@Test
	void caCertificateInTheTrustStoreIsWarnedAboutAndALeafIsNot() throws Throwable {
		TripGenerator_WebAPI_refactor.prop.setProperty("api.tls.trustStore", trustCa.toString());
		TripGenerator_WebAPI_refactor.prop.setProperty("api.tls.trustStorePassword", TRUST_PASS);
		String withCa = printedWhile(this::generator);
		assertTrue(withCa.contains("[tls] WARNING") && withCa.contains("relay-ca") && withCa.contains("CA certificate"),
				withCa);

		setTrustStore(trustIp);
		String withLeaf = printedWhile(this::generator);
		assertTrue(withLeaf.contains("[tls] server certificates checked"), withLeaf);
		assertTrue(!withLeaf.contains("WARNING"), withLeaf);
	}

	// ------------------------------------------------------------------ redirects

	@Test
	void redirectIsNotFollowed() throws Exception {
		// A 303 would make HttpClient re-send the request to the Location, with any header set by
		// hand (the session Cookie on route calls). The client must stop at the 3xx instead.
		int port = startHttps(serverIp);
		https.createContext("/webapi/Redirect", ex -> {
			ex.getResponseHeaders().add("Location", "https://localhost:" + https.getAddress().getPort() + "/elsewhere");
			ex.sendResponseHeaders(303, -1);
			ex.close();
		});
		https.createContext("/elsewhere", ex -> {
			elsewhereHits.incrementAndGet();
			handleCreateSession(ex);
		});
		setCreateSessionUrl("https://127.0.0.1:" + port + "/webapi/Redirect");
		setTrustStore(trustIp);

		TripGenerator_WebAPI_refactor gen = generator();
		RuntimeException e = assertThrows(RuntimeException.class, gen::createSession);
		assertTrue(e.getMessage().contains("HTTP 303"), e.getMessage());
		assertEquals(0, elsewhereHits.get(), "the redirect was followed");
	}

	// ------------------------------------------------------------------ api.connectTo (tunnels)

	@Test
	void connectToReachesATunnelAndChecksTheCertificateAgainstTheUrlHost() throws Exception {
		// Relay case c: an SSH or TCP tunnel on a local port forwards to the real server, whose
		// certificate names the real host. The URL keeps the real host (default port 443);
		// api.connectTo names the tunnel. The client sends the URL host as SNI.
		int port = startHttps(serverTunnel);
		setCreateSessionUrl("https://" + TUNNEL_HOST + "/webapi/CreateSession");
		TripGenerator_WebAPI_refactor.prop.setProperty("api.connectTo", "127.0.0.1:" + port);
		setTrustStore(trustTunnel); // the real server's certificate is publicly trusted; this stub's is not

		assertEquals(SID, generator().createSession());
		assertEquals(1, createHits.get());
		assertEquals(Collections.singletonList(TUNNEL_HOST), sniSeen);
	}

	@Test
	void connectToDoesNotRelaxTheHostNameCheck() throws Exception {
		// The tunnel answers with a certificate for 127.0.0.1, not for the URL's host.
		int port = startHttps(serverIp);
		setCreateSessionUrl("https://" + TUNNEL_HOST + "/webapi/CreateSession");
		TripGenerator_WebAPI_refactor.prop.setProperty("api.connectTo", "127.0.0.1:" + port);
		setTrustStore(trustIp);

		TripGenerator_WebAPI_refactor gen = generator();
		assertThrows(SSLPeerUnverifiedException.class, gen::createSession);
		assertEquals(0, createHits.get());
	}

	@Test
	void malformedConnectToStopsTheGeneratorAndNamesTheKey() {
		for (String bad : Arrays.asList("127.0.0.1", "127.0.0.1:", ":8443", "127.0.0.1:0", "127.0.0.1:65536",
				"127.0.0.1:https", "[::1]", "[::1:8443", "::1:8443", "127.0.0.1 :8443")) {
			TripGenerator_WebAPI_refactor.prop.setProperty("api.connectTo", bad);
			IllegalArgumentException e = assertThrows(IllegalArgumentException.class, this::generator,
					"accepted api.connectTo=" + bad);
			assertTrue(e.getMessage().contains("api.connectTo"), e.getMessage());
		}
	}

	@Test
	void connectToAcceptsHostPortAndBracketedIpv6() throws Exception {
		// Blank means not set, as a config template leaves it.
		for (String good : Arrays.asList("127.0.0.1:8443", "localhost:1", "[::1]:65535", "", " ")) {
			TripGenerator_WebAPI_refactor.prop.setProperty("api.connectTo", good);
			generator(); // must not throw
		}
	}

	// ------------------------------------------------------------------ plain http

	@Test
	void plainHttpToALoopbackRelayStillWorks() throws Exception {
		// Relay case a: http://127.0.0.1 to a local relay that does TLS itself.
		int port = startHttp();
		setCreateSessionUrl("http://127.0.0.1:" + port + "/webapi/CreateSession");

		assertEquals(SID, generator().createSession());
		assertEquals(1, createHits.get());
	}

	@Test
	void plainHttpToANonLoopbackAddressIsRefusedBeforeConnecting() throws Exception {
		setCreateSessionUrl("http://192.0.2.1:9/webapi/CreateSession");
		TripGenerator_WebAPI_refactor gen = generator();
		Exception e = assertTimeoutPreemptively(Duration.ofSeconds(10),
				() -> assertThrows(Exception.class, gen::createSession));
		assertRefusedForPlainHttp(e);
	}

	@Test
	void connectToCannotSendPlainHttpOffTheMachine() throws Exception {
		// The URL host is loopback but api.connectTo points elsewhere: the bytes would leave the machine.
		setCreateSessionUrl("http://127.0.0.1:9/webapi/CreateSession");
		TripGenerator_WebAPI_refactor.prop.setProperty("api.connectTo", "192.0.2.1:9");
		TripGenerator_WebAPI_refactor gen = generator();
		Exception e = assertTimeoutPreemptively(Duration.ofSeconds(10),
				() -> assertThrows(Exception.class, gen::createSession));
		assertRefusedForPlainHttp(e);
	}

	@Test
	void loopbackGuardRefusesEveryNonLoopbackAddressBeforeConnecting() throws Exception {
		HttpHost host = new HttpHost("relay.test", 9);
		List<InetSocketAddress> refused = Arrays.asList(
				new InetSocketAddress(InetAddress.getByName("192.0.2.1"), 9),
				new InetSocketAddress(InetAddress.getByName("0.0.0.0"), 9),
				// IPv4-mapped IPv6: the JDK maps it to the IPv4 address, which is checked.
				new InetSocketAddress(InetAddress.getByName("::ffff:192.0.2.1"), 9),
				InetSocketAddress.createUnresolved("relay.test", 9));
		for (InetSocketAddress remote : refused) {
			ConnectException e = assertThrows(ConnectException.class,
					() -> RouteServiceHttp.LoopbackOnlyPlainSocketFactory.INSTANCE.connectSocket(
							1, new Socket(), host, remote, null, null),
					"not refused: " + remote);
			assertTrue(e.getMessage().contains("loopback"), e.getMessage());
		}
	}

	@Test
	void loopbackGuardConnectsToLoopbackAddresses() throws Exception {
		int port = startHttp();
		HttpHost host = new HttpHost("relay.test", port);
		for (String address : Arrays.asList("127.0.0.1", "::ffff:127.0.0.1")) {
			InetSocketAddress remote = new InetSocketAddress(InetAddress.getByName(address), port);
			try (Socket s = RouteServiceHttp.LoopbackOnlyPlainSocketFactory.INSTANCE.connectSocket(
					1000, new Socket(), host, remote, null, null)) {
				assertTrue(s.isConnected(), address);
			}
		}
	}

	// ------------------------------------------------------------------ legacy generators

	/**
	 * The five legacy WebAPI generators are outside the Maven build, so no test can run them. This
	 * source scan is their guard (and the main generator's): no trust-anything strategy, no
	 * host-name verifier or TLS setting of their own, every connection manager comes from
	 * RouteServiceHttp, which holds the checks, and every client disables redirect handling.
	 */
	@Test
	void webApiSourcesDoNotSwitchOffCertificateOrHostNameChecks() throws IOException {
		Pattern weakening = Pattern.compile(
				"TrustSelfSignedStrategy|TrustAllStrategy|NoopHostnameVerifier|AllowAllHostnameVerifier"
				+ "|ALLOW_ALL_HOSTNAME_VERIFIER|X509TrustManager|new\\s+(javax\\.net\\.ssl\\.)?HostnameVerifier\\s*\\("
				+ "|\\(\\s*hostname\\s*,\\s*session\\s*\\)\\s*->"
				+ "|loadTrustMaterial|PFLOW_API_HOST|TrustStrategy|SSLContextBuilder|SSLContexts|SSLConnectionSocketFactory"
				+ "|setSSLContext|setSSLHostnameVerifier|setSSLSocketFactory|useSystemProperties|HttpsURLConnection");
		Pattern ownConnManager = Pattern.compile("new\\s+PoolingHttpClientConnectionManager\\s*\\(");
		Path srcDir = Paths.get(System.getProperty("basedir", "."), "src", "pseudo", "gen");
		List<String> offending = new ArrayList<>();
		for (String name : Arrays.asList("TripGenerator_WebAPI", "TripGenerator_WebAPI_refactor",
				"TripGenerator_WebAPI_refactor2", "TripGenerator_WebAPI_GTFS",
				"TripGenerator_WebAPI_GTFS_OpenTripPlanner", "STInterpolatedPoints")) {
			List<String> lines = Files.readAllLines(srcDir.resolve(name + ".java"), StandardCharsets.UTF_8);
			boolean usesHelper = false;
			boolean noRedirects = false;
			for (int i = 0; i < lines.size(); i++) {
				String line = lines.get(i);
				String trimmed = line.trim();
				if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
					continue;
				}
				usesHelper |= line.contains("RouteServiceHttp.connectionManager(");
				noRedirects |= line.contains(".disableRedirectHandling()");
				if (weakening.matcher(line).find() || ownConnManager.matcher(line).find()) {
					offending.add(name + ".java:" + (i + 1) + ": " + line.trim());
				}
			}
			if (!usesHelper) {
				offending.add(name + ".java: does not build its connection manager with RouteServiceHttp.connectionManager(");
			}
			if (!noRedirects) {
				offending.add(name + ".java: its HttpClient does not call .disableRedirectHandling()");
			}
		}
		assertEquals(Collections.emptyList(), offending);
	}

	// ------------------------------------------------------------------ helpers

	private TripGenerator_WebAPI_refactor generator() throws Exception {
		TripGenerator_WebAPI_refactor gen = new TripGenerator_WebAPI_refactor(null, null, null, null, false);
		Map<String, String> login = new HashMap<>();
		login.put("PFLOW_API_USER", USER);
		login.put("PFLOW_API_PASS", PASSWORD);
		gen.env = login::get;
		return gen;
	}

	private void stopHttps() {
		https.stop(0);
		https = null;
	}

	/** What runs prints on stdout while it runs. */
	private static String printedWhile(org.junit.jupiter.api.function.Executable runs) throws Throwable {
		PrintStream saved = System.out;
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
		try {
			runs.execute();
		} finally {
			System.setOut(saved);
		}
		return out.toString(StandardCharsets.UTF_8);
	}

	private static void setCreateSessionUrl(String url) {
		TripGenerator_WebAPI_refactor.prop.setProperty("api.createSessionURL", url);
	}

	private static void setTrustStore(Path store) {
		TripGenerator_WebAPI_refactor.prop.setProperty("api.tls.trustStore", store.toString());
		TripGenerator_WebAPI_refactor.prop.setProperty("api.tls.trustStorePassword", TRUST_PASS);
	}

	private static void assertRefusedForPlainHttp(Throwable e) {
		for (Throwable c = e; c != null; c = c.getCause()) {
			if (c instanceof ConnectException && c.getMessage() != null && c.getMessage().contains("loopback")) {
				assertTrue(c.getMessage().contains("192.0.2.1"), c.getMessage());
				return;
			}
		}
		fail("expected a ConnectException naming loopback in the cause chain, got: " + e);
	}

	private void handleCreateSession(HttpExchange ex) throws IOException {
		createHits.incrementAndGet();
		try (InputStream in = ex.getRequestBody()) {
			in.readAllBytes();
		}
		byte[] body = ("0," + SID + "\r\n").getBytes(StandardCharsets.UTF_8);
		ex.sendResponseHeaders(200, body.length);
		try (OutputStream os = ex.getResponseBody()) {
			os.write(body);
		}
	}

	private int startHttps(Path keystore) throws Exception {
		KeyStore ks = KeyStore.getInstance("PKCS12");
		try (InputStream in = Files.newInputStream(keystore)) {
			ks.load(in, SERVER_PASS.toCharArray());
		}
		KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
		kmf.init(ks, SERVER_PASS.toCharArray());
		SSLContext ctx = SSLContext.getInstance("TLS");
		ctx.init(kmf.getKeyManagers(), null, null);

		https = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		https.setHttpsConfigurator(new HttpsConfigurator(ctx) {
			@Override
			public void configure(HttpsParameters params) {
				SSLParameters sp = getSSLContext().getDefaultSSLParameters();
				sp.setSNIMatchers(Collections.singletonList(new SNIMatcher(StandardConstants.SNI_HOST_NAME) {
					@Override
					public boolean matches(SNIServerName name) {
						sniSeen.add(((SNIHostName) name).getAsciiName());
						return true;
					}
				}));
				params.setSSLParameters(sp);
			}
		});
		https.createContext("/webapi/CreateSession", this::handleCreateSession);
		https.start();
		return https.getAddress().getPort();
	}

	private int startHttp() throws IOException {
		http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		http.createContext("/webapi/CreateSession", this::handleCreateSession);
		http.start();
		return http.getAddress().getPort();
	}

	/** A self-signed EC key pair in a PKCS12 keystore, its certificate exported beside it as name.pem. */
	private static Path serverKeystore(String name, String dname, String san) throws Exception {
		Path ks = keys.resolve("server-" + name + ".p12");
		keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
				"-dname", dname, "-ext", san, "-validity", "2",
				"-keystore", ks.toString(), "-storetype", "PKCS12",
				"-storepass", SERVER_PASS, "-keypass", SERVER_PASS);
		keytool("-exportcert", "-rfc", "-alias", "server", "-file", keys.resolve(name + ".pem").toString(),
				"-keystore", ks.toString(), "-storetype", "PKCS12", "-storepass", SERVER_PASS);
		return ks;
	}

	/** A PKCS12 trust store holding one trusted-certificate entry: name.pem. */
	private static Path trustStoreOf(String name) throws Exception {
		Path ts = keys.resolve("trust-" + name + ".p12");
		keytool("-importcert", "-noprompt", "-alias", "relay-" + name, "-file", keys.resolve(name + ".pem").toString(),
				"-keystore", ts.toString(), "-storetype", "PKCS12", "-storepass", TRUST_PASS);
		return ts;
	}

	private static void keytool(String... args) throws Exception {
		boolean windows = System.getProperty("os.name", "").toLowerCase().startsWith("windows");
		List<String> cmd = new ArrayList<>();
		cmd.add(Paths.get(System.getProperty("java.home"), "bin", windows ? "keytool.exe" : "keytool").toString());
		cmd.addAll(Arrays.asList(args));
		Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
		String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
			fail("keytool " + String.join(" ", args) + " failed:\n" + out);
		}
	}
}
