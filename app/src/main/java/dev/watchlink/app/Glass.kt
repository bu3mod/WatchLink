package dev.watchlink.app

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Liquid Glass material for WatchLink (v1.3.0), inspired by the Liquid
 * Glass design system (glass refraction, backdrop blur, dynamic
 * highlights, springy micro-interactions), implemented natively in
 * Compose. No web code is copied.
 *
 * What is real here:
 * - Backdrop blur for the floating top bar / tab bar: the scrolling
 *   content (background + screens) is recorded into a GraphicsLayer and
 *   redrawn, blurred with a RenderEffect, clipped inside the bars
 *   (API 31+). Below API 31 the bars fall back to a translucent tint.
 * - Refraction lens in the tab bar: on API 33+ an AGSL RuntimeShader
 *   magnifies and bends the blurred backdrop inside the travelling
 *   selection lens (sample coordinates pull toward the lens centre,
 *   with extra bend near the rim). On API 31-32 the lens backdrop is
 *   drawn scaled up around the lens centre (magnification without rim
 *   bend). Below API 31 the lens is a tinted glass pill.
 * - Specular rim: every glass surface gets a 1dp gradient border that
 *   is brightest at the top-left and fades around the edge, plus an
 *   inner top highlight, so edges catch light like real glass.
 * - Dynamic highlight: cards/buttons track the pointer and move a soft
 *   specular glow under the finger; presses swell the surface with a
 *   spring instead of a ripple.
 * - Springs everywhere: tab lens travel + stretch, switch knob swell,
 *   button/card press swell. Animations settle; nothing loops.
 *
 * Cards themselves are translucent tinted glass (they sit inside the
 * recorded content, so they cannot sample their own backdrop); the
 * layered gradient/blob background shows through them and scrolls
 * under the floating bars, which do blur/refract for real.
 */

// ---------- backdrop capture (real blur + refraction) ----------

private const val LENS_SHADER = """
uniform shader content;
uniform float2 lensCenter;
uniform float lensRadius;

half4 main(float2 coord) {
    float2 dir = coord - lensCenter;
    float dist = length(dir);
    float t = 1.0 - smoothstep(lensRadius * 0.45, lensRadius, dist);
    // Magnify: sample closer to the centre than the fragment position.
    float2 sampleCoord = lensCenter + dir * (1.0 - 0.30 * t);
    // Rim bend: extra outward pull in a band near the edge, like light
    // bending through the curved rim of a glass lens.
    float rim = smoothstep(lensRadius * 0.55, lensRadius * 0.92, dist)
        * (1.0 - smoothstep(lensRadius * 0.92, lensRadius * 1.05, dist));
    sampleCoord += normalize(dir + float2(0.001)) * rim * lensRadius * 0.10;
    return content.eval(sampleCoord);
}
"""

class BackdropController {
    lateinit var contentLayer: GraphicsLayer
    lateinit var blurLayer: GraphicsLayer
    lateinit var lensLayer: GraphicsLayer

    /** Incremented whenever content redraws; bars read it in draw phase. */
    val frameTick = mutableIntStateOf(0)

    var topBarBounds by mutableStateOf(Rect.Zero)
    var tabBarBounds by mutableStateOf(Rect.Zero)

    /** Lens centre in root coordinates + radius, for the shader. */
    var lensCenterRoot by mutableStateOf(Offset.Zero)
    var lensRadiusPx by mutableFloatStateOf(0f)

    var lensShader: RuntimeShader? = null
        private set

    private var effectsInstalled = false

    fun installEffects() {
        if (effectsInstalled) return
        effectsInstalled = true
        if (Build.VERSION.SDK_INT >= 31) {
            blurLayer.renderEffect = BlurEffect(30f, 30f, TileMode.Clamp)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val shader = RuntimeShader(LENS_SHADER)
                lensShader = shader
                val shaderEffect =
                    AndroidRenderEffect.createRuntimeShaderEffect(shader, "content")
                val blur = AndroidRenderEffect.createBlurEffect(
                    18f, 18f, android.graphics.Shader.TileMode.CLAMP
                )
                // chain(outer, inner): inner (blur) runs first, then the
                // refraction shader bends the blurred backdrop.
                lensLayer.renderEffect =
                    AndroidRenderEffect.createChainEffect(shaderEffect, blur)
                        .asComposeRenderEffect()
            } catch (_: Throwable) {
                lensShader = null
                lensLayer.renderEffect = BlurEffect(18f, 18f, TileMode.Clamp)
            }
        } else if (Build.VERSION.SDK_INT >= 31) {
            lensLayer.renderEffect = BlurEffect(18f, 18f, TileMode.Clamp)
        }
    }
}

