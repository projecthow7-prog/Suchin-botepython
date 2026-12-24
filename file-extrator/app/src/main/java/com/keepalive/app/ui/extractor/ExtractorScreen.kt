package com.keepalive.app.ui.extractor

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.keepalive.app.data.entity.ExtractionStatus
import com.keepalive.app.ui.viewmodel.ExtractorUiState
import com.keepalive.app.ui.viewmodel.ExtractorViewModel

@Composable
fun ExtractorScreen(
    uiState: ExtractorUiState,
    viewModel: ExtractorViewModel,
    onRequestAllFilesAccess: () -> Unit,
    onPickSafInputFolder: () -> Unit,
    onPickSafOutputFolder: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedSubTab by remember { mutableIntStateOf(0) }
    val subTabs = listOf("Rules & Browser", "Queue & Logs", "Failures (${uiState.failureEntries.size})")

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        // Watcher Status Header Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (uiState.watcherState.watching) {
                                "Watcher Active (:extractor) • ${uiState.watcherState.activeRuleCount} rule(s)"
                            } else {
                                "Extractor Idle (:extractor)"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Done: ${uiState.watcherState.processedCount} • Skipped: ${uiState.watcherState.skippedCount} • DRM: ${uiState.watcherState.drmCount} • Failed: ${uiState.watcherState.failedCount}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (uiState.watcherState.currentFile.isNotBlank()) {
                            Text(
                                text = "Processing: ${uiState.watcherState.currentFile}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        IconButton(onClick = { viewModel.setWatcherPaused(!uiState.watcherState.paused) }) {
                            Icon(
                                imageVector = if (uiState.watcherState.paused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                contentDescription = if (uiState.watcherState.paused) "Resume Watcher" else "Pause Watcher"
                            )
                        }
                        IconButton(onClick = viewModel::scanAllNow) {
                            Icon(Icons.Default.Refresh, contentDescription = "Scan All Now")
                        }
                    }
                }
            }
        }

        if (!uiState.hasAllFilesAccess) {
            Spacer(modifier = Modifier.height(6.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Security, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Grant All Files Access for instant FileObserver watching, or use SAF folder pickers below.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    TextButton(onClick = onRequestAllFilesAccess) {
                        Text("Grant")
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        TabRow(selectedTabIndex = selectedSubTab) {
            subTabs.forEachIndexed { idx, title ->
                Tab(
                    selected = selectedSubTab == idx,
                    onClick = { selectedSubTab = idx },
                    text = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        when (selectedSubTab) {
            0 -> RulesAndFileBrowserTab(
                uiState = uiState,
                viewModel = viewModel,
                onPickSafInputFolder = onPickSafInputFolder,
                onPickSafOutputFolder = onPickSafOutputFolder
            )
            1 -> LedgerListTab(
                entries = uiState.ledgerEntries,
                onClear = viewModel::clearLedger
            )
            else -> LedgerListTab(
                entries = uiState.failureEntries,
                onClear = viewModel::clearLedger
            )
        }
    }
}

@Composable
private fun RulesAndFileBrowserTab(
    uiState: ExtractorUiState,
    viewModel: ExtractorViewModel,
    onPickSafInputFolder: () -> Unit,
    onPickSafOutputFolder: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Folder Pair Rule Creator
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("New Input -> Output Folder Rule", style = MaterialTheme.typography.titleMedium)

                    OutlinedTextField(
                        value = uiState.draftRuleName,
                        onValueChange = viewModel::setDraftRuleName,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Rule Name (optional)") }
                    )

                    Text(
                        text = "Input: ${uiState.draftInputPath.ifBlank { "(not selected)" }}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "Output: ${uiState.draftOutputPath.ifBlank { "(not selected)" }}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.setDraftInputPath(uiState.currentBrowsePath) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Use Current as Input", maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { viewModel.setDraftOutputPath(uiState.currentBrowsePath) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Use Current as Output", maxLines = 1)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(onClick = onPickSafInputFolder, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("SAF Input", maxLines = 1)
                        }
                        OutlinedButton(onClick = onPickSafOutputFolder, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("SAF Output", maxLines = 1)
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = uiState.draftRecursive,
                            onCheckedChange = viewModel::setDraftRecursive
                        )
                        Text("Mirror subfolders", style = MaterialTheme.typography.bodySmall)
                        Spacer(modifier = Modifier.width(12.dp))
                        Checkbox(
                            checked = uiState.draftOverwrite,
                            onCheckedChange = viewModel::setDraftOverwrite
                        )
                        Text("Overwrite modified", style = MaterialTheme.typography.bodySmall)
                    }

                    Button(
                        onClick = viewModel::saveDraftRule,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Save & Start Watching Rule")
                    }

                    if (uiState.statusMessage.isNotBlank()) {
                        Text(
                            text = uiState.statusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // Configured Rules
        item {
            Text("Configured Folder Rules (${uiState.rules.size})", style = MaterialTheme.typography.titleMedium)
        }

        items(uiState.rules, key = { it.id }) { rule ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(rule.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "In: ${rule.inputPath.ifBlank { rule.inputTreeUri.orEmpty() }}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Out: ${rule.outputPath.ifBlank { rule.outputTreeUri.orEmpty() }}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = { viewModel.scanRuleNow(rule.id) }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Scan Rule")
                    }
                    Switch(
                        checked = rule.enabled,
                        onCheckedChange = { viewModel.toggleRuleEnabled(rule.id, it) }
                    )
                    IconButton(onClick = { viewModel.deleteRule(rule.id) }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete Rule")
                    }
                }
            }
        }

        // Built-In Local File Browser
        item {
            HorizontalDivider()
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Built-In File Browser", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = uiState.currentBrowsePath,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = viewModel::navigateUpDirectory) {
                    Icon(Icons.Default.ArrowUpward, contentDescription = "Parent Directory")
                }
            }
        }

        items(uiState.browserItems, key = { it.path }) { item ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (item.isDirectory) viewModel.browseDirectory(item.path)
                    }
                    .padding(vertical = 6.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (item.isDirectory) Icons.Default.Folder else Icons.Default.Description,
                    contentDescription = null,
                    tint = if (item.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(item.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!item.isDirectory) {
                        Text("${item.sizeBytes} bytes", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun LedgerListTab(
    entries: List<com.keepalive.app.data.entity.ExtractionLedgerEntity>,
    onClear: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Entries (${entries.size})", style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = onClear) {
                Text("Clear Ledger")
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(entries, key = { it.id }) { entry ->
                val statusColor = when (entry.status) {
                    ExtractionStatus.SUCCESS -> Color(0xFF1B873F)
                    ExtractionStatus.SKIPPED -> Color(0xFF6E7781)
                    ExtractionStatus.DRM_PROTECTED -> Color(0xFF9A6700)
                    else -> Color(0xFFCF222E)
                }
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = entry.status + if (entry.ocrUsed) " (OCR)" else "",
                                style = MaterialTheme.typography.labelMedium,
                                color = statusColor,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "${entry.durationMs}ms • ${entry.pageCount}p",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        Text(
                            text = entry.sourcePath,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (entry.outputPath.isNotBlank()) {
                            Text(
                                text = "-> ${entry.outputPath}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!entry.errorMessage.isNullOrBlank()) {
                            Text(
                                text = entry.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        }
    }
}
