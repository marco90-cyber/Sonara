package com.marco.mlplayer.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.marco.mltheme.MLChevron
import com.marco.mltheme.MLGroup
import com.marco.mltheme.MLNavRow
import com.marco.mltheme.MLSettingsScaffold
import com.marco.mltheme.MLSwitchRow
import com.marco.mltheme.mlPrefColors

/** Sezione con menu (Impostazioni): una pagina per livello, con animazione avanti/indietro. */
@Composable
fun MenuPage(env: AppEnv, nav: Nav) {
    AnimatedContent(
        targetState = nav.top,
        transitionSpec = {
            val from = nav.stack.indexOf(initialState)
            val forward = nav.stack.indexOf(targetState) > from && from >= 0
            if (forward) {
                (slideInHorizontally(tween(220)) { it / 4 } + fadeIn(tween(220))) togetherWith
                    (slideOutHorizontally(tween(220)) { -it / 8 } + fadeOut(tween(160)))
            } else {
                (slideInHorizontally(tween(220)) { -it / 8 } + fadeIn(tween(220))) togetherWith
                    (slideOutHorizontally(tween(220)) { it / 4 } + fadeOut(tween(160)))
            }
        },
        label = "menu"
    ) { e ->
        val onBack: (() -> Unit)? = if (nav.stack.indexOf(e) > 0) ({ env.feedback.tapScreen(); nav.pop() }) else null
        when (val s = e.screen) {
            SettingsHomeScreen -> SettingsHome(env)
            AppearanceScreen -> AppearancePage(env, onBack)
            ResetScreen -> ResetPage(env, onBack)
            GenresScreen -> GenresPage(env, onBack)
            ArtistsScreen -> ArtistsPage(env, onBack)
            is MenuScreen -> SettingsList(env, s, onBack)
        }
    }
}

// ---------------------------------------------------------------- impostazioni (sottopagine)

@Composable
private fun SettingsList(env: AppEnv, screen: MenuScreen, onBack: (() -> Unit)?) {
    val items: List<MenuItem> =
        screen.build(env)
    MLSettingsScaffold(screen.title, onBack) {
        if (items.isEmpty()) {
            Text("Nessun elemento", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(24.dp))
        } else {
            MLGroup { for (item in items) SettingsRow(env, item) }
        }
    }
}

@Composable
private fun SettingsRow(env: AppEnv, item: MenuItem) {
    val cs = MaterialTheme.colorScheme
    when {
        item.toggle != null -> MLSwitchRow(item.label, item.sub, item.toggle) { env.feedback.tapScreen(); item.onClick() }
        item.dimmed && item.sub == null && !item.chevron -> ListItem(
            headlineContent = { Text(item.label, color = cs.onSurfaceVariant) },
            trailingContent = if (item.value != null) ({ Text(item.value, color = cs.onSurfaceVariant) }) else null,
            colors = mlPrefColors(),
        )
        else -> MLNavRow(
            title = item.label,
            subtitle = item.sub,
            trailing = when {
                item.chevron && item.value != null -> ({
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(item.value, style = MaterialTheme.typography.labelLarge, color = cs.primary)
                        MLChevron()
                    }
                })
                item.chevron -> ({ MLChevron() })
                item.value != null -> ({ Text(item.value, style = MaterialTheme.typography.labelLarge, color = cs.primary) })
                else -> null
            },
        ) { env.feedback.tapScreen(); item.onClick() }
    }
}