@Composable
fun rememberBackdropController(): BackdropController {
    val controller = remember { BackdropController() }
    controller.contentLayer = rememberGraphicsLayer()
    controller.blurLayer = rememberGraphicsLayer()
    controller.lensLayer = rememberGraphicsLayer()
    controller.installEffects()
    return controller
}

/**
 * Records everything drawn by [content] (background + screen) so the
 * floating bars can redraw it blurred/refracted, then draws it normally.
 */
@Composable
fun BackdropSource(
    controller: BackdropController,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Box(
        modifier = modifier.drawWithContent {
            val contentScope = this
            val layerDensity = androidx.compose.ui.unit.Density(density)
            val layerSize = androidx.compose.ui.unit.IntSize(
                size.width.toInt(), size.height.toInt()
            )
            controller.contentLayer.record(
                layerDensity, layoutDirection, layerSize
            ) { contentScope.drawContent() }
            controller.blurLayer.record(
                layerDensity, layoutDirection, layerSize
            ) { drawLayer(controller.contentLayer) }
            controller.lensLayer.record(
                layerDensity, layoutDirection, layerSize
            ) { drawLayer(controller.contentLayer) }
            drawLayer(controller.contentLayer)
            // Wake the bars so their backdrop follows scrolling.
            controller.frameTick.intValue++
        }
    ) { content() }
}

/**
 * Draws the blurred backdrop inside a floating bar. [bounds] is the
 * bar's rect in root coordinates; [lensRectLocal] (tab bar only) is the
 * selection lens rect in bar-local coordinates, drawn with the
 * refraction layer on top of the plain blur.
 */
@Composable
fun BarBackdrop(
    controller: BackdropController,
    bounds: Rect,
    cornerRadiusPx: Float,
    lensRectLocal: Rect? = null,
    modifier: Modifier = Modifier
) {
    val dark = isSystemInDarkTheme()
    Canvas(modifier = modifier.fillMaxSize()) {
        // Subscribe to content redraws (scroll) in the draw phase.
        @Suppress("UNUSED_EXPRESSION")
        controller.frameTick.intValue
        if (bounds.width <= 0f) return@Canvas
        val barPath = Path().apply {
            addRoundRect(
                RoundRect(
                    Rect(Offset.Zero, size),
                    CornerRadius(cornerRadiusPx, cornerRadiusPx)
                )
            )
        }
        clipPath(barPath) {
            if (Build.VERSION.SDK_INT >= 31) {
                translate(-bounds.left, -bounds.top) {
                    drawLayer(controller.blurLayer)
                }
            }
            // Saturation/brightness lift + tint so text stays legible.
            drawRect(
                color = if (dark) Color.Black.copy(alpha = 0.28f)
                else Color.White.copy(alpha = 0.30f)
            )
            if (lensRectLocal != null && Build.VERSION.SDK_INT >= 31) {
                val lensPath = Path().apply {
                    addRoundRect(
                        RoundRect(
                            lensRectLocal,
                            CornerRadius(
                                lensRectLocal.height / 2f,
                                lensRectLocal.height / 2f
                            )
                        )
                    )
                }
                clipPath(lensPath) {
                    if (controller.lensShader != null &&
                        Build.VERSION.SDK_INT >= 33
                    ) {
                        controller.lensShader?.setFloatUniform(
                            "lensCenter",
                            controller.lensCenterRoot.x,
                            controller.lensCenterRoot.y
                        )
                        controller.lensShader?.setFloatUniform(
                            "lensRadius",
                            controller.lensRadiusPx.coerceAtLeast(1f)
                        )
                        translate(-bounds.left, -bounds.top) {
                            drawLayer(controller.lensLayer)
                        }
                    } else {
                        // API 31-32: magnify by scaling the backdrop
                        // around the lens centre.
                        val centre = lensRectLocal.center
                        translate(centre.x, centre.y) {
                            scale(1.18f, 1.18f, Offset.Zero) {
                                translate(
                                    -centre.x - bounds.left,
                                    -centre.y - bounds.top
                                ) { drawLayer(controller.lensLayer) }
                            }
                        }
                    }
                    // Lens tint: clearer glass than the bar around it.
                    drawRect(
                        color = if (dark) Color.White.copy(alpha = 0.10f)
                        else Color.White.copy(alpha = 0.16f)
                    )
                }
            }
        }
    }
}

