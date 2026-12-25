package tv.projectivy.plugin.wallpaperprovider.bokeh

import android.app.Service
import android.content.Intent
import android.util.Log
import tv.projectivy.plugin.wallpaperprovider.api.Event
import tv.projectivy.plugin.wallpaperprovider.api.IWallpaperProviderService
import tv.projectivy.plugin.wallpaperprovider.api.Wallpaper
import tv.projectivy.plugin.wallpaperprovider.api.WallpaperDisplayMode
import tv.projectivy.plugin.wallpaperprovider.api.WallpaperType

class WallpaperProviderService : Service() {
    /** Only started to keep the process awake while the launcher is told about a new loop. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_NOT_STICKY

    override fun onBind(intent: Intent) = object : IWallpaperProviderService.Stub() {
        override fun getWallpapers(event: Event?): List<Wallpaper> {
            if (event !is Event.TimeElapsed) return emptyList()
            val uri = LoopStore.current(this@WallpaperProviderService)?.toString()
                ?: "android.resource://$packageName/raw/default_loop"
            Log.i("Bokeh", "Serving $uri")
            LoopStore.onServed()
            return listOf(Wallpaper(uri, WallpaperType.VIDEO, WallpaperDisplayMode.CROP, title = getString(R.string.plugin_name)))
        }

        override fun getPreferences(): String = Prefs.load(this@WallpaperProviderService).toJson()

        override fun setPreferences(params: String) {
            val config = runCatching { BokehConfig.fromJson(params) }.getOrNull() ?: return
            Prefs.save(this@WallpaperProviderService, config)
            LoopStore.render(this@WallpaperProviderService, config)
        }
    }
}
