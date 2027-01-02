package app.rocat.core.common.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The error log lives in Android/data where it can be shared for support,
 * so redaction must catch every secret shape a script/provider error can
 * embed, while leaving host/status/handler diagnostics readable.
 */
class LogRedactorTest {

    private fun assertRedacted(input: String, vararg secrets: String): String {
        val out = LogRedactor.redact(input)
        for (secret in secrets) {
            assertFalse("secret leaked in: $out", out.contains(secret))
        }
        assertTrue("expected redaction marker in: $out", out.contains(LogRedactor.REDACTED))
        return out
    }

    @Test
    fun `cookie and set-cookie headers are fully redacted`() {
        assertRedacted(
            "headers={Cookie: session_id=abc123; XSRF-TOKEN=xyz789; theme=dark}",
            "abc123", "xyz789",
        )
        assertRedacted(
            "Set-Cookie: session=deadbeef; Path=/; HttpOnly",
            "deadbeef",
        )
        assertRedacted(
            """{"cookie":"session_id=abc123; other=1"}""",
            "abc123",
        )
    }

    @Test
    fun `authorization and bearer tokens are redacted`() {
        assertRedacted("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.signature", "eyJhbGciOiJIUzI1NiJ9")
        assertRedacted("retry with Bearer abc.def-123_xyz failed", "abc.def-123_xyz")
        assertRedacted("Authorization=Basic dXNlcjpwYXNz", "dXNlcjpwYXNz")
    }

    @Test
    fun `sensitive key value fields are redacted`() {
        assertRedacted("login failed password=hunter2 user=rocky", "hunter2")
        assertRedacted("""{"otp":"123456","host":"tempmail.example"}""", "123456")
        assertRedacted("csrfToken=tok_abc csrf_token=tok_def _token=tok_ghi", "tok_abc", "tok_def", "tok_ghi")
        assertRedacted("access_token=aaa refresh-token=bbb idToken=ccc", "aaa", "bbb", "ccc")
        assertRedacted("session_id=sess1 XSRF-TOKEN=xsrf1 PHPSESSID=php1", "sess1", "xsrf1", "php1")
        assertRedacted("verification_code=998877 code=112233", "998877", "112233")
        assertRedacted("api_key=key123 secret=s3cr3t", "key123", "s3cr3t")
        assertRedacted("https://host.example/cb?token=qtok&next=/home", "qtok")
    }

    @Test
    fun `space separated password and otp are redacted`() {
        assertRedacted("password hunter2 rejected", "hunter2")
        assertRedacted("otp 123456 expired", "123456")
    }

    @Test
    fun `jwt and url userinfo are redacted`() {
        assertRedacted(
            "jwt eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signaturepart",
            "eyJzdWIiOiIxMjM0NTY3ODkwIn0",
        )
        val out = assertRedacted("proxy https://user:p4ssw0rd@proxy.example:8080 failed", "p4ssw0rd")
        assertTrue(out.contains("proxy.example"))
    }

    @Test
    fun `email keeps only the domain`() {
        val out = LogRedactor.redact("signup gagal untuk rocky.secret+tag@tempmail.example status=422")
        assertFalse(out.contains("rocky.secret"))
        assertTrue(out.contains("***@tempmail.example"))
        assertTrue(out.contains("status=422"))
    }

    @Test
    fun `diagnostics without secrets stay readable`() {
        val line = "fetch gagal host=api.example.com method=POST status=0 " +
            "handler=buatAkun scriptName=Manus AI error=Unable to resolve host"
        assertEquals(line, LogRedactor.redact(line))
    }

    @Test
    fun `sensitive diagnostic keys are recognised`() {
        assertTrue(LogRedactor.isSensitiveKey("token"))
        assertTrue(LogRedactor.isSensitiveKey("otpCode"))
        assertTrue(LogRedactor.isSensitiveKey("session_id"))
        assertTrue(LogRedactor.isSensitiveKey("Cookie"))
        assertTrue(LogRedactor.isSensitiveKey("password"))
        assertFalse(LogRedactor.isSensitiveKey("host"))
        assertFalse(LogRedactor.isSensitiveKey("status"))
        assertFalse(LogRedactor.isSensitiveKey("handler"))
    }
}
