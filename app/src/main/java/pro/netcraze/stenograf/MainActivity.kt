package pro.netcraze.stenograf

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.regex.Pattern

class MainActivity : ComponentActivity() {
    var sharedUrl by mutableStateOf<String?>(null)
    var sharedUri by mutableStateOf<Uri?>(null)
    var debugFormatId by mutableStateOf<String?>(null)
    var debugFormatRestart by mutableStateOf(false)
    data class DebugLink(val url: String, val title: String, val action: String, val formatId: String, val ext: String)
    var debugLink by mutableStateOf<DebugLink?>(null)
    private var askedNotifications = false

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private fun askNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        val prefs = getSharedPreferences("stenograf", MODE_PRIVATE)
        if (prefs.getBoolean("notifications_asked", false)) return
        prefs.edit().putBoolean("notifications_asked", true).apply()
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun extractUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val m = Pattern.compile("https?://\\S+").matcher(text)
        return if (m.find()) m.group().trim().trimEnd('.', ',', ';', ')') else text.trim().takeIf { it.startsWith("http") }
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (BuildConfig.DEBUG) {
            intent.getStringExtra("debug_format_id")?.let { id ->
                intent.getStringExtra("debug_llm_backend")?.let { AppPrefs.setLlmBackend(this, it) }
                if (intent.hasExtra("debug_llm_mtp")) AppPrefs.setLlmMtp(this, intent.getBooleanExtra("debug_llm_mtp", true))
                if (intent.hasExtra("debug_llm_threads")) AppPrefs.setLlmThreads(this, intent.getIntExtra("debug_llm_threads", 4))
                AppPrefs.setLlmChunkLimit(this, intent.getIntExtra("debug_llm_chunk_limit", 0))
                debugFormatRestart = intent.getBooleanExtra("debug_format_restart", false)
                debugFormatId = id
            }
            intent.getStringExtra("debug_url")?.let { sharedUrl = it }
            intent.getStringExtra("debug_file")?.let { sharedUri = Uri.parse(it) }
            intent.getStringExtra("debug_link_url")?.let { u ->
                debugLink = DebugLink(
                    url = u,
                    title = intent.getStringExtra("debug_link_title") ?: "Проверка ссылки",
                    action = intent.getStringExtra("debug_link_action") ?: "TRANSCRIBE",
                    formatId = intent.getStringExtra("debug_link_format") ?: "bestaudio/best",
                    ext = intent.getStringExtra("debug_link_ext") ?: "m4a",
                )
            }
        }
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val type = intent.type.orEmpty()
                if (type.startsWith("text/")) {
                    extractUrl(intent.getStringExtra(Intent.EXTRA_TEXT))?.let { sharedUrl = it }
                } else {
                    val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
                    }
                    if (uri != null) sharedUri = uri
                }
            }
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return
                if (data.scheme == "content" || data.scheme == "file") sharedUri = data
                else extractUrl(data.toString())?.let { sharedUrl = it }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            handleIntent(intent)
            askNotificationsOnce()
        }
        setContent { StenografTheme { StenografApp(this) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }
}