// ---------- background ----------

/** Layered gradient + soft colour blobs for the glass to refract. */
@Composable
fun GlassBackground(tabIndex: Int, modifier: Modifier = Modifier) {
    val dark = isSystemInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    // Blobs drift gently toward a per-tab arrangement (spring, settles).
    val drift by animateFloatAsState(
        targetValue = tabIndex.toFloat(),
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioLowBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "blobDrift"
    )
    Canvas(modifier = modifier.fillMaxSize()) {
        val base = if (dark) Color(0xFF0B0E1A) else Color(0xFFF2F4FB)
        drawRect(
            brush = Brush.verticalGradient(
                listOf(
                    base,
                    if (dark) Color(0xFF141A30) else Color(0xFFE6ECFA),
                    if (dark) Color(0xFF0A0F22) else Color(0xFFF7F1FA)
                )
            )
        )
        fun blob(
            centre: Offset,
            radius: Float,
            color: Color,
            alpha: Float
        ) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        color.copy(alpha = alpha),
                        color.copy(alpha = 0f)
                    ),
                    center = centre,
                    radius = radius
                ),
                radius = radius,
                center = centre
            )
        }
        val w = size.width
        val h = size.height
        val a = if (dark) 0.55f else 0.50f
        blob(
            Offset(w * (0.12f + 0.10f * drift), h * 0.08f),
            w * 0.85f, scheme.primary, a
        )
        blob(
            Offset(w * (0.95f - 0.12f * drift), h * 0.30f),
            w * 0.75f, scheme.tertiary, a * 0.85f
        )
        blob(
            Offset(w * (0.25f + 0.15f * drift), h * 0.72f),
            w * 0.90f, scheme.secondary, a * 0.75f
        )
        blob(
            Offset(w * 0.85f, h * (0.95f - 0.05f * drift)),
            w * 0.70f, scheme.primaryContainer, a
        )
    }
}

// ---------- glass surface material ----------

@Composable
fun glassTint(alphaScale: Float = 1f): Brush {
    val dark = isSystemInDarkTheme()
    return if (dark) {
        Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = 0.16f * alphaScale),
                Color.White.copy(alpha = 0.07f * alphaScale),
                Color.White.copy(alpha = 0.10f * alphaScale)
            )
        )
    } else {
        Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = 0.62f * alphaScale),
                Color.White.copy(alpha = 0.38f * alphaScale),
                Color.White.copy(alpha = 0.48f * alphaScale)
            )
        )
    }
}

/** Specular rim: bright top-left, fading around, faint bottom bounce. */
@Composable
fun specularRim(): Brush {
    val dark = isSystemInDarkTheme()
    val hi = if (dark) 0.65f else 0.95f
    return Brush.linearGradient(
        colorStops = arrayOf(
            0f to Color.White.copy(alpha = hi),
            0.35f to Color.White.copy(alpha = hi * 0.25f),
            0.65f to Color.White.copy(alpha = hi * 0.08f),
            1f to Color.White.copy(alpha = hi * 0.45f)
        ),
        start = Offset.Zero,
        end = Offset(600f, 600f)
    )
}

/**
 * Glass material modifier: soft shadow, translucent tint gradient,
 * specular rim border, inner top highlight, and an optional
 * pointer-tracking specular glow.
 */
