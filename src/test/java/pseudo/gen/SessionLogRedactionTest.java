package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Edge cases of the log-safe stand-ins; the end-to-end check is WebApiSessionLogRedactionTest. */
class SessionLogRedactionTest {

	@Test
	void fingerprintIsEightHexStableWithinARunAndDiffersBetweenSecrets() {
		String a = SessionLogRedaction.fingerprint("FAKE-SID-qwzk");
		assertTrue(a.matches("[0-9a-f]{8}"), a);
		assertEquals(a, SessionLogRedaction.fingerprint("FAKE-SID-qwzk"));
		assertNotEquals(a, SessionLogRedaction.fingerprint("FAKE-SID-qwzj"));
	}

	@Test
	void redactShowsOnlyTheFingerprint() {
		String r = SessionLogRedaction.redact("FAKE-SID-qwzk");
		assertEquals("<redacted fp:" + SessionLogRedaction.fingerprint("FAKE-SID-qwzk") + ">", r);
		assertEquals("<none>", SessionLogRedaction.redact(null));
		assertEquals("<none>", SessionLogRedaction.redact(""));
	}

	@Test
	void bodyShowsOnlyItsTrimmedLength() {
		assertEquals("<redacted, 6 chars>", SessionLogRedaction.body("0,qwzk\r\n"));
		assertEquals("<none>", SessionLogRedaction.body(null));
	}

	@Test
	void setCookieKeepsNameAndKnownAttributeNamesOnly() {
		String out = SessionLogRedaction.setCookie(
				"JSESSIONID=FAKE-qwzk; Path=/webapi; Domain=example.invalid; SameSite=Lax; Secure; HttpOnly; Foo=bar");
		assertEquals("JSESSIONID=" + SessionLogRedaction.redact("FAKE-qwzk")
				+ "; Path; Domain; SameSite; Secure; HttpOnly; <attr>", out);
	}

	@Test
	void setCookieFoldedIntoAnAttributeValueDoesNotLeak() {
		// A non-compliant relay folding two Set-Cookie headers into one.
		String out = SessionLogRedaction.setCookie("a=FAKE-ONE-qwzk; Path=/, b=FAKE-TWO-vxlm; HttpOnly");
		assertFalse(out.contains("FAKE-ONE"), out);
		assertFalse(out.contains("FAKE-TWO"), out);
		assertTrue(out.startsWith("a=<redacted fp:"), out);
	}

	@Test
	void setCookieWithoutNameOrAttributes() {
		assertEquals(SessionLogRedaction.redact("FAKE-qwzk"), SessionLogRedaction.setCookie("FAKE-qwzk"));
		assertEquals("<none>", SessionLogRedaction.setCookie(""));
		assertEquals("<none>", SessionLogRedaction.setCookie(null));
	}

	@Test
	void setCookieOfSeparatorsOnlyDoesNotThrow() {
		// ";".split(";") is an empty array: a logging helper must not abort createSession.
		assertEquals("<none>", SessionLogRedaction.setCookie(";"));
		assertEquals("<none>", SessionLogRedaction.setCookie(";;"));
		assertEquals("<none>; Path", SessionLogRedaction.setCookie(" ; Path=/"));
	}

	@Test
	void cookieHeaderKeepsNamesAndRedactsEveryValue() {
		String out = SessionLogRedaction.cookieHeader("JSESSIONID=FAKE-ONE-qwzk; AWSALB=FAKE-TWO-vxlm");
		assertEquals("JSESSIONID=" + SessionLogRedaction.redact("FAKE-ONE-qwzk")
				+ "; AWSALB=" + SessionLogRedaction.redact("FAKE-TWO-vxlm"), out);
		assertEquals("<none>", SessionLogRedaction.cookieHeader(""));
		assertEquals("<none>", SessionLogRedaction.cookieHeader(null));
	}
}
