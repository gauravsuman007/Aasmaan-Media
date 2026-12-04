package aasmaan.player.download

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/**
 * Joined segments into an ordinary MP4, copying the picture and sound as they
 * are. Joined fMP4 cannot be sought at all, and other players prefer MP4.
 */
object Remux {
    /** Null on success, otherwise why not; the joined file is then kept as it is. */
    @OptIn(UnstableApi::class)
    suspend fun toMp4(context: Context, input: Uri, output: File): String? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { waiting ->
            val transformer = Transformer.Builder(context)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (waiting.isActive) waiting.resume(null)
                    }

                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        if (waiting.isActive) waiting.resume(exportException.errorCodeName)
                    }
                })
                .build()
            waiting.invokeOnCancellation { Handler(Looper.getMainLooper()).post { transformer.cancel() } }
            try {
                transformer.start(MediaItem.fromUri(input), output.absolutePath)
            } catch (e: Exception) {
                if (waiting.isActive) waiting.resume(e.message ?: "could not convert")
            }
        }
    }
}
