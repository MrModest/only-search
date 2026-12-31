package app.onlysearch

import app.onlysearch.imports.IconPack
import app.onlysearch.widgets.Builtins
import app.onlysearch.widgets.cells
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import android.view.View
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import kotlin.math.roundToInt

data class App(val label: String, val component: ComponentName, val user: UserHandle) {
    val key = "${component.flattenToString()}#${user.hashCode()}"
}

/** Where a launch starts on screen, so the app window zooms out of that icon. */
class LaunchSource(private val view: View, val bounds: Rect) {
    fun options(): Bundle =
        ActivityOptions.makeScaleUpAnimation(view, bounds.left, bounds.top, bounds.width(), bounds.height()).toBundle()
}

/** Something on a home page grid: an app key, "w:<id>" for a widget, or "b:<kind>:<n>" for a built-in widget. Position and size are in cells. */
data class Cell(val key: String, val x: Int, val y: Int, val w: Int = 1, val h: Int = 1) {
    val widgetId get() = if (key.startsWith("w:")) key.substring(2).toIntOrNull() else null
    val builtin get() = if (key.startsWith("b:")) key.split(":")[1] else null
    val isWidget get() = widgetId != null || builtin != null
}

/** One home screen page. [id] only lives in memory, so moved pages keep their composables. */
data class HomePage(val items: List<Cell> = emptyList(), val id: Long = nextPageId++)
private var nextPageId = 0L

/** A home folder ("f:<n>" on the grid): a name and its app keys, in order. */
data class Folder(val name: String, val apps: List<String>)

/** A drawer tab: a named set of app keys. */
data class AppGroup(val name: String, val apps: List<String>)

/** A rendered app icon. [mono] is the monochrome layer for themed icons; [packed] ones are already shaped, so they aren't clipped. */
class IconArt(val icon: ImageBitmap, val mono: ImageBitmap?, val packed: Boolean)

/** A custom icon, saved as "icon:<app key>": "app", "pack:<package>/<drawable>" or "img:<base64 PNG>". */
// ponytail: images sit in the prefs (about 100 KB each at worst) so backups carry them; move them to files if many custom images slow prefs down.
internal sealed interface IconChoice {
    /** The app's own icon, even while an icon pack is on. */
    data object Own : IconChoice
    data class Pack(val pkg: String, val drawable: String) : IconChoice
    class Image(val png: ByteArray) : IconChoice
}

private val PackChoice = Regex("""pack:([\w.]+)/([\w.]+)""")

