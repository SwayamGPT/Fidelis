package com.fidelis.desktop.bridge

import com.fidelis.desktop.acquire.AcquireState
import com.fidelis.desktop.acquire.TorrentRow
import com.fidelis.torrent.discovery.RelevanceFilter

/** BitTorrent as the Windows Torrents page shows it (what the old page computed from the state). */
data class TorrentView(
    val enabled: Boolean,
    /** The BitTorrent settings (Settings → BitTorrent). */
    val settings: com.fidelis.torrent.TorrentSettings,
    /** A search box is offered (the Internet Archive or at least one indexer). */
    val canSearch: Boolean,
    val hasIndexers: Boolean,
    val running: Boolean,
    val error: String?,
    val busy: String?,
    val searching: Boolean,
    val sheet: SheetView?,
    val groups: List<TorrentRow>,
    val results: List<ResultView>,
)

/** The Add sheet: the files that can be picked, the ones ticked at first, and the seeding default. */
data class SheetView(val groupId: String, val title: String?, val files: List<SheetFile>, val hidden: Int, val preselected: List<Int>, val seedByDefault: Boolean)
data class SheetFile(val index: Int, val path: String, val length: Long, val audio: Boolean)

/** A search result; [index] names it in torrent.addResult and torrent.playArchive. */
data class ResultView(val index: Int, val title: String, val indexer: String, val licence: String?, val size: Long?, val seeders: Int?, val audioCategory: Boolean, val archive: Boolean)

object TorrentViews {
    fun of(a: AcquireState): TorrentView {
        val t = a.torrent
        val sheet = t.sheet?.let { s ->
            SheetView(s.groupId, s.title, s.selectable.map { SheetFile(it.index, it.path, it.length, RelevanceFilter.ext(it.path) in RelevanceFilter.AUDIO) },
                s.files.size - s.selectable.size, s.preselected(a.settings.formatPolicy.order, a.settings.allowLossy).sorted(), t.settings.seedByDefault)
        }
        return TorrentView(t.settings.enabled, t.settings, t.settings.archiveEnabled || t.settings.indexers.isNotEmpty(), t.settings.indexers.isNotEmpty(),
            t.running, t.error, t.busy, t.searching, sheet, t.groups,
            t.results.mapIndexed { i, r -> ResultView(i, r.title, r.indexer, r.licence, r.size, r.seeders, r.audioCategory, r.result.provenance.source == "Internet Archive") })
    }
}
