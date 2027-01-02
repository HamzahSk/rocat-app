package app.rocat.domain.script

import app.rocat.scripting.api.model.Script

/**
 * Use case to install/update a script from raw JS source. Metadata is parsed from the
 * userscript header block; an explicit [id] keeps the entry stable across re-installs.
 *
 * When the existing script is a ZIP package, [source] is treated as an edit of
 * its entry file: the package files (with the entry replaced), domain
 * permissions and entry path are preserved, so saving from the editor never
 * silently demotes a package to a single file.
 */
class UpsertScript(private val repository: ScriptRepository) {
    suspend fun await(
        id: String,
        name: String,
        source: String,
        description: String = "",
    ): Script {
        val metadata = ScriptMetadataParser.parse(source)
        val existing = repository.getScriptById(id)
        // Non-null only when the existing script is a ZIP package.
        val pkg = existing?.takeIf { it.files.isNotEmpty() }
        val script = Script(
            id = id,
            name = name.ifBlank {
                metadata.name.ifBlank { pkg?.name ?: "Unnamed script" }
            },
            version = if (pkg != null && metadata.version == "0.0.0") {
                pkg.version
            } else {
                metadata.version
            },
            description = description.ifBlank { metadata.description }
                .ifBlank { pkg?.description ?: "" },
            author = metadata.author.ifBlank { pkg?.author ?: "" },
            icon = metadata.icon.ifBlank { pkg?.icon ?: "" },
            category = metadata.category.ifBlank { pkg?.category ?: "" },
            source = source,
            matches = metadata.matches.ifEmpty { pkg?.matches ?: emptyList() },
            enabled = existing?.enabled ?: true,
            updatedAt = System.currentTimeMillis(),
            files = pkg?.let { it.files + (it.entryPath to source) } ?: emptyMap(),
            allowedDomains = pkg?.allowedDomains ?: emptyList(),
            entryPath = existing?.entryPath ?: "main.js",
            tcpAllowed = pkg?.tcpAllowed ?: false,
            tcpHosts = pkg?.tcpHosts ?: emptyList(),
        )
        repository.upsertScript(script)
        return script
    }
}
