package dev.amenhancer.module.hook

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.LayerOutsets
import androidx.compose.ui.graphics.TileMode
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
import io.github.neoruaa.glasmio.glass.ToolbarActionTransform
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sqrt

// Same geometry spring as the shared headers in GlasmioNavigationScaffold.
private const val ToolbarDamping = .75f
private const val ToolbarStiffness = 228.1251f

private fun pulseStiffness(seconds: Float): Float = (4 * PI * PI / (seconds * seconds)).toFloat()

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
    var lastActionCount by remember { mutableIntStateOf(actions.size) }
    SideEffect {
        retained.putAll(active)
        if (actions.isNotEmpty()) lastActionCount = actions.size
    }
    val slots = retained.filterKeys { it !in active } + active
    val density = LocalDensity.current
    val button = with(density) { buttonSize.roundToPx() }
    val step = button + with(density) { 8.dp.roundToPx() }
    // A departing group keeps its width. Only changes within a group resize the glass.
    val actionCount = if (actions.isEmpty()) lastActionCount else actions.size
    val targetWidth = if (actionCount == 0) 0 else button + step * (actionCount - 1)
    val width by animateFloatAsState(
        targetWidth.toFloat(), spring(dampingRatio = ToolbarDamping, stiffness = ToolbarStiffness),
    )
    val presence by animateFloatAsState(
        if (actions.isEmpty()) 0f else 1f,
        spring(dampingRatio = ToolbarDamping, stiffness = ToolbarStiffness),
    )
    val atRight = alignEnd != (LocalLayoutDirection.current == LayoutDirection.Rtl)
    var containerWidth by remember { mutableIntStateOf(0) }
    var containerHeight by remember { mutableIntStateOf(0) }
    val empty = slots.isEmpty() && actions.isEmpty()
    LaunchedEffect(empty) { if (empty) currentOnEmpty() }
    val actionKeys = active.keys.toList()
    var previousKeys by remember { mutableStateOf(actionKeys) }
    val horizontalPulse = remember { Animatable(0f) }
    val verticalPulse = remember { Animatable(0f) }
    LaunchedEffect(actionKeys) {
        val previous = previousKeys
        previousKeys = actionKeys
        if (alignEnd && previous.isNotEmpty() && actionKeys.isNotEmpty() && previous != actionKeys) {
            coroutineScope {
                launch { horizontalPulse.bounce(.142f, .5f) }
                launch { verticalPulse.bounce(.113f, .584f) }
            }
        } else {
            horizontalPulse.snapTo(0f)
            verticalPulse.snapTo(0f)
        }
    }
    val pulseLimit = with(density) { 16.dp.toPx() }
    val visualWidth = { width.coerceIn(0f, containerWidth.toFloat()) }
    val visualLeft = { if (atRight) containerWidth - visualWidth() else 0f }
    val visualTop = { (containerHeight - button) / 2f }

    GlasmioToolbarActionHost(
        modifier = Modifier.fillMaxSize()
            .onSizeChanged {
                containerWidth = it.width
                containerHeight = it.height
            }
            .graphicsLayer {
                alpha = presence.coerceIn(0f, 1f)
                outsets = LayerOutsets(64.dp, 64.dp, 64.dp, 64.dp)
            },
        presentationBounds = {
            val extent = visualWidth()
            val left = visualLeft()
            val top = visualTop()
            Rect(left, top, left + extent, top + button)
        },
        presentationTransform = {
            val extent = visualWidth()
            val presenceScale = 1.2f - .2f * presence.coerceIn(0f, 1f)
            val scaleX = toolbarPulseScale(horizontalPulse.value, extent, pulseLimit) * presenceScale
            val scaleY = toolbarPulseScale(verticalPulse.value, button.toFloat(), pulseLimit) * presenceScale
            ToolbarActionTransform(
                scaleX = scaleX,
                scaleY = scaleY,
                translationX = (visualLeft() + extent / 2f) * (1f - scaleX),
                translationY = (visualTop() + button / 2f) * (1f - scaleY),
            )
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
                        val visibility = remember {
                            Animatable(if (live && slot.action.icon == TopBarActionIcon.Back) 1f else 0f)
                        }
                        LaunchedEffect(live) {
                            visibility.animateTo(
                                if (live) 1f else 0f,
                                spring(dampingRatio = ToolbarDamping, stiffness = ToolbarStiffness),
                            )
                            if (!live) {
                                // The shell needs a member even after the last glyph has faded.
                                snapshotFlow { current.isNotEmpty() || presence == 0f }.first { it }
                                if (id !in current) retained.remove(id)
                            }
                        }
                        Box(
                            Modifier.graphicsLayer {
                                val progress = visibility.value.coerceIn(0f, 1f)
                                alpha = progress
                                scaleX = .2f + .8f * progress
                                scaleY = scaleX
                                outsets = LayerOutsets(32.dp, 32.dp, 32.dp, 32.dp)
                                val blur = 10.dp.toPx() * (1f - progress)
                                renderEffect = if (blur > .01f) BlurEffect(blur, blur, TileMode.Decal) else null
                            }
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

/** Rise quickly, then return from the current position and velocity. */
private suspend fun Animatable<Float, AnimationVector1D>.bounce(holdSeconds: Float, returnDamping: Float) = coroutineScope {
    val rise = launch {
        animateTo(1f, spring(dampingRatio = .5f, stiffness = pulseStiffness(.292f)))
    }
    delay((holdSeconds * 1000).toLong())
    val returnVelocity = velocity
    rise.cancelAndJoin()
    animateTo(0f, spring(dampingRatio = returnDamping, stiffness = ToolbarStiffness), initialVelocity = returnVelocity)
}

private fun toolbarPulseScale(progress: Float, size: Float, limit: Float): Float =
    1f + (sqrt(minOf(1.2f, 1f + limit / size.coerceAtLeast(1f))) - 1f) * progress.coerceAtLeast(0f)
