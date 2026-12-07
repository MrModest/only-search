package app.onlysearch

import android.app.Activity
import android.content.Context
import android.content.pm.LauncherApps
import android.os.Bundle
import androidx.core.content.edit

/**
 * Handles CONFIRM_PIN_SHORTCUT ("Add to Home screen" / "Install" in Chrome and other apps). Without it the system
 * reports pinning as unsupported for this launcher and Chrome hides those menu items. The caller already asked the user,
 * so we accept straight away and queue the shortcut; [Apps.addPendingPins] puts it on home when the launcher resumes.
 */
class PinShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val req = getSystemService(LauncherApps::class.java).getPinItemRequest(intent)
        val info = req?.shortcutInfo
        if (req != null && req.isValid && info != null && req.accept()) {
            val key = "s:${info.userHandle.hashCode()}:${info.`package`}/${info.id}"
            val sp = getSharedPreferences("launcher", Context.MODE_PRIVATE)
            sp.edit { putString("pendingPins", listOfNotNull(sp.getString("pendingPins", null), key).joinToString("\n")) }
        }
        finish()
    }
}
