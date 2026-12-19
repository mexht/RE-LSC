package com.emi.tuyeasie.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.emi.tuyeasie.BuildConfig
import com.emi.tuyeasie.data.InlineToken
import com.emi.tuyeasie.data.MarkdownBlock
import com.emi.tuyeasie.data.ReleaseNotesMarkdown
import java.util.Locale

private sealed interface StyledMarkdownBlock {
    data class Heading(val level: Int, val text: AnnotatedString) : StyledMarkdownBlock
    data class Bullet(val text: AnnotatedString) : StyledMarkdownBlock
    data class Numbered(val marker: String, val text: AnnotatedString) : StyledMarkdownBlock
    data class Paragraph(val text: AnnotatedString) : StyledMarkdownBlock
    data class CodeBlock(val code: String) : StyledMarkdownBlock
    data object Divider : StyledMarkdownBlock
}

@Composable
fun UpdateDialog(
    state: AppUpdateUiState,
    onDownload: () -> Unit,
    onInstall: () -> Unit,
    onDismiss: () -> Unit
) {
    val release = state.release ?: return
    if (state.dismissed) return
    val downloading = state.phase is UpdatePhase.Downloading

    val onSurface = MaterialTheme.colorScheme.onSurface
    val primary = MaterialTheme.colorScheme.primary
    val codeBackground = MaterialTheme.colorScheme.surfaceContainerHighest

    AlertDialog(
        onDismissRequest = { if (!downloading) onDismiss() },
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Update available")
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "v${BuildConfig.VERSION_NAME} →",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            "v${release.version}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                    release.apkSizeBytes?.let { size ->
                        Text(
                            formatMb(size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                release.notes?.let { notes ->
                    val styledBlocks = remember(notes, onSurface, primary, codeBackground) {
                        ReleaseNotesMarkdown.parseBlocks(notes).map { block ->
                            when (block) {
                                is MarkdownBlock.Heading -> StyledMarkdownBlock.Heading(
                                    block.level,
                                    buildInlineText(block.text, onSurface, primary, codeBackground)
                                )
                                is MarkdownBlock.Bullet -> StyledMarkdownBlock.Bullet(
                                    buildInlineText(block.text, onSurface, primary, codeBackground)
                                )
                                is MarkdownBlock.Numbered -> StyledMarkdownBlock.Numbered(
                                    block.marker,
                                    buildInlineText(block.text, onSurface, primary, codeBackground)
                                )
                                is MarkdownBlock.Paragraph -> StyledMarkdownBlock.Paragraph(
                                    buildInlineText(block.text, onSurface, primary, codeBackground)
                                )
                                is MarkdownBlock.CodeBlock -> StyledMarkdownBlock.CodeBlock(block.code)
                                MarkdownBlock.Divider -> StyledMarkdownBlock.Divider
                            }
                        }
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 280.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(12.dp)
                        ) {
                            MarkdownNotes(styledBlocks)
                        }
                    }
                }
                when (val phase = state.phase) {
                    UpdatePhase.Available -> Unit
                    is UpdatePhase.Downloading -> {
                        val total = phase.totalBytes
                        if (total != null && total > 0L) {
                            val fraction = (phase.downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { fraction },
                                strokeCap = StrokeCap.Round,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                "Downloading… ${formatMb(phase.downloadedBytes)} / ${formatMb(total)} (${(fraction * 100).toInt()}%)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            LinearProgressIndicator(
                                strokeCap = StrokeCap.Round,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                "Downloading… ${formatMb(phase.downloadedBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    is UpdatePhase.ReadyToInstall -> {
                        Text(
                            if (phase.permissionHint) {
                                "Allow RE-LSC to install apps in Android settings, then tap Install."
                            } else {
                                "Download complete. Tap Install if the installer didn't open."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (phase.permissionHint) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                    is UpdatePhase.Failed -> {
                        Text(
                            phase.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (state.phase) {
                UpdatePhase.Available -> Button(onClick = onDownload) { Text("Update") }
                is UpdatePhase.Downloading -> Unit
                is UpdatePhase.ReadyToInstall -> Button(onClick = onInstall) { Text("Install") }
                is UpdatePhase.Failed -> Button(onClick = onDownload) { Text("Retry") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(if (downloading) "Cancel" else "Later")
            }
        }
    )
}

@Composable
private fun MarkdownNotes(blocks: List<StyledMarkdownBlock>) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val codeBackground = MaterialTheme.colorScheme.surfaceContainerHighest

    blocks.forEachIndexed { index, block ->
        when (block) {
            is StyledMarkdownBlock.Heading -> {
                if (index > 0) Spacer(Modifier.height(if (block.level <= 2) 6.dp else 4.dp))
                Text(
                    text = block.text,
                    style = if (block.level <= 2) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = onSurface
                )
            }
            is StyledMarkdownBlock.Bullet -> {
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "•",
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurfaceVariant,
                        modifier = Modifier.width(14.dp)
                    )
                    Text(
                        text = block.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            is StyledMarkdownBlock.Numbered -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = block.marker,
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurfaceVariant
                    )
                    Text(
                        text = block.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            is StyledMarkdownBlock.Paragraph -> {
                if (index > 0) Spacer(Modifier.height(2.dp))
                Text(
                    text = block.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = onSurfaceVariant
                )
            }
            is StyledMarkdownBlock.CodeBlock -> {
                Surface(
                    color = codeBackground,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = block.code,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = onSurface,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }
            StyledMarkdownBlock.Divider -> HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

private fun buildInlineText(
    text: String,
    boldColor: Color,
    linkColor: Color,
    codeBackground: Color
): AnnotatedString = buildAnnotatedString {
    val linkStyles = TextLinkStyles(
        style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
    )
    for (token in ReleaseNotesMarkdown.parseInline(text)) {
        when (token) {
            is InlineToken.Text -> append(token.value)
            is InlineToken.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = boldColor)) {
                append(token.value)
            }
            is InlineToken.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                append(token.value)
            }
            is InlineToken.Code -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    color = boldColor,
                    background = codeBackground
                )
            ) {
                append(" ${token.value} ")
            }
            is InlineToken.Link -> withLink(LinkAnnotation.Url(token.url, linkStyles)) {
                append(token.label)
            }
        }
    }
}

private fun formatMb(bytes: Long): String =
    String.format(Locale.US, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
