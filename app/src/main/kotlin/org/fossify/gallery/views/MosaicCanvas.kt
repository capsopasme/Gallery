package org.fossify.gallery.views

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Magnifier
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * fork: pixelate brush for the editor.
 *
 * Coordinates: strokes live in "document" space = pixels of the preview bitmap. The final image is rendered by
 * scaling the same strokes onto the full-resolution bitmap ([renderOnto]); the block grid is defined in document
 * space too, so preview and output have identical block boundaries.
 *
 * Pixelation never copies the image per stroke: a tiny bitmap (one pixel per block) is drawn through the stroke
 * with a nearest-neighbour BitmapShader. Memory overhead is that tiny bitmap per block size.
 *
 * Gestures: one finger paints (with a magnifier above the finger), two fingers zoom and pan.
 */
class MosaicCanvas(context: Context, attrs: AttributeSet) : View(context, attrs) {
    companion object {
        // blocks across the longer image side for the three block sizes
        val BLOCKS_ACROSS = intArrayOf(120, 60, 30)
        private const val MAX_ZOOM = 8f
        private const val MIN_BRUSH_DP = 8f
        private const val MAX_BRUSH_DP = 72f
        private const val MAGNIFIER_ZOOM = 2f
        private const val MAGNIFIER_SIZE_DP = 120
    }

    private class Stroke(val path: Path, val width: Float, val blockLevel: Int)

    private var docBitmap: Bitmap? = null
    private val strokes = ArrayList<Stroke>()
    private var currentStroke: Stroke? = null
    private val smallBitmaps = HashMap<Int, Bitmap>()

    private val density = resources.displayMetrics.density
    private var baseScale = 1f
    private var baseDx = 0f
    private var baseDy = 0f
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private val docToView = Matrix()
    private val viewToDoc = Matrix()

    private val strokePaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        isAntiAlias = true
        isFilterBitmap = false // nearest neighbour -> crisp blocks
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val outlinePaint = Paint().apply {
        style = Paint.Style.STROKE
        isAntiAlias = true
        strokeWidth = 1.5f * resources.displayMetrics.density
        color = Color.WHITE
        setShadowLayer(2f, 0f, 0f, Color.BLACK)
    }

    var brushPercent = 40
    var blockLevel = 1
    var onStrokesChanged: (() -> Unit)? = null

