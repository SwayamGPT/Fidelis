package com.fidelis.soulseek

import java.security.MessageDigest

/** File attribute codes (protocol doc, "File Attribute Types"). */
object Attr {
    const val BITRATE = 0
    const val DURATION = 1
    const val VBR = 2
    const val SAMPLE_RATE = 4
    const val BIT_DEPTH = 5
}

/** A file as it travels in search results, shared lists and folder listings. Paths use `\`. */
data class FileInfo(val path: String, val size: Long, val attrs: Map<Int, Int> = emptyMap()) {
    val extension get() = path.substringAfterLast('.', "").lowercase()
    val bitDepth get() = attrs[Attr.BIT_DEPTH]
    val sampleRate get() = attrs[Attr.SAMPLE_RATE]
    val bitRate get() = attrs[Attr.BITRATE]
    val durationSec get() = attrs[Attr.DURATION]
    val basename get() = path.substringAfterLast('\\').substringAfterLast('/')
    /** Folder part of [path] (everything before the last separator). */
    val folder get() = path.substringBeforeLast('\\', "")
}

/** One peer's answer to a search. [locked] files are only shared with that peer's friends. */
data class SearchResult(
    val username: String,
    val token: Long,
    val files: List<FileInfo>,
    val slotFree: Boolean,
    val uploadSpeed: Long,
    val queueLength: Long,
    val locked: List<FileInfo> = emptyList(),
)

/** A folder with its files, for shared lists and folder contents. */
data class SharedFolder(val path: String, val files: List<FileInfo>)

data class UserInfo(val description: String, val uploadSlots: Int, val queueSize: Long, val slotFree: Boolean)

/**
 * Encoders and decoders for the messages Fidelis uses. Codes and layouts follow the Nicotine+
 * protocol documentation (doc/SLSKPROTOCOL.md). Each `encode*` returns the frame body: the
 * message code followed by its fields (the caller adds the length prefix).
 */
object Server {
    const val LOGIN = 1
    const val SET_WAIT_PORT = 2
    const val GET_PEER_ADDRESS = 3
    const val CONNECT_TO_PEER = 18
    const val FILE_SEARCH = 26
    const val SET_STATUS = 28
    const val SERVER_PING = 32
    const val SHARED_FOLDERS_FILES = 35
    const val RELOGGED = 41
    const val HAVE_NO_PARENT = 71
    const val EMBEDDED_MESSAGE = 93
    const val ACCEPT_CHILDREN = 100
    const val POSSIBLE_PARENTS = 102
    const val BRANCH_LEVEL = 126
    const val BRANCH_ROOT = 127
    const val RESET_DISTRIBUTED = 130
    const val EXCLUDED_SEARCH_PHRASES = 160
    const val CANT_CONNECT_TO_PEER = 1001

    const val STATUS_AWAY = 1
    const val STATUS_ONLINE = 2

    /** "Experimental clients may use major version 177" (protocol doc, Major Versions). */
    const val MAJOR_VERSION = 177

    private fun msg(code: Int) = Writer().u32(code)

    fun md5Hex(s: String): String = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun login(username: String, password: String, minorVersion: Int) = msg(LOGIN).str(username).str(password)
        .u32(MAJOR_VERSION).str(md5Hex(username + password)).u32(minorVersion).toByteArray()

    fun setWaitPort(port: Int) = msg(SET_WAIT_PORT).u32(port).toByteArray()
    fun getPeerAddress(user: String) = msg(GET_PEER_ADDRESS).str(user).toByteArray()
    fun connectToPeer(token: Long, user: String, type: String) = msg(CONNECT_TO_PEER).u32(token).str(user).str(type).toByteArray()
    fun fileSearch(token: Long, text: String) = msg(FILE_SEARCH).u32(token).str(text).toByteArray()
    fun setStatus(status: Int) = msg(SET_STATUS).u32(status).toByteArray()
    fun ping() = msg(SERVER_PING).toByteArray()
    fun sharedFoldersFiles(folders: Int, files: Int) = msg(SHARED_FOLDERS_FILES).u32(folders).u32(files).toByteArray()
    fun haveNoParent(noParent: Boolean) = msg(HAVE_NO_PARENT).bool(noParent).toByteArray()
    fun acceptChildren(accept: Boolean) = msg(ACCEPT_CHILDREN).bool(accept).toByteArray()
    fun branchLevel(level: Int) = msg(BRANCH_LEVEL).u32(level).toByteArray()
    fun branchRoot(user: String) = msg(BRANCH_ROOT).str(user).toByteArray()
    fun cantConnectToPeer(token: Long, user: String) = msg(CANT_CONNECT_TO_PEER).u32(token).str(user).toByteArray()

    // ---- received --------------------------------------------------------------------------------

    sealed interface LoginResult
    data class LoggedIn(val motd: String, val ownIp: String) : LoginResult
    data class LoginRejected(val reason: String, val detail: String?) : LoginResult

