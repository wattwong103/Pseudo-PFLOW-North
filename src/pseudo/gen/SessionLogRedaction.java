package pseudo.gen;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Log-safe stand-ins for the route service's session secrets: the session id, cookie values and
 * response bodies (which carry the session id, or may echo the login).
 *
 * A fingerprint is the first 8 hex digits of HMAC-SHA256 under a key drawn at random when the JVM
 * loads this class and never printed. Within one run the same secret always gives the same
 * fingerprint, so a log line can be matched to the session it used; across runs, or from the log
 * alone, a fingerprint cannot be turned back into the secret, even for a short id.
 */
final class SessionLogRedaction {

	private static final String HMAC = "HmacSHA256";
	private static final byte[] KEY = new byte[32];

	static {
		new SecureRandom().nextBytes(KEY);
	}

	/** Set-Cookie attributes whose names are printed; their values, and any other token, are not. */
	private static final Set<String> COOKIE_ATTRIBUTES = new HashSet<>(Arrays.asList(
			"path", "domain", "expires", "max-age", "secure", "httponly", "samesite", "partitioned"));

	private SessionLogRedaction() {
	}

	/** "&lt;redacted fp:1a2b3c4d&gt;", or "&lt;none&gt;" for a null or empty value. */
	static String redact(String secret) {
		if (secret == null || secret.isEmpty()) {
			return "<none>";
		}
		return "<redacted fp:" + fingerprint(secret) + ">";
	}

	static String fingerprint(String secret) {
		try {
			Mac mac = Mac.getInstance(HMAC);
			mac.init(new SecretKeySpec(KEY, HMAC));
			byte[] h = mac.doFinal(secret.getBytes(StandardCharsets.UTF_8));
			return String.format("%02x%02x%02x%02x", h[0] & 0xff, h[1] & 0xff, h[2] & 0xff, h[3] & 0xff);
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException(HMAC + " unavailable", e);
		}
	}

	/** A response body as its length only. */
	static String body(String body) {
		return body == null ? "<none>" : "<redacted, " + body.trim().length() + " chars>";
	}

	/**
	 * A Set-Cookie value as "name=&lt;redacted fp:…&gt;" followed by the names of its known
	 * attributes ("; Path; Secure; HttpOnly"). Attribute values are dropped, so a header that folds
	 * a second cookie into an attribute value cannot leak it.
	 */
	static String setCookie(String headerValue) {
		if (headerValue == null || headerValue.isEmpty()) {
			return "<none>";
		}
		String[] parts = headerValue.split(";");
		if (parts.length == 0) {
			return "<none>"; // ";" alone splits to nothing
		}
		StringBuilder sb = new StringBuilder(cookiePair(parts[0]));
		for (int i = 1; i < parts.length; i++) {
			String token = parts[i].trim();
			int eq = token.indexOf('=');
			String name = (eq < 0 ? token : token.substring(0, eq)).trim();
			sb.append("; ").append(COOKIE_ATTRIBUTES.contains(name.toLowerCase(Locale.ROOT)) ? name : "<attr>");
		}
		return sb.toString();
	}

	/** A Cookie request header ("a=1; b=2") with every value redacted and the names kept. */
	static String cookieHeader(String header) {
		if (header == null || header.isEmpty()) {
			return "<none>";
		}
		StringBuilder sb = new StringBuilder();
		for (String pair : header.split(";")) {
			if (sb.length() > 0) {
				sb.append("; ");
			}
			sb.append(cookiePair(pair));
		}
		return sb.length() == 0 ? "<none>" : sb.toString();
	}

	private static String cookiePair(String nameValue) {
		String pair = nameValue.trim();
		int eq = pair.indexOf('=');
		if (eq < 0) {
			return redact(pair);
		}
		return pair.substring(0, eq).trim() + "=" + redact(pair.substring(eq + 1).trim());
	}
}
