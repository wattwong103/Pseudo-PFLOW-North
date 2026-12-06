package pseudo.gen;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;

/**
 * HttpClient logs every request header and body under org.apache.http.headers and
 * org.apache.http.wire at DEBUG: the CreateSession form (UserID, Password), the Cookie header and
 * the Set-Cookie replies. log4j2.xml sends the root logger to the console at trace, so those two
 * categories are switched off there. Today commons-logging reaches JUL, not log4j2 (no log4j-jcl
 * bridge on the classpath), so this guards the day a bridge arrives.
 */
class HttpClientWireLoggingTest {

	@Test
	void wireAndHeaderLoggersAreOffInLog4j2Config() {
		for (String name : new String[] {"org.apache.http.wire", "org.apache.http.headers"}) {
			assertFalse(LogManager.getLogger(name).isEnabled(Level.FATAL), name + " is on");
		}
	}
}
