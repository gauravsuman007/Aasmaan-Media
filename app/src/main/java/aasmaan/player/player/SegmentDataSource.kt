package aasmaan.player.player

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.annotation.OptIn
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import aasmaan.player.app
import aasmaan.player.download.HlsDownload
import aasmaan.player.download.LivePlaylist
import java.io.FileInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer

/**
 * `muxhls://<download id>/…`: a streaming download still arriving, as a
 * playlist over its own segments (see [LivePlaylist]). Opening a segment that
 * is not saved yet WAITS for it, which the player shows as buffering; the
 * wait ends when the player cancels the load, as in [GrowingFileDataSource].
 */
@OptIn(UnstableApi::class)
class SegmentDataSource(private val context: Context) : BaseDataSource(false) {
    private var uri: Uri? = null
    private var text: ByteArray? = null
    private var file: ParcelFileDescriptor? = null
    private var stream: FileInputStream? = null
    private var position = 0L
    private var remaining = 0L
    private var opened = false

    private fun folder(id: String): DocumentFile {
        val e = context.app.downloads.get(id) ?: throw IOException("This download was removed")
        return context.app.downloads.dirOf(e) ?: throw IOException("This download's folder is gone")
    }

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        val id = dataSpec.uri.host ?: throw IOException("Bad download address")
        val wanted = LivePlaylist.parse(dataSpec.uri.path.orEmpty()) ?: throw IOException("Bad download address")
        transferInitializing(dataSpec)
        val folder = folder(id)
        var record: DocumentFile? = null
        var from = 0L
        var length = 0L
        while (true) {
            val files = if (record == null) folder.listFiles() else null
            if (files != null) record = files.firstOrNull { it.name?.endsWith(HlsDownload.STATE_SUFFIX) == true }
            val state = record?.let { HlsDownload.readState(context.app, it) }
            if (state != null && state.seconds.isNotEmpty()) {
                if (wanted is LivePlaylist.Request.Playlist) {
                    val bytes = LivePlaylist.text(state.seconds, state.jumps, state.fragmented).toByteArray()
                    text = bytes
                    length = bytes.size.toLong()
                    break
                }
                val range = when (wanted) {
                    is LivePlaylist.Request.Header -> 0L until state.header
                    is LivePlaylist.Request.Segment -> LivePlaylist.range(state.header, state.ends, wanted.index)
                    else -> null
                }
                if (range != null && !range.isEmpty()) {
                    val joined = folder.findFile(record!!.name!!.removeSuffix(".json")) ?: throw IOException("The saved video is gone")
                    val descriptor = context.contentResolver.openFileDescriptor(joined.uri, "r") ?: throw IOException("Cannot open the file")
                    file = descriptor
                    stream = FileInputStream(descriptor.fileDescriptor)
                    from = range.first
                    length = range.last - range.first + 1
                    break
                }
            }
            // A deleted download must not be waited for.
            if (context.app.downloads.get(id) == null) throw IOException("This download was removed")
            pause()
        }
        if (dataSpec.position > length) throw IOException("Past the end")
        position = from + dataSpec.position
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(dataSpec.length, length - dataSpec.position) else length - dataSpec.position
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val want = minOf(length.toLong(), remaining).toInt()
        val playlist = text
        val n = if (playlist != null) {
            playlist.copyInto(buffer, offset, position.toInt(), position.toInt() + want)
            want
        } else {
            stream!!.channel.read(ByteBuffer.wrap(buffer, offset, want), position)
        }
        if (n <= 0) throw IOException("The saved video ended early")
        position += n
        remaining -= n
        bytesTransferred(n)
        return n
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

    override fun close() {
        runCatching { stream?.close() }
        runCatching { file?.close() }
        stream = null
        file = null
        text = null
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
