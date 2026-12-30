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
import android.graphics.Color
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
import co.elastic.otel.android.instrumentation.replay.R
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
        retainedByTransition: Boolean = false,
        clippedToOwnBounds: Boolean = true,
    ) {
        val viewAnimation = view.animation
        val retainedByLegacyAnimation = hasActiveLegacyAnimation(viewAnimation)
        if ((view.visibility != View.VISIBLE && !retainedByLegacyAnimation && !retainedByTransition) ||
            view.alpha <= 0f
        ) {
            return
        }

        val legacyTransformActive =
            hasActiveLegacyTransform || hasGeometryAffectingLegacyAnimation(viewAnimation)
        val allowsUnclippedChildren = view is ViewGroup && !view.clipChildren
        // A ViewGroup's own clipChildren only clips each child to that child's own bounds;
        // whether descendants can paint outside this ViewGroup's bounds depends on whether
        // this ViewGroup itself was clipped by its parent.
        val childrenMayExceedOwnBounds = view is ViewGroup && !clippedToOwnBounds
        val hasSize = view.width > 0 && view.height > 0
        if (!hasSize && clippedToOwnBounds) {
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
        val selfMaskRect = if (hasSize && !clippedToOwnBounds) {
            when (view) {
                is TextView -> computeTextMaskRect(
                    view = view,
                    baseRect = clippedSelfRect,
                    viewMatrix = viewMatrix,
                    clipRect = clipRect,
                    legacyTransformActive = legacyTransformActive,
                )
                is ImageView -> computeImageViewMaskRect(
                    view = view,
                    baseRect = clippedSelfRect,
                    viewMatrix = viewMatrix,
                    clipRect = clipRect,
                    legacyTransformActive = legacyTransformActive,
                )
                else -> clippedSelfRect
            }
        } else {
            clippedSelfRect
        }

        val directTag = resolveDirectTag(view)
        val tagOverride = when {
            inheritedTag == TagOverride.MASK || directTag == TagOverride.MASK -> TagOverride.MASK
            directTag != TagOverride.NONE -> directTag
            else -> inheritedTag
        }

        val viewOverlay = readViewOverlay(view)
        if (selfMaskRect == null && !childrenMayExceedOwnBounds && viewOverlay == null) {
            return
        }

        // Compute effectiveTag before inspecting overlays so overlay views inherit MASK.
        val matchesMaskClass = tagOverride != TagOverride.MASK &&
            directTag != TagOverride.UNMASK &&
            matchesAnyClass(view, config.maskViewClasses)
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
            if (selfMaskRect != null) {
                out.add(selfMaskRect)
            }
            if (!childrenMayExceedOwnBounds) {
                return
            }
        }

        // 2. Password fields stay masked even inside an UNMASK subtree, if tagged UNMASK,
        //    or if listed in unmaskViewClasses.
        if (selfMaskRect != null && view is TextView && isPasswordView(view)) {
            out.add(selfMaskRect)
            return
        }

        // 3. maskViewClasses masks unless directly tagged UNMASK (not bypassed by ancestor UNMASK),
        //    propagates MASK to children when descendants can paint outside own bounds, and beats unmaskViewClasses.
        if (matchesMaskClass) {
            if (selfMaskRect != null) {
                out.add(selfMaskRect)
            }
            if (!childrenMayExceedOwnBounds) {
                return
            }
        }

        val effectiveComposeClip = if (clippedToOwnBounds) clippedSelfRect else clipRect
        if (effectiveComposeClip != null && !effectiveComposeClip.isEmpty) {
            if (view.javaClass.name == ComposeMaskCollector.ANDROID_COMPOSE_VIEW_CLASS) {
                val sizeBeforeCompose = out.size
                try {
                    ComposeMaskCollector.collect(
                        composeView = view,
                        composeBoundsInRoot = clippedSelfRect ?: effectiveComposeClip,
                        effectiveClipInRoot = effectiveComposeClip,
                        rootOriginX = rootOriginX,
                        rootOriginY = rootOriginY,
                        config = config,
                        initialTag = effectiveTag,
                        out = out,
                    )
                } catch (_: Throwable) {
                    // Fail closed if Compose internals or reflection fail to load or execute.
                    out.add(Rect(effectiveComposeClip))
                }
                if (legacyTransformActive && out.size > sizeBeforeCompose) {
                    while (out.size > sizeBeforeCompose) {
                        out.removeAt(out.lastIndex)
                    }
                    out.add(effectiveComposeClip)
                }
                // Continue traversing ViewGroup children so native views hosted via Compose AndroidView
                // (WebView, EditText/password, ImageView, tagged views) are also masked.
            } else if (view is ViewGroup &&
                view.childCount > 0 &&
                isAbstractComposeView(view) &&
                !hasAndroidComposeViewChild(view)
            ) {
                // Fail closed if a future Compose version renames AndroidComposeView inside ComposeView.
                out.add(Rect(effectiveComposeClip))
            }
        }

        // 4. Opaque surfaces require a direct UNMASK tag on the view itself so neither an ancestor
        //    UNMASK container nor unmaskViewClasses can silently expose web or surface content.
        if (selfMaskRect != null && effectiveTag != TagOverride.MASK &&
            (view is WebView || view is SurfaceView || view is TextureView)
        ) {
            if (directTag != TagOverride.UNMASK) {
                out.add(selfMaskRect)
                return
            }
        }

        // 5. unmaskViewClasses suppresses only default maskAll* rules on the matched view itself
        //    and does not propagate to children.
        val matchedUnmaskClass = effectiveTag != TagOverride.UNMASK &&
            effectiveTag != TagOverride.MASK &&
            matchesAnyClass(view, config.unmaskViewClasses)

        if (selfMaskRect != null &&
            effectiveTag != TagOverride.UNMASK &&
            effectiveTag != TagOverride.MASK &&
            !matchedUnmaskClass
        ) {
            when {
                config.maskAllImages && hasImageBearingDrawable(view) -> {
                    out.add(selfMaskRect)
                    if (!childrenMayExceedOwnBounds) {
                        return
                    }
                }
                view is TextView && config.maskAllImages &&
                    (hasCompoundDrawable(view) || hasInlineDrawableSpan(view)) -> {
                    out.add(selfMaskRect)
                    return
                }
                view is EditText -> {
                    if (config.maskAllInputs || config.maskAllText) {
                        out.add(selfMaskRect)
                        return
                    }
                }
                view is TextView -> {
                    if (config.maskAllText && hasVisibleTextContent(view)) {
                        out.add(selfMaskRect)
                        return
                    }
                }
                view is ImageView -> {
                    if (config.maskAllImages &&
                        (view.drawable != null || view.background != null || view.foreground != null)
                    ) {
                        out.add(selfMaskRect)
                        return
                    }
                }
            }
            if (view is ViewGroup && config.maskAllText && isTextInputLayout(view)) {
                computeTextInputLayoutHintRect(
                    view = view,
                    viewMatrix = viewMatrix,
                    clipRect = clipRect,
                    clippedSelfRect = clippedSelfRect ?: selfMaskRect,
                    legacyTransformActive = legacyTransformActive,
                )?.let { out.add(it) }
            }
        }

        if (view is ViewGroup) {
            val childClip = if (!clippedToOwnBounds || legacyTransformActive) {
                clipRect
            } else {
                clippedSelfRect ?: return
            }
            val disappearingField = disappearingChildrenField
            val transitioningField = transitioningViewsField
            val disappearing = readViewGroupList(view, disappearingField)
            val transitioning = readViewGroupList(view, transitioningField)
            val hasRunningLayoutTransition = view.layoutTransition?.isRunning == true
            val childCount = view.childCount
            val scrollX = view.scrollX
            val scrollY = view.scrollY
            for (i in 0 until childCount) {
                val child = view.getChildAt(i) ?: continue
                val childRetainedByTransition = isInIdentityList(disappearing, child) ||
                    isInIdentityList(transitioning, child) ||
                    (child.visibility != View.VISIBLE && hasRunningLayoutTransition)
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
                    retainedByTransition = childRetainedByTransition,
                    clippedToOwnBounds = !allowsUnclippedChildren,
                )
            }
            walkTransitionRetainedChildren(
                parent = view,
                disappearing = disappearing,
                transitioning = transitioning,
                fieldsAvailable = disappearingField != null || transitioningField != null,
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
                clippedToOwnBounds = !allowsUnclippedChildren,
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
        retainedByTransition: Boolean = false,
        clippedToOwnBounds: Boolean = true,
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
            retainedByTransition = retainedByTransition,
            clippedToOwnBounds = clippedToOwnBounds,
        )
    }

    private fun walkTransitionRetainedChildren(
        parent: ViewGroup,
        disappearing: List<*>?,
        transitioning: List<*>?,
        fieldsAvailable: Boolean,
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
        clippedToOwnBounds: Boolean = true,
    ) {
        if (!fieldsAvailable) {
            if (parent.layoutTransition?.isRunning == true && !childClip.isEmpty) {
                out.add(Rect(childClip))
            }
            return
        }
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
                    retainedByTransition = true,
                    clippedToOwnBounds = clippedToOwnBounds,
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
                    retainedByTransition = true,
                    clippedToOwnBounds = clippedToOwnBounds,
                )
            }
        }
    }

    private fun isInIdentityList(list: List<*>?, candidate: View): Boolean {
        if (list.isNullOrEmpty()) {
            return false
        }
        for (entry in list) {
            if (entry === candidate) {
                return true
            }
        }
        return false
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

    internal fun walkViewOverlay(
        overlay: ViewOverlay,
        viewMatrix: Matrix,
        clipRect: Rect,
        rootOriginX: Int,
        rootOriginY: Int,
        config: ReplayConfiguration,
        inheritedTag: TagOverride,
        hasActiveLegacyTransform: Boolean,
        out: MutableList<Rect>,
        overlayViewGroupFieldOverride: Field? = overlayViewGroupField,
        overlayDrawablesFieldOverride: Field? = overlayDrawablesField,
    ) {
        // On API 28+ hidden-API restrictions can block mOverlayViewGroup or mDrawables.
        // Do not emit a full-screen Rect(clipRect) blackout when they are unreadable, because
        // empty, ripple, and framework-allocated overlays would otherwise blank the whole screen.
        val overlayGroup = readOverlayViewGroup(overlay, overlayViewGroupFieldOverride) ?: return

        val maskOverlayDrawables = inheritedTag == TagOverride.MASK ||
            (config.maskAllImages && inheritedTag != TagOverride.UNMASK)
        if (maskOverlayDrawables) {
            val drawables = readOverlayDrawables(overlayGroup, overlayDrawablesFieldOverride)
            if (drawables != null) {
                for (entry in drawables) {
                    val drawable = entry as? Drawable ?: continue
                    if (inheritedTag != TagOverride.MASK && !isImageBearingDrawable(drawable)) {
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
                clippedToOwnBounds = false,
            )
        }
    }

    private val viewOverlayField: Field? by lazy { resolveViewOverlayField() }

    private val overlayViewGroupField: Field? by lazy { resolveOverlayViewGroupField() }

    private val overlayDrawablesField: Field? by lazy { resolveOverlayDrawablesField() }

    private val disappearingChildrenField: Field? by lazy { resolveDisappearingChildrenField() }

    private val transitioningViewsField: Field? by lazy { resolveTransitioningViewsField() }

    private class TextInputLayoutMethods(
        val isHintEnabled: Method?,
        val getHint: Method?,
        val getEditText: Method?,
    )

    private val switchLabelGettersCache = ConcurrentHashMap<Class<*>, Pair<Method?, Method?>>()

    private val abstractComposeViewClassCache = ConcurrentHashMap<Class<*>, Boolean>()

    private val textInputLayoutClassCache = ConcurrentHashMap<Class<*>, Boolean>()

    private val textInputLayoutMethodsCache = ConcurrentHashMap<Class<*>, TextInputLayoutMethods>()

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

    private fun resolveDirectTag(view: View): TagOverride {
        return when (view.getTag(R.id.elastic_replay_mask_tag)) {
            ElasticSessionReplay.MASK_VIEW_TAG -> TagOverride.MASK
            ElasticSessionReplay.UNMASK_VIEW_TAG -> TagOverride.UNMASK
            else -> when (view.tag) {
                ElasticSessionReplay.MASK_VIEW_TAG -> TagOverride.MASK
                ElasticSessionReplay.UNMASK_VIEW_TAG -> TagOverride.UNMASK
                else -> TagOverride.NONE
            }
        }
    }

    internal fun readViewOverlay(view: View, field: Field? = viewOverlayField): ViewOverlay? {
        if (field == null) {
            return null
        }
        // Never fall back to public View.getOverlay(): it lazily allocates a fresh ViewOverlay on
        // every walked view even when the view has no overlay.
        return try {
            field.get(view) as? ViewOverlay
        } catch (_: Throwable) {
            null
        }
    }

    private fun computeTextMaskRect(
        view: TextView,
        baseRect: Rect?,
        viewMatrix: Matrix,
        clipRect: Rect,
        legacyTransformActive: Boolean,
    ): Rect? {
        if (legacyTransformActive) {
            return if (!clipRect.isEmpty) Rect(clipRect) else null
        }
        val radius = view.shadowRadius
        if (radius <= 0f || Color.alpha(view.shadowColor) == 0) {
            return baseRect
        }
        val dx = view.shadowDx
        val dy = view.shadowDy
        if (!radius.isFinite() || !dx.isFinite() || !dy.isFinite()) {
            return if (!clipRect.isEmpty) Rect(clipRect) else null
        }
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        val mapped = mapRectOutward(
            matrix = viewMatrix,
            left = minOf(0f, dx - radius),
            top = minOf(0f, dy - radius),
            right = maxOf(w, w + dx + radius),
            bottom = maxOf(h, h + dy + radius),
        )
        if (!mapped.intersect(clipRect) || mapped.isEmpty) {
            return baseRect
        }
        return if (baseRect == null) mapped else Rect(baseRect).apply { union(mapped) }
    }

    private fun computeImageViewMaskRect(
        view: ImageView,
        baseRect: Rect?,
        viewMatrix: Matrix,
        clipRect: Rect,
        legacyTransformActive: Boolean,
    ): Rect? {
        if (legacyTransformActive) {
            return if (!clipRect.isEmpty) Rect(clipRect) else null
        }
        if (view.cropToPadding) {
            return baseRect
        }
        val drawable = view.drawable ?: return baseRect
        val scaleType = view.scaleType
        if (scaleType != ImageView.ScaleType.MATRIX &&
            scaleType != ImageView.ScaleType.CENTER &&
            scaleType != ImageView.ScaleType.CENTER_CROP
        ) {
            return baseRect
        }

        val bounds = drawable.bounds.takeIf { !it.isEmpty }
            ?: if (drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
                Rect(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
            } else {
                return if (!clipRect.isEmpty) Rect(clipRect) else null
            }

        val drawMatrix = Matrix()
        when (scaleType) {
            ImageView.ScaleType.MATRIX -> {
                val imgMatrix = view.imageMatrix
                val values = FloatArray(9)
                imgMatrix.getValues(values)
                if (values.any { !it.isFinite() }) {
                    return if (!clipRect.isEmpty) Rect(clipRect) else null
                }
                drawMatrix.set(imgMatrix)
            }
            ImageView.ScaleType.CENTER -> {
                val vWidth = (view.width - view.paddingLeft - view.paddingRight).toFloat()
                val vHeight = (view.height - view.paddingTop - view.paddingBottom).toFloat()
                drawMatrix.setTranslate(
                    (vWidth - bounds.width()) * 0.5f,
                    (vHeight - bounds.height()) * 0.5f,
                )
            }
            ImageView.ScaleType.CENTER_CROP -> {
                val vWidth = (view.width - view.paddingLeft - view.paddingRight).toFloat()
                val vHeight = (view.height - view.paddingTop - view.paddingBottom).toFloat()
                val dWidth = bounds.width().toFloat()
                val dHeight = bounds.height().toFloat()
                if (dWidth <= 0f || dHeight <= 0f) {
                    return if (!clipRect.isEmpty) Rect(clipRect) else null
                }
                val scale = maxOf(vWidth / dWidth, vHeight / dHeight)
                val dx = (vWidth - dWidth * scale) * 0.5f
                val dy = (vHeight - dHeight * scale) * 0.5f
                drawMatrix.setScale(scale, scale)
                drawMatrix.postTranslate(dx, dy)
            }
            else -> return baseRect
        }

        val fullMatrix = Matrix(viewMatrix)
        fullMatrix.preTranslate(view.paddingLeft.toFloat(), view.paddingTop.toFloat())
        fullMatrix.preConcat(drawMatrix)
        val mapped = mapRectOutward(
            matrix = fullMatrix,
            left = bounds.left.toFloat(),
            top = bounds.top.toFloat(),
            right = bounds.right.toFloat(),
            bottom = bounds.bottom.toFloat(),
        )
        if (!mapped.intersect(clipRect) || mapped.isEmpty) {
            return baseRect
        }
        return if (baseRect == null) mapped else Rect(baseRect).apply { union(mapped) }
    }

    private fun readOverlayViewGroup(
        overlay: ViewOverlay,
        field: Field? = overlayViewGroupField,
    ): ViewGroup? {
        if (field == null) {
            return null
        }
        return try {
            field.get(overlay) as? ViewGroup
        } catch (_: Throwable) {
            null
        }
    }

    private fun readOverlayDrawables(
        overlayGroup: ViewGroup,
        field: Field? = overlayDrawablesField,
    ): List<*>? {
        if (field == null) {
            return null
        }
        return try {
            field.get(overlayGroup) as? List<*>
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
    internal const val TEXT_INPUT_LAYOUT_CLASS = "com.google.android.material.textfield.TextInputLayout"

    private fun isAbstractComposeView(view: View): Boolean {
        val cls = view.javaClass
        abstractComposeViewClassCache[cls]?.let { return it }
        val match = hasSuperclassNamed(cls, ComposeMaskCollector.ABSTRACT_COMPOSE_VIEW_CLASS)
        abstractComposeViewClassCache.putIfAbsent(cls, match)
        return match
    }

    private fun hasAndroidComposeViewChild(parent: ViewGroup): Boolean {
        for (i in 0 until parent.childCount) {
            if (parent.getChildAt(i)?.javaClass?.name == ComposeMaskCollector.ANDROID_COMPOSE_VIEW_CLASS) {
                return true
            }
        }
        return false
    }

    private fun isTextInputLayout(view: View): Boolean {
        val cls = view.javaClass
        textInputLayoutClassCache[cls]?.let { return it }
        val match = hasSuperclassNamed(cls, TEXT_INPUT_LAYOUT_CLASS)
        textInputLayoutClassCache.putIfAbsent(cls, match)
        return match
    }

    private fun hasSuperclassNamed(cls: Class<*>, targetName: String): Boolean {
        var current: Class<*>? = cls
        while (current != null && current != Any::class.java) {
            if (current.name == targetName) {
                return true
            }
            current = current.superclass
        }
        return false
    }

    private fun resolveTextInputLayoutMethods(cls: Class<*>): TextInputLayoutMethods {
        textInputLayoutMethodsCache[cls]?.let { return it }
        val methods = TextInputLayoutMethods(
            isHintEnabled = try {
                cls.getMethod("isHintEnabled")
            } catch (_: Throwable) {
                null
            },
            getHint = try {
                cls.getMethod("getHint")
            } catch (_: Throwable) {
                null
            },
            getEditText = try {
                cls.getMethod("getEditText")
            } catch (_: Throwable) {
                null
            },
        )
        return textInputLayoutMethodsCache.putIfAbsent(cls, methods) ?: methods
    }

    private fun hasVisibleTextInputLayoutHint(view: ViewGroup): Boolean {
        val methods = resolveTextInputLayoutMethods(view.javaClass)
        val hintEnabled = try {
            methods.isHintEnabled?.invoke(view) as? Boolean
        } catch (_: Throwable) {
            null
        }
        if (hintEnabled == false) {
            return false
        }
        val getHint = methods.getHint ?: return true
        return try {
            val hint = getHint.invoke(view) as? CharSequence
            hint != null && hint.isNotBlank()
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * Masks Material TextInputLayout's floating hint region (drawn directly onto TextInputLayout's
     * own Canvas by CollapsingTextHelper above/across the top of its child EditText) without
     * extending beyond TextInputLayout's own bounds into unrelated siblings.
     */
    private fun computeTextInputLayoutHintRect(
        view: ViewGroup,
        viewMatrix: Matrix,
        clipRect: Rect,
        clippedSelfRect: Rect,
        legacyTransformActive: Boolean,
    ): Rect? {
        if (!hasVisibleTextInputLayoutHint(view)) {
            return null
        }
        if (legacyTransformActive) {
            return Rect(clippedSelfRect)
        }
        val methods = resolveTextInputLayoutMethods(view.javaClass)
        val editText = try {
            methods.getEditText?.invoke(view) as? EditText
        } catch (_: Throwable) {
            null
        }
        val hintBottom = if (editText != null && editText.height > 0) {
            val editTextTop = computeTopOffsetRelativeToAncestor(editText, view)
            if (editTextTop != null) {
                val bandBottom = (editTextTop + editText.paddingTop)
                    .coerceIn(editTextTop, view.height)
                if (bandBottom > 0) {
                    bandBottom
                } else {
                    (editTextTop + editText.height).coerceAtMost(view.height)
                }
            } else {
                view.height
            }
        } else {
            view.height
        }
        if (hintBottom <= 0) {
            return null
        }
        val mapped = mapRectOutward(
            matrix = viewMatrix,
            left = 0f,
            top = 0f,
            right = view.width.toFloat(),
            bottom = hintBottom.toFloat(),
        )
        return if (mapped.intersect(clipRect) && !mapped.isEmpty) mapped else null
    }

    private fun computeTopOffsetRelativeToAncestor(descendant: View, ancestor: ViewGroup): Int? {
        var top = 0
        var current: View? = descendant
        var depth = 0
        while (current != null && current !== ancestor && depth < 16) {
            val parent = current.parent as? ViewGroup ?: return null
            top += current.top - parent.scrollY
            current = parent
            depth++
        }
        return if (current === ancestor) top else null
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
