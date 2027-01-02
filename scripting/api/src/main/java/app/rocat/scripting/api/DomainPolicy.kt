package app.rocat.scripting.api

import java.net.URI

/**
 * Thrown when a package script tries to reach a host its manifest did not
 * declare in `permissions.domains`. The message names the denied host and the
 * declared permissions so the script author can fix the manifest.
 */
class DomainNotAllowedException(message: String) : IllegalArgumentException(message)

/**
 * Domain-permission policy for ZIP script packages.
 *
 * An empty allow-list means unrestricted (single-file scripts, and packages
 * that declare no domains). With a non-empty list, a host is allowed when it
 * equals an entry or is a subdomain of it: entry `manus.im` allows
 * `manus.im` and `api.manus.im`; entry `*.x.com` allows subdomains of
 * `x.com` only, not `x.com` itself. Matching is case-insensitive and ignores
 * a trailing dot. Only `http`/`https` URLs are reachable (plus the inert
 * `about:blank` page); anything else is denied while restricted.
 */
object DomainPolicy {

    private val label = "[a-z0-9](?:[a-z0-9-]*[a-z0-9])?"
    private val domainPattern = Regex("^(\\*\\.)?$label(\\.$label)*$")

    /** True when [entry] is a syntactically valid manifest domain entry. */
    fun isValidDomainEntry(entry: String): Boolean {
        val normalized = entry.trim().lowercase().removeSuffix(".")
        if (normalized.isEmpty() || normalized.length > 253) return false
        if (!domainPattern.matches(normalized)) return false
        // A wildcard needs a real parent domain: "*.com" would allow everything.
        if (normalized.startsWith("*.") && normalized.removePrefix("*.").count { it == '.' } < 1) {
            return false
        }
        return true
    }

    /** Canonical form stored on the script: trimmed, lowercase, no trailing dot. */
    fun normalizeDomainEntry(entry: String): String =
        entry.trim().lowercase().removeSuffix(".")

    /** True when [host] may be reached under [allowedDomains]. */
    fun isHostAllowed(allowedDomains: List<String>, host: String?): Boolean {
        if (allowedDomains.isEmpty()) return true
        val normalizedHost = host?.trim()?.lowercase()?.removeSuffix(".").orEmpty()
        if (normalizedHost.isEmpty()) return false
        return allowedDomains.any { rawEntry ->
            val entry = normalizeDomainEntry(rawEntry)
            if (entry.startsWith("*.")) {
                val parent = entry.removePrefix("*.")
                normalizedHost != parent && normalizedHost.endsWith(".$parent")
            } else {
                normalizedHost == entry || normalizedHost.endsWith(".$entry")
            }
        }
    }

    /**
     * Enforces the policy for one outbound [url] (fetch or page navigation).
     * No-op when [allowedDomains] is empty.
     *
     * @throws DomainNotAllowedException naming the denied host/URL and the
     *   manifest permissions.
     */
    fun checkUrl(allowedDomains: List<String>, url: String, action: String = "access") {
        if (allowedDomains.isEmpty()) return
        val trimmed = url.trim()
        if (trimmed.equals("about:blank", ignoreCase = true)) return
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            throw DomainNotAllowedException(
                "Domain permission denied: cannot parse URL \"$url\" for $action; " +
                    "manifest permissions.domains = ${allowedDomains.joinToString(", ", "[", "]")}",
            )
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw DomainNotAllowedException(
                "Domain permission denied: scheme \"${scheme ?: "(none)"}\" in \"$url\" is not " +
                    "allowed for $action; only http/https hosts in manifest " +
                    "permissions.domains = ${allowedDomains.joinToString(", ", "[", "]")} may be reached",
            )
        }
        val host = uri.host
        if (!isHostAllowed(allowedDomains, host)) {
            throw DomainNotAllowedException(
                "Domain permission denied: host \"${host ?: "(unknown)"}\" ($url) is not allowed " +
                    "for $action; manifest permissions.domains = " +
                    allowedDomains.joinToString(", ", "[", "]") +
                    ". Add the domain to permissions.domains in manifest.json to allow it.",
            )
        }
    }
}
