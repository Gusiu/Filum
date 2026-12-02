package pl.wspa.filum.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import pl.wspa.filum.scan.ExclusionRules

/** A folder open on the Folders screen. */
data class FolderListing(
    /** Where the folder lies on this phone - to list it and to go up from it. */
    val absolutePath: String,
    /** As the scan writes it: relative to the storage root, empty for the root itself. */
    val path: String,
    /** Folders first, then files; null when the folder could not be read. */
    val items: List<FolderItem>?,
)

/** A folder or a file in the folder being browsed. */
data class FolderItem(
    /** As the scan and the exclusions write it: relative to the storage root. */
    val path: String,
    val name: String,
    val absolutePath: String,
    val isDirectory: Boolean,
    /** What a folder holds, or -1 when it cannot be read. */
    val itemCount: Int,
    /** The size of a file in bytes. */
    val size: Long,
)

/** Whether the scan leaves an item out of the backup, and why. */
enum class Exclusion {
    NONE,

    /** The person excluded the item itself - the one exclusion they can lift here. */
    OWN,

    /** The person excluded a folder the item is in. */
    BY_FOLDER,

    /** Always skipped: inaccessible, or reproducible data such as caches and thumbnails. */
    ALWAYS,
}

/** The exclusions that apply whatever the person chooses. */
private val ALWAYS_SKIPPED = ExclusionRules()

/**
 * Why, if at all, the scan leaves out [path], given the person's exclusions. Their own comes
 * first, so that an exclusion of theirs always shows as theirs and can be lifted.
 */
fun exclusionOf(path: String, isDirectory: Boolean, excluded: Set<String>): Exclusion = when {
    path in excluded -> Exclusion.OWN
    excluded.any { ExclusionRules.covers(it, path) } -> Exclusion.BY_FOLDER
    isDirectory && ALWAYS_SKIPPED.isExcludedDirectory(path) -> Exclusion.ALWAYS
    !isDirectory && ALWAYS_SKIPPED.isExcluded(path) -> Exclusion.ALWAYS
    else -> Exclusion.NONE
}

/** The line under an item's name: what it holds or weighs, and why it is left out, if it is. */
fun detail(item: FolderItem, exclusion: Exclusion): String {
    val content = when {
        !item.isDirectory -> formatBytes(item.size)
        item.itemCount < 0 -> "unavailable"
        item.itemCount == 1 -> "1 item"
        else -> "${item.itemCount} items"
    }
    val reason = when (exclusion) {
        Exclusion.BY_FOLDER -> " - in an excluded folder"
        Exclusion.ALWAYS -> " - always skipped"
        // The suggestions name top-level folders, the only paths without a slash.
        Exclusion.NONE -> if (item.path in ExclusionRules.SUGGESTED_FOR_EXCLUSION) " - often worth skipping" else ""
        Exclusion.OWN -> ""
    }
    return content + reason
}

@Composable
fun FoldersScreen(
    folder: FolderListing?,
    loading: Boolean,
    excluded: List<String>,
    onOpen: (String) -> Unit,
    onUp: () -> Unit,
    onToggle: (String, Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val nestedPath = folder?.path?.takeIf { it.isNotEmpty() }

    // The system back button goes up a level, as in any file browser, and leaves the screen
    // from the top of the storage.
    BackHandler { if (nestedPath == null) onBack() else onUp() }

    val excludedSet = remember(excluded) { excluded.toSet() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 24.dp, top = 24.dp, end = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Folders", style = MaterialTheme.typography.headlineMedium)
            TextButton(onClick = onBack) { Text("Back") }
        }

        if (nestedPath != null) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(nestedPath, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onUp) { Text("Up") }
            }
        }

        if (loading || folder == null) {
            Text("Reading the folder…", style = MaterialTheme.typography.bodyMedium)
        } else {
            // A fresh list for every folder, so that each one opens at its top.
            key(folder.absolutePath) {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (nestedPath == null) overview(excluded, onToggle)

                    val entries = folder.items
                    when {
                        entries == null -> item {
                            Text("This folder could not be read.", style = MaterialTheme.typography.bodyMedium)
                        }

                        entries.isEmpty() -> item {
                            Text("This folder is empty.", style = MaterialTheme.typography.bodyMedium)
                        }

                        else -> items(entries) { entry ->
                            FolderRow(entry, exclusionOf(entry.path, entry.isDirectory, excludedSet), onOpen, onToggle)
                        }
                    }

                    if (nestedPath == null) item { AlwaysSkipped() }
                }
            }
        }
    }
}

/** What the top of the storage shows above its folders: how exclusions work, and the person's own. */
private fun LazyListScope.overview(excluded: List<String>, onToggle: (String, Boolean) -> Unit) {
    item {
        Text(
            "Tap a folder to open it, and tick a folder or a file to leave it out of the backup. " +
                "What is already on the computer stays there; what still waits to be sent is " +
                "left out from now on.",
            style = MaterialTheme.typography.bodyMedium,
        )
    }

    if (excluded.isNotEmpty()) {
        item { Text("Excluded", style = MaterialTheme.typography.titleMedium) }

        items(excluded) { path ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(path, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { onToggle(path, false) }) { Text("Include") }
            }
        }

        item {
            Text(
                "Including something again makes the next sync walk the whole storage to find it, " +
                    "so that sync takes longer.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    item { HorizontalDivider() }
}

@Composable
private fun FolderRow(
    item: FolderItem,
    exclusion: Exclusion,
    onOpen: (String) -> Unit,
    onToggle: (String, Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = exclusion != Exclusion.NONE,
            onCheckedChange = { onToggle(item.path, it) },
            // Only the item's own exclusion changes here: one that comes from a folder changes at
            // that folder, and what is always skipped is not the person's to change.
            enabled = exclusion == Exclusion.NONE || exclusion == Exclusion.OWN,
        )

        val open = if (item.isDirectory) {
            Modifier.clickable(onClickLabel = "Open") { onOpen(item.absolutePath) }
        } else {
            Modifier
        }

        Column(
            Modifier
                .weight(1f)
                .then(open)
                .padding(vertical = 4.dp),
        ) {
            Text(if (item.isDirectory) "${item.name}/" else item.name, style = MaterialTheme.typography.bodyLarge)
            Text(detail(item, exclusion), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun AlwaysSkipped() {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Always skipped", style = MaterialTheme.typography.titleSmall)
            Text(
                "Android/data and Android/obb have been inaccessible to applications since " +
                    "Android 11 and we do not try to work around that. Thumbnails, trash and " +
                    "caches are skipped too - that data is reproducible.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "Android/media stays in the backup: WhatsApp, among others, keeps its files there.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
