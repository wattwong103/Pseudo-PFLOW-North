package pseudo.gen;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.apache.http.HttpHost;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.conn.DnsResolver;
import org.apache.http.conn.SchemePortResolver;
import org.apache.http.conn.socket.ConnectionSocketFactory;
import org.apache.http.conn.socket.PlainConnectionSocketFactory;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.impl.conn.ManagedHttpClientConnectionFactory;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.http.protocol.HttpContext;

import util.PathResolver;

/**
 * The connection manager every WebAPI generator talks to the route service through. The login
 * (PFLOW_API_USER / PFLOW_API_PASS) and the session cookies travel on these connections, so the
 * checks below are not optional:
 * <ul>
 *   <li>https: the server certificate must chain to a root the JVM trusts (cacerts, or the store
 *       named by the standard -Djavax.net.ssl.trustStore flag), and it must name the host in the
 *       URL (the standard host-name check, SAN entries).</li>
 *   <li>http: only to a loopback address, so the login never crosses a network in the clear. This
 *       is for a relay on the same machine that speaks https to the service itself.</li>
 * </ul>
 * Two opt-in keys, read by {@link #connectionManager(Properties, int, int)}, make the relays work
 * without switching a check off:
 * <ul>
 *   <li>{@code api.tls.trustStore} (a JKS or PKCS12 file; {@code ${PFLOW_HOME}} is resolved) and
 *       {@code api.tls.trustStorePassword} (verbatim; blank means none): certificates added to the
 *       JVM's trust, not replacing it, and trusted for every host. For an https relay with its own
 *       certificate, which must still name the host in the URL. A CA entry gets a [tls] WARNING.</li>
 *   <li>{@code api.connectTo=host:port} ({@code [ipv6]:port} for IPv6): every connection of this
 *       manager opens there, whatever the URL's host, while SNI and the certificate check keep
 *       using the URL's host. For an SSH or TCP tunnel that forwards to the real server, like
 *       curl's --connect-to.</li>
 * </ul>
 * There is no switch that trusts any certificate or skips the host-name check. The generators'
 * clients also disable redirect handling, so a 3xx can never carry the Cookie header elsewhere.
 */
final class RouteServiceHttp {

	static final String TRUST_STORE = "api.tls.trustStore";
	static final String TRUST_STORE_PASSWORD = "api.tls.trustStorePassword";
	static final String CONNECT_TO = "api.connectTo";

	private static final Pattern PORT = Pattern.compile("[0-9]{1,5}");

	private RouteServiceHttp() {
	}

	/** Strict defaults with no opt-in keys: the legacy generators use this. */
	static PoolingHttpClientConnectionManager connectionManager(int maxTotal, int maxPerRoute) {
		return connectionManager(null, maxTotal, maxPerRoute);
	}

	/**
	 * @param prop the generator's config; null means strict defaults with no opt-in keys
	 * @throws IllegalArgumentException if an opt-in key is set but unusable; the message names the key
	 */
	static PoolingHttpClientConnectionManager connectionManager(Properties prop, int maxTotal, int maxPerRoute) {
		String trustStore = prop == null ? null : blankToNull(prop.getProperty(TRUST_STORE));
		// Verbatim (a password may end in a space); blank means none, as a template leaves it.
		String trustStorePassword = prop == null ? null : prop.getProperty(TRUST_STORE_PASSWORD);
		if (trustStorePassword != null && trustStorePassword.isEmpty()) {
			trustStorePassword = null;
		}
		InetSocketAddress connectTo = prop == null ? null : parseConnectTo(prop.getProperty(CONNECT_TO));

		SSLContext sslContext = sslContext(trustStore == null ? null : PathResolver.resolve(trustStore),
				trustStorePassword);
		SSLConnectionSocketFactory https = new SSLConnectionSocketFactory(
				sslContext,
				new String[]{"TLSv1.2", "TLSv1.3"},
				null,
				SSLConnectionSocketFactory.getDefaultHostnameVerifier());

		DnsResolver dns = null; // null: the system resolver
		SchemePortResolver ports = null; // null: the URL's port, or 80/443
		if (connectTo != null) {
			String host = connectTo.getHostString();
			int port = connectTo.getPort();
			dns = name -> InetAddress.getAllByName(host);
			ports = target -> port;
		}

		PoolingHttpClientConnectionManager cm = new PoolingHttpClientConnectionManager(
				RegistryBuilder.<ConnectionSocketFactory>create()
						.register("https", https)
						.register("http", LoopbackOnlyPlainSocketFactory.INSTANCE)
						.build(),
				ManagedHttpClientConnectionFactory.INSTANCE,
				ports,
				dns,
				-1, TimeUnit.MILLISECONDS);
		cm.setMaxTotal(maxTotal);
		cm.setDefaultMaxPerRoute(maxPerRoute);

		System.out.println("[tls] server certificates checked against the JVM trust"
				+ (trustStore == null ? "" : " + " + TRUST_STORE + " " + trustStore)
				+ "; host names checked against the URL; plain http only to loopback"
				+ (connectTo == null ? "" : "; " + CONNECT_TO + " " + hostPort(connectTo)));
		return cm;
	}

	/**
	 * The JVM's trust, plus the trusted-certificate entries of {@code trustStorePath} when it is not
	 * null. One PKIX trust manager over the union: JSSE would use only the first of two managers.
	 */
	static SSLContext sslContext(String trustStorePath, String trustStorePassword) {
		try {
			TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
			if (trustStorePath == null) {
				tmf.init((KeyStore) null);
			} else {
				tmf.init(jvmTrustPlus(trustStorePath, trustStorePassword));
			}
			SSLContext ctx = SSLContext.getInstance("TLS");
			ctx.init(null, tmf.getTrustManagers(), null);
			return ctx;
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException("Failed to initialize the TLS context for the route service", e);
		}
	}