    fun decodeLogin(r: Reader): LoginResult = if (r.bool()) {
        val motd = r.str(); val ip = Ip.toText(r.u32())
        LoggedIn(motd, ip)
    } else {
        val reason = r.str()
        LoginRejected(reason, if (reason == "INVALIDUSERNAME" && r.remaining >= 4) r.str() else null)
    }

    data class PeerAddress(val user: String, val ip: String, val port: Int)
    fun decodePeerAddress(r: Reader) = PeerAddress(r.str(), Ip.toText(r.u32()), r.u32().toInt())

    data class ConnectRequest(val user: String, val type: String, val ip: String, val port: Int, val token: Long)
    fun decodeConnectToPeer(r: Reader) = ConnectRequest(r.str(), r.str(), Ip.toText(r.u32()), r.u32().toInt(), r.u32())

    fun decodeExcludedPhrases(r: Reader): List<String> = List(r.u32().toInt().coerceAtMost(10_000)) { r.str() }

    data class Parent(val user: String, val ip: String, val port: Int)
    fun decodePossibleParents(r: Reader): List<Parent> = List(r.u32().toInt().coerceAtMost(100)) { Parent(r.str(), Ip.toText(r.u32()), r.u32().toInt()) }
}

object PeerInit {
    const val PIERCE_FIREWALL = 0
    const val PEER_INIT = 1

    fun pierceFirewall(token: Long) = Writer().u8(PIERCE_FIREWALL).u32(token).toByteArray()
    fun peerInit(user: String, type: String) = Writer().u8(PEER_INIT).str(user).str(type).u32(0).toByteArray()
}

object Peer {
    const val SHARED_FILE_LIST_REQUEST = 4
    const val SHARED_FILE_LIST_RESPONSE = 5
    const val FILE_SEARCH_RESPONSE = 9
    const val USER_INFO_REQUEST = 15
    const val USER_INFO_RESPONSE = 16
    const val FOLDER_CONTENTS_REQUEST = 36
    const val FOLDER_CONTENTS_RESPONSE = 37
    const val TRANSFER_REQUEST = 40
    const val TRANSFER_RESPONSE = 41
    const val QUEUE_UPLOAD = 43
    const val PLACE_IN_QUEUE_RESPONSE = 44
    const val UPLOAD_FAILED = 46
    const val UPLOAD_DENIED = 50
    const val PLACE_IN_QUEUE_REQUEST = 51

    const val DIRECTION_DOWNLOAD = 0
    const val DIRECTION_UPLOAD = 1

    private fun msg(code: Int) = Writer().u32(code)

    private fun Writer.file(f: FileInfo, name: String) = apply {
        u8(1).str(name).u64(f.size).str("").u32(f.attrs.size)
        f.attrs.toSortedMap().forEach { (k, v) -> u32(k).u32(v) }
    }

    private fun Reader.file(): FileInfo? {
        val code = u8(); val name = str(); val size = u64(); str()
        val attrs = HashMap<Int, Int>()
        repeat(u32().toInt().coerceAtMost(64)) { attrs[u32().toInt()] = u32().toInt() }
        return if (code == 0) null else FileInfo(name, size, attrs)
    }

    private fun Reader.files(): List<FileInfo> = List(u32().toInt().coerceAtMost(100_000)) { file() }.filterNotNull()

    private fun Writer.folders(list: List<SharedFolder>) = apply {
        u32(list.size)
        list.forEach { d -> str(d.path).u32(d.files.size); d.files.forEach { file(it, it.basename) } }
    }

    private fun Reader.folders(): List<SharedFolder> = List(u32().toInt().coerceAtMost(100_000)) {
        val path = str()
        SharedFolder(path, files().map { it.copy(path = "$path\\${it.path}") })
    }

    fun fileSearchResponse(user: String, token: Long, files: List<FileInfo>, slotFree: Boolean, speed: Long, queue: Long): ByteArray {
        val body = Writer().str(user).u32(token).u32(files.size)
        files.forEach { body.file(it, it.path) }
        body.bool(slotFree).u32(speed).u32(queue).u32(0).u32(0)
        return msg(FILE_SEARCH_RESPONSE).raw(Zlib.compress(body.toByteArray())).toByteArray()
    }

    fun decodeFileSearchResponse(r: Reader): SearchResult {
        val z = Reader(Zlib.decompress(r.rest()))
        val user = z.str(); val token = z.u32(); val files = z.files()
        val free = z.bool(); val speed = z.u32(); val queue = z.u32()
        var locked = emptyList<FileInfo>()
        if (z.remaining >= 4) z.u32()
        if (z.remaining >= 4) locked = z.files()
        return SearchResult(user, token, files, free, speed, queue, locked)
    }