/** Null for no choice, or one that can't be read: both mean the default icon. */
internal fun parseIcon(value: String?): IconChoice? = when {
    value == "app" -> IconChoice.Own
    value?.startsWith("img:") == true ->
        runCatching { Base64.getDecoder().decode(value.substring(4)) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(IconChoice::Image)
    else -> value?.let(PackChoice::matchEntire)?.destructured?.let { (pkg, drawable) -> IconChoice.Pack(pkg, drawable) }
}

data class Shortcut(val label: String, val app: App, val info: ShortcutInfo)

/** Installed apps, icons, and the user's pins / launch counts. All state is Compose-observable. */
internal fun parsePages(json: String): List<HomePage> {
    val arr = JSONArray(json)
    return (0 until arr.length()).map { i ->
        val items = arr.getJSONObject(i).getJSONArray("items")
        HomePage((0 until items.length()).map { j ->
            items.getJSONObject(j).run { Cell(getString("k"), getInt("x"), getInt("y"), getInt("w"), getInt("h")) }
        })
    }.ifEmpty { listOf(HomePage()) }
}

internal fun parseGroups(json: String): List<AppGroup> {
    val arr = JSONArray(json)
    return (0 until arr.length()).map { i ->
        arr.getJSONObject(i).run { val a = getJSONArray("apps"); AppGroup(getString("name"), (0 until a.length()).map(a::getString)) }
    }
}

internal fun parseFolders(json: String): Map<String, Folder> {
    val o = JSONObject(json)
    return o.keys().asSequence().associateWith { k -> val f = o.getJSONObject(k); val a = f.getJSONArray("apps"); Folder(f.getString("name"), (0 until a.length()).map(a::getString)) }
}

class Apps(private val context: Context) {
    private val launcher = context.getSystemService(LauncherApps::class.java)
    private val sp = context.getSharedPreferences("launcher", Context.MODE_PRIVATE)

    val all = mutableStateListOf<App>()
    val icons = mutableStateMapOf<String, ImageBitmap>()
    /** Monochrome layers (Android 13+), white; drawn tinted when themed icons are on. */
    val monoIcons = mutableStateMapOf<String, ImageBitmap>()
    /** Icons that come from the icon pack, already shaped: drawn as they are, not clipped to our icon shape. */
    val packed = mutableStateMapOf<String, Boolean>()
    val pages = mutableStateListOf<HomePage>().apply { addAll(loadPages()) }
    var defaultPage by mutableIntStateOf(sp.getInt("defaultPage", 0).coerceIn(pages.indices))
    /** The page on screen; new pins and widgets land here. */
    var currentPage by mutableIntStateOf(defaultPage)
    val dock = mutableStateListOf<String>().apply { addAll(sp.list("dock")) }
    val history = mutableStateListOf<Pair<String, String>>().apply {
        addAll(sp.list("history").mapNotNull { it.split('\t').takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } })
    }
    val recent = mutableStateListOf<String>().apply { addAll(sp.list("recent")) }
    val hidden = mutableStateListOf<String>().apply { addAll(sp.list("hidden")) }
    /** Apps shown in the drawer and search: everything not hidden. */
    val visible get() = hidden.toSet().let { h -> all.filter { it.key !in h } }
    private val systemLabels = mutableMapOf<String, String>()
    val groups = mutableStateListOf<AppGroup>().apply { addAll(parseGroups(sp.getString("groups", "[]")!!)) }
    val folders = mutableStateMapOf<String, Folder>().apply { putAll(parseFolders(sp.getString("folders", "{}")!!)) }
    private val counts = mutableStateMapOf<String, Int>()
    val loaded = mutableStateOf(false)

    fun byKey(key: String) = all.firstOrNull { it.key == key }

    /** [art]: per app key, the custom icon it was rendered for (null = default) and the result. */
    private class Loaded(val apps: List<Pair<App, LauncherActivityInfo>>, val art: Map<String, Pair<String?, IconArt>>, val labels: Map<String, String>)

    private val scope = MainScope()
    private val iconPx = (56 * context.resources.displayMetrics.density).toInt()

    /** The app's custom icon as saved (see [IconChoice]), or null. */
    fun iconChoice(key: String): String? = sp.getString("icon:$key", null)

    /** [app]'s icon for a custom [choice]; without one, or if it can't be drawn, the icon pack's or the app's own. */
    private fun render(app: App, info: LauncherActivityInfo, choice: String?, packs: MutableMap<String, Result<IconPack>>): IconArt {
        fun pack(pkg: String) = packs.getOrPut(pkg) { runCatching { IconPack(context, pkg) } }.getOrNull()
        val custom = parseIcon(choice)
        when (custom) {
            is IconChoice.Pack -> pack(custom.pkg)?.icon(custom.drawable, iconPx)?.let { return IconArt(it, null, true) }
            is IconChoice.Image -> runCatching { squareImage(ImageDecoder.createSource(ByteBuffer.wrap(custom.png)), iconPx) }.getOrNull()
                ?.let { return IconArt(it.asImageBitmap(), null, false) }
            else -> {}
        }
        if (custom != IconChoice.Own && prefs.iconPack.isNotEmpty()) pack(prefs.iconPack)?.let { p ->
            (p.icon(p.nameFor(app.component), iconPx) ?: runCatching { p.fallback(info.getIcon(0), iconPx) }.getOrNull())?.let { return IconArt(it, null, true) }
        }
        return IconArt(squareIcon(info.getIcon(0), iconPx), monoIcon(info.getIcon(0), iconPx), false)
    }

    /** Null if the app is gone. */
    suspend fun iconArt(app: App, choice: String?): IconArt? = withContext(Dispatchers.Default) {
        launcher.resolveActivity(Intent().setComponent(app.component), app.user)?.let { render(app, it, choice, mutableMapOf()) }
    }

    private fun show(key: String, art: IconArt) {
        icons[key] = art.icon
        if (art.mono != null) monoIcons[key] = art.mono else monoIcons.remove(key)
        if (art.packed) packed[key] = true else packed.remove(key)
    }

    /** Saves a custom icon for the app (see [IconChoice]); null goes back to the default one. */
    fun setIcon(app: App, choice: String?) {
        sp.edit { if (choice == null) remove("icon:${app.key}") else putString("icon:${app.key}", choice) }
        scope.launch { iconArt(app, choice)?.let { if (iconChoice(app.key) == choice) show(app.key, it) } }
    }

    /** A picked image as an icon choice: the middle square, at icon size. Throws if it can't be read. */
    suspend fun imageChoice(uri: Uri): String = withContext(Dispatchers.IO) {
        val png = ByteArrayOutputStream().also { squareImage(ImageDecoder.createSource(context.contentResolver, uri), iconPx).compress(Bitmap.CompressFormat.PNG, 100, it) }
        "img:" + Base64.getEncoder().encodeToString(png.toByteArray())
    }

    /** The system image picker is open for an icon: leaving home for it must not reset what's on screen. */
    var pickingImage = false

    /** [changed]: packages whose icons must be rendered again (updated, replaced). */
    suspend fun load(changed: Set<String> = emptySet()) {
        if (changed.isNotEmpty()) {
            val stale = icons.keys.filter { k -> k.substringBefore('/') in changed || iconChoice(k).let { c -> changed.any { c?.startsWith("pack:$it/") == true } } }
            listOf(icons, monoIcons, packed).forEach { it.keys.removeAll(stale) }
        }
        val r = withContext(Dispatchers.Default) {
            val users = context.getSystemService(UserManager::class.java).userProfiles
            val labels = mutableMapOf<String, String>()
            val apps = users.flatMap { user ->
                launcher.getActivityList(null, user).map { App(it.label.toString(), it.componentName, user) to it }
            }.filter { it.first.component.packageName != context.packageName }
                .map { (app, info) -> labels[app.key] = app.label; app.copy(label = sp.getString("label:${app.key}", null) ?: app.label) to info }
                .sortedBy { it.first.label.lowercase() }
            val packs = mutableMapOf<String, Result<IconPack>>()
            Loaded(apps, apps.filter { it.first.key !in icons }.associate { (app, info) -> iconChoice(app.key).let { app.key to (it to render(app, info, it, packs)) } }, labels)
        }
        val apps = r.apps
        systemLabels.clear(); systemLabels.putAll(r.labels)
        // An icon changed while this ran is setIcon's to show.
        r.art.forEach { (key, a) -> if (iconChoice(key) == a.first) show(key, a.second) }
        val live = apps.map { it.first.key }.toSet()
        listOf(icons, monoIcons, packed).forEach { m -> m.keys.retainAll(live) }
        sp.all.forEach { (k, v) -> if (k.startsWith("count:") && v is Int) counts[k.removePrefix("count:")] = v }
        all.clear(); all.addAll(apps.map { it.first })
        if (dock.isEmpty() && pages.all { it.items.isEmpty() } && !sp.getBoolean("seeded", false)) seedDefaults()
        if (!sp.getBoolean("builtins", false)) migrateBuiltins()
        loaded.value = true
    }

    /** After the icon pack changes. */
    suspend fun reloadIcons() { icons.clear(); monoIcons.clear(); packed.clear(); load() }

    fun count(app: App) = counts[app.key] ?: 0
    fun lastLaunch(app: App) = sp.getLong("last:${app.key}", 0L)

    fun frequent(n: Int) = visible.filter { (counts[it.key] ?: 0) > 0 }.sortedByDescending { counts[it.key] }.take(n)

    /** True between launching an app and coming back home; drives the return animation. */
    var returningFromApp = false

    fun launch(app: App, from: LaunchSource? = null) {
        counts[app.key] = (counts[app.key] ?: 0) + 1
        recent.remove(app.key); recent.add(0, app.key)
        while (recent.size > 5) recent.removeAt(recent.lastIndex)
        sp.edit { putInt("count:${app.key}", counts[app.key]!!); putString("recent", recent.joinToString("\n")); putLong("last:${app.key}", System.currentTimeMillis()) }
        returningFromApp = true
        launcher.startMainActivity(app.component, app.user, from?.bounds, from?.options())
    }

    fun toggle(list: MutableList<String>, name: String, app: App, max: Int) {
        if (!list.remove(app.key) && list.size < max) list.add(app.key)
        sp.edit { putString(name, list.joinToString("\n")) }
    }
    fun onHome(app: App) = pages.any { p -> p.items.any { it.key == app.key } } || folders.values.any { app.key in it.apps }

    /** True if a w×h block fits at (x, y) on [page] without overlapping anything except [ignore]. */
    fun fits(page: Int, x: Int, y: Int, w: Int, h: Int, ignore: String? = null) =
        cellFits(pages[page].items, x, y, w, h, prefs.columns, prefs.rows, ignore)

    /** First free spot for a w×h block; apps fill up from the bottom row, widgets down from the top. */
    fun freeSpot(page: Int, w: Int, h: Int, fromBottom: Boolean) = findSpot(pages[page].items, w, h, prefs.columns, prefs.rows, fromBottom)

    /** Moves [cell]'s item to that spot on [page], from wherever it was. False if the spot isn't free. */
    fun place(page: Int, cell: Cell): Boolean {
        if (!fits(page, cell.x, cell.y, cell.w, cell.h, cell.key)) return false
        dropItem(cell.key)
        pages[page] = pages[page].copy(items = pages[page].items + cell)
        savePages()
        return true
    }

    private fun dropItem(key: String) {
        for (i in pages.indices) if (pages[i].items.any { it.key == key }) pages[i] = pages[i].copy(items = pages[i].items.filter { it.key != key })
    }

    fun removeItem(key: String) { dropItem(key); savePages() }

    /** Unpins the app wherever it is, or pins it to the current page (or the first one with room). */
    fun toggleHome(app: App) {
        if (onHome(app)) return removeItem(app.key)
        addToHome(app.key)
    }

    /** Puts [key] on the current page, or the first one with room. False if every page is full. */
    private fun addToHome(key: String): Boolean {
        for (p in (listOf(currentPage) + pages.indices).filter { it in pages.indices }) {
            val (x, y) = freeSpot(p, AppSpan, AppSpan, fromBottom = true) ?: continue
            return place(p, Cell(key, x, y, AppSpan, AppSpan))
        }
        return false
    }

    /** Puts shortcuts accepted by [PinShortcutActivity] on home; returns how many found no room. */
    fun addPendingPins(): Int {
        val keys = sp.list("pendingPins").distinct()
        if (keys.isEmpty()) return 0
        sp.edit { remove("pendingPins") }
        return keys.count { k -> pages.none { p -> p.items.any { it.key == k } } && !addToHome(k) }
    }

    /** Where the next bound widget goes, if it was dropped on a spot; saved like [app.onlysearch.widgets.Widgets.pending]. */
    var widgetSpot: Pair<Int, Cell>?
        get() = sp.getString("widgetSpot", null)?.split(",")?.map(String::toInt)?.let { it[0] to Cell("", it[1], it[2], it[3], it[4]) }
        set(v) { sp.edit { if (v == null) remove("widgetSpot") else v.let { (p, c) -> putString("widgetSpot", "$p,${c.x},${c.y},${c.w},${c.h}") } } }

    /** Puts a newly bound widget of w×h app cells on the page; false if there's no room for it. */
    fun addWidget(id: Int, w: Int, h: Int): Boolean {
        val spot = widgetSpot.also { widgetSpot = null }
        if (spot != null && place(spot.first, spot.second.copy(key = "w:$id"))) return true
        val p = currentPage.coerceIn(pages.indices)
        val cw = (w * AppSpan).coerceAtMost(prefs.columns); val ch = (h * AppSpan).coerceAtMost(prefs.rows)
        val (x, y) = freeSpot(p, cw, ch, fromBottom = false) ?: return false
        return place(p, Cell("w:$id", x, y, cw, ch))
    }

    /** Adds a built-in widget at [spot] (page, cell), or at the first free spot on the current page. */
    fun addBuiltin(kind: String, spot: Pair<Int, Cell>? = null): Boolean {
        val key = "b:$kind:${System.currentTimeMillis()}"
        if (spot != null) return place(spot.first, spot.second.copy(key = key))
        val (w, h) = Builtins.first { it.kind == kind }.size()
        val p = currentPage.coerceIn(pages.indices)
        val (x, y) = freeSpot(p, w, h, fromBottom = false) ?: return false
        return place(p, Cell(key, x, y, w, h))
    }

    // The clock, next-event line and Today card used to sit above the grid; they become built-in widgets at the top of each page.
    private fun migrateBuiltins() {
        val cols = prefs.columns
        val shifts = pages.indices.map { p ->
            val add = listOfNotNull("clock", "event".takeIf { prefs.nextEvent }, "today".takeIf { prefs.todayCard && p == defaultPage })
                .map { kind -> kind to Builtins.first { it.kind == kind }.size().second }
            var y = 0
            val cells = add.map { (kind, h) -> Cell("b:$kind:$p", 0, y, cols, h).also { y += h } }
            pages[p] = pages[p].copy(items = cells + pages[p].items.map { it.copy(y = it.y + y) })
            y
        }
        prefs.rows = (prefs.rows + shifts.max()).coerceAtMost(MaxRows)
        fitGrid()
        savePages()
        sp.edit { putBoolean("builtins", true) }
    }

    fun pruneWidgets(valid: (Int) -> Boolean) {
        val bad = pages.flatMap { p -> p.items.mapNotNull { it.widgetId }.filterNot(valid) }
        if (bad.isEmpty()) return
        bad.forEach { dropItem("w:$it") }
        savePages()
    }

    /** After the grid shrinks: see [fitPages]. */
    fun fitGrid() {
        val fitted = fitPages(pages.map { it.items }, prefs.columns, prefs.rows)
        if (fitted == pages.map { it.items }) return
        fitted.forEachIndexed { i, items ->
            if (i > pages.lastIndex) pages.add(HomePage(items)) else if (pages[i].items != items) pages[i] = pages[i].copy(items = items)
        }
        savePages()
    }

    fun addPage() { pages.add(HomePage()); savePages() }

    /** Returns the deleted page's widget ids so the caller can release them. */
    fun deletePage(i: Int): List<Int> {
        val gone = pages.removeAt(i)
        if (defaultPage > i || defaultPage == pages.size) defaultPage--
        defaultPage = defaultPage.coerceIn(pages.indices)
        currentPage = currentPage.coerceIn(pages.indices)
        savePages()
        return gone.items.mapNotNull { it.widgetId }
    }

    fun movePage(from: Int, to: Int) {
        val def = pages[defaultPage].id
        pages.add(to, pages.removeAt(from))
        defaultPage = pages.indexOfFirst { it.id == def }
        savePages()
    }

    fun makeDefault(i: Int) { defaultPage = i; savePages() }

    private fun savePages() = syncPins().also { sp.edit {
        putString("pages", JSONArray(pages.map { p ->
            JSONObject().put("items", JSONArray(p.items.map { JSONObject().put("k", it.key).put("x", it.x).put("y", it.y).put("w", it.w).put("h", it.h) }))
        }).toString())
        putInt("defaultPage", defaultPage)
    } }

    // Before pages there was one "home" list (apps sat in the bottom rows) and one "widgets" list (stacked at the top).
    private fun loadPages(): List<HomePage> {
        val json = sp.getString("pages", null) ?: run {
            val cols = prefs.columns / AppSpan; val rows = prefs.rows / AppSpan; val s = AppSpan
            val apps = sp.list("home").take(cols * rows)
            val top = rows - (apps.size + cols - 1) / cols
            val widgets = sp.getString("widgets", "")!!.split(",").mapNotNull { it.toIntOrNull() }
                .take(top / 2).mapIndexed { i, id -> Cell("w:$id", 0, i * 2 * s, cols * s, 2 * s) }
            return listOf(HomePage(widgets + apps.mapIndexed { i, k -> Cell(k, i % cols * s, (top + i / cols) * s, s, s) }))
        }
        return parsePages(json)
    }

    fun toggleDock(app: App) = toggle(dock, "dock", app, prefs.dockSize)

    fun saveDock() = sp.edit { putString("dock", dock.joinToString("\n")) }

    /** Moves an app into the dock at [index] (reordering if it's already there); takes it off the home grid. False if the dock is full. */
    fun dropOnDock(key: String, index: Int): Boolean {
        // Apps past the dock size (after it was made smaller) don't show; drop them rather than keep them invisibly.
        while (dock.size > prefs.dockSize) dock.removeAt(dock.lastIndex)
        if (key !in dock && dock.size >= prefs.dockSize) return false
        dock.remove(key)
        dock.add(index.coerceIn(0, dock.size), key)
        dropItem(key); savePages(); saveDock()
        return true
    }

    /** [place], or for an app dropped on another app: the two swap cells. */
    fun moveTo(page: Int, target: Cell): Boolean {
        if (place(page, target)) return true
        if (target.key.startsWith("w:") || target.key.startsWith("b:")) return false
        val other = pages[page].items.firstOrNull { it.x == target.x && it.y == target.y && it.w == target.w && it.h == target.h && !it.isWidget } ?: return false
        val fromPage = pages.indexOfFirst { p -> p.items.any { it.key == target.key } }
        if (fromPage < 0) return false
        val from = pages[fromPage].items.first { it.key == target.key }
        dropItem(other.key); dropItem(target.key)
        pages[page] = pages[page].copy(items = pages[page].items + target)
        pages[fromPage] = pages[fromPage].copy(items = pages[fromPage].items + other.copy(x = from.x, y = from.y))
        savePages()
        return true
    }

    private fun saveFolders() = sp.edit {
        putString("folders", JSONObject().apply { folders.forEach { (k, f) -> put(k, JSONObject().put("name", f.name).put("apps", JSONArray(f.apps))) } }.toString())
    }

    fun newFolderKey() = "f:${System.currentTimeMillis()}"

    fun saveFolder(key: String, folder: Folder) { folders[key] = folder; saveFolders() }

    fun renameFolder(key: String, name: String) { folders[key]?.let { saveFolder(key, it.copy(name = name)) } }

    /** [app] dropped on [over] (an app or a folder): joins the folder, or both become a new folder in that cell. False if nothing changed. */
    fun dropOnto(page: Int, over: Cell, app: String): Boolean {
        if (over.key == app) return false
        if (over.key.startsWith("f:")) {
            val f = folders[over.key] ?: return false
            saveFolder(over.key, f.copy(apps = f.apps - app + app))
            dropItem(app); if (dock.remove(app)) saveDock()
            savePages(); return true
        }
        val key = newFolderKey()
        saveFolder(key, Folder("Folder", listOf(over.key, app)))
        dropItem(app); dropItem(over.key); if (dock.remove(app)) saveDock()
        pages[page] = pages[page].copy(items = pages[page].items + over.copy(key = key))
        savePages()
        return true
    }

    /** Takes [app] out of a folder. A folder left with one app turns back into that app; an empty one goes away. */
    fun takeFromFolder(key: String, app: String) {
        val f = folders[key] ?: return
        val rest = f.apps - app
        if (rest.size > 1) return saveFolder(key, f.copy(apps = rest))
        folders.remove(key); saveFolders()
        val p = pages.indexOfFirst { pg -> pg.items.any { it.key == key } }
        if (p < 0) return
        val cell = pages[p].items.first { it.key == key }
        pages[p] = pages[p].copy(items = pages[p].items.filter { it.key != key } + listOfNotNull(rest.firstOrNull()?.let { cell.copy(key = it) }))
        savePages()
    }

    fun removeFolder(key: String) { folders.remove(key); saveFolders(); removeItem(key) }

    fun hide(app: App, hide: Boolean) {
        hidden.remove(app.key); if (hide) hidden.add(app.key)
        sp.edit { putString("hidden", hidden.joinToString("\n")) }
    }

    /** Adds the group at [index] (-1 = new) or replaces it. */
    fun saveGroup(index: Int, group: AppGroup) {
        if (index in groups.indices) groups[index] = group else groups.add(group)
        saveGroups()
    }

    fun deleteGroup(index: Int) { groups.removeAt(index); saveGroups() }

    private fun saveGroups() = sp.edit {
        putString("groups", JSONArray(groups.map { JSONObject().put("name", it.name).put("apps", JSONArray(it.apps)) }).toString())
    }

    fun systemLabel(app: App) = systemLabels[app.key] ?: app.label

    /** A custom name for the app; blank goes back to the app's own name. */
    fun rename(app: App, label: String) {
        val name = label.trim().ifEmpty { systemLabel(app) }
        sp.edit { if (name == systemLabel(app)) remove("label:${app.key}") else putString("label:${app.key}", name) }
        val i = all.indexOfFirst { it.key == app.key }
        if (i >= 0) all[i] = all[i].copy(label = name)
        all.sortBy { it.label.lowercase() }
    }

    // Pinned shortcuts live on the grid as "s:<user>:<package>/<id>".
    fun shortcutKey(s: Shortcut) = "s:${s.app.user.hashCode()}:${s.info.`package`}/${s.info.id}"

    private fun parseShortcut(key: String): Triple<Int, String, String>? {
        val (user, rest) = key.removePrefix("s:").split(":", limit = 2).takeIf { it.size == 2 } ?: return null
        val (pkg, id) = rest.split("/", limit = 2).takeIf { it.size == 2 } ?: return null
        return Triple(user.toIntOrNull() ?: return null, pkg, id)
    }

    private val shortcutCache = java.util.Collections.synchronizedMap(mutableMapOf<String, Shortcut?>())

    fun pinnedShortcut(key: String): Shortcut? = shortcutCache.getOrPut(key) {
        val (user, pkg, id) = parseShortcut(key) ?: return null
        val app = all.toList().firstOrNull { it.component.packageName == pkg && it.user.hashCode() == user } ?: return null
        if (!launcher.hasShortcutHostPermission()) return null
        val q = LauncherApps.ShortcutQuery().setPackage(pkg).setShortcutIds(listOf(id)).setQueryFlags(
            LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED
        )
        runCatching { launcher.getShortcuts(q, app.user) }.getOrNull()?.firstOrNull()?.let { Shortcut((it.shortLabel ?: it.longLabel ?: "").toString(), app, it) }
    }

    private var pinned = pages.flatMap { p -> p.items.map { it.key } }.filter { it.startsWith("s:") }.toSet()

    // The system only keeps a shortcut alive while a launcher pins it; pinShortcuts replaces a package's whole set.
    private fun syncPins() {
        val now = pages.flatMap { p -> p.items.map { it.key } }.filter { it.startsWith("s:") }.toSet()
        if (now == pinned) return
        (now + pinned).mapNotNull(::parseShortcut).map { it.first to it.second }.distinct().forEach { (user, pkg) ->
            val handle = all.firstOrNull { it.component.packageName == pkg && it.user.hashCode() == user }?.user ?: return@forEach
            val ids = now.mapNotNull(::parseShortcut).filter { it.first == user && it.second == pkg }.map { it.third }
            runCatching { launcher.pinShortcuts(pkg, ids, handle) }
        }
        pinned = now
    }

    fun remember(expression: String, result: String) {
        history.removeAll { it.first == expression }
        history.add(0, expression to result)
        while (history.size > 20) history.removeAt(history.lastIndex)
        sp.edit { putString("history", history.joinToString("\n") { "${it.first}\t${it.second}" }) }
    }

    fun clearHistory() { history.clear(); sp.edit { remove("history") } }

    fun shortcuts(app: App): List<Shortcut> {
        if (!launcher.hasShortcutHostPermission()) return emptyList()
        val q = LauncherApps.ShortcutQuery().setPackage(app.component.packageName).setQueryFlags(
            LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED
        )
        return runCatching { launcher.getShortcuts(q, app.user).orEmpty() }.getOrDefault(emptyList())
            .map { Shortcut((it.shortLabel ?: it.longLabel ?: "").toString(), app, it) }
    }

    fun launch(s: Shortcut, from: LaunchSource? = null) {
        returningFromApp = true
        launcher.startShortcut(s.info, from?.bounds, from?.options())
    }

    fun shortcutIcon(s: Shortcut): ImageBitmap? = runCatching {
        val size = (40 * context.resources.displayMetrics.density).toInt()
        squareIcon(launcher.getShortcutIconDrawable(s.info, context.resources.displayMetrics.densityDpi)!!, size)
    }.getOrNull()

    fun appInfo(app: App) = launcher.startAppDetailsActivity(app.component, app.user, null, null)

    fun uninstall(app: App) = context.startActivity(
        Intent(Intent.ACTION_DELETE, Uri.fromParts("package", app.component.packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )

    fun homeSettings() = context.startActivity(Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    // Dock gets the default phone, SMS, browser and camera apps on first run.
    private fun seedDefaults() {
        val pm = context.packageManager
        listOf(
            Intent(Intent.ACTION_DIAL),
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")),
            Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")),
            Intent("android.media.action.STILL_IMAGE_CAMERA"),
        ).mapNotNull { pm.resolveActivity(it, 0)?.activityInfo?.packageName }
            .mapNotNull { pkg -> all.firstOrNull { it.component.packageName == pkg && it.user == Process.myUserHandle() } }
            .distinct().forEach { dock.add(it.key) }
        sp.edit { putString("dock", dock.joinToString("\n")); putBoolean("seeded", true) }
    }

    private fun android.content.SharedPreferences.list(name: String) =
        getString(name, "")!!.split("\n").filter { it.isNotEmpty() }
}

/** True if a w×h block fits at (x, y) on a cols×rows grid without overlapping [items] other than [ignore]. */
fun cellFits(items: List<Cell>, x: Int, y: Int, w: Int, h: Int, cols: Int, rows: Int, ignore: String? = null): Boolean {
    if (x < 0 || y < 0 || x + w > cols || y + h > rows) return false
    return items.none { it.key != ignore && x < it.x + it.w && it.x < x + w && y < it.y + it.h && it.y < y + h }
}

/** First free spot for a w×h block; apps fill up from the bottom row, widgets down from the top. */
fun findSpot(items: List<Cell>, w: Int, h: Int, cols: Int, rows: Int, fromBottom: Boolean): Pair<Int, Int>? {
    val ys = (0..rows - h).let { if (fromBottom) it.reversed() else it }
    for (y in ys) for (x in 0..cols - w) if (cellFits(items, x, y, w, h, cols, rows)) return x to y
    return null
}

/** Fits [pages] to a cols×rows grid: items that still fit stay put, oversized ones are clamped, and the rest move to a free spot
 *  on their own page, then any other page, then new pages at the end. Nothing is dropped. */
fun fitPages(pages: List<List<Cell>>, cols: Int, rows: Int): List<List<Cell>> {
    val out = pages.map { mutableListOf<Cell>() }.toMutableList()
    val moving = mutableListOf<Pair<Int, Cell>>()
    pages.forEachIndexed { p, items ->
        items.forEach { c ->
            val s = c.copy(w = c.w.coerceAtMost(cols), h = c.h.coerceAtMost(rows))
            if (s == c && cellFits(out[p], s.x, s.y, s.w, s.h, cols, rows)) out[p] += s else moving += p to s
        }
    }
    for ((home, s) in moving) {
        val fromBottom = s.widgetId == null
        val p = (listOf(home) + out.indices).firstOrNull { findSpot(out[it], s.w, s.h, cols, rows, fromBottom) != null }
            ?: out.size.also { out += mutableListOf<Cell>() }
        val (x, y) = findSpot(out[p], s.w, s.h, cols, rows, fromBottom)!!
        out[p] += s.copy(x = x, y = y)
    }
    return out
}

/** The adaptive icon's monochrome layer, centred like the launcher draws it, or null. */
fun monoIcon(d: Drawable, size: Int): ImageBitmap? {
    if (android.os.Build.VERSION.SDK_INT < 33 || d !is AdaptiveIconDrawable) return null
    val mono = d.monochrome ?: return null
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val inset = size / 4
    mono.setBounds(-inset, -inset, size + inset, size + inset)
    mono.setTint(android.graphics.Color.WHITE)
    mono.draw(Canvas(bmp))
    return bmp.asImageBitmap()
}

/** Renders adaptive icons full-bleed (no system mask) so the UI can clip them to its own near-square shape. */
fun squareIcon(d: Drawable, size: Int): ImageBitmap {
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    if (d is AdaptiveIconDrawable) {
        val inset = size / 4
        listOfNotNull(d.background, d.foreground).forEach { it.setBounds(-inset, -inset, size + inset, size + inset); it.draw(c) }
    } else {
        d.setBounds(0, 0, size, size); d.draw(c)
    }
    return bmp.asImageBitmap()
}

/** The middle square of an image, size × size, decoded no larger than it needs to be. Throws on anything it can't read. */
internal fun squareImage(source: ImageDecoder.Source, size: Int): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
    val w = info.size.width; val h = info.size.height
    // The short side sets the scale, so an extremely long strip would still decode to a huge bitmap.
    require(maxOf(w, h) <= 20L * minOf(w, h)) { "Too long and thin" }
    val scale = size.toFloat() / minOf(w, h)
    val sw = (w * scale).roundToInt().coerceAtLeast(size); val sh = (h * scale).roundToInt().coerceAtLeast(size)
    decoder.setTargetSize(sw, sh)
    decoder.crop = Rect((sw - size) / 2, (sh - size) / 2, (sw + size) / 2, (sh + size) / 2)
    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
}

/** Score for fuzzy app matching; null = no match. Higher is better. Returns the matched range for highlighting. */
fun match(label: String, query: String, fuzzy: Boolean = true): Pair<Int, IntRange?>? {
    val l = label.lowercase(); val q = query.lowercase().trim()
    if (q.isEmpty()) return null
    if (l.startsWith(q)) return 100 to q.indices
    val word = Regex("\\b${Regex.escape(q)}").find(l)
    if (word != null) return 80 to word.range
    val i = l.indexOf(q)
    if (i >= 0) return 60 to (i until i + q.length)
    if (!fuzzy) return null
    var j = 0
    for (ch in l) if (j < q.length && ch == q[j]) j++
    return if (j == q.length && q.length > 1) 30 to null else null
}
