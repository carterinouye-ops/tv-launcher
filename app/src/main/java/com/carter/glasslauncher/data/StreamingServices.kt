package com.carter.glasslauncher.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class StreamingService(val app: AppInfo, val provider: Int)

/** Direct subscriptions only; channel add-ons are not assumed to be subscribed. */
object StreamingServices {
    private val providers = linkedMapOf(
        "com.netflix.ninja" to 8, "com.netflix.mediaclient" to 8,
        "com.disney.disneyplus" to 337, "com.hulu.plus" to 15,
        "com.hbo.hbonow" to 1899, "com.wbd.stream" to 1899,
        "com.amazon.firebat" to 9, "com.amazon.avod.thirdpartyclient" to 9,
        "com.amazon.amazonvideo.livingroom" to 9,
        "com.apple.atve.androidtv" to 350, "com.apple.atve.amazon.appletv" to 350,
        "com.cbs.ott" to 531, "com.cbs.ott.firetv" to 531,
        "com.peacocktv.peacockandroid" to 386
    )
    val packages: Set<String> get() = providers.keys

    suspend fun installed(context: Context): List<StreamingService> = withContext(Dispatchers.IO) {
        providers.mapNotNull { (pkg, provider) ->
            runCatching {
                val intent = context.packageManager.getLeanbackLaunchIntentForPackage(pkg)
                    ?: context.packageManager.getLaunchIntentForPackage(pkg) ?: return@runCatching null
                val info = context.packageManager.getApplicationInfo(pkg, 0)
                StreamingService(AppInfo(pkg, pkg, intent.component?.className,
                    info.loadLabel(context.packageManager).toString(), intent), provider)
            }.getOrNull()
        }.distinctBy { it.provider }
    }
}
