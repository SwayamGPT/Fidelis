package com.fidelis.torrent.discovery

/**
 * First-party discovery providers shipped inside Fidelis.
 *
 * Providers are registered here instead of requiring a separately hosted Jackett or Prowlarr
 * process. Add a provider only after its public interface, content rights, rate limits and
 * result-link handling have been reviewed and covered by tests.
 */
data class BuiltInIndexerDefinition(
    val id: String,
    val name: String,
    val description: String,
    val rightsNote: String,
)

object BuiltInIndexerCatalog {
    /** Only providers with a documented public search interface and suitable rights policy belong here. */
    val providers: List<BuiltInIndexerDefinition> = listOf(
        BuiltInIndexerDefinition(
            id = "archive.org",
            name = "Internet Archive",
            description = "Audio on archive.org: live recordings, netlabels, Creative Commons, public domain and more.",
            rightsNote = "A licence is shown when the item states one; many do not, and they are not hidden.",
        ),
    )

    fun find(id: String): BuiltInIndexerDefinition? = providers.firstOrNull { it.id == id }

    /** Unknown IDs are ignored rather than loaded from arbitrary URLs. */
    fun create(id: String, archive: () -> ArchiveSource): DiscoverySource? = when (id) {
        "archive.org" -> archive()
        else -> null
    }
}
