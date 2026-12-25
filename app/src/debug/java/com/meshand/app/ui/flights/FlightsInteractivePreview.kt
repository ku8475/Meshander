
package com.meshand.app.ui.flights

import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Preview(name = "Flights landscape · Case 16 H01", widthDp = 1180, heightDp = 780)
@Composable
private fun FlightsLandscapePreview() {
    PreviewHost(PreviewCase.CASE_16, PreviewStation.H01)
}

@Preview(
    name = "Flights portrait · Case 16 H02 · dark, large text",
    widthDp = 664, heightDp = 940, fontScale = 1.3f, uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun FlightsPortraitPreview() {
    PreviewHost(PreviewCase.CASE_16, PreviewStation.H02)
}

@Composable
private fun PreviewHost(initialCase: PreviewCase, initialStation: PreviewStation) {
    var case by remember { mutableStateOf(initialCase) }
    var station by remember { mutableStateOf(initialStation) }
    var session by remember(case, station) { mutableStateOf(PreviewSession.start(case, station)) }
    val pending = session.pending
    LaunchedEffect(case, station, pending) {
        if (pending != null) {
            delay(850)
            session = session.finishWrite()
        }
    }
    // MeshAndTheme reads the live app graph. The tooling host uses Material 3 with the same
    // primary colors and system light/dark behavior, without creating that graph.
    val colors = if (isSystemInDarkTheme()) {
        darkColorScheme(primary = Color(0xFF8ED1B5), onPrimary = Color(0xFF0B2E23),
            primaryContainer = Color(0xFF1F5A47), onPrimaryContainer = Color(0xFFD3EBE1))
    } else {
        lightColorScheme(primary = Color(0xFF1F5A47), onPrimary = Color.White,
            primaryContainer = Color(0xFFD3EBE1), onPrimaryContainer = Color(0xFF0B2E23))
    }
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize()) {
            Column {
                Surface(color = colors.secondaryContainer) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Text("Simulation · no live radio", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FixtureMenu("Fixture $station", PreviewStation.entries, { it.name }) { station = it }
                            FixtureMenu(case.title, PreviewCase.entries, { it.title }) { case = it }
                        }
                    }
                }
                FlightsScreen(session.screen, onIntent = { session = session.dispatch(it) }, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun <T> FixtureMenu(current: String, choices: List<T>, label: (T) -> String, onSelect: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) { Text(current) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (choice in choices) DropdownMenuItem(text = { Text(label(choice)) }, onClick = {
                expanded = false
                onSelect(choice)
            })
        }
    }
}
