package tv.projectivy.plugin.wallpaperprovider.bokeh

import android.app.Activity
import android.os.Bundle
import android.util.Log
import java.io.File
import kotlin.concurrent.thread

/** Debug builds only: encodes short clips with "name:mime:bitrate:cbr:maxQp:grain" settings to compare them.
 * The optional extra "config" is a look in the format of [BokehConfig.toJson]. */
class EncoderTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val specs = intent.getStringExtra("specs").orEmpty().split(",")
        val config = intent.getStringExtra("config")?.let { BokehConfig.fromJson(it) } ?: BokehConfig()
        thread {
            for (spec in specs) runCatching {
                val (name, codec, rate, cbr, qp) = spec.split(":")
                val mime = "video/$codec"
                val quality = LoopEncoder.Quality(mime, rate.toInt(), cbr == "1", qp.toInt(), spec.split(":")[5].toFloat())
                val started = System.currentTimeMillis()
                val file = File(getExternalFilesDir(null), "$name.mp4")
                LoopEncoder.encodeWith(LoopEncoder.hardwareEncoder(mime)!!, quality, config, null, file, 360, 45) {}
                Log.i("BokehTest", "$spec ${file.length()} bytes ${System.currentTimeMillis() - started} ms")
            }.onFailure { Log.e("BokehTest", "$spec failed", it) }
            Log.i("BokehTest", "ALL DONE")
            finish()
        }
    }
}
