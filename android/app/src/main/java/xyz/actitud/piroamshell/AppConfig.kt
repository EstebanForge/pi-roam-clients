package xyz.actitud.piroamshell

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * App configuration, kept in a plain JSON file the user can edit:
 * Android/data/xyz.actitud.piroamshell/files/config.json
 * (app-private files dir when external storage is unavailable).
 */
data class AppConfig(
    val serverUrl: String = "",
    val useEmbeddedTailnet: Boolean = true,
    val localPort: Int = AppConfigStore.DEFAULT_PORT,
    val deviceName: String = "",
)

object AppConfigStore {
    const val FILE_NAME = "config.json"
    const val DEFAULT_PORT = 7832

    fun file(context: Context): File {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        dir.mkdirs()
        return File(dir, FILE_NAME)
    }

    fun ensureTemplate(context: Context) {
        val f = file(context)
        if (!f.exists()) f.writeText(template())
    }

    fun template(): String = """
{
  "_help": {
    "server_url": "Your Pi Roam server's HTTPS URL (tailscale serve address), e.g. https://mybox.tailnet.ts.net:48444",
    "use_embedded_tailnet": "true: the app joins your tailnet itself (no Tailscale VPN app). false: use the phone's Tailscale VPN and load server_url directly.",
    "local_port": "Loopback port for the embedded tunnel. Change only if another app uses this port.",
    "device_name": "Tailscale device name. Empty: pi-roam-<phone model>."
  },
  "server_url": "",
  "use_embedded_tailnet": true,
  "local_port": $DEFAULT_PORT,
  "device_name": ""
}
""".trimIndent() + "\n"

    fun load(context: Context): AppConfig {
        ensureTemplate(context)
        return parse(runCatching { file(context).readText() }.getOrDefault(""))
    }

    fun parse(text: String): AppConfig {
        if (text.isBlank()) return AppConfig()
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return AppConfig()
        val rawUrl = json.optString("server_url", "").trim().trimEnd('/')
        val url = if (rawUrl.isEmpty()) "" else (NavGuard.normalizeServerUrl(rawUrl) ?: rawUrl)
        val embedded = json.optBoolean("use_embedded_tailnet", true)
        val port = json.optInt("local_port", DEFAULT_PORT).let {
            if (it in 1024..65535) it else DEFAULT_PORT
        }
        val device = json.optString("device_name", "").trim()
        return AppConfig(url, embedded, port, device)
    }

    fun save(context: Context, config: AppConfig) {
        val json = JSONObject().apply {
            put("_help", JSONObject().apply {
                put("server_url", "Your Pi Roam server's HTTPS URL (tailscale serve address), e.g. https://mybox.tailnet.ts.net:48444")
                put("use_embedded_tailnet", "true: the app joins your tailnet itself (no Tailscale VPN app). false: use the phone's Tailscale VPN and load server_url directly.")
                put("local_port", "Loopback port for the embedded tunnel. Change only if another app uses this port.")
                put("device_name", "Tailscale device name. Empty: pi-roam-<phone model>.")
            })
            put("server_url", config.serverUrl.trim().trimEnd('/'))
            put("use_embedded_tailnet", config.useEmbeddedTailnet)
            put("local_port", config.localPort)
            put("device_name", config.deviceName.trim())
        }
        file(context).writeText(json.toString(2) + "\n")
    }
}
