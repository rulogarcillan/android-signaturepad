package com.github.gcacace.signaturepad.compose

import android.graphics.Bitmap
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.github.gcacace.signaturepad.utils.Bezier
import com.github.gcacace.signaturepad.utils.ControlTimedPoints
import com.github.gcacace.signaturepad.utils.TimedPoint
import com.github.gcacace.signaturepad.views.SignaturePad
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * A Composable wrapper for the legacy SignaturePad View.
 * Use this if you want exact parity with the original View implementation.
 */
@Composable
fun SignaturePadView(
    modifier: Modifier = Modifier,
    penColor: Color = Color.Black,
    penMinWidth: Dp = 3.dp,
    penMaxWidth: Dp = 7.dp,
    velocityFilterWeight: Float = 0.9f,
    onSigned: () -> Unit = {},
    onClear: () -> Unit = {},
    onStartSigning: () -> Unit = {}
) {
    val currentOnSigned by rememberUpdatedState(onSigned)
    val currentOnClear by rememberUpdatedState(onClear)
    val currentOnStartSigning by rememberUpdatedState(onStartSigning)

    AndroidView(
        modifier = modifier,
        factory = { context ->
            SignaturePad(context, null)
        },
        update = { view ->
             view.setPenColor(android.graphics.Color.argb(
                (penColor.alpha * 255).toInt(),
                (penColor.red * 255).toInt(),
                (penColor.green * 255).toInt(),
                (penColor.blue * 255).toInt()
            ))
            view.setMinWidth(penMinWidth.value)
            view.setMaxWidth(penMaxWidth.value)
            view.setVelocityFilterWeight(velocityFilterWeight)

            view.setOnSignedListener(object : SignaturePad.OnSignedListener {
                override fun onStartSigning() {
                    currentOnStartSigning()
                }

                override fun onSigned() {
                    currentOnSigned()
                }

                override fun onClear() {
                    currentOnClear()
                }
            })
        }
    )
}

/**
 * State holder for [SignaturePad].
 */
@Stable
class SignaturePadState {
    internal var bitmap by mutableStateOf<Bitmap?>(null)
    internal var invalidationTrigger by mutableLongStateOf(0L)
    internal var isEmpty by mutableStateOf(true)

    /**
     * Clears the signature pad.
     */
    fun clear() {
        val currentBitmap = bitmap ?: return
        val canvas = android.graphics.Canvas(currentBitmap)
        canvas.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        invalidationTrigger++
        isEmpty = true
    }
}

@Composable
fun rememberSignaturePadState(): SignaturePadState {
    return remember { SignaturePadState() }
}

/**
 * A native Jetpack Compose implementation of Signature Pad.
 *
 * Features:
 * - Efficient drawing using an offscreen Bitmap buffer (avoiding full redraws).
 * - Variable stroke width based on velocity (Bezier curves).
 * - Only necessary recompositions (Canvas draw block uses state reads inside).
 */
