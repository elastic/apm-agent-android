/*
 * Licensed to Elasticsearch B.V. under one or more contributor
 * license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright
 * ownership. Elasticsearch B.V. licenses this file to you under
 * the Apache License, Version 2.0 (the "License"); you may
 * not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *	http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package co.elastic.otel.android.replay.internal.masking

import android.graphics.Rect
import android.view.View
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawStyle
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.ModifierInfo
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import co.elastic.otel.android.replay.ElasticSessionReplay
import co.elastic.otel.android.replay.ReplayConfiguration
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal object ComposeMaskCollector {

    const val ANDROID_COMPOSE_VIEW_CLASS = "androidx.compose.ui.platform.AndroidComposeView"

    const val ABSTRACT_COMPOSE_VIEW_CLASS = "androidx.compose.ui.platform.AbstractComposeView"

    private class ReflectionMismatchException(message: String) : RuntimeException(message)

    private class CachedMethod(val method: Method?)

    private class CachedField(val field: Field?)

    private val methodCache = ConcurrentHashMap<Class<*>, ConcurrentHashMap<String, CachedMethod>>()

    private val fieldCache = ConcurrentHashMap<Class<*>, ConcurrentHashMap<String, CachedField>>()

    private val inputTextProperty: SemanticsPropertyKey<AnnotatedString>? by lazy {
        try {
            SemanticsProperties.InputText
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Collects mask rectangles for an `AndroidComposeView` in root-view coordinates.
     * Fails closed: any reflection or API error masks the entire Compose view bounds.
     */
    fun collect(
        composeView: View,
        composeBoundsInRoot: Rect,
        rootOriginX: Int,
        rootOriginY: Int,
        config: ReplayConfiguration,
        out: MutableList<Rect>,
        initialTag: ViewMaskCollector.TagOverride = ViewMaskCollector.TagOverride.NONE,
        effectiveClipInRoot: Rect = composeBoundsInRoot,
    ) {
        if (effectiveClipInRoot.isEmpty) {
            return
        }
        val collected = ArrayList<Rect>()
        try {
            val rootNode = getRootLayoutNode(composeView)
            if (rootNode == null) {
                out.add(Rect(effectiveClipInRoot))
                return
            }
            walkNode(
                node = rootNode,
                clipRect = effectiveClipInRoot,
                rootOriginX = rootOriginX,
                rootOriginY = rootOriginY,
                config = config,
                inheritedTag = initialTag,
                out = collected,
            )
            out.addAll(collected)
        } catch (_: Throwable) {
            // Fail closed when Compose internals differ or classes are missing.
            out.add(Rect(effectiveClipInRoot))
        }
    }

    internal fun walkNode(
        node: Any,
        clipRect: Rect,
        rootOriginX: Int,
        rootOriginY: Int,
        config: ReplayConfiguration,
        inheritedTag: ViewMaskCollector.TagOverride,
        out: MutableList<Rect>,
    ) {
        val layoutInfo = node as? LayoutInfo
        if (layoutInfo != null && !layoutInfo.isPlaced) {
            return
        }
        if (isNodeTransparent(node)) {
            return
        }

        val semantics = readSemantics(node)
        val directTag = resolveTagOverride(semantics)
        // Inherited MASK stays dominant so an UNMASK descendant overflowing an unclipped
        // masked Compose container cannot leak outside the parent's mask rectangle.
        val nodeTag = when {
            inheritedTag == ViewMaskCollector.TagOverride.MASK ||
                directTag == ViewMaskCollector.TagOverride.MASK -> ViewMaskCollector.TagOverride.MASK
            directTag != null -> directTag
            else -> inheritedTag
        }

        val coords = resolveCoordinates(node, layoutInfo)
        val nodeRect = computeNodeRect(coords, rootOriginX, rootOriginY)
        val visibleRect = if (nodeRect != null) {
            Rect(nodeRect).takeIf { it.intersect(clipRect) }
        } else {
            null
        }

        // Password fields and explicit/inherited MASK tags cannot be overridden by UNMASK.
        // Continue traversing children when MASK is active because Compose containers do not clip
        // overflowing descendants by default.
        if (nodeTag == ViewMaskCollector.TagOverride.MASK || isPasswordSemantics(semantics)) {
            val maskRect = expandForTextPaintBounds(
                baseRect = visibleRect,
                coords = coords,
                semantics = semantics,
                modifierFlags = inspectModifiers(node, layoutInfo),
                clipRect = clipRect,
                rootOriginX = rootOriginX,
                rootOriginY = rootOriginY,
            )
            if (maskRect != null && !maskRect.isEmpty) {
                out.add(maskRect)
            }
            val children = readChildren(node)
            for (child in children) {
                if (child != null) {
                    walkNode(
                        node = child,
                        clipRect = clipRect,
                        rootOriginX = rootOriginX,
                        rootOriginY = rootOriginY,
                        config = config,
                        inheritedTag = ViewMaskCollector.TagOverride.MASK,
                        out = out,
                    )
                }
            }
            return
        }

        // Primary masking spine: public Compose Semantics. Private modifier inspection runs as an
        // additive precision layer for unsemantic Painter/Text modifiers and paint-outset bounds.
        val maskBySemantics = nodeTag != ViewMaskCollector.TagOverride.UNMASK &&
            shouldMaskSemantics(semantics, config)
        val modifierFlags = if (nodeTag == ViewMaskCollector.TagOverride.UNMASK) {
            null
        } else {
            inspectModifiers(node, layoutInfo)
        }
        val shouldMask = maskBySemantics ||
            (modifierFlags != null &&
                ((config.maskAllText && modifierFlags.hasTextModifier) ||
                    (config.maskAllImages && modifierFlags.hasImagePainter)))

        if (shouldMask) {
            val maskRect = expandForTextPaintBounds(
                baseRect = visibleRect,
                coords = coords,
                semantics = semantics,
                modifierFlags = modifierFlags,
                clipRect = clipRect,
                rootOriginX = rootOriginX,
                rootOriginY = rootOriginY,
            )
            if (maskRect != null && !maskRect.isEmpty) {
                out.add(maskRect)
            }
        }

        val childTag = if (shouldMask && semantics?.isClearingSemantics == true) {
            ViewMaskCollector.TagOverride.MASK
        } else {
            nodeTag
        }
        val children = readChildren(node)
        for (child in children) {
            if (child != null) {
                walkNode(
                    node = child,
                    clipRect = clipRect,
                    rootOriginX = rootOriginX,
                    rootOriginY = rootOriginY,
                    config = config,
                    inheritedTag = childTag,
                    out = out,
                )
            }
        }
    }

    private fun isNodeTransparent(node: Any): Boolean {
        val method = findMethod(node.javaClass, "isTransparent") ?: return false
        val value = method.invoke(node)
        if (value != null && value !is Boolean) {
            throw ReflectionMismatchException("Unexpected isTransparent return type: ${value.javaClass.name}")
        }
        return value == true
    }

    private fun readSemantics(node: Any): SemanticsConfiguration? {
        val method = findMethod(node.javaClass, "getSemanticsConfiguration")
            ?: findMethod(node.javaClass, "getCollapsedSemantics\$ui_release")
            ?: findMethod(node.javaClass, "getCollapsedSemantics")
            ?: throw ReflectionMismatchException("Missing Compose semantics accessor on ${node.javaClass.name}")
        val raw = method.invoke(node) ?: return null
        return raw as? SemanticsConfiguration
            ?: throw ReflectionMismatchException("Unexpected Compose semantics type: ${raw.javaClass.name}")
    }

    private fun readChildren(node: Any): List<Any?> {
        val method = findMethod(node.javaClass, "getChildrenInfo")
            ?: findMethod(node.javaClass, "getZSortedChildren")
            ?: findMethod(node.javaClass, "getChildren\$ui_release")
            ?: findMethod(node.javaClass, "getChildren")
            ?: throw ReflectionMismatchException("Missing Compose children accessor on ${node.javaClass.name}")
        val raw = method.invoke(node)
            ?: throw ReflectionMismatchException("Null Compose children collection on ${node.javaClass.name}")
        return when (raw) {
            is List<*> -> raw
            else -> {
                val asMutableList = findMethod(raw.javaClass, "asMutableList")
                    ?: throw ReflectionMismatchException("Unsupported Compose children container: ${raw.javaClass.name}")
                asMutableList.invoke(raw) as? List<*>
                    ?: throw ReflectionMismatchException("asMutableList did not return List on ${raw.javaClass.name}")
            }
        }
    }

    private fun resolveCoordinates(
        node: Any,
        layoutInfo: LayoutInfo?,
    ): LayoutCoordinates? {
        val coords: LayoutCoordinates = if (layoutInfo != null) {
            layoutInfo.coordinates
        } else {
            val method = findMethod(node.javaClass, "getOuterCoordinator\$ui_release")
                ?: findMethod(node.javaClass, "getCoordinates")
                ?: throw ReflectionMismatchException("Missing Compose coordinates accessor on ${node.javaClass.name}")
            method.invoke(node) as? LayoutCoordinates
                ?: throw ReflectionMismatchException("Unexpected Compose coordinates value on ${node.javaClass.name}")
        }
        return coords.takeIf { it.isAttached }
    }

    private fun computeNodeRect(
        coords: LayoutCoordinates?,
        rootOriginX: Int,
        rootOriginY: Int,
    ): Rect? {
        if (coords == null) {
            return null
        }
        val bounds = coords.boundsInWindow()
        if (bounds.isEmpty) {
            return null
        }
        return Rect(
            floor(bounds.left - rootOriginX).toInt(),
            floor(bounds.top - rootOriginY).toInt(),
            ceil(bounds.right - rootOriginX).toInt(),
            ceil(bounds.bottom - rootOriginY).toInt(),
        )
    }

    /**
     * Expands a masked Compose text node's rectangle when painted glyphs, strokes, or shadows can
     * extend outside [LayoutCoordinates.boundsInWindow].
     *
     * For [TextOverflow.Visible], derives a bounded strip from the node's own layout bounds rather
     * than [TextLayoutResult.multiParagraph] metrics (because Compose's
     * `ParagraphLayoutCache.slowCreateTextLayoutResultOrNull` omits `resolveDefaults` and ignores
     * `softWrap = false`, which under-measures default-fontSize text on high-density displays).
     * Intersecting the strip with [clipRect] ensures scrolled-off rows emit zero masks while
     * covering any overflowing glyphs regardless of font metrics or density.
     */
    private fun expandForTextPaintBounds(
        baseRect: Rect?,
        coords: LayoutCoordinates?,
        semantics: SemanticsConfiguration?,
        modifierFlags: ModifierMaskFlags?,
        clipRect: Rect,
        rootOriginX: Int,
        rootOriginY: Int,
    ): Rect? {
        val hasTextSemantics = semantics != null &&
            (semantics.contains(SemanticsProperties.Text) || hasEditableTextSemantics(semantics))
        val hasText = hasTextSemantics || modifierFlags?.hasTextModifier == true
        if (!hasText) {
            return baseRect
        }

        // Skip SemanticsActions.GetTextLayoutResult (which triggers MultiParagraph re-layout via
        // ParagraphLayoutCache.slowCreateTextLayoutResultOrNull on the UI thread) when standard
        // text modifier inspection already proves no TextOverflow.Visible, shadow, or stroke.
        val needsTextLayoutInspection = modifierFlags == null ||
            !modifierFlags.hasTextModifier ||
            modifierFlags.hasVisibleTextOverflow ||
            modifierFlags.hasTextPaintOutset ||
            semanticsHasActivePaintOutset(semantics)
        if (!needsTextLayoutInspection) {
            return baseRect
        }

        val layoutResults = ArrayList<TextLayoutResult>(1)
        val getTextLayoutAction = semantics?.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
        var fetchedLayout = false
        if (getTextLayoutAction != null) {
            fetchedLayout = try {
                getTextLayoutAction.invoke(layoutResults)
                layoutResults.isNotEmpty()
            } catch (_: Throwable) {
                false
            }
        }

        if (fetchedLayout) {
            var expanded: Rect? = baseRect?.let { Rect(it) }
            for (result in layoutResults) {
                val isVisibleOverflow = result.layoutInput.overflow == TextOverflow.Visible
                val activeShadows = collectActiveShadows(result)
                val activeStrokes = collectActiveStrokes(result)
                if (!isVisibleOverflow && activeShadows.isEmpty() && activeStrokes.isEmpty()) {
                    continue
                }
                if (result.lineCount == 0 && result.layoutInput.text.isEmpty()) {
                    continue
                }
                if (coords == null) {
                    return Rect(clipRect)
                }

                val layoutWidth = result.size.width.toFloat()
                val layoutHeight = result.size.height.toFloat()
                if (!layoutWidth.isFinite() || !layoutHeight.isFinite() ||
                    layoutWidth < 0f || layoutHeight < 0f
                ) {
                    return Rect(clipRect)
                }

                var maxStrokePad = 0f
                for (stroke in activeStrokes) {
                    val pad = computeStrokeOutset(stroke)
                    if (!pad.isFinite()) {
                        return Rect(clipRect)
                    }
                    maxStrokePad = max(maxStrokePad, pad)
                }
                val baseLeft = -maxStrokePad
                val baseTop = -maxStrokePad
                val baseRight = layoutWidth + maxStrokePad
                val baseBottom = layoutHeight + maxStrokePad
                var minLeft = baseLeft
                var minTop = baseTop
                var maxRight = baseRight
                var maxBottom = baseBottom
                for (shadow in activeShadows) {
                    val dx = shadow.offset.x
                    val dy = shadow.offset.y
                    val blur = shadow.blurRadius
                    if (!dx.isFinite() || !dy.isFinite() || !blur.isFinite()) {
                        return Rect(clipRect)
                    }
                    val pad = max(0f, blur)
                    minLeft = min(minLeft, baseLeft + dx - pad)
                    minTop = min(minTop, baseTop + dy - pad)
                    maxRight = max(maxRight, baseRight + dx + pad)
                    maxBottom = max(maxBottom, baseBottom + dy + pad)
                }

                if (!minLeft.isFinite() || !minTop.isFinite() ||
                    !maxRight.isFinite() || !maxBottom.isFinite()
                ) {
                    return Rect(clipRect)
                }

                val padLeft = max(0f, -minLeft)
                val padTop = max(0f, -minTop)
                val padRight = max(0f, maxRight - layoutWidth)
                val padBottom = max(0f, maxBottom - layoutHeight)

                if (isVisibleOverflow) {
                    val overflow = classifyVisibleOverflow(result)
                    if (overflow.canOverflowHorizontally || overflow.canOverflowVertically) {
                        val stripRect = buildVisibleOverflowStrip(
                            coords = coords,
                            clipRect = clipRect,
                            rootOriginX = rootOriginX,
                            rootOriginY = rootOriginY,
                            canOverflowHorizontally = overflow.canOverflowHorizontally,
                            canOverflowVertically = overflow.canOverflowVertically,
                            canExtendLeft = overflow.canExtendLeft,
                            localPadLeft = padLeft,
                            localPadTop = padTop,
                            localPadRight = padRight,
                            localPadBottom = padBottom,
                        )
                        if (stripRect != null && !stripRect.isEmpty) {
                            if (expanded == null) {
                                expanded = stripRect
                            } else {
                                expanded.union(stripRect)
                            }
                        }
                        continue
                    }
                }

                if (minLeft < 0f || minTop < 0f || maxRight > layoutWidth || maxBottom > layoutHeight) {
                    val paintedRect = mapLocalBoxToRoot(
                        coords = coords,
                        left = minLeft,
                        top = minTop,
                        right = maxRight,
                        bottom = maxBottom,
                        rootOriginX = rootOriginX,
                        rootOriginY = rootOriginY,
                    )
                    if (paintedRect == null) {
                        return Rect(clipRect)
                    }
                    if (paintedRect.intersect(clipRect) && !paintedRect.isEmpty) {
                        if (expanded == null) {
                            expanded = paintedRect
                        } else {
                            expanded.union(paintedRect)
                        }
                    }
                }
            }
            return expanded
        }

        // No TextLayoutResult available: bound single-line unwrapped TextOverflow.Visible to its
        // horizontal row strip when axis-aligned; otherwise fail closed to clipRect.
        val hasPaintOutset = modifierFlags?.hasTextPaintOutset == true ||
            semanticsHasActivePaintOutset(semantics)
        if (modifierFlags?.hasVisibleTextOverflow == true || hasPaintOutset) {
            return horizontalStripOrClipFallback(
                coords = coords,
                clipRect = clipRect,
                rootOriginX = rootOriginX,
                rootOriginY = rootOriginY,
                allowHorizontalStrip = !hasPaintOutset &&
                    modifierFlags?.isSingleLineHorizontalOverflow == true,
            )
        }
        return baseRect
    }

    private data class VisibleOverflowAxes(
        val canOverflowHorizontally: Boolean,
        val canOverflowVertically: Boolean,
        val canExtendLeft: Boolean,
    )

    private fun classifyVisibleOverflow(result: TextLayoutResult): VisibleOverflowAxes {
        val input = result.layoutInput
        val constraints = input.constraints
        val text = input.text
        val hasNewline = text.indexOf('\n') >= 0
        val explicitLineCount = if (hasNewline) 1 + text.count { it == '\n' } else 1

        // Use only real laid-out size vs constraints (preserved accurately by ParagraphLayoutCache)
        // and never result.didOverflowWidth / result.didOverflowHeight, because
        // slowCreateTextLayoutResultOrNull builds a synthetic MultiParagraph at maxWidth without
        // resolveDefaults or softWrap = false (causing bogus overflow flags on both axes).
        val hitMaxWidth = constraints.hasBoundedWidth && result.size.width >= constraints.maxWidth
        val hitMaxHeight = constraints.hasBoundedHeight && result.size.height >= constraints.maxHeight

        val canOverflowHorizontally = hitMaxWidth && (!input.softWrap || hasLineHorizontalOverflow(result))
        val canOverflowVertically = if (input.softWrap) {
            hitMaxHeight ||
                (input.maxLines < Int.MAX_VALUE && (hitMaxWidth || explicitLineCount > input.maxLines))
        } else {
            hitMaxHeight || explicitLineCount > input.maxLines
        }

        return VisibleOverflowAxes(
            canOverflowHorizontally = canOverflowHorizontally,
            canOverflowVertically = canOverflowVertically,
            canExtendLeft = canOverflowHorizontally && canHorizontalOverflowExtendLeft(result),
        )
    }

    private fun hasLineHorizontalOverflow(result: TextLayoutResult): Boolean {
        if (result.didOverflowWidth) {
            return true
        }
        val maxWidth = result.layoutInput.constraints.maxWidth.toFloat()
        for (line in 0 until result.lineCount) {
            if (result.getLineLeft(line) < 0f || result.getLineRight(line) > maxWidth) {
                return true
            }
        }
        return false
    }

    private fun buildVisibleOverflowStrip(
        coords: LayoutCoordinates,
        clipRect: Rect,
        rootOriginX: Int,
        rootOriginY: Int,
        canOverflowHorizontally: Boolean,
        canOverflowVertically: Boolean,
        canExtendLeft: Boolean,
        localPadLeft: Float,
        localPadTop: Float,
        localPadRight: Float,
        localPadBottom: Float,
    ): Rect? {
        val transform = axisAlignedScale(coords) ?: return Rect(clipRect)
        val nodeRect = computeNodeRect(coords, rootOriginX, rootOriginY) ?: return Rect(clipRect)

        val padLeft = (if (transform.flippedX) localPadRight else localPadLeft) * transform.scaleX
        val padRight = (if (transform.flippedX) localPadLeft else localPadRight) * transform.scaleX
        val padTop = (if (transform.flippedY) localPadBottom else localPadTop) * transform.scaleY
        val padBottom = (if (transform.flippedY) localPadTop else localPadBottom) * transform.scaleY

        val left = if (canOverflowHorizontally && (canExtendLeft || transform.flippedX)) {
            clipRect.left
        } else {
            floor(nodeRect.left - padLeft).toInt()
        }
        val right = if (canOverflowHorizontally) {
            clipRect.right
        } else {
            ceil(nodeRect.right + padRight).toInt()
        }
        val top = if (canOverflowVertically && transform.flippedY) {
            clipRect.top
        } else {
            floor(nodeRect.top - padTop).toInt()
        }
        val bottom = if (canOverflowVertically && !transform.flippedY) {
            clipRect.bottom
        } else {
            ceil(nodeRect.bottom + padBottom).toInt()
        }

        val strip = Rect(left, top, right, bottom)
        return strip.takeIf { it.intersect(clipRect) && !it.isEmpty }
    }

    private fun canHorizontalOverflowExtendLeft(result: TextLayoutResult): Boolean {
        val align = result.layoutInput.style.textAlign
        if (align == TextAlign.Left) {
            return false
        }
        if (align == TextAlign.Right || align == TextAlign.Center) {
            return true
        }
        var hasRtlParagraph = false
        var hasLtrParagraph = false
        if (result.layoutInput.text.isNotEmpty()) {
            for (line in 0 until result.lineCount) {
                val offset = result.getLineStart(line)
                val dir = try {
                    result.getParagraphDirection(offset)
                } catch (_: Throwable) {
                    return true
                }
                if (dir == ResolvedTextDirection.Rtl) {
                    hasRtlParagraph = true
                } else {
                    hasLtrParagraph = true
                }
            }
        } else if (result.layoutInput.layoutDirection == LayoutDirection.Rtl) {
            hasRtlParagraph = true
        } else {
            hasLtrParagraph = true
        }
        return when (align) {
            TextAlign.End -> hasLtrParagraph
            else -> hasRtlParagraph
        }
    }

    private fun horizontalStripOrClipFallback(
        coords: LayoutCoordinates?,
        clipRect: Rect,
        rootOriginX: Int,
        rootOriginY: Int,
        allowHorizontalStrip: Boolean,
    ): Rect? {
        if (allowHorizontalStrip && coords != null && axisAlignedScale(coords) != null) {
            val nodeRect = computeNodeRect(coords, rootOriginX, rootOriginY)
            if (nodeRect != null) {
                val strip = Rect(clipRect.left, nodeRect.top, clipRect.right, nodeRect.bottom)
                return strip.takeIf { it.intersect(clipRect) && !it.isEmpty }
            }
        }
        return Rect(clipRect)
    }

    private data class AxisAlignedTransform(
        val scaleX: Float,
        val scaleY: Float,
        val flippedX: Boolean,
        val flippedY: Boolean,
    )

    private fun axisAlignedScale(coords: LayoutCoordinates): AxisAlignedTransform? {
        return try {
            val origin = coords.localToWindow(Offset.Zero)
            val unitX = coords.localToWindow(Offset(1f, 0f))
            val unitY = coords.localToWindow(Offset(0f, 1f))
            if (!origin.x.isFinite() || !origin.y.isFinite() ||
                !unitX.x.isFinite() || !unitX.y.isFinite() ||
                !unitY.x.isFinite() || !unitY.y.isFinite()
            ) {
                return null
            }
            if (kotlin.math.abs(unitX.y - origin.y) >= 1e-3f ||
                kotlin.math.abs(unitY.x - origin.x) >= 1e-3f
            ) {
                return null
            }
            val dx = unitX.x - origin.x
            val dy = unitY.y - origin.y
            val scaleX = kotlin.math.abs(dx)
            val scaleY = kotlin.math.abs(dy)
            if (!scaleX.isFinite() || !scaleY.isFinite()) {
                return null
            }
            AxisAlignedTransform(
                scaleX = scaleX,
                scaleY = scaleY,
                flippedX = dx < 0f,
                flippedY = dy < 0f,
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun collectActiveShadows(result: TextLayoutResult): List<Shadow> {
        val shadows = ArrayList<Shadow>(1)
        val styleShadow = result.layoutInput.style.shadow
        if (styleShadow != null && styleShadow.isActiveShadow()) {
            shadows.add(styleShadow)
        }
        for (range in result.layoutInput.text.spanStyles) {
            val spanShadow = range.item.shadow
            if (spanShadow != null && spanShadow.isActiveShadow()) {
                shadows.add(spanShadow)
            }
        }
        return shadows
    }

    private fun collectActiveStrokes(result: TextLayoutResult): List<Stroke> {
        val strokes = ArrayList<Stroke>(1)
        val styleDrawStyle = result.layoutInput.style.drawStyle
        if (styleDrawStyle is Stroke) {
            strokes.add(styleDrawStyle)
        }
        for (range in result.layoutInput.text.spanStyles) {
            val spanDrawStyle = range.item.drawStyle
            if (spanDrawStyle is Stroke) {
                strokes.add(spanDrawStyle)
            }
        }
        return strokes
    }

    internal fun computeStrokeOutset(stroke: Stroke): Float {
        if (!stroke.width.isFinite() || stroke.width < 0f) {
            return Float.NaN
        }
        val halfWidth = max(stroke.width, 1f) * 0.5f
        return if (stroke.join == StrokeJoin.Miter) {
            if (!stroke.miter.isFinite() || stroke.miter < 0f) {
                Float.NaN
            } else {
                halfWidth * max(stroke.miter, 1f)
            }
        } else {
            halfWidth
        }
    }

    private fun semanticsHasActivePaintOutset(semantics: SemanticsConfiguration?): Boolean {
        if (semantics == null) {
            return false
        }
        val textList = semantics.getOrNull(SemanticsProperties.Text)
        if (textList != null && textList.any { it.hasActivePaintOutset() }) {
            return true
        }
        if (semantics.getOrNull(SemanticsProperties.EditableText)?.hasActivePaintOutset() == true) {
            return true
        }
        val inputKey = inputTextProperty
        return inputKey != null && semantics.getOrNull(inputKey)?.hasActivePaintOutset() == true
    }

    private fun AnnotatedString.hasActivePaintOutset(): Boolean =
        spanStyles.any { it.item.shadow.isActiveShadow() || it.item.drawStyle.isActiveStroke() }

    private fun Shadow?.isActiveShadow(): Boolean =
        this != null && this != Shadow.None && color.alpha > 0f

    private fun DrawStyle?.isActiveStroke(): Boolean = this is Stroke

    private fun mapLocalBoxToRoot(
        coords: LayoutCoordinates,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        rootOriginX: Int,
        rootOriginY: Int,
    ): Rect? {
        return try {
            val c1 = coords.localToWindow(Offset(left, top))
            val c2 = coords.localToWindow(Offset(right, top))
            val c3 = coords.localToWindow(Offset(left, bottom))
            val c4 = coords.localToWindow(Offset(right, bottom))
            val winLeft = min(min(c1.x, c2.x), min(c3.x, c4.x))
            val winTop = min(min(c1.y, c2.y), min(c3.y, c4.y))
            val winRight = max(max(c1.x, c2.x), max(c3.x, c4.x))
            val winBottom = max(max(c1.y, c2.y), max(c3.y, c4.y))
            if (!winLeft.isFinite() || !winTop.isFinite() ||
                !winRight.isFinite() || !winBottom.isFinite()
            ) {
                return null
            }
            Rect(
                floor(winLeft - rootOriginX).toInt(),
                floor(winTop - rootOriginY).toInt(),
                ceil(winRight - rootOriginX).toInt(),
                ceil(winBottom - rootOriginY).toInt(),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveTagOverride(semantics: SemanticsConfiguration?): ViewMaskCollector.TagOverride? {
        if (semantics == null) {
            return null
        }
        if (!semantics.contains(SemanticsProperties.TestTag)) {
            return null
        }
        return when (semantics[SemanticsProperties.TestTag]) {
            ElasticSessionReplay.MASK_VIEW_TAG -> ViewMaskCollector.TagOverride.MASK
            ElasticSessionReplay.UNMASK_VIEW_TAG -> ViewMaskCollector.TagOverride.UNMASK
            else -> null
        }
    }

    private fun isPasswordSemantics(semantics: SemanticsConfiguration?): Boolean =
        semantics != null && semantics.contains(SemanticsProperties.Password)

    private fun hasEditableTextSemantics(semantics: SemanticsConfiguration): Boolean {
        if (semantics.contains(SemanticsProperties.EditableText)) {
            return true
        }
        val inputKey = inputTextProperty
        return inputKey != null && semantics.contains(inputKey)
    }

    internal fun shouldMaskSemantics(
        semantics: SemanticsConfiguration?,
        config: ReplayConfiguration,
    ): Boolean {
        if (semantics == null) {
            return false
        }
        if (isPasswordSemantics(semantics)) {
            return true
        }
        // Fail closed when semantics were explicitly cleared (e.g. Modifier.clearAndSetSemantics {})
        // so text or images whose semantics were stripped cannot bypass masking.
        if (semantics.isClearingSemantics &&
            (config.maskAllText || config.maskAllImages || config.maskAllInputs)
        ) {
            return true
        }
        if ((config.maskAllInputs || config.maskAllText) && hasEditableTextSemantics(semantics)) {
            return true
        }
        if (config.maskAllText && semantics.contains(SemanticsProperties.Text)) {
            return true
        }
        val role = semantics.getOrNull(SemanticsProperties.Role)
        if (config.maskAllImages && role == Role.Image) {
            return true
        }
        if (role != Role.Image && (config.maskAllText || config.maskAllImages)) {
            val contentDescriptions = semantics.getOrNull(SemanticsProperties.ContentDescription)
            if (!contentDescriptions.isNullOrEmpty() && contentDescriptions.any { it.isNotBlank() }) {
                return true
            }
        }
        return false
    }

    private data class ModifierMaskFlags(
        val hasImagePainter: Boolean = false,
        val hasTextModifier: Boolean = false,
        val hasVisibleTextOverflow: Boolean = false,
        val hasTextPaintOutset: Boolean = false,
        val isSingleLineHorizontalOverflow: Boolean = false,
    )

    private fun inspectModifiers(node: Any, layoutInfo: LayoutInfo?): ModifierMaskFlags {
        val modifiers = layoutInfo?.getModifierInfo() ?: run {
            val getModifierInfo = findMethod(node.javaClass, "getModifierInfo")
                ?: throw ReflectionMismatchException("Missing Compose getModifierInfo on ${node.javaClass.name}")
            getModifierInfo.invoke(node) as? List<*>
                ?: throw ReflectionMismatchException("Unexpected Compose getModifierInfo return type")
        }
        var hasImagePainter = false
        var hasTextModifier = false
        var hasVisibleTextOverflow = false
        var hasTextPaintOutset = false
        var allVisibleOverflowSingleLineHorizontal = true
        for (info in modifiers) {
            if (info == null) {
                continue
            }
            val modifier = if (info is ModifierInfo) {
                info.modifier
            } else {
                val modMethod = findMethod(info.javaClass, "getModifier")
                    ?: throw ReflectionMismatchException("Missing ModifierInfo.getModifier on ${info.javaClass.name}")
                modMethod.invoke(info)
                    ?: throw ReflectionMismatchException("Null modifier from ${info.javaClass.name}")
            }
            val name = modifier.javaClass.name
            if (name.contains("PainterElement")) {
                hasImagePainter = true
            }
            val isAnnotatedText = name.contains("TextAnnotatedStringElement") ||
                name.contains("SelectableTextAnnotatedStringElement")
            if (isAnnotatedText || name.contains("TextStringSimpleElement")) {
                hasTextModifier = true
                if (isTextModifierOverflowVisible(modifier)) {
                    hasVisibleTextOverflow = true
                    if (!isTextModifierSingleLineHorizontalOverflow(modifier)) {
                        allVisibleOverflowSingleLineHorizontal = false
                    }
                }
                if (hasTextModifierPaintOutsetOrUnreadable(modifier, isAnnotated = isAnnotatedText)) {
                    hasTextPaintOutset = true
                }
            }
        }
        return ModifierMaskFlags(
            hasImagePainter = hasImagePainter,
            hasTextModifier = hasTextModifier,
            hasVisibleTextOverflow = hasVisibleTextOverflow,
            hasTextPaintOutset = hasTextPaintOutset,
            isSingleLineHorizontalOverflow = hasVisibleTextOverflow && allVisibleOverflowSingleLineHorizontal,
        )
    }

    internal fun isTextModifierSingleLineHorizontalOverflow(modifier: Any): Boolean {
        return try {
            val softWrapField = findField(modifier.javaClass, "softWrap") ?: return false
            val softWrap = softWrapField.get(modifier) as? Boolean ?: return false
            if (softWrap) {
                return false
            }
            val maxLinesField = findField(modifier.javaClass, "maxLines")
            val maxLines = maxLinesField?.get(modifier) as? Int
            if (maxLines == 1) {
                return true
            }
            val textField = findField(modifier.javaClass, "text") ?: return false
            val text = textField.get(modifier) as? CharSequence ?: return false
            text.indexOf('\n') < 0
        } catch (_: Throwable) {
            false
        }
    }

    internal fun isTextModifierOverflowVisible(modifier: Any): Boolean {
        return try {
            val field = findField(modifier.javaClass, "overflow") ?: return true
            when (val value = field.get(modifier)) {
                is Int -> value == TEXT_OVERFLOW_VISIBLE_VALUE
                is TextOverflow -> value == TextOverflow.Visible
                else -> true
            }
        } catch (_: Throwable) {
            true
        }
    }

    internal fun hasTextModifierPaintOutsetOrUnreadable(
        modifier: Any,
        isAnnotated: Boolean,
    ): Boolean {
        return try {
            val styleField = findField(modifier.javaClass, "style") ?: return true
            val style = styleField.get(modifier) as? TextStyle ?: return true
            if (style.shadow.isActiveShadow() || style.drawStyle.isActiveStroke()) {
                return true
            }
            if (isAnnotated) {
                val textField = findField(modifier.javaClass, "text") ?: return true
                val annotated = textField.get(modifier) as? AnnotatedString ?: return true
                if (annotated.hasActivePaintOutset()) {
                    return true
                }
            }
            false
        } catch (_: Throwable) {
            true
        }
    }

    private fun findField(cls: Class<*>, name: String): Field? {
        val classFields = fieldCache[cls] ?: ConcurrentHashMap<String, CachedField>().let {
            fieldCache.putIfAbsent(cls, it) ?: it
        }
        val cached = classFields[name]
        if (cached != null) {
            return cached.field
        }
        var resolved: Field? = null
        var current: Class<*>? = cls
        while (current != null && current != Any::class.java) {
            try {
                resolved = current.getDeclaredField(name).apply { isAccessible = true }
                break
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        classFields.putIfAbsent(name, CachedField(resolved))
        return resolved
    }

    // TextOverflow.Visible.value in androidx.compose.ui.text.style.TextOverflow (Clip=1, Ellipsis=2, Visible=3).
    internal const val TEXT_OVERFLOW_VISIBLE_VALUE = 3

    private fun getRootLayoutNode(composeView: View): Any? {
        val getRoot = findMethod(composeView.javaClass, "getRoot") ?: return null
        return getRoot.invoke(composeView)
    }

    private fun findMethod(cls: Class<*>, name: String): Method? {
        val classMethods = methodCache[cls] ?: ConcurrentHashMap<String, CachedMethod>().let {
            methodCache.putIfAbsent(cls, it) ?: it
        }
        val cached = classMethods[name]
        if (cached != null) {
            return cached.method
        }
        val resolved = try {
            cls.getMethod(name)
        } catch (_: NoSuchMethodException) {
            try {
                cls.getDeclaredMethod(name).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                null
            }
        }
        classMethods.putIfAbsent(name, CachedMethod(resolved))
        return resolved
    }
}