	private static KeyStore jvmTrustPlus(String path, String password) throws GeneralSecurityException {
		File file = new File(path).getAbsoluteFile();
		if (!file.isFile()) {
			throw new IllegalArgumentException(TRUST_STORE + ": no such file: " + file);
		}
		KeyStore extra;
		try {
			extra = KeyStore.getInstance(file, password == null ? null : password.toCharArray());
		} catch (IOException | GeneralSecurityException e) {
			// The JDK's message ("keystore password was incorrect", ...) never carries the password.
			throw new IllegalArgumentException(TRUST_STORE + ": cannot open " + file + " (wrong "
					+ TRUST_STORE_PASSWORD + ", or not a JKS/PKCS12 file): " + e.getMessage(), e);
		}

		KeyStore merged = KeyStore.getInstance(KeyStore.getDefaultType());
		try {
			merged.load(null, null);
		} catch (IOException e) {
			throw new IllegalStateException("Failed to create an in-memory trust store", e);
		}
		TrustManagerFactory jvm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
		jvm.init((KeyStore) null);
		int n = 0;
		for (TrustManager tm : jvm.getTrustManagers()) {
			if (tm instanceof X509TrustManager) {
				for (X509Certificate ca : ((X509TrustManager) tm).getAcceptedIssuers()) {
					merged.setCertificateEntry("jvm-" + n++, ca);
				}
			}
		}
		int added = 0;
		for (String alias : Collections.list(extra.aliases())) {
			if (extra.isCertificateEntry(alias)) {
				java.security.cert.Certificate cert = extra.getCertificate(alias);
				merged.setCertificateEntry("extra-" + added++, cert);
				if (cert instanceof X509Certificate && ((X509Certificate) cert).getBasicConstraints() >= 0) {
					System.out.println("[tls] WARNING: " + TRUST_STORE + " entry '" + alias + "' ("
							+ ((X509Certificate) cert).getSubjectX500Principal().getName() + ") is a CA certificate:"
							+ " whoever holds its key can vouch for any host, the route service included."
							+ " Import only the relay's own certificate.");
				}
			}
		}
		if (added == 0) {
			throw new IllegalArgumentException(TRUST_STORE + ": " + file + " holds no trusted certificate entry."
					+ " Import the relay's certificate with keytool -importcert; if the file is password-protected,"
					+ " set " + TRUST_STORE_PASSWORD + ".");
		}
		return merged;
	}

	/**
	 * Parses {@code host:port} or {@code [ipv6]:port}; null or blank means not set.
	 *
	 * @return an unresolved address (resolved at each connect), or null
	 * @throws IllegalArgumentException naming the key if the value is malformed
	 */
	static InetSocketAddress parseConnectTo(String value) {
		String v = blankToNull(value);
		if (v == null) {
			return null;
		}
		String host;
		String port;
		if (v.startsWith("[")) {
			int close = v.indexOf(']');
			if (close < 0 || close + 1 >= v.length() || v.charAt(close + 1) != ':') {
				throw badConnectTo(value);
			}
			host = v.substring(1, close);
			port = v.substring(close + 2);
		} else {
			int colon = v.lastIndexOf(':');
			if (colon < 0) {
				throw badConnectTo(value);
			}
			host = v.substring(0, colon);
			port = v.substring(colon + 1);
			if (host.indexOf(':') >= 0) {
				throw badConnectTo(value); // an IPv6 literal needs brackets
			}
		}
		if (host.isEmpty() || host.chars().anyMatch(Character::isWhitespace) || !PORT.matcher(port).matches()) {
			throw badConnectTo(value);
		}
		int p = Integer.parseInt(port);
		if (p < 1 || p > 65535) {
			throw badConnectTo(value);
		}
		return InetSocketAddress.createUnresolved(host, p);
	}

	private static IllegalArgumentException badConnectTo(String value) {
		return new IllegalArgumentException(CONNECT_TO + " must be host:port or [ipv6]:port with a port"
				+ " from 1 to 65535, got: '" + value + "'");
	}

	private static String hostPort(InetSocketAddress a) {
		String host = a.getHostString();
		return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + a.getPort();
	}

	private static String blankToNull(String s) {
		return s == null || s.trim().isEmpty() ? null : s.trim();
	}

	/** Plain http, refused unless the address the socket would connect to is a loopback address. */
	static final class LoopbackOnlyPlainSocketFactory implements ConnectionSocketFactory {

		static final LoopbackOnlyPlainSocketFactory INSTANCE = new LoopbackOnlyPlainSocketFactory();

		private LoopbackOnlyPlainSocketFactory() {
		}

		@Override
		public Socket createSocket(HttpContext context) throws IOException {
			return PlainConnectionSocketFactory.INSTANCE.createSocket(context);
		}

		@Override
		public Socket connectSocket(int connectTimeout, Socket sock, HttpHost host, InetSocketAddress remoteAddress,
				InetSocketAddress localAddress, HttpContext context) throws IOException {
			InetAddress address = remoteAddress.getAddress();
			if (address == null || !address.isLoopbackAddress()) {
				if (sock != null) {
					sock.close();
				}
				// A ConnectException: the retry handler does not retry it. The connection operator
				// does try a host's next address, and that one is checked here too.
				throw new ConnectException("plain http is allowed only to a loopback address (a relay on this"
						+ " machine); refusing " + host.toHostString() + " at "
						+ (address == null ? remoteAddress.getHostString() : address.getHostAddress())
						+ ". Use https, or a relay at http://127.0.0.1:<port>.");
			}
			return PlainConnectionSocketFactory.INSTANCE.connectSocket(connectTimeout, sock, host, remoteAddress,
					localAddress, context);
		}
	}
}
