package com.putair.putair

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Immutable
data class CompactNavTab(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String,
    val showLiveUploadBadge: Boolean = false
)

object PutAirNavRoutes {
    const val BROWSER = "browser"
    const val UPLOADS = "uploads"
    const val FILES = "files"
    const val DIAGNOSTICS = "diagnostics"

    val defaultTabs: List<CompactNavTab> = listOf(
        CompactNavTab(
            route = BROWSER,
            labelRes = R.string.nav_browser,
            selectedIcon = Icons.Filled.Language,
            unselectedIcon = Icons.Outlined.Language,
            testTag = "nav_browser_tab"
        ),
        CompactNavTab(
            route = UPLOADS,
            labelRes = R.string.nav_uploads,
            selectedIcon = Icons.Filled.CloudUpload,
            unselectedIcon = Icons.Outlined.CloudUpload,
            testTag = "nav_uploads_tab",
            showLiveUploadBadge = true
        ),
        CompactNavTab(
            route = FILES,
            labelRes = R.string.nav_files,
            selectedIcon = Icons.Rounded.Folder,
            unselectedIcon = Icons.Rounded.FolderOpen,
            testTag = "nav_files_tab"
        ),
        CompactNavTab(
            route = DIAGNOSTICS,
            labelRes = R.string.nav_diagnostics,
            selectedIcon = Icons.Filled.MonitorHeart,
            unselectedIcon = Icons.Outlined.MonitorHeart,
            testTag = "nav_diagnostics_tab"
        )
    )
}

/**
 * YouTube-style compact 52.dp bottom navigation bar with edge-to-edge gesture inset support,
 * 0.5.dp top hairline divider, filled/outlined icon distinction (no chunky M3 pill),
 * 2.dp icon-to-label gap, 10.sp labels, snappy high-stiffness press scale animation,
 * and an isolated live active-upload badge that avoids recomposing sibling tabs.
 */
@Composable
fun CompactBottomBar(
    tabs: List<CompactNavTab>,
    currentRoute: String,
    onSelectRoute: (String) -> Unit,
    modifier: Modifier = Modifier,
    activeUploadCountFlow: Flow<Int> = remember {
        NativeBridge.uploads
            .map { list -> list.count { it.status == "ACTIVE" } }
            .distinctUntilChanged()
    }
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(
                thickness = 0.5.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .height(52.dp)
                    .testTag("compact_bottom_bar"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                tabs.forEach { tab ->
                    val isSelected = currentRoute == tab.route
                    CompactBottomBarItem(
                        tab = tab,
                        selected = isSelected,
                        onClick = { onSelectRoute(tab.route) },
                        activeUploadCountFlow = activeUploadCountFlow,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactBottomBarItem(
    tab: CompactNavTab,
    selected: Boolean,
    onClick: () -> Unit,
    activeUploadCountFlow: Flow<Int>,
    modifier: Modifier = Modifier
) {
    val label = stringResource(tab.labelRes)
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.92f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessHigh
        ),
        label = "compact_tab_scale"
    )

    val contentColor = if (selected) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .semantics { this.selected = selected }
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = false, radius = 26.dp),
                role = Role.Tab,
                onClick = onClick
            )
            .testTag(tab.testTag),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .padding(horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(contentAlignment = Alignment.TopEnd) {
                Icon(
                    imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                    contentDescription = label,
                    tint = contentColor,
                    modifier = Modifier.size(22.dp)
                )

                if (tab.showLiveUploadBadge) {
                    LiveActiveUploadBadge(
                        activeUploadCountFlow = activeUploadCountFlow,
                        modifier = Modifier.offset(x = 7.dp, y = (-3).dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            Text(
                text = label,
                color = contentColor,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Isolated collector composable so active upload count changes only recompose the tiny
 * badge overlay instead of invalidating the entire CompactBottomBar.
 */
@Composable
private fun LiveActiveUploadBadge(
    activeUploadCountFlow: Flow<Int>,
    modifier: Modifier = Modifier
) {
    val activeCount by activeUploadCountFlow.collectAsStateWithLifecycle(initialValue = 0)

    AnimatedVisibility(
        visible = activeCount > 0,
        enter = fadeIn() + scaleIn(initialScale = 0.6f),
        exit = fadeOut() + scaleOut(targetScale = 0.6f),
        modifier = modifier
    ) {
        Box(
            modifier = Modifier
                .widthIn(min = 14.dp)
                .height(14.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
                .padding(horizontal = 3.dp)
                .testTag("nav_uploads_live_badge"),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (activeCount > 9) "9+" else "$activeCount",
                color = MaterialTheme.colorScheme.onPrimary,
                fontSize = 8.sp,
                lineHeight = 10.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}
