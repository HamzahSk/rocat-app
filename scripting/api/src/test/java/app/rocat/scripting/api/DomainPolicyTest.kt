package app.rocat.scripting.api

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainPolicyTest {

    @Test
    fun `empty allow list is unrestricted`() {
        assertTrue(DomainPolicy.isHostAllowed(emptyList(), "anything.example"))
        DomainPolicy.checkUrl(emptyList(), "https://anything.example/x")
        DomainPolicy.checkUrl(emptyList(), "file:///etc/passwd")
    }

    @Test
    fun `plain entry allows host and subdomains only`() {
        val allowed = listOf("manus.im")
        assertTrue(DomainPolicy.isHostAllowed(allowed, "manus.im"))
        assertTrue(DomainPolicy.isHostAllowed(allowed, "api.manus.im"))
        assertTrue(DomainPolicy.isHostAllowed(allowed, "deep.api.manus.im"))
        assertTrue(DomainPolicy.isHostAllowed(allowed, "API.MANUS.IM."))
        assertFalse(DomainPolicy.isHostAllowed(allowed, "evilmanus.im"))
        assertFalse(DomainPolicy.isHostAllowed(allowed, "manus.im.evil.com"))
        assertFalse(DomainPolicy.isHostAllowed(allowed, "example.com"))
        assertFalse(DomainPolicy.isHostAllowed(allowed, null))
        assertFalse(DomainPolicy.isHostAllowed(allowed, ""))
    }

    @Test
    fun `wildcard entry allows subdomains but not the parent`() {
        val allowed = listOf("*.x.com")
        assertTrue(DomainPolicy.isHostAllowed(allowed, "a.x.com"))
        assertTrue(DomainPolicy.isHostAllowed(allowed, "a.b.x.com"))
        assertFalse(DomainPolicy.isHostAllowed(allowed, "x.com"))
        assertFalse(DomainPolicy.isHostAllowed(allowed, "ax.com"))
    }

    @Test
    fun `checkUrl denies with host and manifest permissions in message`() {
        val error = assertThrows(DomainNotAllowedException::class.java) {
            DomainPolicy.checkUrl(listOf("manus.im"), "https://evil.com/steal", "fetch")
        }
        assertTrue(error.message.orEmpty().contains("evil.com"))
        assertTrue(error.message.orEmpty().contains("permissions.domains"))
        assertTrue(error.message.orEmpty().contains("manus.im"))

        // Ports and userinfo do not smuggle a different host past the check.
        DomainPolicy.checkUrl(listOf("manus.im"), "https://user@api.manus.im:8443/x", "fetch")
        assertThrows(DomainNotAllowedException::class.java) {
            DomainPolicy.checkUrl(listOf("manus.im"), "https://manus.im@evil.com/x", "fetch")
        }
        // Non-http schemes are denied while restricted; about:blank is inert.
        assertThrows(DomainNotAllowedException::class.java) {
            DomainPolicy.checkUrl(listOf("manus.im"), "file:///etc/passwd", "page open/goto")
        }
        DomainPolicy.checkUrl(listOf("manus.im"), "about:blank", "page open/goto")
    }

    @Test
    fun `domain entry validation`() {
        assertTrue(DomainPolicy.isValidDomainEntry("manus.im"))
        assertTrue(DomainPolicy.isValidDomainEntry("*.manus.im"))
        assertTrue(DomainPolicy.isValidDomainEntry("localhost"))
        assertTrue(DomainPolicy.isValidDomainEntry("127.0.0.1"))
        assertFalse(DomainPolicy.isValidDomainEntry("https://manus.im"))
        assertFalse(DomainPolicy.isValidDomainEntry("manus.im:8080"))
        assertFalse(DomainPolicy.isValidDomainEntry("manus.im/path"))
        assertFalse(DomainPolicy.isValidDomainEntry("*.com"))
        assertFalse(DomainPolicy.isValidDomainEntry("-bad.com"))
        assertFalse(DomainPolicy.isValidDomainEntry(""))
        assertFalse(DomainPolicy.isValidDomainEntry("exa mple.com"))
    }
}
