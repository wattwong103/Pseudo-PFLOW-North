package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;

/**
 * HttpClient logs secrets below INFO. org.apache.http.wire and org.apache.http.headers carry every
 * request and response (the CreateSession form with UserID and Password, the Cookie header, the
 * Set-Cookie replies). At DEBUG, org.apache.http.client.protocol.ResponseProcessCookies logs
 * "Cookie accepted [name=\"value\" ...]", and RequestAddCookies logs each cookie it sends.
 * log4j2.xml sends the root logger to the console at trace, so HttpClient is capped at INFO there,
 * and wire and headers are off. Today commons-logging reaches JUL, not log4j2 (no log4j-jcl bridge on
 * the classpath), so this guards the day a bridge arrives.
 */
class HttpClientWireLoggingTest {

	@Test
	void wireAndHeaderLoggersAreOff() {
		for (String name : new String[] {"org.apache.http.wire", "org.apache.http.headers"}) {
			assertFalse(LogManager.getLogger(name).isEnabled(Level.FATAL), name + " is on");
		}
	}

	@Test
	void httpClientLogsNothingBelowInfo() {
		for (String name : new String[] {
				"org.apache.http.client.protocol.ResponseProcessCookies",
				"org.apache.http.client.protocol.RequestAddCookies",
				"org.apache.http.impl.execchain.MainClientExec",
				"org.apache.http.impl.conn.PoolingHttpClientConnectionManager"}) {
			assertFalse(LogManager.getLogger(name).isDebugEnabled(), name + " logs at DEBUG");
			assertTrue(LogManager.getLogger(name).isInfoEnabled(), name + " should still log INFO and above");
		}
	}
}
