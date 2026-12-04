package aasmaan.player.player

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.annotation.OptIn
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import aasmaan.player.DownloadState
import aasmaan.player.app
import aasmaan.player.download.DownloadStore
import aasmaan.player.download.LivePlaylist
import aasmaan.player.download.Storage
import java.io.FileInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer

/**
 * `muxdl://<download id>/<part>`: a file that is still being downloaded.
 *
 * The player is told the FINAL length. A read of bytes that are on disk
 * returns at once; a read past them WAITS for the downloader, which the
 * player shows as buffering -- and playback resumes by itself when the bytes
 * arrive, exactly like a web video. The one exception to "front to back" is
 * the index at the end of the file, which the downloader fetches first into a
 * `.tail` file beside it (see Mp4Index).
 *
 * The wait ends when the player cancels the load (it interrupts the thread),
 * so seeking and closing never hang.
 */
@OptIn(UnstableApi::class)
class GrowingFileDataSource(private val context: Context) : BaseDataSource(false) {
    private var uri: Uri? = null
    private var id = ""
    private var index = 0
    private var position = 0L
    private var remaining = 0L
    private var total = 0L

    private var file: DocumentFile? = null
    private var tail: DocumentFile? = null
    private var open: Pair<Uri, ParcelFileDescriptor>? = null
    private var stream: FileInputStream? = null
    private var opened = false

    private fun entry(): DownloadStore.Entry =
        context.app.downloads.get(id) ?: throw IOException("This download was removed")

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        id = dataSpec.uri.host ?: throw IOException("Bad download address")
        index = dataSpec.uri.lastPathSegment?.toIntOrNull() ?: 0
        transferInitializing(dataSpec)
        // The size is known once the downloader has reached this file.
        while (true) {
            val size = entry().meta.parts.getOrNull(index)?.size
            if (size != null && size > 0) {
                total = size
                break
            }
            pause()
        }
        position = dataSpec.position
        if (position > total) throw IOException("Past the end of the file")
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else total - position
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val want = minOf(length.toLong(), remaining).toInt()
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val e = entry()
            val part = e.meta.parts.getOrNull(index) ?: throw IOException("This download changed")
            val main = file ?: find(e, part.filename)?.also { file = it }
            val have = main?.length() ?: 0L

            if (main != null && position < have) {
                val n = readAt(main.uri, position, buffer, offset, minOf(want.toLong(), have - position).toInt())
                if (n > 0) return consumed(n)
            }

            // The prefetched end of the file.
            val tailStart = part.tailStart
            if (tailStart != null && position >= tailStart) {
                val t = tail ?: find(e, part.filename + TAIL_SUFFIX)?.also { tail = it }
                val available = (t?.length() ?: 0L) - (position - tailStart)
                if (t != null && available > 0) {
                    val n = readAt(t.uri, position - tailStart, buffer, offset, minOf(want.toLong(), available).toInt())
                    if (n > 0) return consumed(n)
                }
            }
            if (part.done && main != null && position >= have) return C.RESULT_END_OF_INPUT
            pause()
        }
    }

    private fun consumed(n: Int): Int {
        position += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    private fun find(e: DownloadStore.Entry, name: String): DocumentFile? =
        context.app.downloads.dirOf(e)?.findFile(name)

    private fun readAt(target: Uri, at: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (open?.first != target) {
            closeFile()
            val fd = context.contentResolver.openFileDescriptor(target, "r") ?: throw IOException("Cannot open the file")
            open = target to fd
            stream = FileInputStream(fd.fileDescriptor)
        }
        return stream!!.channel.read(ByteBuffer.wrap(buffer, offset, length), at)
    }

    private fun pause() {
        try {
            Thread.sleep(400)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        }
    }

    override fun getUri(): Uri? = uri

    private fun closeFile() {
        runCatching { stream?.close() }
        runCatching { open?.second?.close() }
        stream = null
        open = null
    }

    override fun close() {
        closeFile()
        file = null
        tail = null
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    companion object {
        const val SCHEME = "muxdl"
        const val TAIL_SUFFIX = ".tail"

        fun uri(id: String, part: Int) = "$SCHEME://$id/$part"
    }

    /** Sends `muxdl:` here and everything else to [other]. */
    class Router(private val context: Context, private val other: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = object : DataSource {
            private val listeners = mutableListOf<androidx.media3.datasource.TransferListener>()
            private var active: DataSource? = null

            override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
                listeners.add(transferListener)
            }

            override fun open(dataSpec: DataSpec): Long {
                val source = when (dataSpec.uri.scheme) {
                    SCHEME -> GrowingFileDataSource(context)
                    LivePlaylist.SCHEME -> SegmentDataSource(context)
                    else -> other.createDataSource()
                }
                listeners.forEach(source::addTransferListener)
                active = source
                return source.open(dataSpec)
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int) = active!!.read(buffer, offset, length)
            override fun getUri(): Uri? = active?.uri
            override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()
            override fun close() {
                active?.close()
                active = null
            }
        }
    }
}
