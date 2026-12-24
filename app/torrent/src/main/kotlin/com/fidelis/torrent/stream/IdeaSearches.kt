package com.fidelis.torrent.stream

import com.fidelis.djmodel.IdeaSearch
import com.fidelis.soulseek.SoulseekClient
import com.fidelis.torrent.discovery.ArchiveSource
import com.fidelis.torrent.discovery.MusicQuery
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/**
 * The searches that check the model's ideas online (spec §15). The idea text is only ever a search query
 * (a quoted parameter / a Soulseek search string), never a path, URL or command. "Can stream" means a lossless
 * file from a source that can really start now.
 */
object IdeaSearches {
    private val LOSSLESS = setOf("flac", "wav", "aiff", "aif")

    fun soulseek(client: () -> SoulseekClient?, waitMs: Long = 6_000): IdeaSearch = object : IdeaSearch {
        override val name = "soulseek"
        override val spacingMs = 5_000L
        override fun search(query: String): IdeaSearch.Found? {
            val c = client() ?: return null
            val h = c.search(query)
            try {
                Thread.sleep(waitMs)
                val results = h.results
                if (results.isEmpty()) return null
                val lossless = results.filter { r -> r.files.any { it.extension in LOSSLESS } }
                val ready = lossless.any { it.slotFree }
                return when {
                    ready -> IdeaSearch.Found(canStream = true, canDownload = true, where = "Soulseek")
                    lossless.isNotEmpty() -> IdeaSearch.Found(canStream = false, canDownload = true, where = "Soulseek (senders busy)")
                    else -> IdeaSearch.Found(canStream = false, canDownload = false, where = "Soulseek (not lossless)")
                }
            } finally { h.close() }
        }
    }

    fun archive(source: () -> ArchiveSource?): IdeaSearch = object : IdeaSearch {
        override val name = "archive"
        override val spacingMs = 1_000L
        override fun search(query: String): IdeaSearch.Found? {
            val s = source() ?: return null
            val items = runCatching { runBlocking { s.search(MusicQuery(null, null, query)).take(3).toList() } }.getOrNull().orEmpty()
            if (items.isEmpty()) return null
            val id = items.firstNotNullOfOrNull { it.provenance.resultId } ?: return IdeaSearch.Found(false, false, "Internet Archive")
            val files = runCatching { s.files(id) }.getOrDefault(emptyList())
            return if (files.isNotEmpty()) IdeaSearch.Found(canStream = true, canDownload = true, where = "Internet Archive")
                else IdeaSearch.Found(canStream = false, canDownload = false, where = "Internet Archive (no lossless files)")
        }
    }
}
