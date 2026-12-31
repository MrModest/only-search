package app.onlysearch.imports

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.drawable.Drawable
import android.util.Xml
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import org.xmlpull.v1.XmlPullParser

/** Icon packs in the ADW / Nova format (what Icon Pack Studio exports): installed apps that answer these intents. */
private val PackIntents = listOf("org.adw.launcher.THEMES", "com.novalauncher.THEME", "com.teslacoilsw.launcher.THEME")

/** Installed icon packs as package → name. */
fun iconPacks(context: Context): List<Pair<String, String>> {
    val pm = context.packageManager
    return PackIntents.flatMap { pm.queryIntentActivities(Intent(it), 0) }
        .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
}

/**
 * One icon pack's appfilter.xml: drawables per activity, plus the back / mask / front layers and scale
 * it applies to apps it has no icon for. Read on first use; a malformed file counts up to where it breaks.
 */
class IconPack(context: Context, val pkg: String) {
    private val res: Resources = context.packageManager.getResourcesForApplication(pkg)
    private val density = context.resources.displayMetrics.densityDpi

    private class Filter {
        val icons = mutableMapOf<String, String>()
        var back: String? = null
        var mask: String? = null
        var front: String? = null
        var scale = 1f
    }

    private val filter by lazy {
        Filter().apply {
            readTags("appfilter") { parser ->
                when (parser.name) {
                    "item" -> {
                        // "ComponentInfo{pkg/cls}"; the class may be written relative (".Main").
                        val c = parser.getAttributeValue(null, "component")?.removePrefix("ComponentInfo{")?.removeSuffix("}")
                        val d = parser.getAttributeValue(null, "drawable")
                        val cn = c?.let(ComponentName::unflattenFromString)
                        if (cn != null && d != null) icons.putIfAbsent(cn.flattenToString(), d)
                    }
                    "iconback" -> back = parser.getAttributeValue(null, "img1")
                    "iconmask" -> mask = parser.getAttributeValue(null, "img1")
                    "iconupon" -> front = parser.getAttributeValue(null, "img1")
                    "scale" -> scale = parser.getAttributeValue(null, "factor")?.toFloatOrNull() ?: 1f
                }
            }
        }
    }

    /** Runs [onTag] on every start tag of the pack's [file].xml (a resource or an asset); stops quietly where the file is missing or broken. */
    private fun readTags(file: String, onTag: (XmlPullParser) -> Unit) {
        runCatching {
            val id = res.getIdentifier(file, "xml", pkg)
            val parser: XmlPullParser = if (id != 0) res.getXml(id) else Xml.newPullParser().apply { setInput(res.assets.open("$file.xml"), null) }
            while (parser.next() != XmlPullParser.END_DOCUMENT) if (parser.eventType == XmlPullParser.START_TAG) onTag(parser)
        }
    }

    private fun drawableId(name: String) = res.getIdentifier(name, "drawable", pkg)

    private fun drawable(name: String?): Drawable? {
        val id = name?.let(::drawableId) ?: 0
        return if (id == 0) null else runCatching { res.getDrawableForDensity(id, density, null) }.getOrNull()
    }

    /** The name of the pack's own icon for [component], or null. */
    fun nameFor(component: ComponentName): String? = filter.icons[component.flattenToString()]

    /** Every icon the pack offers, by name: what drawable.xml lists, or what appfilter.xml uses when that's missing. */
    fun names(): List<String> {
        val listed = mutableListOf<String>()
        readTags("drawable") { p -> if (p.name == "item") p.getAttributeValue(null, "drawable")?.let(listed::add) }
        return listed.ifEmpty { filter.icons.values }.distinct().filter { drawableId(it) != 0 }
    }

    /** The icon called [name], or null. Pack icons come shaped, so they're drawn as they are. */
    fun icon(name: String?, size: Int): ImageBitmap? = runCatching { drawable(name)?.toBitmap(size, size)?.asImageBitmap() }.getOrNull()

    /** An app the pack doesn't cover, styled the pack's way (scaled onto its back, cut by its mask); null if it has no back. */
    fun fallback(original: Drawable, size: Int): ImageBitmap? {
        val b = drawable(filter.back) ?: return null
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        b.setBounds(0, 0, size, size); b.draw(c)
        // The app's icon, scaled, with the mask cut out of it (not out of the back).
        val layer = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val lc = Canvas(layer)
        val inner = (size * filter.scale).toInt(); val o = ((size - inner) / 2).toFloat()
        lc.drawBitmap(original.toBitmap(inner, inner), o, o, null)
        drawable(filter.mask)?.let { m -> lc.drawBitmap(m.toBitmap(size, size), 0f, 0f, Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }) }
        c.drawBitmap(layer, 0f, 0f, null)
        drawable(filter.front)?.let { it.setBounds(0, 0, size, size); it.draw(c) }
        return bmp.asImageBitmap()
    }
}
