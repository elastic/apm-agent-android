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
        val out = ArrayList<Rect>()
        walk(
            view = rootView,
            viewLeftInRoot = 0,
            viewTopInRoot = 0,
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
        viewLeftInRoot: Int,
        viewTopInRoot: Int,
        clipRect: Rect,
        rootOriginX: Int,
        rootOriginY: Int,
        config: ReplayConfiguration,
        inheritedTag: TagOverride,
        out: MutableList<Rect>,
    ) {
        if (view.visibility != View.VISIBLE || view.alpha <= 0f || view.width <= 0 || view.height <= 0) {
            return
        }

        val left = viewLeftInRoot
        val top = viewTopInRoot
        val viewRect = Rect(left, top, left + view.width, top + view.height)
        if (!viewRect.intersect(clipRect) || viewRect.isEmpty) {
            return
        }

        val tagOverride = when (view.tag) {
            ElasticSessionReplay.MASK_VIEW_TAG -> TagOverride.MASK
            ElasticSessionReplay.UNMASK_VIEW_TAG -> TagOverride.UNMASK
            else -> inheritedTag
        }

        if (tagOverride == TagOverride.MASK) {
            out.add(viewRect)
            return
        }

        if (view.javaClass.name == ComposeMaskCollector.ANDROID_COMPOSE_VIEW_CLASS) {
            ComposeMaskCollector.collect(
                composeView = view,
                composeBoundsInRoot = viewRect,
                rootOriginX = rootOriginX,
                rootOriginY = rootOriginY,
                config = config,
                initialTag = tagOverride,
                out = out,
            )
            return
        }

        // Password fields stay masked even inside an UNMASK subtree or if explicitly tagged UNMASK.
        if (view is EditText && isPasswordInput(view.inputType)) {
            out.add(viewRect)
            return
        }

        if (tagOverride != TagOverride.UNMASK) {
            when {
                view is WebView || view is SurfaceView || view is TextureView -> {
                    out.add(viewRect)
                    return
                }
                view is EditText -> {
                    if (config.maskAllInputs || config.maskAllText) {
                        out.add(viewRect)
                        return
                    }
                }
                view is TextView -> {
                    if (config.maskAllText && !view.text.isNullOrEmpty()) {
                        collectTextViewRects(view, left, top, viewRect, out)
                        return
                    }
                }
                view is ImageView -> {
                    if (config.maskAllImages && view.drawable != null) {
                        out.add(viewRect)
                        return
                    }
                }
            }
        }

        if (view is ViewGroup) {
            val childCount = view.childCount
            val scrollX = view.scrollX
            val scrollY = view.scrollY
            for (i in 0 until childCount) {
                val child = view.getChildAt(i) ?: continue
                walk(
                    view = child,
                    viewLeftInRoot = left + child.left - scrollX + child.translationX.toInt(),
                    viewTopInRoot = top + child.top - scrollY + child.translationY.toInt(),
                    clipRect = viewRect,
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
        rawLeft: Int,
        rawTop: Int,
        clippedViewRect: Rect,
        out: MutableList<Rect>,
    ) {
        val layout = textView.layout
        if (layout == null || layout.lineCount == 0) {
            out.add(clippedViewRect)
            return
        }
        val offsetX = rawLeft + textView.totalPaddingLeft - textView.scrollX
        val offsetY = rawTop + textView.totalPaddingTop - textView.scrollY
        var addedAny = false
        for (line in 0 until layout.lineCount) {
            val lineLeft = offsetX + layout.getLineLeft(line).toInt()
            val lineRight = offsetX + layout.getLineRight(line).toInt()
            val lineTop = offsetY + layout.getLineTop(line)
            val lineBottom = offsetY + layout.getLineBottom(line)
            if (lineRight <= lineLeft || lineBottom <= lineTop) {
                continue
            }
            val lineRect = Rect(lineLeft, lineTop, lineRight, lineBottom)
            if (lineRect.intersect(clippedViewRect) && !lineRect.isEmpty) {
                out.add(lineRect)
                addedAny = true
            }
        }
        if (!addedAny) {
            out.add(clippedViewRect)
        }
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