@Composable
fun Modifier.glass(
    shape: Shape = RoundedCornerShape(28.dp),
    tint: Color? = null,
    tintAlpha: Float = 0.55f,
    elevation: androidx.compose.ui.unit.Dp = 10.dp,
    glowCentre: Offset? = null,
    glowAlpha: Float = 0f
): Modifier {
    val dark = isSystemInDarkTheme()
    val rim = specularRim()
    val tintBrush = glassTint()
    return this
        .shadow(
            elevation = elevation,
            shape = shape,
            clip = false,
            ambientColor = Color.Black.copy(alpha = if (dark) 0.5f else 0.18f),
            spotColor = Color.Black.copy(alpha = if (dark) 0.5f else 0.18f)
        )
        .clip(shape)
        .background(tintBrush)
        .then(
            if (tint != null) Modifier.background(tint.copy(alpha = tintAlpha))
            else Modifier
        )
        .border(1.dp, rim, shape)
        .drawWithContent {
            drawContent()
            // Inner top highlight: light catching the upper inner edge.
            val inset = 1.5f
            drawRoundRect(
                brush = Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = if (dark) 0.28f else 0.55f),
                        Color.Transparent
                    ),
                    startY = 0f,
                    endY = size.height * 0.35f
                ),
                topLeft = Offset(inset, inset),
                size = Size(size.width - inset * 2, size.height - inset * 2),
                cornerRadius = CornerRadius(26.dp.toPx(), 26.dp.toPx()),
                style = Stroke(width = 1.2f)
            )
            // Pointer-tracking specular glow.
            if (glowCentre != null && glowAlpha > 0.01f) {
                val radius = size.minDimension * 0.9f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.35f * glowAlpha),
                            Color.Transparent
                        ),
                        center = glowCentre,
                        radius = radius
                    ),
                    radius = radius,
                    center = glowCentre,
                    blendMode = BlendMode.Screen
                )
            }
        }
}

/** Observes pointer position/press without consuming events. */
fun Modifier.trackPointer(
    onChange: (position: Offset?, pressed: Boolean) -> Unit
): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull()
            onChange(change?.position, event.changes.any { it.pressed })
        }
    }
}

// ---------- components ----------

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    tint: Color? = null,
    tintAlpha: Float = 0.45f,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    var glowCentre by remember { mutableStateOf<Offset?>(null) }
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed && onClick != null) 1.025f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "cardSwell"
    )
    val glowAlpha by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "cardGlow"
    )
    var cardModifier = modifier
        .fillMaxWidth()
        .trackPointer { pos, isPressed ->
            glowCentre = pos
            pressed = isPressed
        }
    if (onClick != null) {
        cardModifier = cardModifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            role = Role.Button,
            onClick = onClick
        )
    }
    Box(
        modifier = cardModifier
            .glass(
                tint = tint,
                tintAlpha = tintAlpha,
                glowCentre = glowCentre,
                glowAlpha = glowAlpha
            )
            .drawWithContent {
                // Swell around the centre while pressed.
                val cx = size.width / 2f
                val cy = size.height / 2f
                translate(cx, cy) {
                    scale(scale, scale, Offset.Zero) {
                        translate(-cx, -cy) { this@drawWithContent.drawContent() }
                    }
                }
            }
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content
        )
    }
}

enum class GlassButtonKind { PRIMARY, TONAL, OUTLINE, TEXT }

@Composable
fun GlassButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    kind: GlassButtonKind = GlassButtonKind.PRIMARY,
    content: @Composable RowScope.() -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    var glowCentre by remember { mutableStateOf<Offset?>(null) }
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 1.06f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "buttonSwell"
    )
    val glowAlpha by animateFloatAsState(
        targetValue = if (pressed && enabled) 1f else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "buttonGlow"
    )
    val shape = RoundedCornerShape(percent = 50)
    val tint = when (kind) {
        GlassButtonKind.PRIMARY -> scheme.primary
        GlassButtonKind.TONAL -> scheme.secondaryContainer
        GlassButtonKind.OUTLINE, GlassButtonKind.TEXT -> null
    }
    val contentColor = when {
        !enabled -> scheme.onSurface.copy(alpha = 0.38f)
        kind == GlassButtonKind.PRIMARY -> scheme.onPrimary
        kind == GlassButtonKind.TONAL -> scheme.onSecondaryContainer
        else -> scheme.primary
    }
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .trackPointer { pos, isPressed ->
                glowCentre = pos
                pressed = isPressed
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .then(
                if (kind == GlassButtonKind.TEXT) Modifier
                else Modifier.glass(
                    shape = shape,
                    tint = tint,
                    tintAlpha = when (kind) {
                        GlassButtonKind.PRIMARY -> if (dark) 0.75f else 0.85f
                        GlassButtonKind.TONAL -> 0.55f
                        else -> 0.3f
                    },
                    elevation = if (kind == GlassButtonKind.PRIMARY) 8.dp else 4.dp,
                    glowCentre = glowCentre,
                    glowAlpha = glowAlpha
                )
            )
            .drawWithContent {
                val cx = size.width / 2f
                val cy = size.height / 2f
                translate(cx, cy) {
                    scale(scale, scale, Offset.Zero) {
                        translate(-cx, -cy) { this@drawWithContent.drawContent() }
                    }
                }
            }
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides contentColor
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                content = content
            )
        }
    }
}

