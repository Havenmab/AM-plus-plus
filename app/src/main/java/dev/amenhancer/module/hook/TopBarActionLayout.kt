package dev.amenhancer.module.hook

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.glass.GlasmioToolbarActionHost

private const val ToolbarDamping = .82f
private const val ToolbarStiffness = 228f

private data class ActionKey(val icon: TopBarActionIcon, val occurrence: Int)
private data class ActionSlot(val action: TopBarAction, val index: Int)

/** Place the native Glasmio material and its buttons on the same edge during a page change. */
@Composable
internal fun TopBarActionLayout(
    actions: List<TopBarAction>,
    buttonSize: Dp,
    alignEnd: Boolean,
    onEmpty: () -> Unit,
    content: @Composable (TopBarAction) -> Unit,
) {
    val active = remember(actions, alignEnd) {
        val occurrences = mutableMapOf<TopBarActionIcon, Int>()
        val ordered = if (alignEnd) actions.asReversed() else actions
        buildMap {
            ordered.forEachIndexed { index, action ->
                val occurrence = occurrences.getOrDefault(action.icon, 0)
                occurrences[action.icon] = occurrence + 1
                put(ActionKey(action.icon, occurrence), ActionSlot(action, index))
            }
        }
    }
    val current by rememberUpdatedState(active)
    val currentOnEmpty by rememberUpdatedState(onEmpty)
    val retained = remember { mutableStateMapOf<ActionKey, ActionSlot>() }
    SideEffect { retained.putAll(active) }
    val slots = retained.filterKeys { it !in active } + active
    val density = LocalDensity.current
    val button = with(density) { buttonSize.roundToPx() }
    val step = button + with(density) { 8.dp.roundToPx() }
    val targetWidth = if (actions.isEmpty()) 0 else button + step * actions.lastIndex
    val width by animateIntAsState(
        targetWidth, spring(dampingRatio = ToolbarDamping, stiffness = ToolbarStiffness),
    )
    val atRight = alignEnd != (LocalLayoutDirection.current == LayoutDirection.Rtl)
    var containerWidth by remember { mutableIntStateOf(0) }
    var containerHeight by remember { mutableIntStateOf(0) }
    val empty = slots.isEmpty() && width == 0
    LaunchedEffect(empty) { if (empty) currentOnEmpty() }

    GlasmioToolbarActionHost(
        modifier = Modifier.fillMaxSize().onSizeChanged {
            containerWidth = it.width
            containerHeight = it.height
        },
        presentationBounds = {
            val extent = width.coerceIn(0, containerWidth).toFloat()
            val left = if (atRight) containerWidth - extent else 0f
            val top = (containerHeight - button) / 2f
            Rect(left, top, left + extent, top + button)
        },
    ) {
        val positions = slots.map { (id, slot) ->
            key(id) {
                animateIntAsState(
                    slot.index * step,
                    spring(dampingRatio = ToolbarDamping, stiffness = ToolbarStiffness),
                )
            }
        }
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                slots.forEach { (id, slot) ->
                    key(id) {
                        val live = id in active
                        val visibility = remember { Animatable(0f) }
                        LaunchedEffect(live) {
                            visibility.animateTo(
                                if (live) 1f else 0f,
                                spring(dampingRatio = ToolbarDamping, stiffness = ToolbarStiffness),
                            )
                            if (id !in current) retained.remove(id)
                        }
                        Box(
                            Modifier.graphicsLayer { alpha = visibility.value.coerceIn(0f, 1f) }
                                .then(if (live) Modifier else Modifier.clearAndSetSemantics {}),
                        ) {
                            content(if (live) slot.action else slot.action.copy(enabled = false))
                        }
                    }
                }
            },
        ) { measurables, constraints ->
            val placeables = measurables.map { it.measure(Constraints.fixed(button, button)) }
            layout(constraints.maxWidth, constraints.maxHeight) {
                placeables.forEachIndexed { index, placeable ->
                    val offset = positions[index].value
                    val x = if (atRight) constraints.maxWidth - button - offset else offset
                    placeable.place(x, (constraints.maxHeight - button) / 2)
                }
            }
        }
    }
}