    fun sharedFileListRequest() = msg(SHARED_FILE_LIST_REQUEST).toByteArray()
    fun sharedFileListResponse(folders: List<SharedFolder>): ByteArray =
        msg(SHARED_FILE_LIST_RESPONSE).raw(Zlib.compress(Writer().folders(folders).u32(0).u32(0).toByteArray())).toByteArray()
    fun decodeSharedFileList(r: Reader): List<SharedFolder> = Reader(Zlib.decompress(r.rest())).folders()

    fun userInfoRequest() = msg(USER_INFO_REQUEST).toByteArray()
    fun userInfoResponse(i: UserInfo) = msg(USER_INFO_RESPONSE).str(i.description).bool(false).u32(i.uploadSlots).u32(i.queueSize).bool(i.slotFree).toByteArray()
    fun decodeUserInfo(r: Reader): UserInfo {
        val desc = r.str(); if (r.bool()) r.bytes()
        return UserInfo(desc, r.u32().toInt(), r.u32(), r.bool())
    }

    fun folderContentsRequest(token: Long, folder: String) = msg(FOLDER_CONTENTS_REQUEST).u32(token).str(folder).toByteArray()
    fun folderContentsResponse(token: Long, folder: String, folders: List<SharedFolder>) =
        msg(FOLDER_CONTENTS_RESPONSE).raw(Zlib.compress(Writer().u32(token).str(folder).folders(folders).toByteArray())).toByteArray()
    data class FolderContents(val token: Long, val folder: String, val folders: List<SharedFolder>)
    fun decodeFolderContents(r: Reader): FolderContents { val z = Reader(Zlib.decompress(r.rest())); return FolderContents(z.u32(), z.str(), z.folders()) }

    data class TransferRequest(val direction: Int, val token: Long, val path: String, val size: Long?)
    fun transferRequest(t: TransferRequest) = msg(TRANSFER_REQUEST).u32(t.direction).u32(t.token).str(t.path)
        .apply { if (t.direction == DIRECTION_UPLOAD) u64(t.size ?: 0) }.toByteArray()
    fun decodeTransferRequest(r: Reader): TransferRequest {
        val dir = r.u32().toInt(); val token = r.u32(); val path = r.str()
        return TransferRequest(dir, token, path, if (dir == DIRECTION_UPLOAD && r.remaining >= 8) r.u64() else null)
    }

    data class TransferResponse(val token: Long, val allowed: Boolean, val reason: String?, val size: Long? = null)
    fun transferResponse(token: Long, allowed: Boolean, reason: String? = null) =
        msg(TRANSFER_RESPONSE).u32(token).bool(allowed).apply { if (!allowed) str(reason ?: "Cancelled") }.toByteArray()
    fun decodeTransferResponse(r: Reader): TransferResponse {
        val token = r.u32(); val ok = r.bool()
        return if (ok) TransferResponse(token, true, null, if (r.remaining >= 8) r.u64() else null) else TransferResponse(token, false, if (r.remaining >= 4) r.str() else null)
    }

    fun queueUpload(path: String) = msg(QUEUE_UPLOAD).str(path).toByteArray()
    fun placeInQueueRequest(path: String) = msg(PLACE_IN_QUEUE_REQUEST).str(path).toByteArray()
    fun placeInQueueResponse(path: String, place: Long) = msg(PLACE_IN_QUEUE_RESPONSE).str(path).u32(place).toByteArray()
    fun uploadFailed(path: String) = msg(UPLOAD_FAILED).str(path).toByteArray()
    fun uploadDenied(path: String, reason: String) = msg(UPLOAD_DENIED).str(path).str(reason).toByteArray()
}

object Distrib {
    const val PING = 0
    const val SEARCH = 3
    const val BRANCH_LEVEL = 4
    const val BRANCH_ROOT = 5
    const val EMBEDDED = 93

    data class Search(val user: String, val token: Long, val query: String)
    fun search(user: String, token: Long, query: String) = Writer().u8(SEARCH).u32(49).str(user).u32(token).str(query).toByteArray()
    fun decodeSearch(r: Reader): Search? { if (r.u32() != 49L) return null; return Search(r.str(), r.u32(), r.str()) }
    fun branchLevel(level: Int) = Writer().u8(BRANCH_LEVEL).u32(level).toByteArray()
    fun branchRoot(user: String) = Writer().u8(BRANCH_ROOT).str(user).toByteArray()
}

/** Reasons from the protocol doc ("Transfer Rejection Reasons"). */
object Reasons {
    const val BANNED = "Banned"
    const val CANCELLED = "Cancelled"
    const val COMPLETE = "Complete"
    const val NOT_SHARED = "File not shared."
    const val READ_ERROR = "File read error."
    const val PENDING_SHUTDOWN = "Pending shutdown."
    const val QUEUED = "Queued"
    const val TOO_MANY_FILES = "Too many files"
}
