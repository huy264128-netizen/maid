package top.aaa000111.maid.chat

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.aaa000111.maid.R
import java.io.File

@Composable
internal fun FileMessageCard(
    item: ChatItem.FileCardItem,
    attachmentLookup: Map<String, SessionAttachment> = emptyMap(),
    onImageClick: (String) -> Unit = {},
    onOpenFile: (attachmentId: String?, fileName: String, uri: String, fallbackUri: String) -> Unit = { _, _, _, _ -> },
) {
    val matched = item.attachmentId.takeIf { it.isNotBlank() }?.let { attachmentLookup[it] }
        ?: attachmentLookup[item.uri]
    val effectiveUri = matched?.uri ?: item.uri
    val effectiveFallbackUri = matched?.originalUri ?: item.uri
    val effectiveFileName = item.fileName.trim().ifEmpty {
        matched?.normalizedFileName ?: formatAttachmentUriLabel(effectiveUri)
    }
    val effectiveDescription = item.description.trim().ifEmpty {
        matched?.normalizedDescription.orEmpty()
    }
    val effectiveId = item.attachmentId.trim().ifEmpty { matched?.id.orEmpty() }
    val isImageCard = item.isImage || (matched?.isImage == true)
    val thumbnail = if (isImageCard) {
        rememberUriThumbnail(
            uri = effectiveUri,
            fallbackUri = effectiveFallbackUri,
            maxDimension = 240,
        )
    } else {
        null
    }

    val openAction: () -> Unit = {
        onOpenFile(
            effectiveId.takeIf { it.isNotEmpty() },
            effectiveFileName,
            effectiveUri,
            effectiveFallbackUri,
        )
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 2.dp,
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                if (isImageCard && thumbnail != null) {
                    onImageClick(effectiveUri)
                } else {
                    openAction()
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (isImageCard && thumbnail != null) {
                Image(
                    bitmap = thumbnail,
                    contentDescription = effectiveFileName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onImageClick(effectiveUri) },
                )
            } else {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(48.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(
                                if (isImageCard) R.drawable.ic_image else R.drawable.ic_attach_file,
                            ),
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = effectiveFileName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (effectiveId.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ) {
                            Text(
                                text = effectiveId,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                if (effectiveDescription.isNotBlank() && effectiveDescription != effectiveFileName) {
                    Text(
                        text = effectiveDescription,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        text = stringResource(
                            if (isImageCard) R.string.chat_file_card_image_label else R.string.chat_file_card_label,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            FilledTonalButton(
                onClick = openAction,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            ) {
                Text(
                    text = stringResource(R.string.chat_file_card_open),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
internal fun MessageAttachmentsSection(
    imageUris: List<String>,
    fileUris: List<String>,
    attachmentLookup: Map<String, SessionAttachment> = emptyMap(),
    onImageClick: (String) -> Unit = {},
    onFileClick: (attachmentId: String?, fileName: String, uri: String, fallbackUri: String) -> Unit = { _, _, _, _ -> },
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (imageUris.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                imageUris.forEach { uri ->
                    val matched = attachmentLookup[uri]
                    val displayUri = matched?.uri ?: uri
                    val thumbnail = rememberUriThumbnail(
                        uri = displayUri,
                        fallbackUri = matched?.originalUri ?: uri,
                        maxDimension = 320,
                    )
                    if (thumbnail != null) {
                        Box(
                            modifier = Modifier
                                .size(88.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onImageClick(uri) },
                        ) {
                            Image(
                                bitmap = thumbnail,
                                contentDescription = matched?.normalizedFileName
                                    ?: formatAttachmentUriLabel(uri),
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                            if (matched != null) {
                                Surface(
                                    shape = RoundedCornerShape(topStart = 8.dp),
                                    color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f),
                                    contentColor = Color.White,
                                    modifier = Modifier.align(Alignment.BottomEnd),
                                ) {
                                    Text(
                                        text = matched.id,
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    } else {
                        AttachmentUriBadge(
                            iconRes = R.drawable.ic_image,
                            prefix = matched?.id ?: stringResource(R.string.chat_attachment_image_label),
                            uri = uri,
                            fileName = matched?.normalizedFileName,
                            onClick = { onImageClick(uri) },
                        )
                    }
                }
            }
        }
        if (fileUris.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                fileUris.forEach { uri ->
                    val matched = attachmentLookup[uri]
                    val resolvedName = matched?.normalizedFileName ?: formatAttachmentUriLabel(uri)
                    AttachmentUriBadge(
                        iconRes = R.drawable.ic_attach_file,
                        prefix = matched?.id ?: stringResource(R.string.chat_attachment_file_label),
                        uri = uri,
                        fileName = resolvedName,
                        onClick = {
                            onFileClick(
                                matched?.id,
                                resolvedName,
                                matched?.uri ?: uri,
                                matched?.originalUri ?: uri,
                            )
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun AttachmentUriBadge(
    iconRes: Int,
    prefix: String,
    uri: String,
    fileName: String? = null,
    onClick: (() -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = if (onClick != null) {
            Modifier.clickable(onClick = onClick)
        } else {
            Modifier
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            val displayLabel = fileName?.takeIf { it.isNotBlank() } ?: formatAttachmentUriLabel(uri)
            val labelText = "$prefix: $displayLabel"
            Text(
                text = labelText,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 200.dp),
            )
        }
    }
}

/**
 * 全屏图片放大预览弹窗，支持：
 * - 双指捏合缩放（0.5x ～ 5.0x）；
 * - 单指/双指拖拽平移；
 * - 旋转或双击快速在 1.0x 与 2.5x 之间切换/重置；
 * - 顶部状态栏显示图片 ID/描述与一键重置/关闭按钮。
 */
@Composable
fun ZoomableImageViewerDialog(
    uri: String,
    fallbackUri: String = uri,
    title: String = "",
    onDismiss: () -> Unit,
) {
    val bitmap = rememberUriThumbnail(
        uri = uri,
        fallbackUri = fallbackUri,
        maxDimension = 2048,
    )
    var scale by remember(uri) { mutableFloatStateOf(1f) }
    var offset by remember(uri) { mutableStateOf(Offset.Zero) }
    var rotation by remember(uri) { mutableFloatStateOf(0f) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.92f)),
        ) {
            if (bitmap != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(uri) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (scale > 1.05f || offset != Offset.Zero || rotation != 0f) {
                                        scale = 1f
                                        offset = Offset.Zero
                                        rotation = 0f
                                    } else {
                                        scale = 2.5f
                                    }
                                },
                            )
                        }
                        .pointerInput(uri) {
                            detectTransformGestures { _, pan, zoom, gestureRotate ->
                                val nextScale = (scale * zoom).coerceIn(0.5f, 5f)
                                scale = nextScale
                                offset += pan
                                if (kotlin.math.abs(gestureRotate) > 1.5f) {
                                    rotation = (rotation + gestureRotate) % 360f
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                                rotationZ = rotation
                            },
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_image),
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.75f),
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        text = stringResource(R.string.chat_image_viewer_load_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = uri,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.7f),
                        textAlign = TextAlign.Center,
                    )
                }
            }

            // 顶部信息与操作栏
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .align(Alignment.TopCenter),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = title.ifBlank { stringResource(R.string.chat_attachment_image_label) },
                    style = MaterialTheme.typography.titleSmall,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (scale != 1f || offset != Offset.Zero || rotation != 0f) {
                        TextButton(
                            onClick = {
                                scale = 1f
                                offset = Offset.Zero
                                rotation = 0f
                            },
                        ) {
                            Text(
                                text = stringResource(R.string.chat_image_viewer_reset),
                                color = Color.White,
                            )
                        }
                    }

                    Surface(
                        shape = CircleShape,
                        color = Color.White.copy(alpha = 0.18f),
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                painter = painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.chat_image_viewer_close),
                                tint = Color.White,
                            )
                        }
                    }
                }
            }

            // 底部手势提示栏
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color.Black.copy(alpha = 0.55f),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 28.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.chat_image_viewer_gesture_hint,
                        (scale * 100).toInt(),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.85f),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
internal fun rememberUriThumbnail(
    uri: String,
    fallbackUri: String = uri,
    maxDimension: Int = 320,
): ImageBitmap? {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(
        initialValue = null,
        key1 = uri,
        key2 = fallbackUri,
        key3 = maxDimension,
    ) {
        value = withContext(Dispatchers.IO) {
            val candidates = listOf(uri.trim(), fallbackUri.trim())
                .filter { it.isNotEmpty() }
                .distinct()
            var decoded: ImageBitmap? = null
            for (candidate in candidates) {
                val attempt = runCatching {
                    val parsed = Uri.parse(candidate)
                    val bytes = when {
                        candidate.startsWith("content://", ignoreCase = true) ->
                            context.contentResolver.openInputStream(parsed)?.use { it.readBytes() }
                        candidate.startsWith("file:", ignoreCase = true) || candidate.startsWith("/") -> {
                            val file = if (candidate.startsWith("file:", ignoreCase = true)) {
                                File(parsed.path ?: return@runCatching null)
                            } else {
                                File(candidate)
                            }
                            if (file.exists() && file.canRead()) file.readBytes() else null
                        }
                        else -> null
                    } ?: return@runCatching null

                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    val maxEdge = maxOf(bounds.outWidth, bounds.outHeight)
                    val sample = if (maxEdge > maxDimension) {
                        (maxEdge / maxDimension).coerceAtLeast(1)
                    } else {
                        1
                    }
                    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)?.asImageBitmap()
                }.getOrNull()
                if (attempt != null) {
                    decoded = attempt
                    break
                }
            }
            decoded
        }
    }
    return bitmap
}