@Composable
fun GlassTonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit
) = GlassButton(onClick, modifier, enabled, GlassButtonKind.TONAL, content)

@Composable
fun GlassOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit
) = GlassButton(onClick, modifier, enabled, GlassButtonKind.OUTLINE, content)

@Composable
fun GlassTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit
) = GlassButton(onClick, modifier, enabled, GlassButtonKind.TEXT, content)

/** Glass switch: knob swells into clear glass while pressed/dragged. */
@Composable
fun GlassSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    var pressed by remember { mutableStateOf(false) }
    val knobOffset by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "knobTravel"
    )
    val knobScale by animateFloatAsState(
        targetValue = if (pressed) 1.35f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "knobSwell"
    )
    Box(
        modifier = modifier
            .size(width = 56.dp, height = 48.dp)
            .trackPointer { _, isPressed -> pressed = isPressed }
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(width = 52.dp, height = 32.dp)
                .glass(
                    shape = RoundedCornerShape(percent = 50),
                    tint = if (checked) scheme.primary else scheme.surfaceVariant,
                    tintAlpha = if (checked) 0.8f else 0.5f,
                    elevation = 3.dp
                )
        )
        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = ((knobOffset - 0.5f) * 20.dp.toPx()).roundToInt(),
                        y = 0
                    )
                }
                .size(26.dp)
                .drawWithContent {
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    translate(cx, cy) {
                        scale(knobScale, knobScale, Offset.Zero) {
                            translate(-cx, -cy) {
                                this@drawWithContent.drawContent()
                            }
                        }
                    }
                }
                .glass(
                    shape = CircleShape,
                    tint = if (pressed) null else Color.White,
                    tintAlpha = if (dark) 0.85f else 0.95f,
                    elevation = 5.dp
                )
        )
    }
}

/** Glass chip with a travelling-lens feel on selection. */
@Composable
fun GlassChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: String,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) 1.08f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "chipSwell"
    )
    Box(
        modifier = modifier
            .heightIn(min = 40.dp)
            .trackPointer { _, isPressed -> pressed = isPressed }
            .selectable(selected = selected, role = Role.RadioButton) { onClick() }
            .glass(
                shape = RoundedCornerShape(percent = 50),
                tint = if (selected) scheme.primary else null,
                tintAlpha = 0.8f,
                elevation = if (selected) 6.dp else 3.dp
            )
            .drawWithContent {
                val cx = size.width / 2f
                val cy = size.height / 2f
                translate(cx, cy) {
                    scale(scale, scale, Offset.Zero) {
                        translate(-cx, -cy) { this@drawWithContent.drawContent() }
                    }
                }
            }
            .padding(horizontal = 16.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) scheme.onPrimary else scheme.onSurface
        )
    }
}

// ---------- floating tab bar with refraction lens ----------

data class GlassTab(val label: String, val icon: @Composable (Color) -> Unit)