    private var touchX = -1f
    private var touchY = -1f
    private var lastDocX = 0f
    private var lastDocY = 0f
    private var isPainting = false
    private var wasMultiTouch = false
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var magnifier: Magnifier? = null

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val newZoom = (zoom * detector.scaleFactor).coerceIn(1f, MAX_ZOOM)
            val factor = newZoom / zoom
            // keep the focal point under the fingers
            panX = detector.focusX - (detector.focusX - panX) * factor
            panY = detector.focusY - (detector.focusY - panY) * factor
            zoom = newZoom
            updateMatrix()
            return true
        }
    })

    fun hasChanges() = strokes.isNotEmpty()

    fun setDocument(bitmap: Bitmap) {
        docBitmap = bitmap
        strokes.clear()
        currentStroke = null
        smallBitmaps.values.forEach { it.recycle() }
        smallBitmaps.clear()
        zoom = 1f
        panX = 0f
        panY = 0f
        updateMatrix()
        onStrokesChanged?.invoke()
    }

    fun undo() {
        if (strokes.isNotEmpty()) {
            strokes.removeAt(strokes.lastIndex)
            invalidate()
            onStrokesChanged?.invoke()
        }
    }

    fun clear() {
        strokes.clear()
        invalidate()
        onStrokesChanged?.invoke()
    }

    /** Draws all strokes onto [target] (the full-resolution image), using a block bitmap built from it. */
    fun renderOnto(target: Bitmap) {
        val doc = docBitmap ?: return
        if (strokes.isEmpty()) {
            return
        }

        val sx = target.width.toFloat() / doc.width
        val sy = target.height.toFloat() / doc.height
        val canvas = Canvas(target)
        canvas.scale(sx, sy)
        val paint = Paint(strokePaint)
        val levels = strokes.map { it.blockLevel }.toSet()
        val shaders = HashMap<Int, BitmapShader>()
        val tmp = ArrayList<Bitmap>()
        levels.forEach { level ->
            val (w, h) = gridFor(doc, level)
            // block colours averaged from the full-resolution pixels, grid identical to the preview
            val small = downscaleSmooth(target, w, h)
            tmp.add(small)
            shaders[level] = makeShader(small, doc)
        }

        for (stroke in strokes) {
            paint.shader = shaders[stroke.blockLevel]
            paint.strokeWidth = stroke.width
            canvas.drawPath(stroke.path, paint)
        }
        tmp.forEach { it.recycle() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateMatrix()
    }

    private fun updateMatrix() {
        val doc = docBitmap ?: return
        if (width == 0 || height == 0) {
            return
        }

        baseScale = min(width.toFloat() / doc.width, height.toFloat() / doc.height)
        baseDx = (width - doc.width * baseScale) / 2f
        baseDy = (height - doc.height * baseScale) / 2f

        // keep the image within the view when zoomed
        val scaledW = doc.width * baseScale * zoom
        val scaledH = doc.height * baseScale * zoom
        panX = clampPan(panX, scaledW, width.toFloat(), baseDx * zoom)
        panY = clampPan(panY, scaledH, height.toFloat(), baseDy * zoom)

        docToView.reset()
        docToView.postScale(baseScale, baseScale)
        docToView.postTranslate(baseDx, baseDy)
        docToView.postScale(zoom, zoom)
        docToView.postTranslate(panX, panY)
        docToView.invert(viewToDoc)
        invalidate()
    }

    private fun clampPan(pan: Float, content: Float, viewport: Float, offset: Float): Float {
        return if (content <= viewport) {
            // centered: undo the zoomed base offset
            (viewport - content) / 2f - offset
        } else {
            pan.coerceIn(viewport - content - offset, -offset)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val doc = docBitmap ?: return
        canvas.save()
        canvas.concat(docToView)
        canvas.drawBitmap(doc, 0f, 0f, bitmapPaint)
        for (stroke in strokes) {
            drawStroke(canvas, doc, stroke)
        }
        currentStroke?.let { drawStroke(canvas, doc, it) }
        canvas.restore()

        if (isPainting && touchX >= 0f) {
            val radius = currentBrushWidthDoc() * baseScale * zoom / 2f
            canvas.drawCircle(touchX, touchY, radius, outlinePaint)
        }
    }

    private fun drawStroke(canvas: Canvas, doc: Bitmap, stroke: Stroke) {
        strokePaint.shader = shaderFor(doc, stroke.blockLevel)
        strokePaint.strokeWidth = stroke.width
        canvas.drawPath(stroke.path, strokePaint)
    }

    private val previewShaders = HashMap<Int, BitmapShader>()

    private fun shaderFor(doc: Bitmap, level: Int): BitmapShader {
        previewShaders[level]?.let { if (smallBitmaps[level]?.isRecycled == false) return it }
        val (w, h) = gridFor(doc, level)
        val small = downscaleSmooth(doc, w, h)
        smallBitmaps[level]?.recycle()
        smallBitmaps[level] = small
        return makeShader(small, doc).also { previewShaders[level] = it }
    }

    /** one small-bitmap pixel = one block, stretched over the document (blocks are square within a fraction) */
    private fun makeShader(small: Bitmap, doc: Bitmap): BitmapShader {
        return BitmapShader(small, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply { setScale(doc.width.toFloat() / small.width, doc.height.toFloat() / small.height) })
        }
    }

    /** number of blocks horizontally / vertically for the given block size level */
    private fun gridFor(doc: Bitmap, level: Int): Pair<Int, Int> {
        val block = max(doc.width, doc.height).toFloat() / BLOCKS_ACROSS[level.coerceIn(0, BLOCKS_ACROSS.lastIndex)]
        val w = max(1, ceil(doc.width / block).toInt())
        val h = max(1, ceil(doc.height / block).toInt())
        return Pair(w, h)
    }

    /** Scales [src] down to [w]x[h]; halving steps approximate an area average instead of sparse sampling. */
    private fun downscaleSmooth(src: Bitmap, w: Int, h: Int): Bitmap {
        var current = src
        while (current.width / 2 >= w * 2 && current.height / 2 >= h * 2) {
            val next = Bitmap.createScaledBitmap(current, current.width / 2, current.height / 2, true)
            if (current !== src) {
                current.recycle()
            }
            current = next
        }

        var result = Bitmap.createScaledBitmap(current, w, h, true)
        if (result === src) {
            // createScaledBitmap returns the source itself when the size already matches
            result = src.copy(Bitmap.Config.ARGB_8888, false)
        }
        if (current !== src && current !== result) {
            current.recycle()
        }
        return result
    }

    private fun currentBrushWidthDoc(): Float {
        val dp = MIN_BRUSH_DP + (MAX_BRUSH_DP - MIN_BRUSH_DP) * brushPercent / 100f
        return dp * density / (baseScale * zoom)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (docBitmap == null) {
            return false
        }

        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                wasMultiTouch = false
                startStroke(event.x, event.y)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // second finger: this is a zoom/pan gesture, drop the stroke that just started
                wasMultiTouch = true
                cancelStroke()
                lastFocusX = focusX(event)
                lastFocusY = focusY(event)
            }

            MotionEvent.ACTION_MOVE -> {
                if (wasMultiTouch) {
                    if (event.pointerCount >= 2) {
                        val fx = focusX(event)
                        val fy = focusY(event)
                        panX += fx - lastFocusX
                        panY += fy - lastFocusY
                        lastFocusX = fx
                        lastFocusY = fy
                        updateMatrix()
                    }
                } else {
                    for (i in 0 until event.historySize) {
                        moveStroke(event.getHistoricalX(i), event.getHistoricalY(i))
                    }
                    moveStroke(event.x, event.y)
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // reset the focus so the remaining finger doesn't jump the image
                val remaining = (0 until event.pointerCount).filter { it != event.actionIndex }
                if (remaining.isNotEmpty()) {
                    lastFocusX = remaining.map { event.getX(it) }.average().toFloat()
                    lastFocusY = remaining.map { event.getY(it) }.average().toFloat()
                }
            }

            MotionEvent.ACTION_UP -> finishStroke()
            MotionEvent.ACTION_CANCEL -> cancelStroke()
        }
        return true
    }

    private fun focusX(event: MotionEvent) = (0 until event.pointerCount).map { event.getX(it) }.average().toFloat()

    private fun focusY(event: MotionEvent) = (0 until event.pointerCount).map { event.getY(it) }.average().toFloat()

    private fun toDoc(x: Float, y: Float): FloatArray {
        val point = floatArrayOf(x, y)
        viewToDoc.mapPoints(point)
        return point
    }

    private fun startStroke(x: Float, y: Float) {
        val p = toDoc(x, y)
        val path = Path().apply { moveTo(p[0], p[1]) }
        currentStroke = Stroke(path, currentBrushWidthDoc(), blockLevel)
        lastDocX = p[0]
        lastDocY = p[1]
        isPainting = true
        touchX = x
        touchY = y
        showMagnifier(x, y)
        invalidate()
    }

    private fun moveStroke(x: Float, y: Float) {
        val stroke = currentStroke ?: return
        val p = toDoc(x, y)
        stroke.path.quadTo(lastDocX, lastDocY, (p[0] + lastDocX) / 2f, (p[1] + lastDocY) / 2f)
        lastDocX = p[0]
        lastDocY = p[1]
        touchX = x
        touchY = y
        showMagnifier(x, y)
        invalidate()
    }

    private fun finishStroke() {
        val stroke = currentStroke
        if (stroke != null && !wasMultiTouch) {
            // a tap paints a dot
            stroke.path.lineTo(lastDocX + 0.1f, lastDocY + 0.1f)
            strokes.add(stroke)
            onStrokesChanged?.invoke()
        }
        currentStroke = null
        endTouch()
    }

    private fun cancelStroke() {
        currentStroke = null
        endTouch()
    }

    private fun endTouch() {
        isPainting = false
        touchX = -1f
        magnifier?.dismiss()
        invalidate()
    }

    private fun showMagnifier(x: Float, y: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return
        }

        if (magnifier == null) {
            magnifier = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val size = (MAGNIFIER_SIZE_DP * density).toInt()
                Magnifier.Builder(this)
                    .setSize(size, size)
                    .setInitialZoom(MAGNIFIER_ZOOM)
                    .setCornerRadius(size / 2f)
                    .setDefaultSourceToMagnifierOffset(0, -(size * 0.9f).toInt())
                    .build()
            } else {
                Magnifier(this)
            }
        }
        magnifier?.show(x, y)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        magnifier?.dismiss()
        magnifier = null
    }
}
