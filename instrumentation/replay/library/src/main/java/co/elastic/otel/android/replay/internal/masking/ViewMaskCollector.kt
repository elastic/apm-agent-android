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

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.text.InputType
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import co.elastic.otel.android.replay.ElasticSessionReplay
import co.elastic.otel.android.replay.ReplayConfiguration
import kotlin.math.ceil
import kotlin.math.floor

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal object ViewMaskCollector {

    enum class TagOverride {
        NONE,
        MASK,
        UNMASK,
    }

    /**
     * Collects mask rectangles in [rootView] coordinate space.
     * Must be invoked on the UI thread immediately prior to frame capture.
     */
    fun collect(rootView: View, config: ReplayConfiguration): List<Rect> {
        val rootWidth = rootView.width
        val rootHeight = rootView.height
        if (rootWidth <= 0 || rootHeight <= 0 || rootView.visibility != View.VISIBLE) {
            return emptyList()
        }
        val rootLocation = IntArray(2)
        rootView.getLocationInWindow(rootLocation)
        val rootBounds = Rect(0, 0, rootWidth, rootHeight)
        val rootMatrix = Matrix()
        val localRootMatrix = rootView.matrix
        if (localRootMatrix != null && !localRootMatrix.isIdentity) {
            rootMatrix.set(localRootMatrix)
        }
        val out = ArrayList<Rect>()
        walk(
            view = rootView,
            viewMatrix = rootMatrix,
            clipRect = rootBounds,
            rootOriginX = rootLocation[0],
            rootOriginY = rootLocation[1],
            config = config,
            inheritedTag = TagOverride.NONE,
            out = out,
        )
        return out
    }

    private fun walk(
        view: View,
        viewMatrix: Matrix,
        clipRect: Rect,
        rootOriginX: Int,
        rootOriginY: Int,
        config: ReplayConfiguration,
        inheritedTag: TagOverride,
        out: MutableList<Rect>,
    ) {
        if (view.visibility != View.VISIBLE || view.alpha <= 0f) {
            return
        }

        val allowsUnclippedChildren = view is ViewGroup && !view.clipChildren
        val hasSize = view.width > 0 && view.height > 0
        if (!hasSize && !allowsUnclippedChildren) {
            return
        }

        val clippedSelfRect = if (hasSize) {
            val mapped = mapRectOutward(
                matrix = viewMatrix,
                left = 0f,
                top = 0f,
                right = view.width.toFloat(),
                bottom = view.height.toFloat(),
            )
            if (mapped.intersect(clipRect) && !mapped.isEmpty) mapped else null
        } else {
            null
        }

        if (clippedSelfRect == null && !allowsUnclippedChildren) {
            return
        }

        val directTag = when (view.tag) {
            ElasticSessionReplay.MASK_VIEW_TAG -> TagOverride.MASK
            ElasticSessionReplay.UNMASK_VIEW_TAG -> TagOverride.UNMASK
            else -> TagOverride.NONE
        }
        val tagOverride = if (directTag != TagOverride.NONE) directTag else inheritedTag

        if (tagOverride == TagOverride.MASK) {
            if (clippedSelfRect != null) {
                out.add(clippedSelfRect)
            }
            if (!allowsUnclippedChildren) {
                return
            }
        }

        if (clippedSelfRect != null &&
            view.javaClass.name == ComposeMaskCollector.ANDROID_COMPOSE_VIEW_CLASS
        ) {
            ComposeMaskCollector.collect(
                composeView = view,
                composeBoundsInRoot = clippedSelfRect,
                rootOriginX = rootOriginX,
                rootOriginY = rootOriginY,
                config = config,
                initialTag = tagOverride,
                out = out,
            )
            return
        }

        // Password fields stay masked even inside an UNMASK subtree or if explicitly tagged UNMASK.
        // Check TextView (EditText's superclass) so password-typed TextViews are also caught.
        if (clippedSelfRect != null && view is TextView && isPasswordInput(view.inputType)) {
            out.add(clippedSelfRect)
            return
        }

        // Opaque surfaces require a direct UNMASK tag on the view itself so an ancestor UNMASK
        // container never silently exposes embedded web or surface content.
        if (clippedSelfRect != null && tagOverride != TagOverride.MASK &&
            (view is WebView || view is SurfaceView || view is TextureView)
        ) {
            if (directTag != TagOverride.UNMASK) {
                out.add(clippedSelfRect)
                return
            }
        }

        if (clippedSelfRect != null && tagOverride != TagOverride.UNMASK && tagOverride != TagOverride.MASK) {
            when {
                view is EditText -> {
                    if (config.maskAllInputs || config.maskAllText) {
                        out.add(clippedSelfRect)
                        return
                    }
                }
                view is TextView -> {
                    if (config.maskAllText) {
                        if (!view.text.isNullOrEmpty()) {
                            collectTextViewRects(view, viewMatrix, clippedSelfRect, out)
                            return
                        }
                        if (!view.hint.isNullOrEmpty()) {
                            out.add(clippedSelfRect)
                            return
                        }
                    }
                }
                view is ImageView -> {
                    if (config.maskAllImages && view.drawable != null) {
                        out.add(clippedSelfRect)
                        return
                    }
                }
            }
        }

        if (view is ViewGroup) {
            val childClip = if (allowsUnclippedChildren) {
                clipRect
            } else {
                clippedSelfRect ?: return
            }
            val childCount = view.childCount
            val scrollX = view.scrollX
            val scrollY = view.scrollY
            for (i in 0 until childCount) {
                val child = view.getChildAt(i) ?: continue
                val childMatrix = Matrix(viewMatrix)
                childMatrix.preTranslate(
                    (child.left - scrollX).toFloat(),
                    (child.top - scrollY).toFloat(),
                )
                val localMatrix = child.matrix
                if (localMatrix != null && !localMatrix.isIdentity) {
                    childMatrix.preConcat(localMatrix)
                }
                walk(
                    view = child,
                    viewMatrix = childMatrix,
                    clipRect = childClip,
                    rootOriginX = rootOriginX,
                    rootOriginY = rootOriginY,
                    config = config,
                    inheritedTag = tagOverride,
                    out = out,
                )
            }
        }
    }

    private fun collectTextViewRects(
        textView: TextView,
        viewMatrix: Matrix,
        clippedViewRect: Rect,
        out: MutableList<Rect>,
    ) {
        val layout = textView.layout
        if (layout == null || layout.lineCount == 0) {
            out.add(clippedViewRect)
            return
        }
        val offsetX = (textView.totalPaddingLeft - textView.scrollX).toFloat()
        val offsetY = (textView.totalPaddingTop - textView.scrollY).toFloat()
        var addedAny = false
        for (line in 0 until layout.lineCount) {
            val lineLeft = offsetX + layout.getLineLeft(line)
            val lineRight = offsetX + layout.getLineRight(line)
            val lineTop = offsetY + layout.getLineTop(line).toFloat()
            val lineBottom = offsetY + layout.getLineBottom(line).toFloat()
            if (lineRight <= lineLeft || lineBottom <= lineTop) {
                continue
            }
            val lineRect = mapRectOutward(viewMatrix, lineLeft, lineTop, lineRight, lineBottom)
            if (lineRect.intersect(clippedViewRect) && !lineRect.isEmpty) {
                out.add(lineRect)
                addedAny = true
            }
        }
        if (!addedAny) {
            out.add(clippedViewRect)
        }
    }

    private fun mapRectOutward(
        matrix: Matrix,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): Rect {
        val rectF = RectF(left, top, right, bottom)
        matrix.mapRect(rectF)
        return Rect(
            floor(rectF.left).toInt(),
            floor(rectF.top).toInt(),
            ceil(rectF.right).toInt(),
            ceil(rectF.bottom).toInt(),
        )
    }

    internal fun isPasswordInput(inputType: Int): Boolean {
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputClass) {
            InputType.TYPE_CLASS_TEXT ->
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            InputType.TYPE_CLASS_NUMBER ->
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }
}