@Composable
fun GlassTabBar(
    controller: BackdropController,
    tabs: List<GlassTab>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    var barWidthPx by remember { mutableFloatStateOf(0f) }
    var barHeightPx by remember { mutableFloatStateOf(0f) }
    // Lens position in "tab units"; springs to the selected tab, follows
    // the finger while dragging, stretches with travel speed.
    var dragUnits by remember { mutableStateOf<Float?>(null) }
    val lensUnits by animateFloatAsState(
        targetValue = dragUnits ?: selected.toFloat(),
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioLowBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "lensTravel"
    )
    var pressed by remember { mutableStateOf(false) }
    val lensSwell by animateFloatAsState(
        targetValue = if (pressed || dragUnits != null) 1.12f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "lensSwell"
    )
    val stretch = 1f + (abs(lensUnits - (dragUnits ?: selected.toFloat())) * 0.25f)
        .coerceAtMost(0.35f)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(68.dp)
            .onGloballyPositioned { coords ->
                val pos = coords.positionInRoot()
                controller.tabBarBounds = Rect(
                    pos.x, pos.y,
                    pos.x + coords.size.width, pos.y + coords.size.height
                )
                barWidthPx = coords.size.width.toFloat()
                barHeightPx = coords.size.height.toFloat()
            }
            .trackPointer { _, isPressed -> pressed = isPressed }
            .pointerInput(tabs.size) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        if (barWidthPx > 0f) {
                            dragUnits = (offset.x / barWidthPx * tabs.size - 0.5f)
                                .coerceIn(0f, (tabs.size - 1).toFloat())
                        }
                    },
                    onHorizontalDrag = { change, _ ->
                        if (barWidthPx > 0f) {
                            dragUnits =
                                (change.position.x / barWidthPx * tabs.size - 0.5f)
                                    .coerceIn(0f, (tabs.size - 1).toFloat())
                        }
                    },
                    onDragEnd = {
                        dragUnits?.let {
                            onSelect(it.roundToInt().coerceIn(0, tabs.size - 1))
                        }
                        dragUnits = null
                    },
                    onDragCancel = { dragUnits = null }
                )
            }
    ) {
        val itemWidthPx = if (tabs.isNotEmpty()) barWidthPx / tabs.size else 0f
        val lensWidthPx = itemWidthPx * 0.92f * stretch * lensSwell
        val lensHeightPx = barHeightPx * 0.78f * lensSwell
        val lensCentreX = itemWidthPx * (lensUnits + 0.5f)
        val lensRect = Rect(
            left = lensCentreX - lensWidthPx / 2f,
            top = (barHeightPx - lensHeightPx) / 2f,
            right = lensCentreX + lensWidthPx / 2f,
            bottom = (barHeightPx + lensHeightPx) / 2f
        )
        // Publish lens geometry for the refraction shader.
        controller.lensCenterRoot = Offset(
            controller.tabBarBounds.left + lensCentreX,
            controller.tabBarBounds.top + barHeightPx / 2f
        )
        controller.lensRadiusPx = lensWidthPx / 2f

        // Blurred + refracted backdrop, then glass rim on top.
        BarBackdrop(
            controller = controller,
            bounds = controller.tabBarBounds,
            cornerRadiusPx = barHeightPx / 2f,
            lensRectLocal = lensRect
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .border(1.dp, specularRim(), RoundedCornerShape(percent = 50))
                .shadow(
                    elevation = 14.dp,
                    shape = RoundedCornerShape(percent = 50),
                    clip = false,
                    ambientColor = Color.Black.copy(alpha = if (dark) 0.5f else 0.2f),
                    spotColor = Color.Black.copy(alpha = if (dark) 0.5f else 0.2f)
                )
        )
        // Lens rim highlight travelling with the selection.
        if (barWidthPx > 0f) {
            val rimBrush = specularRim()
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRoundRect(
                    brush = rimBrush,
                    topLeft = lensRect.topLeft,
                    size = lensRect.size,
                    cornerRadius = CornerRadius(
                        lensRect.height / 2f, lensRect.height / 2f
                    ),
                    style = Stroke(width = 1.4f)
                )
                // Top specular streak on the lens.
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = if (dark) 0.30f else 0.55f),
                            Color.Transparent
                        ),
                        startY = lensRect.top,
                        endY = lensRect.top + lensRect.height * 0.45f
                    ),
                    topLeft = lensRect.topLeft + Offset(2f, 2f),
                    size = Size(lensRect.width - 4f, lensRect.height - 4f),
                    cornerRadius = CornerRadius(
                        lensRect.height / 2f, lensRect.height / 2f
                    ),
                    style = Stroke(width = 1.2f)
                )
            }
        }
        Row(modifier = Modifier.fillMaxSize()) {
            tabs.forEachIndexed { index, tab ->
                val isSelected = index == selected
                val tint = if (isSelected) scheme.primary
                else scheme.onSurfaceVariant
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab
                        ) { onSelect(index) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    tab.icon(tint)
                    Text(
                        tab.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = tint
                    )
                }
            }
        }
    }
}
