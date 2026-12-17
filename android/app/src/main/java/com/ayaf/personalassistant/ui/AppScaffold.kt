package com.ayaf.personalassistant.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import com.ayaf.personalassistant.R
import com.ayaf.personalassistant.ui.theme.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ayaf.personalassistant.ui.chat.ChatScreen
import com.ayaf.personalassistant.ui.skills.SkillsScreen

@Composable
fun AppScaffold() {
    var selectedTab by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(0) }

    Scaffold(
        modifier = Modifier.safeDrawingPadding(),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) == 0) Column {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                NavigationBar(
                    modifier = Modifier.height(68.dp),
                    containerColor = MaterialTheme.colorScheme.surface,
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    tonalElevation = 0.dp
                ) {
                    val colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = MaterialTheme.colorScheme.primary, selectedTextColor = MaterialTheme.colorScheme.primary,
                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant, unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        indicatorColor = Color.Transparent
                    )
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        label = { Text("Chat") },
                        icon = { Icon(Icons.AutoMirrored.Outlined.Chat, null) },
                        colors = colors
                    )
                    ThemeSwitch()
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        label = { Text("Skills") },
                        icon = { Icon(Icons.Outlined.AutoStories, null) },
                        colors = colors
                    )
                }
            }
        }
    ) { padding ->
        when (selectedTab) {
            0 -> ChatScreen(modifier = Modifier.padding(padding), isActiveTab = true)
            1 -> SkillsScreen(modifier = Modifier.padding(padding))
        }
    }
}

@Composable
private fun ThemeSwitch() {
    val prefs = LocalContext.current.appearancePrefs
    val dark = LocalDarkMode.current
    FilledTonalIconToggleButton(
        checked = dark,
        onCheckedChange = { prefs.edit().putBoolean(DARK_MODE, it).apply() },
        colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
            containerColor = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            checkedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            checkedContentColor = MaterialTheme.colorScheme.secondary
        )
    ) {
        Icon(
            if (dark) Icons.Outlined.LightMode else Icons.Outlined.DarkMode,
            contentDescription = "Dark mode",
            modifier = Modifier.size(21.dp)
        )
    }
}

@Composable
fun SectionHeader(title: String, subtitle: String, modifier: Modifier = Modifier, seal: Boolean = false) {
    Column(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (seal) {
                Spacer(Modifier.width(5.dp))
                InkIcon(R.drawable.ic_seal, Modifier.size(19.dp), "Plus")
            }
        }
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
