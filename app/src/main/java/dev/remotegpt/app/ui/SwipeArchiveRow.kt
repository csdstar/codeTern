package dev.remotegpt.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.R
import dev.remotegpt.app.tr
import kotlin.math.roundToInt

/** Shared by the project previews and the lazy history rows. Never restore an open action. */
internal class ArchiveRevealState {
    var openId by mutableStateOf<String?>(null)
        private set
    var buttonBounds = Rect.Zero

    fun settle(id: String, fraction: Float) {
        if (fraction.isNaN() || fraction < .5f) dismiss(id)
        else if (openId != id) {
            buttonBounds = Rect.Zero
            openId = id
        }
    }

    /** Only the current owner can consume the action, including during animated removal. */
    fun dismiss(id: String? = openId): Boolean {
        if (id == null || openId != id) return false
        openId = null
        buttonBounds = Rect.Zero
        return true
    }
}

/** Consume an outside tap before a row can open, but leave drags to the row or list. */
@Composable internal fun Modifier.dismissArchiveOnTap(state: ArchiveRevealState): Modifier {
    var origin by remember { mutableStateOf(Offset.Zero) }
    return onGloballyPositioned { origin = it.positionInRoot() }.pointerInput(state) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val id = state.openId ?: return@awaitEachGesture
            if (down.position + origin in state.buttonBounds) return@awaitEachGesture
            val up = waitForUpOrCancellation(PointerEventPass.Initial) ?: return@awaitEachGesture
            if (state.dismiss(id)) up.consume()
        }
    }
}

@Composable internal fun SwipeArchiveRow(
    state: ArchiveRevealState,
    id: String,
    enabled: Boolean,
    canOpen: Boolean,
    onOpen: () -> Unit,
    onArchive: () -> Unit,
    content: @Composable () -> Unit,
) {
    val haptic = rememberHaptic()
    val width = 104.dp
    val widthPx = with(LocalDensity.current) { width.toPx() }
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) -1f else 1f
    val available by rememberUpdatedState(enabled)
    val open = enabled && state.openId == id
    DisposableEffect(state, id, enabled) { onDispose { state.dismiss(id) } }

    var drag by remember(state, id, enabled, widthPx, direction) { mutableFloatStateOf(Float.NaN) }
    val fraction by animateFloatAsState(
        targetValue = when { !drag.isNaN() -> drag; open -> 1f; else -> 0f },
        animationSpec = if (drag.isNaN()) Motion.short() else snap(),
        label = "archive-reveal",
    )
    val gesture = Modifier.pointerInput(state, id, enabled, direction, widthPx) {
        detectHorizontalDragGestures(
            onDragStart = {
                if (state.openId != id) state.dismiss()
                if (enabled) drag = if (state.openId == id) 1f else 0f
            },
            onHorizontalDrag = { change, delta ->
                // A horizontal swipe on a read-only row must not become a tap on the session.
                change.consume()
                if (enabled) drag = (drag + direction * delta / widthPx).coerceIn(0f, 1f)
            },
            onDragEnd = {
                if (enabled && available) state.settle(id, drag)
                drag = Float.NaN
            },
            onDragCancel = { drag = Float.NaN },
        )
    }

    val revealKey = if (direction < 0f) Key.DirectionLeft else Key.DirectionRight
    val hideKey = if (revealKey == Key.DirectionLeft) Key.DirectionRight else Key.DirectionLeft
    Box(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).then(gesture)
        .onPreviewKeyEvent { event ->
            when {
                event.type != KeyEventType.KeyDown || !enabled -> false
                !open && event.key == revealKey -> { state.settle(id, 1f); true }
                open && (event.key == hideKey || event.key == Key.Escape) -> state.dismiss(id)
                else -> false
            }
        }) {
        if (enabled && fraction > 0f) {
            val ready = open && drag.isNaN() && fraction == 1f
            val action = if (!ready) Modifier.clearAndSetSemantics {} else Modifier
                .onGloballyPositioned { if (state.openId == id) state.buttonBounds = it.boundsInRoot() }
                .clickable(role = Role.Button, onClickLabel = tr(R.string.ui_archive_session)) {
                    if (available && state.dismiss(id)) {
                        haptic(false)
                        onArchive()
                    }
                }
            Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
                Row(Modifier.width(width).fillMaxHeight().background(MaterialTheme.colorScheme.secondaryContainer).then(action),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                    val tint = MaterialTheme.colorScheme.onSecondaryContainer
                    if (LocalDensity.current.fontScale <= 1.3f) Icon(WorkbenchIcons.Archive, null, Modifier.size(18.dp), tint = tint)
                    Text(tr(R.string.ui_archive), style = MaterialTheme.typography.labelMedium, color = tint)
                }
            }
        }
        Box(Modifier.fillMaxWidth().offset { IntOffset(-(fraction * widthPx).roundToInt(), 0) }
            .background(MaterialTheme.colorScheme.background)
            .clickable(enabled = canOpen) { if (!state.dismiss() && fraction == 0f) onOpen() }
            .semantics {
                if (enabled) customActions = listOf(CustomAccessibilityAction(tr(if (open) R.string.ui_close else R.string.ui_show_archive_action)) {
                    when {
                        !available -> false
                        open -> state.dismiss(id)
                        else -> { state.settle(id, 1f); true }
                    }
                })
            }) { content() }
    }
}
