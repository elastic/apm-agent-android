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

import android.annotation.SuppressLint
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.NinePatchDrawable
import android.graphics.drawable.PictureDrawable
import android.text.InputType
import android.text.Spanned
import android.text.method.PasswordTransformationMethod
import android.text.style.DynamicDrawableSpan
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOverlay
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.view.animation.AnimationSet
import android.webkit.WebView
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.Switch
import android.widget.TextView
import android.widget.ToggleButton
import co.elastic.otel.android.replay.ElasticSessionReplay
import co.elastic.otel.android.replay.ReplayConfiguration
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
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
            hasActiveLegacyTransform = false,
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
        hasActiveLegacyTransform: Boolean,
        out: MutableList<Rect>,
    ) {
        val viewAnimation = view.animation
        val retainedByLegacyAnimation = hasActiveLegacyAnimation(viewAnimation)
        if ((view.visibility != View.VISIBLE && !retainedByLegacyAnimation) || view.alpha <= 0f) {
            return
        }

        val legacyTransformActive =
            hasActiveLegacyTransform || hasGeometryAffectingLegacyAnimation(viewAnimation)
        val allowsUnclippedChildren = view is ViewGroup && !view.clipChildren
        val hasSize = view.width > 0 && view.height > 0
        if (!hasSize && !allowsUnclippedChildren) {
            return
        }

        // Legacy View Animations (Translate/Scale/Rotate) are applied at draw time outside
        // View.matrix, so fail closed to the enclosing clipRect while active or latched via fillAfter.
        val clippedSelfRect = if (hasSize) {
            if (legacyTransformActive) {
                if (!clipRect.isEmpty) Rect(clipRect) else null
            } else {
                val mapped = mapRectOutward(
                    matrix = viewMatrix,
                    left = 0f,
                    top = 0f,
                    right = view.width.toFloat(),
                    bottom = view.height.toFloat(),
                )
                if (mapped.intersect(clipRect) && !mapped.isEmpty) mapped else null
            }
        } else {
            null
        }

        val directTag = when (view.tag) {
            ElasticSessionReplay.MASK_VIEW_TAG -> TagOverride.MASK
            ElasticSessionReplay.UNMASK_VIEW_TAG -> TagOverride.UNMASK
            else -> TagOverride.NONE
        }
        val tagOverride = when {
            inheritedTag == TagOverride.MASK || directTag == TagOverride.MASK -> TagOverride.MASK
            directTag != TagOverride.NONE -> directTag
            else -> inheritedTag
        }

        val viewOverlay = readViewOverlay(view)
        if (clippedSelfRect == null && !allowsUnclippedChildren && viewOverlay == null) {
            return
        }

        // Compute effectiveTag before inspecting overlays so overlay views inherit MASK.
        val matchesMaskClass = tagOverride != TagOverride.MASK &&
            directTag != TagOverride.UNMASK &&
            matchesAnyClass(view, config.effectiveMaskViewClasses)
        val effectiveTag = if (matchesMaskClass) TagOverride.MASK else tagOverride

        if (viewOverlay != null) {
            walkViewOverlay(
                overlay = viewOverlay,
                viewMatrix = viewMatrix,
                clipRect = clipRect,
                rootOriginX = rootOriginX,
                rootOriginY = rootOriginY,
                config = config,
                inheritedTag = effectiveTag,
                hasActiveLegacyTransform = legacyTransformActive,
                out = out,
            )
        }

        // 1. MASK_VIEW_TAG (direct or inherited) always masks.
        if (tagOverride == TagOverride.MASK) {
            if (clippedSelfRect != null) {
                out.add(clippedSelfRect)
            }
            if (!allowsUnclippedChildren) {
                return
            }
        }

        // 2. Password fields stay masked even inside an UNMASK subtree, if tagged UNMASK,
        //    or if listed in unmaskViewClasses.
        if (clippedSelfRect != null && view is TextView && isPasswordView(view)) {
            out.add(clippedSelfRect)
            return
        }

        // 3. maskViewClasses masks unless directly tagged UNMASK (not bypassed by ancestor UNMASK),
        //    propagates MASK to children when clipChildren=false, and beats unmaskViewClasses.
        if (matchesMaskClass) {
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
            val sizeBeforeCompose = out.size
            ComposeMaskCollector.collect(
                composeView = view,
                composeBoundsInRoot = clippedSelfRect,
                rootOriginX = rootOriginX,
                rootOriginY = rootOriginY,
                config = config,
                initialTag = effectiveTag,
                out = out,
            )
            if (legacyTransformActive && out.size > sizeBeforeCompose) {
                while (out.size > sizeBeforeCompose) {
                    out.removeAt(out.lastIndex)
                }
                out.add(clippedSelfRect)
            }
            // Continue traversing ViewGroup children so native views hosted via Compose AndroidView
            // (WebView, EditText/password, ImageView, tagged views) are also masked.
        }

        // 4. Opaque surfaces require a direct UNMASK tag on the view itself so neither an ancestor
        //    UNMASK container nor unmaskViewClasses can silently expose web or surface content.
        if (clippedSelfRect != null && effectiveTag != TagOverride.MASK &&
            (view is WebView || view is SurfaceView || view is TextureView)
        ) {
            if (directTag != TagOverride.UNMASK) {
                out.add(clippedSelfRect)
                return
            }
        }

        // 5. unmaskViewClasses suppresses only default maskAll* rules on the matched view itself
        //    and does not propagate to children.
        val matchedUnmaskClass = effectiveTag != TagOverride.UNMASK &&
            effectiveTag != TagOverride.MASK &&
            matchesAnyClass(view, config.effectiveUnmaskViewClasses)

        if (clippedSelfRect != null &&
            effectiveTag != TagOverride.UNMASK &&
            effectiveTag != TagOverride.MASK &&
            !matchedUnmaskClass
        ) {
            when {
                config.maskAllImages && hasImageBearingDrawable(view) -> {
                    out.add(clippedSelfRect)
                    if (!allowsUnclippedChildren) {
                        return
                    }
                }
                view is TextView && config.maskAllImages &&
                    (hasCompoundDrawable(view) || hasInlineDrawableSpan(view)) -> {
                    out.add(clippedSelfRect)
                    return
                }
                view is EditText -> {
                    if (config.maskAllInputs || config.maskAllText) {
                        out.add(clippedSelfRect)
                        return
                    }
                }
                view is TextView -> {
                    if (config.maskAllText && hasVisibleTextContent(view)) {
                        out.add(clippedSelfRect)
                        return
                    }
                }
                view is ImageView -> {
                    if (config.maskAllImages &&
                        (view.drawable != null || view.background != null || view.foreground != null)
                    ) {
                        out.add(clippedSelfRect)
                        return
                    }
                }
            }
        }

        if (view is ViewGroup) {
            val childClip = if (allowsUnclippedChildren || legacyTransformActive) {
                clipRect
            } else {
                clippedSelfRect ?: return
            }
            val childCount = view.childCount
            val scrollX = view.scrollX
            val scrollY = view.scrollY
            for (i in 0 until childCount) {
                val child = view.getChildAt(i) ?: continue
                walkChild(
                    child = child,
                    parentMatrix = viewMatrix,
                    scrollX = scrollX,
                    scrollY = scrollY,
                    childClip = childClip,
                    rootOriginX = rootOriginX,
                    rootOriginY = rootOriginY,
                    config = config,
                    inheritedTag = effectiveTag,
                    hasActiveLegacyTransform = legacyTransformActive,
                    out = out,
                )
            }
            walkTransitionRetainedChildren(
                parent = view,
                parentMatrix = viewMatrix,
                scrollX = scrollX,
                scrollY = scrollY,
                childClip = childClip,
                rootOriginX = rootOriginX,
                rootOriginY = rootOriginY,
                config = config,
                inheritedTag = effectiveTag,
                hasActiveLegacyTransform = legacyTransformActive,
                out = out,
            )
        }
    }

    private fun walkChild(
        child: View,
        parentMatrix: Matrix,
        scrollX: Int,
        scrollY: Int,
        childClip: Rect,
        rootOriginX: Int,
        rootOriginY: Int,
        config: ReplayConfiguration,
        inheritedTag: TagOverride,
        hasActiveLegacyTransform: Boolean,
        out: MutableList<Rect>,
    ) {
        val childMatrix = Matrix(parentMatrix)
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
            inheritedTag = inheritedTag,
            hasActiveLegacyTransform = hasActiveLegacyTransform,
            out = out,
        )
    }

    private fun walkTransitionRetainedChildren(
        parent: ViewGroup,
        parentMatrix: Matrix,
        scrollX: Int,
        scrollY: Int,
        childClip: Rect,
        rootOriginX: Int,
        rootOriginY: Int,
        config: ReplayConfiguration,
        inheritedTag: TagOverride,
        hasActiveLegacyTransform: Boolean,
        out: MutableList<Rect>,
    ) {
        val disappearingField = disappearingChildrenField
        val transitioningField = transitioningViewsField
        if (disappearingField == null && transitioningField == null) {
            if (parent.layoutTransition?.isRunning == true && !childClip.isEmpty) {
                out.add(Rect(childClip))
            }
            return
        }
        val disappearing = readViewGroupList(parent, disappearingField)
        val transitioning = readViewGroupList(parent, transitioningField)
        if (disappearing.isNullOrEmpty() && transitioning.isNullOrEmpty()) {
            return
        }
        val visited = ArrayList<View>((disappearing?.size ?: 0) + (transitioning?.size ?: 0))
        if (disappearing != null) {
            for (entry in disappearing) {
                val child = entry as? View ?: continue
                if (isAlreadyVisitedOrCurrentChild(parent, child, visited)) {
                    continue
                }
                visited.add(child)
                walkChild(
                    child = child,
                    parentMatrix = parentMatrix,
                    scrollX = scrollX,
                    scrollY = scrollY,
                    childClip = childClip,
                    rootOriginX = rootOriginX,
                    rootOriginY = rootOriginY,
                    config = config,
                    inheritedTag = inheritedTag,
                    hasActiveLegacyTransform = hasActiveLegacyTransform,
                    out = out,
                )
            }
        }
        if (transitioning != null) {
            for (entry in transitioning) {
                val child = entry as? View ?: continue
                if (isAlreadyVisitedOrCurrentChild(parent, child, visited)) {
                    continue
                }
                visited.add(child)
                walkChild(
                    child = child,
                    parentMatrix = parentMatrix,
                    scrollX = scrollX,
                    scrollY = scrollY,
                    childClip = childClip,
                    rootOriginX = rootOriginX,
                    rootOriginY = rootOriginY,
                    config = config,
                    inheritedTag = inheritedTag,
                    hasActiveLegacyTransform = hasActiveLegacyTransform,
                    out = out,
                )
            }
        }
    }

    private fun isAlreadyVisitedOrCurrentChild(
        parent: ViewGroup,
        candidate: View,
        visited: List<View>,
    ): Boolean {
        for (i in 0 until parent.childCount) {
            if (parent.getChildAt(i) === candidate) {
                return true
            }
        }
        for (i in visited.indices) {
            if (visited[i] === candidate) {
                return true
            }
        }
        return false
    }

    private fun walkViewOverlay(
        overlay: ViewOverlay,
        viewMatrix: Matrix,
        clipRect: Rect,
        rootOriginX: Int,
        rootOriginY: Int,
        config: ReplayConfiguration,
        inheritedTag: TagOverride,
        hasActiveLegacyTransform: Boolean,
        out: MutableList<Rect>,
    ) {
        val overlayGroup = readOverlayViewGroup(overlay)
        if (overlayGroup == null) {
            if (!clipRect.isEmpty) {
                out.add(Rect(clipRect))
            }
            return
        }

        if (config.maskAllImages && inheritedTag != TagOverride.UNMASK) {
            val drawablesField = overlayDrawablesField
            if (drawablesField == null) {
                if (!clipRect.isEmpty) {
                    out.add(Rect(clipRect))
                }
            } else {
                val drawables = try {
                    drawablesField.get(overlayGroup) as? List<*>
                } catch (_: Throwable) {
                    if (!clipRect.isEmpty) {
                        out.add(Rect(clipRect))
                    }
                    null
                }
                if (drawables != null) {
                    for (entry in drawables) {
                        val drawable = entry as? Drawable ?: continue
                        if (!isImageBearingDrawable(drawable)) {
                            continue
                        }
                        val bounds = drawable.bounds
                        if (hasActiveLegacyTransform || bounds.isEmpty) {
                            if (!clipRect.isEmpty) {
                                out.add(Rect(clipRect))
                            }
                        } else {
                            val mapped = mapRectOutward(
                                matrix = viewMatrix,
                                left = bounds.left.toFloat(),
                                top = bounds.top.toFloat(),
                                right = bounds.right.toFloat(),
                                bottom = bounds.bottom.toFloat(),
                            )
                            if (mapped.intersect(clipRect) && !mapped.isEmpty) {
                                out.add(mapped)
                            }
                        }
                    }
                }
            }
        }

        val childCount = overlayGroup.childCount
        for (i in 0 until childCount) {
            val child = overlayGroup.getChildAt(i) ?: continue
            val childMatrix = Matrix(viewMatrix)
            childMatrix.preTranslate(child.left.toFloat(), child.top.toFloat())
            val localMatrix = child.matrix
            if (localMatrix != null && !localMatrix.isIdentity) {
                childMatrix.preConcat(localMatrix)
            }
            walk(
                view = child,
                viewMatrix = childMatrix,
                clipRect = clipRect,
                rootOriginX = rootOriginX,
                rootOriginY = rootOriginY,
                config = config,
                inheritedTag = inheritedTag,
                hasActiveLegacyTransform = hasActiveLegacyTransform,
                out = out,
            )
        }
    }

    private val viewOverlayField: Field? by lazy { resolveViewOverlayField() }

    private val overlayViewGroupField: Field? by lazy { resolveOverlayViewGroupField() }

    private val overlayDrawablesField: Field? by lazy { resolveOverlayDrawablesField() }

    private val disappearingChildrenField: Field? by lazy { resolveDisappearingChildrenField() }

    private val transitioningViewsField: Field? by lazy { resolveTransitioningViewsField() }

    private val switchLabelGettersCache = ConcurrentHashMap<Class<*>, Pair<Method?, Method?>>()

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
    private fun resolveViewOverlayField(): Field? {
        return try {
            View::class.java.getDeclaredField("mOverlay").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
    private fun resolveOverlayViewGroupField(): Field? {
        return try {
            ViewOverlay::class.java.getDeclaredField("mOverlayViewGroup").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
    private fun resolveOverlayDrawablesField(): Field? {
        return try {
            val overlayViewGroupClass = Class.forName("android.view.ViewOverlay\$OverlayViewGroup")
            overlayViewGroupClass.getDeclaredField("mDrawables").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
    private fun resolveDisappearingChildrenField(): Field? {
        return try {
            ViewGroup::class.java.getDeclaredField("mDisappearingChildren").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
    private fun resolveTransitioningViewsField(): Field? {
        return try {
            ViewGroup::class.java.getDeclaredField("mTransitioningViews").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readViewGroupList(viewGroup: ViewGroup, field: Field?): List<*>? {
        if (field == null) {
            return null
        }
        return try {
            field.get(viewGroup) as? List<*>
        } catch (_: Throwable) {
            null
        }
    }

    private fun hasVisibleTextContent(view: TextView): Boolean {
        if (!view.text.isNullOrEmpty() || !view.hint.isNullOrEmpty()) {
            return true
        }
        if (view is Switch) {
            return !view.textOn.isNullOrEmpty() || !view.textOff.isNullOrEmpty()
        }
        if (view is ToggleButton) {
            return !view.textOn.isNullOrEmpty() || !view.textOff.isNullOrEmpty()
        }
        if (view is CompoundButton) {
            val cls = view.javaClass
            val (textOnGetter, textOffGetter) = switchLabelGettersCache[cls] ?: run {
                val onMethod = try {
                    cls.getMethod("getTextOn")
                } catch (_: Throwable) {
                    null
                }
                val offMethod = try {
                    cls.getMethod("getTextOff")
                } catch (_: Throwable) {
                    null
                }
                (onMethod to offMethod).also { switchLabelGettersCache[cls] = it }
            }
            val textOn = try {
                textOnGetter?.invoke(view) as? CharSequence
            } catch (_: Throwable) {
                null
            }
            if (!textOn.isNullOrEmpty()) {
                return true
            }
            val textOff = try {
                textOffGetter?.invoke(view) as? CharSequence
            } catch (_: Throwable) {
                null
            }
            return !textOff.isNullOrEmpty()
        }
        return false
    }

    private fun readViewOverlay(view: View): ViewOverlay? {
        val field = viewOverlayField ?: return null
        return try {
            field.get(view) as? ViewOverlay
        } catch (_: Throwable) {
            null
        }
    }

    private fun readOverlayViewGroup(overlay: ViewOverlay): ViewGroup? {
        val field = overlayViewGroupField ?: return null
        return try {
            field.get(overlay) as? ViewGroup
        } catch (_: Throwable) {
            null
        }
    }

    private fun hasActiveLegacyAnimation(animation: Animation?): Boolean {
        return animation != null && (!animation.hasEnded() || animation.fillAfter)
    }

    internal fun hasGeometryAffectingLegacyAnimation(animation: Animation?): Boolean {
        if (!hasActiveLegacyAnimation(animation)) {
            return false
        }
        return containsGeometryAnimation(animation!!)
    }

    private fun hasImageBearingDrawable(view: View): Boolean {
        if (isImageBearingDrawable(view.background) || isImageBearingDrawable(view.foreground)) {
            return true
        }
        if (view is CompoundButton && isImageBearingDrawable(view.buttonDrawable)) {
            return true
        }
        if (view is Switch &&
            (isImageBearingDrawable(view.thumbDrawable) || isImageBearingDrawable(view.trackDrawable))
        ) {
            return true
        }
        return false
    }

    private fun containsGeometryAnimation(animation: Animation): Boolean {
        return when (animation) {
            is AlphaAnimation -> false
            is AnimationSet -> animation.animations.any { containsGeometryAnimation(it) }
            else -> true
        }
    }

    private fun matchesAnyClass(view: View, classes: Set<Class<out View>>): Boolean {
        if (classes.isEmpty()) {
            return false
        }
        for (cls in classes) {
            if (cls.isInstance(view)) {
                return true
            }
        }
        return false
    }

    private fun hasCompoundDrawable(textView: TextView): Boolean {
        return textView.compoundDrawables.any { it != null } ||
            textView.compoundDrawablesRelative.any { it != null }
    }

    private fun hasInlineDrawableSpan(textView: TextView): Boolean {
        return hasDynamicDrawableSpan(textView.text) || hasDynamicDrawableSpan(textView.hint)
    }

    private fun hasDynamicDrawableSpan(text: CharSequence?): Boolean {
        val spanned = text as? Spanned ?: return false
        if (spanned.isEmpty()) {
            return false
        }
        return spanned.getSpans(0, spanned.length, DynamicDrawableSpan::class.java).isNotEmpty()
    }

    private fun isImageBearingDrawable(drawable: Drawable?, depth: Int = 0): Boolean {
        if (drawable == null) {
            return false
        }
        if (depth > MAX_DRAWABLE_DEPTH) {
            return true
        }
        if (drawable is BitmapDrawable ||
            drawable is NinePatchDrawable ||
            drawable is PictureDrawable ||
            drawable.javaClass.name == ANIMATED_IMAGE_DRAWABLE_CLASS
        ) {
            return true
        }
        if (drawable is DrawableWrapper) {
            return isImageBearingDrawable(drawable.drawable, depth + 1)
        }
        if (drawable is LayerDrawable) {
            for (i in 0 until drawable.numberOfLayers) {
                if (isImageBearingDrawable(drawable.getDrawable(i), depth + 1)) {
                    return true
                }
            }
            return false
        }
        if (drawable is DrawableContainer) {
            val current = drawable.current
            if (current !== drawable && isImageBearingDrawable(current, depth + 1)) {
                return true
            }
            // Inspect instantiated container children as well so drawables still rendering during
            // an exit fade (e.g. StateListDrawable with exitFadeDuration) remain masked.
            val state = drawable.constantState as? DrawableContainer.DrawableContainerState
            val children = state?.children
            if (children != null) {
                val count = minOf(state.childCount, children.size)
                for (i in 0 until count) {
                    val child = children[i]
                    if (child != null && child !== drawable && isImageBearingDrawable(child, depth + 1)) {
                        return true
                    }
                }
            }
            return false
        }
        return false
    }

    private const val MAX_DRAWABLE_DEPTH = 6
    private const val ANIMATED_IMAGE_DRAWABLE_CLASS = "android.graphics.drawable.AnimatedImageDrawable"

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

    internal fun isPasswordView(textView: TextView): Boolean {
        return isPasswordInput(textView.inputType) ||
            textView.transformationMethod is PasswordTransformationMethod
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