@Composable
fun SignaturePad(
    modifier: Modifier = Modifier,
    state: SignaturePadState = rememberSignaturePadState(),
    penColor: Color = Color.Black,
    penMinWidth: Dp = 3.dp,
    penMaxWidth: Dp = 7.dp,
    velocityFilterWeight: Float = 0.9f,
    onSigned: () -> Unit = {},
    onStartSigning: () -> Unit = {},
    onClear: () -> Unit = {}
) {
    val currentOnSigned by rememberUpdatedState(onSigned)
    val currentOnStartSigning by rememberUpdatedState(onStartSigning)
    val currentOnClear by rememberUpdatedState(onClear)

    // Convert Dp to Px
    val density = LocalDensity.current
    val minWidthPx = with(density) { penMinWidth.toPx() }
    val maxWidthPx = with(density) { penMaxWidth.toPx() }

    // Math state (kept across recompositions)
    // We use `remember` to hold mutable objects that shouldn't trigger recomposition themselves
    val points = remember { mutableListOf<TimedPoint>() }
    val pointsCache = remember { mutableListOf<TimedPoint>() }
    val controlTimedPointsCached = remember { ControlTimedPoints() }
    val bezierCached = remember { Bezier() }
    val paint = remember {
        Paint().apply {
            isAntiAlias = true
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
    }

    // Mutable state for logic
    val lastVelocity = remember { mutableFloatStateOf(0f) }
    val lastWidth = remember { mutableFloatStateOf((minWidthPx + maxWidthPx) / 2f) }

    // Update paint color when it changes
    SideEffect {
        paint.color = android.graphics.Color.argb(
            (penColor.alpha * 255).toInt(),
            (penColor.red * 255).toInt(),
            (penColor.green * 255).toInt(),
            (penColor.blue * 255).toInt()
        )
    }

    // Monitor isEmpty state changes to trigger onClear
    LaunchedEffect(state.isEmpty) {
        if (state.isEmpty) {
            currentOnClear()
        }
    }

    // Helper function to get new point (using cache)
    fun getNewPoint(x: Float, y: Float): TimedPoint {
        return if (pointsCache.isEmpty()) {
            TimedPoint()
        } else {
            pointsCache.removeAt(pointsCache.size - 1)
        }.set(x, y)
    }

    fun recyclePoint(point: TimedPoint) {
        pointsCache.add(point)
    }

    fun calculateCurveControlPoints(s1: TimedPoint, s2: TimedPoint, s3: TimedPoint): ControlTimedPoints {
        val dx1 = s1.x - s2.x
        val dy1 = s1.y - s2.y
        val dx2 = s2.x - s3.x
        val dy2 = s2.y - s3.y

        val m1X = (s1.x + s2.x) / 2.0f
        val m1Y = (s1.y + s2.y) / 2.0f
        val m2X = (s2.x + s3.x) / 2.0f
        val m2Y = (s2.y + s3.y) / 2.0f

        val l1 = sqrt(dx1 * dx1 + dy1 * dy1)
        val l2 = sqrt(dx2 * dx2 + dy2 * dy2)

        val dxm = (m1X - m2X)
        val dym = (m1Y - m2Y)
        var k = l2 / (l1 + l2)
        if (k.isNaN()) k = 0.0f
        val cmX = m2X + dxm * k
        val cmY = m2Y + dym * k

        val tx = s2.x - cmX
        val ty = s2.y - cmY

        return controlTimedPointsCached.set(getNewPoint(m1X + tx, m1Y + ty), getNewPoint(m2X + tx, m2Y + ty))
    }

    fun strokeWidth(velocity: Float): Float {
        return (maxWidthPx / (velocity + 1)).coerceAtLeast(minWidthPx)
    }

    fun addBezier(curve: Bezier, startWidth: Float, endWidth: Float, canvas: android.graphics.Canvas) {
        val originalWidth = paint.strokeWidth
        val widthDelta = endWidth - startWidth
        val drawSteps = ceil(curve.length().toDouble()).toFloat()

        for (i in 0 until drawSteps.toInt()) {
            val t = i.toFloat() / drawSteps
            val tt = t * t
            val ttt = tt * t
            val u = 1 - t
            val uu = u * u
            val uuu = uu * u

            var x = uuu * curve.startPoint.x
            x += 3 * uu * t * curve.control1.x
            x += 3 * u * tt * curve.control2.x
            x += ttt * curve.endPoint.x

            var y = uuu * curve.startPoint.y
            y += 3 * uu * t * curve.control1.y
            y += 3 * u * tt * curve.control2.y
            y += ttt * curve.endPoint.y

            paint.strokeWidth = startWidth + ttt * widthDelta
            canvas.drawPoint(x, y, paint)
        }
        paint.strokeWidth = originalWidth
    }

    fun addPoint(newPoint: TimedPoint, canvas: android.graphics.Canvas) {
        points.add(newPoint)

        val pointsCount = points.size
        if (pointsCount > 3) {
            val tmp = calculateCurveControlPoints(points[0], points[1], points[2])
            val c2 = tmp.c2
            recyclePoint(tmp.c1)

            val tmp2 = calculateCurveControlPoints(points[1], points[2], points[3])
            val c3 = tmp2.c1
            recyclePoint(tmp2.c2)

            val curve = bezierCached.set(points[1], c2, c3, points[2])

            val startPoint = curve.startPoint
            val endPoint = curve.endPoint

            var velocity = endPoint.velocityFrom(startPoint)
            if (velocity.isNaN()) velocity = 0.0f

            velocity = velocityFilterWeight * velocity + (1 - velocityFilterWeight) * lastVelocity.floatValue

            val newWidth = strokeWidth(velocity)
            addBezier(curve, lastWidth.floatValue, newWidth, canvas)

            lastVelocity.floatValue = velocity
            lastWidth.floatValue = newWidth

            recyclePoint(points.removeAt(0))
            recyclePoint(c2)
            recyclePoint(c3)
        } else if (pointsCount == 1) {
             val firstPoint = points[0]
             points.add(getNewPoint(firstPoint.x, firstPoint.y))
        }
    }

    Canvas(
        modifier = modifier
            .onSizeChanged { size ->
                if (size.width <= 0 || size.height <= 0) return@onSizeChanged
                // Only create a new bitmap if the size changed and it's necessary
                if (state.bitmap == null || state.bitmap!!.width != size.width || state.bitmap!!.height != size.height) {
                    val newBitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
                    state.bitmap = newBitmap
                    state.clear()
                }
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { offset ->
                        currentOnStartSigning()
                        state.isEmpty = false
                        points.clear()
                        lastVelocity.floatValue = 0f
                        lastWidth.floatValue = (minWidthPx + maxWidthPx) / 2f

                        val canvas = state.bitmap?.let { android.graphics.Canvas(it) }
                        if (canvas != null) {
                            addPoint(getNewPoint(offset.x, offset.y), canvas)
                            state.invalidationTrigger++
                        }
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        val canvas = state.bitmap?.let { android.graphics.Canvas(it) }
                        if (canvas != null) {
                            addPoint(getNewPoint(change.position.x, change.position.y), canvas)
                            state.invalidationTrigger++
                        }
                    },
                    onDragEnd = {
                        currentOnSigned()
                    }
                )
            }
    ) {
        // Read the trigger state to ensure this block re-executes when invalidationTrigger changes
        state.invalidationTrigger

        state.bitmap?.let { b ->
            drawImage(b.asImageBitmap())
        }
    }
}
