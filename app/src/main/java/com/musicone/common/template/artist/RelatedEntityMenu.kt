package com.musicone

import com.musicone.sourceintegration.sourceReference

import androidx.compose.material3.MaterialTheme

import androidx.compose.animation.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.*

@Composable
internal fun RelatedEntityMenu(
    menu: MainSourcePlaylistSongMenuState,
    choosingArtist: Boolean = menu.choosingArtist,
    artworkVisible: Boolean = true,
) {
    val navigation = LocalEntityNavigation.current ?: return
    val track = menu.track ?: return
    if (choosingArtist) {
        SongMenuRow("返回", !menu.busy) { menu.back() }
        track.artistRefs.forEach { artist ->
            ArtistMenuRow(artist.name, artist.id, artist.name, menu, !menu.busy, artworkVisible) {
                navigation.open(EntityTarget.Artist(MainSourceArtist(artist.id, artist.name,
                    null, source = track.source, reference = artist.sourceReference())), menu, "menu:${menu.track?.id}:${artist.id}")
            }
        }
    } else {
        ArtistMenuRow("查看歌手", track.artistRefs.singleOrNull()?.id,
            track.artistRefs.singleOrNull()?.name.orEmpty(), menu,
            !menu.busy && track.artistRefs.isNotEmpty(), artworkVisible) {
            if (track.artistRefs.size == 1) {
                val artist = track.artistRefs.first()
                navigation.open(EntityTarget.Artist(MainSourceArtist(artist.id, artist.name,
                    null, source = track.source, reference = artist.sourceReference())), menu, "menu:${menu.track?.id}:${artist.id}")
            } else menu.choosingArtist = true
        }
        val album = track.relatedAlbum()
        AnimatedVisibility(album != null,
            enter = fadeIn(musicMotion(240)) + slideInVertically(musicMotion(280)) { it / 4 } + expandVertically(musicMotion(280)),
            exit = fadeOut(musicMotion(180)) + slideOutVertically(musicMotion(240)) { -it / 4 } + shrinkVertically(musicMotion(240))) {
            SongMenuRow("查看专辑", !menu.busy && album != null) {
                album?.let { navigation.open(EntityTarget.Album(it), menu) }
            }
        }
    }
}

@Composable
private fun ArtistMenuRow(
    label: String,
    mid: String?,
    artistName: String,
    menu: MainSourcePlaylistSongMenuState,
    enabled: Boolean,
    artworkVisible: Boolean,
    click: () -> Unit,
) {
    // 与 SongMenuRow 同规格：高约 44dp、按下瞬时高亮、无涟漪（头像 32dp + 上下 padding 6 = 44）。
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val dark = MaterialTheme.colorScheme.surface.luminance() < .5f
    val highlight = if (dark) Color(0x40CCCCCC) else Color(0x66BCBCBC)
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp)
        .background(if (pressed) highlight else Color.Transparent, RoundedCornerShape(16.dp))
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = click)
        .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (mid != null) MenuArtistArtwork(mid, "menu:${menu.track?.id}:$mid", artistName.take(1), artworkVisible)
        Text(label, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .38f),
            fontSize = 15.sp, lineHeight = 20.sp)
    }
}
