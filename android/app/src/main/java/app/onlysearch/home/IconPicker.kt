package app.onlysearch.home

import app.onlysearch.App
import app.onlysearch.Apps
import app.onlysearch.ChipLine
import app.onlysearch.Dim
import app.onlysearch.Fg
import app.onlysearch.Field
import app.onlysearch.FieldBg
import app.onlysearch.Ic
import app.onlysearch.IconArt
import app.onlysearch.Label
import app.onlysearch.Muted
import app.onlysearch.imports.IconPack
import app.onlysearch.imports.iconPacks
import app.onlysearch.squareIcon
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** An installed icon pack: its launcher icon, and its own icon for the app being edited, if it has one. */
private class PackEntry(val name: String, val pack: IconPack, val logo: IconArt?, val match: Pair<String, IconArt>?)

private fun choiceOf(pack: IconPack, drawable: String) = "pack:${pack.pkg}/$drawable"

/**
 * Where a custom icon comes from: the app itself, the icon each pack has for it, an image, or anything else in a pack.
 * [onPick] gets the choice as Apps.setIcon saves it.
 */
@Composable
internal fun IconPicker(apps: Apps, app: App, modifier: Modifier, onStepBack: ((() -> Unit)?) -> Unit, onClose: () -> Unit, onPick: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val px = with(LocalDensity.current) { 48.dp.roundToPx() }
    var open by remember { mutableStateOf<PackEntry?>(null) }
    DisposableEffect(open) {
        onStepBack { if (open != null) open = null else onClose() }
        onDispose { onStepBack(null) }
    }
    val own by produceState<IconArt?>(null) { value = apps.iconArt(app, "app") }
    // One by one, so a big pack doesn't hold up the others.
    val packs by produceState(emptyList<PackEntry>()) {
        withContext(Dispatchers.IO) { iconPacks(context) }.forEach { (pkg, name) ->
            val entry = withContext(Dispatchers.IO) {
                runCatching {
                    val pack = IconPack(context, pkg)
                    val match = pack.nameFor(app.component)
                    PackEntry(name, pack, runCatching { IconArt(squareIcon(context.packageManager.getApplicationIcon(pkg), px), null, false) }.getOrNull(),
                        pack.icon(match, px)?.let { match!! to IconArt(it, null, true) })
                }.getOrNull()
            }
            if (entry != null) value += entry
        }
    }
    DisposableEffect(Unit) { onDispose { apps.pickingImage = false } }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        apps.pickingImage = false
        if (uri != null) scope.launch {
            runCatching { apps.imageChoice(uri) }.onSuccess(onPick)
                .onFailure { Toast.makeText(context, "Can't use this image", Toast.LENGTH_SHORT).show() }
        }
    }
    open?.let { return PackIcons(it, px, modifier, onPick) }
    EditorCard(modifier) {
        Text("Choose an icon", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Label("Common")
            LazyRow(Modifier.offset(x = (-4).dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                item { IconButton(own, "App's own icon") { onPick("app") } }
                items(packs.filter { it.match != null }, key = { it.pack.pkg }) { e ->
                    val (drawable, art) = e.match!!
                    IconButton(art, "Icon from ${e.name}") { onPick(choiceOf(e.pack, drawable)) }
                }
            }
        }
        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                SourceRow("Gallery", { Icon(EIc.wallpaper, null, tint = Fg, modifier = Modifier.size(22.dp)) }) {
                    apps.pickingImage = true
                    runCatching { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }.onFailure {
                        apps.pickingImage = false
                        Toast.makeText(context, "No image picker available", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            items(packs, key = { it.pack.pkg }) { e -> SourceRow(e.name, { IconImage(e.logo, null, 32.dp) }) { open = e } }
        }
    }
}

@Composable
private fun SourceRow(name: String, icon: @Composable () -> Unit, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(14.dp)).background(FieldBg).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) { icon() }
        Text(name, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}

/** Only tappable once its icon is there: one that can't be drawn can't be picked. */
@Composable
private fun IconButton(art: IconArt?, label: String, onClick: () -> Unit) {
    Box(Modifier.clip(RoundedCornerShape(12.dp)).clickable(enabled = art != null, role = Role.Button, onClick = onClick).padding(4.dp)
        .semantics { contentDescription = label }) { IconImage(art, null, 48.dp) }
}

/** All icons of one pack, decoded as they scroll into view. */
@Composable
private fun PackIcons(entry: PackEntry, px: Int, modifier: Modifier, onPick: (String) -> Unit) {
    val names by produceState<List<String>?>(null, entry) { value = withContext(Dispatchers.IO) { entry.pack.names() } }
    var filter by remember { mutableStateOf("") }
    val shown = remember(names, filter) { names.orEmpty().filter { it.replace('_', ' ').contains(filter.trim().replace('_', ' '), true) } }
    EditorCard(modifier.fillMaxHeight(0.8f)) {
        Text(entry.name, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(
            Modifier.fillMaxWidth().height(46.dp).clip(RoundedCornerShape(14.dp)).background(FieldBg).border(1.dp, ChipLine, RoundedCornerShape(14.dp)).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Ic.search, null, tint = Muted, modifier = Modifier.size(18.dp))
            Field(filter, { filter = it }, "Search icons", Modifier.weight(1f), autoFocus = false, fontSize = 15) {}
        }
        if (names != null && shown.isEmpty()) Text("No icons found", color = Dim, fontSize = 13.sp)
        LazyVerticalGrid(GridCells.Adaptive(56.dp), Modifier.weight(1f)) {
            items(shown, key = { it }) { name ->
                val art by produceState<IconArt?>(null, name) { value = withContext(Dispatchers.IO) { entry.pack.icon(name, px)?.let { IconArt(it, null, true) } } }
                Box(contentAlignment = Alignment.Center) { IconButton(art, name.replace('_', ' ')) { onPick(choiceOf(entry.pack, name)) } }
            }
        }
    }
}
