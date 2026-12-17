package com.music.spotui.ui.components

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.myspoti.engine.R
import com.music.spotui.data.entity.Lyrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The lyrics share sheet of both looks: the picked lines rendered as a 9:16 story card,
 * shared straight to Instagram's Story composer (or any app through the system chooser),
 * the lines as text as before.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LyricsShareSheet(
    lyrics: Lyrics,
    range: IntRange,
    title: String,
    artist: String,
    coverUri: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lines = remember(lyrics, range) {
        range.mapNotNull { lyrics.lines.getOrNull(it)?.text?.trim() }
            .filter { it.isNotEmpty() && it != "♪" }
            .take(6)
    }
    var style by remember { mutableStateOf(0) }
    var fontScale by remember { mutableStateOf(1f) }
    var ink by remember { mutableStateOf(0) }
    var file by remember { mutableStateOf<File?>(null) }
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(lines, title, artist, coverUri, style, fontScale, ink) {
        file = null
        image = null
        failed = false
        val f = ShareCard.lyricCard(context, lines, title, artist, coverUri, style, fontScale, ink)
        file = f
        failed = f == null
        image = f?.let {
            withContext(Dispatchers.IO) {
                android.graphics.BitmapFactory.decodeFile(it.path)?.asImageBitmap()
            }
        }
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
        ) {
            Text(stringResource(R.string.lyrics_share_card), fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(R.string.lyrics_card_style_cover, R.string.lyrics_card_style_light, R.string.lyrics_card_style_gradient, R.string.lyrics_card_style_black)
                    .forEachIndexed { i, label ->
                        androidx.compose.material3.FilterChip(
                            selected = style == i,
                            onClick = { style = i },
                            label = { Text(stringResource(label), maxLines = 1) },
                        )
                    }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0.85f to R.string.lyrics_size_small, 1f to R.string.lyrics_size_medium, 1.2f to R.string.lyrics_size_large)
                    .forEach { (v, label) ->
                        androidx.compose.material3.FilterChip(selected = fontScale == v, onClick = { fontScale = v }, label = { Text(stringResource(label), maxLines = 1) })
                    }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to R.string.lyrics_color_white, 1 to R.string.lyrics_color_black, 2 to R.string.lyrics_color_green)
                    .forEach { (v, label) ->
                        androidx.compose.material3.FilterChip(selected = ink == v, onClick = { ink = v }, label = { Text(stringResource(label), maxLines = 1) })
                    }
            }
            Spacer(Modifier.height(14.dp))
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .width(200.dp)
                    .height(356.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black),
            ) {
                when {
                    image != null -> Image(
                        bitmap = image!!,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                    failed -> Text(stringResource(R.string.lyrics_share_card_failed), color = Color.White, fontSize = 13.sp)
                    else -> CircularProgressIndicator(color = Color.White)
                }
            }
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    enabled = file != null,
                    onClick = {
                        val f = file ?: return@Button
                        if (ShareCard.shareToInstagramStory(context, f)) onDismiss()
                        else {
                            // No Instagram (or it refused): the system chooser still sends the card.
                            ShareCard.shareImage(context, f, context.getString(R.string.lyrics_share))
                            onDismiss()
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text(stringResource(R.string.lyrics_share_story), maxLines = 1) }
                OutlinedButton(
                    enabled = file != null,
                    onClick = {
                        val f = file ?: return@OutlinedButton
                        ShareCard.shareImage(context, f, context.getString(R.string.lyrics_share))
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f),
                ) { Text(stringResource(R.string.lyrics_share_image), maxLines = 1) }
            }
            TextButton(onClick = {
                shareLyricLines(context, lyrics, range, title, artist)
                onDismiss()
            }) { Text(stringResource(R.string.lyrics_share_text)) }
        }
    }
}
