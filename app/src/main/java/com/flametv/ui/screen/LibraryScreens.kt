package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.foundation.lazy.TvLazyColumn
import com.flametv.data.database.MediaItemEntity
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.component.PosterCard
import com.flametv.ui.groupedShows
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.TextSecondary

/** Movies / TV Shows library - grouped poster grid, 5 across. */
@Composable
fun LibraryScreen(
    title: String,
    items: List<MediaItemEntity>,
    isShows: Boolean,
    onOpenDetails: (MediaItemEntity) -> Unit
) {
    val display = if (isShows) groupedShows(items.filter { it.isTv }) else items.filter { !it.isTv }
    val rows = display.chunked(6)
    Column(Modifier.fillMaxSize().background(BackgroundBlack)) {
        Text(
            title, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 48.dp, top = 32.dp, bottom = 16.dp)
        )
        if (display.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "Nothing here yet.\nSync your virtual folder from Server Setup.",
                    color = TextSecondary, fontSize = 17.sp, textAlign = TextAlign.Center
                )
            }
        } else {
            TvLazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 48.dp, bottom = 40.dp),
                verticalArrangement = Arrangement.spacedBy(28.dp)
            ) {
                items(rows, key = { row -> "row-${row.firstOrNull()?.showKey}-${row.size}-${row.hashCode()}" }) { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        row.forEach { item ->
                            PosterCard(item = item, onClick = { onOpenDetails(item) })
                        }
                    }
                }
            }
        }
    }
}

/** D-pad friendly search (TV on-screen keyboard appears when the field is focused). */
@Composable
fun SearchScreen(
    viewModel: LibraryViewModel,
    onOpenDetails: (MediaItemEntity) -> Unit
) {
    val all by viewModel.allItems.collectAsState()
    var query by remember { mutableStateOf("") }
    val results = remember(query, all) {
        if (query.isBlank()) all
        else all.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.fileName.contains(query, ignoreCase = true) ||
                it.episodeTitle.contains(query, ignoreCase = true)
        }
    }
    val display = groupedShows(results.filter { it.isTv }) +
        results.filter { !it.isTv }.sortedBy { it.title.lowercase() }
    val rows = display.chunked(6)

    Column(Modifier.fillMaxSize().background(BackgroundBlack)) {
        Text(
            "Search", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 48.dp, top = 32.dp, bottom = 14.dp)
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search movies & shows…", color = TextSecondary) },
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                focusedBorderColor = Color.White, unfocusedBorderColor = Color(0xFF555555),
                focusedContainerColor = Color(0xFF1C1C22), unfocusedContainerColor = Color(0xFF1C1C22)
            ),
            modifier = Modifier.padding(start = 48.dp).fillMaxWidth(0.55f)
        )
        if (display.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No matches. Try another title.", color = TextSecondary, fontSize = 17.sp)
            }
        } else {
            TvLazyColumn(
                Modifier.fillMaxSize().padding(top = 24.dp),
                contentPadding = PaddingValues(horizontal = 48.dp, bottom = 40.dp),
                verticalArrangement = Arrangement.spacedBy(28.dp)
            ) {
                items(rows, key = { row -> "srow-${row.hashCode()}" }) { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        row.forEach { item -> PosterCard(item = item, onClick = { onOpenDetails(item) }) }
                    }
                }
            }
        }
    }
}
