package com.music.spotui.ui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.myspoti.engine.R
import com.music.spotui.data.offline.OfflineStatus
import com.music.spotui.data.offline.OfflineStore
import com.music.spotui.ui.theme.AppAccent

/** Under the song's title: queued, downloading with its progress, saved, or failed. */
@Composable
fun DownloadProgressLine(trackId: String, modifier: Modifier = Modifier) {
    if (trackId.isBlank()) return
    when (val status = OfflineStore.statusOf(trackId)) {
        is OfflineStatus.Downloading -> Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = modifier.fillMaxWidth().padding(top = 4.dp),
        ) {
            LinearProgressIndicator(
                progress = { status.progress.coerceIn(0f, 1f) },
                color = AppAccent,
                trackColor = Color.White.copy(alpha = 0.2f),
                modifier = Modifier.width(120.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (status.progress < 0f) stringResource(R.string.download_progress_preparing)
                else stringResource(R.string.download_progress_percent, (status.progress * 100).toInt()),
                color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp,
            )
        }
        OfflineStatus.Done -> Text(
            text = stringResource(R.string.download_progress_done),
            color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp, modifier = modifier.padding(top = 4.dp),
        )
        OfflineStatus.Queued -> Text(
            text = stringResource(R.string.download_progress_queued),
            color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp, modifier = modifier.padding(top = 4.dp),
        )
        OfflineStatus.Failed, OfflineStatus.Unavailable -> Text(
            text = stringResource(R.string.download_progress_failed),
            color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp, modifier = modifier.padding(top = 4.dp),
        )
        null -> {}
    }
}
