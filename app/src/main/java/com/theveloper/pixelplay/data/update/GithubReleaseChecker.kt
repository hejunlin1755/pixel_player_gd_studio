package com.theveloper.pixelplay.data.update

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.theveloper.pixelplay.BuildConfig
import com.theveloper.pixelplay.data.preferences.UserPreferencesRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class UpdateOffer(
    val versionCode: Int,
    val versionName: String,
    val downloadUrl: String
)

@Singleton
class GithubReleaseChecker @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val userPreferences: UserPreferencesRepository
) {
    private val _offer = MutableStateFlow<UpdateOffer?>(null)
    val offer = _offer.asStateFlow()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watching = false

    fun watch() {
        if (watching || BuildConfig.BUILD_TYPE == "benchmark") return
        watching = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                appScope.launch { check() }
            }
        })
    }

    fun dismiss(offer: UpdateOffer, dontAskAgain: Boolean) {
        _offer.value = null
        if (!dontAskAgain) return
        appScope.launch {
            userPreferences.setIgnoredUpdateVersionCode(offer.versionCode)
        }
    }

    suspend fun download(offer: UpdateOffer): File = withContext(Dispatchers.IO) {
        val directory = File(context.cacheDir, "updates").apply { mkdirs() }
        val destination = File(directory, "PixelPlayer-update.apk")
        val partial = File(directory, "PixelPlayer-update.apk.part")
        partial.delete()
        val request = Request.Builder()
            .url(offer.downloadUrl)
            .header("User-Agent", "PixelPlayer")
            .build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("下载失败（${response.code}）")
            val body = response.body ?: error("下载失败")
            partial.outputStream().use { output -> body.byteStream().copyTo(output) }
        }
        if (destination.exists()) destination.delete()
        if (!partial.renameTo(destination)) {
            partial.copyTo(destination, overwrite = true)
            partial.delete()
        }
        destination
    }

    fun install(file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private suspend fun check() {
        val found = try {
            withContext(Dispatchers.IO) { fetchOffer() }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        } ?: return
        if (found.versionCode <= BuildConfig.VERSION_CODE) return
        if (found.versionCode == userPreferences.ignoredUpdateVersionCode()) return
        _offer.value = found
    }

    private fun fetchOffer(): UpdateOffer? {
        val request = Request.Builder()
            .url(RELEASES_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "PixelPlayer")
            .build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val releases = JSONArray(response.body?.string().orEmpty())
            val abi = Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" || it == "armeabi-v7a" }
                ?: "arm64-v8a"
            var best: UpdateOffer? = null
            for (index in 0 until releases.length()) {
                val json = releases.optJSONObject(index) ?: continue
                if (json.optBoolean("draft")) continue
                val offer = offerFrom(json, abi) ?: continue
                val current = best
                if (current == null || offer.versionCode > current.versionCode) best = offer
            }
            return best
        }
    }

    private fun offerFrom(json: JSONObject, abi: String): UpdateOffer? {
        val versionCode = VERSION_CODE.find(json.optString("body"))?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        val assets = json.optJSONArray("assets") ?: return null
        var downloadUrl = ""
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val name = asset.optString("name")
            if (name.endsWith(".apk") && name.contains(abi)) {
                downloadUrl = asset.optString("browser_download_url")
                break
            }
        }
        if (downloadUrl.isBlank()) return null
        return UpdateOffer(
            versionCode = versionCode,
            versionName = json.optString("name").ifBlank { json.optString("tag_name") },
            downloadUrl = downloadUrl
        )
    }

    private companion object {
        const val RELEASES_URL =
            "https://api.github.com/repos/hejunlin1755/pixel_player_gd_studio/releases?per_page=10"
        val VERSION_CODE = Regex("""versionCode:\s*(\d+)""")
    }
}
