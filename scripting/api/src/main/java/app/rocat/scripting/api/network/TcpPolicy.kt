package app.rocat.scripting.api.network

import app.rocat.scripting.api.DomainPolicy

/**
 * Thrown when a script tries to open a TCP connection its manifest did not
 * declare. The message names the denied host and the exact manifest field to
 * add, mirroring [app.rocat.scripting.api.DomainNotAllowedException].
 */
class TcpNotAllowedException(message: String) : IllegalArgumentException(message)

/**
 * TCP permission carried by a running script, from the package manifest:
 * `permissions.tcp` (must be `true`) plus optional `permissions.tcpHosts`.
 *
 * Unlike `permissions.domains` (where an empty list means unrestricted and
 * single-file scripts are unaffected), TCP is **opt-in**: [allowed] defaults
 * to false, so single-file scripts without a manifest can never open a raw
 * socket. When [allowed] is true and [hosts] is empty, any host may be
 * reached — some protocols (e.g. a game zone server) hand the client a
 * host:port at runtime that cannot be listed in the manifest ahead of time.
 * When [hosts] is non-empty, the target host must match an entry with the
 * same subdomain rules as `permissions.domains` (see [DomainPolicy]).
 */
data class TcpAccess(
    val allowed: Boolean = false,
    val hosts: List<String> = emptyList(),
)

/** Validation and enforcement of manifest `permissions.tcp` / `tcpHosts`. */
object TcpPolicy {

    // IPv6 literal, optionally bracketed: hex groups and colons, with an
    // optional embedded IPv4 tail. Full RFC validation is left to
    // InetAddress at connect time; this only rejects obvious non-hosts.
    private val ipv6Pattern = Regex("^\\[?[0-9a-fA-F:]*:[0-9a-fA-F:.]*\\]?$")

    /**
     * True when [entry] is a valid `permissions.tcpHosts` entry: a domain
     * entry as in `permissions.domains` (`example.com`, `*.example.com`, or
     * an IPv4 literal), or an IPv6 literal (`::1`, `[2001:db8::1]`).
     */
    fun isValidHostEntry(entry: String): Boolean {
        val normalized = normalizeHostEntry(entry)
        if (normalized.isEmpty() || normalized.length > 253) return false
        if (normalized.contains(':')) return ipv6Pattern.matches(normalized)
        return DomainPolicy.isValidDomainEntry(normalized)
    }

    /** Canonical form stored on the script: trimmed, lowercase, no brackets/trailing dot. */
    fun normalizeHostEntry(entry: String): String =
        entry.trim().lowercase().removeSurrounding("[", "]").removeSuffix(".")

    /**
     * True when [host] matches the [hosts] allow-list. An empty list allows
     * every host (the any-host case documented on [TcpAccess]); domain
     * entries follow [DomainPolicy] subdomain rules, IPv6 entries match
     * exactly.
     */
    fun isHostAllowed(hosts: List<String>, host: String?): Boolean {
        if (hosts.isEmpty()) return true
        val normalizedHost = host?.let { normalizeHostEntry(it) }.orEmpty()
        if (normalizedHost.isEmpty()) return false
        return hosts.any { rawEntry ->
            val entry = normalizeHostEntry(rawEntry)
            if (entry.contains(':')) {
                normalizedHost == entry
            } else {
                DomainPolicy.isHostAllowed(listOf(entry), normalizedHost)
            }
        }
    }

    /**
     * Enforces [access] for one outbound connection to [host]:[port].
     *
     * @throws TcpNotAllowedException naming the host and the manifest field
     *   that would allow it.
     */
    fun check(access: TcpAccess, host: String, port: Int) {
        if (!access.allowed) {
            throw TcpNotAllowedException(
                "TCP permission denied: connecting to $host:$port requires " +
                    "\"permissions\": {\"tcp\": true} in manifest.json; single-file " +
                    "scripts without a package manifest cannot use TCP",
            )
        }
        if (!isHostAllowed(access.hosts, host)) {
            throw TcpNotAllowedException(
                "TCP permission denied: host \"$host\" ($host:$port) is not allowed; " +
                    "manifest permissions.tcpHosts = " +
                    access.hosts.joinToString(", ", "[", "]") +
                    ". Add the host to permissions.tcpHosts in manifest.json, or " +
                    "remove tcpHosts to allow any host.",
            )
        }
    }
}
