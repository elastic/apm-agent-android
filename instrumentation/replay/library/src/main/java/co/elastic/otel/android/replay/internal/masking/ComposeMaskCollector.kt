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
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.ModifierInfo
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import co.elastic.otel.android.replay.ElasticSessionReplay
import co.elastic.otel.android.replay.ReplayConfiguration
import java.lang.reflect.Method
import kotlin.math.ceil
import kotlin.math.floor

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal object ComposeMaskCollector {

    const val ANDROID_COMPOSE_VIEW_CLASS = "androidx.compose.ui.platform.AndroidComposeView"

    private class ReflectionMismatchException(message: String) : RuntimeException(message)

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
    ) {
        if (composeBoundsInRoot.isEmpty) {
            return
        }
        val collected = ArrayList<Rect>()
        try {
            val rootNode = getRootLayoutNode(composeView)
            if (rootNode == null) {
                out.add(Rect(composeBoundsInRoot))
                return
            }
            walkNode(
                node = rootNode,
                clipRect = composeBoundsInRoot,
                rootOriginX = rootOriginX,
                rootOriginY = rootOriginY,
                config = config,
                inheritedTag = initialTag,
                out = collected,
            )
            out.addAll(collected)
        } catch (_: Throwable) {
            // Fail closed when Compose internals differ or classes are missing.
            out.add(Rect(composeBoundsInRoot))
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
        val nodeTag = resolveTagOverride(semantics) ?: inheritedTag

        val nodeRect = computeNodeRect(node, layoutInfo, rootOriginX, rootOriginY)
        val visibleRect = if (nodeRect != null) {
            Rect(nodeRect).takeIf { it.intersect(clipRect) }
        } else {
            null
        }

        // Password fields and explicit MASK tags cannot be overridden by an ancestor UNMASK tag.
        // Continue traversing children when MASK is active because Compose containers do not clip
        // overflowing descendants by default.
        if (nodeTag == ViewMaskCollector.TagOverride.MASK || isPasswordSemantics(semantics)) {
            if (visibleRect != null && !visibleRect.isEmpty) {
                out.add(visibleRect)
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

        val shouldMask = if (nodeTag == ViewMaskCollector.TagOverride.UNMASK) {
            false
        } else {
            val modifierFlags = inspectModifiers(node, layoutInfo)
            shouldMaskSemantics(semantics, config) ||
                (config.maskAllText && modifierFlags.hasTextModifier) ||
                (config.maskAllImages && modifierFlags.hasImagePainter)
        }

        if (shouldMask && visibleRect != null && !visibleRect.isEmpty) {
            out.add(visibleRect)
            if (semantics?.isClearingSemantics != true) {
                return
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

    private fun computeNodeRect(
        node: Any,
        layoutInfo: LayoutInfo?,
        rootOriginX: Int,
        rootOriginY: Int,
    ): Rect? {
        val coords: LayoutCoordinates = if (layoutInfo != null) {
            layoutInfo.coordinates
        } else {
            val method = findMethod(node.javaClass, "getOuterCoordinator\$ui_release")
                ?: findMethod(node.javaClass, "getCoordinates")
                ?: throw ReflectionMismatchException("Missing Compose coordinates accessor on ${node.javaClass.name}")
            method.invoke(node) as? LayoutCoordinates
                ?: throw ReflectionMismatchException("Unexpected Compose coordinates value on ${node.javaClass.name}")
        }
        if (!coords.isAttached) {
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

    private fun shouldMaskSemantics(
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
        if ((config.maskAllInputs || config.maskAllText) &&
            (semantics.contains(SemanticsProperties.EditableText) ||
                semantics.contains(SemanticsProperties.InputText))
        ) {
            return true
        }
        if (config.maskAllText && semantics.contains(SemanticsProperties.Text)) {
            return true
        }
        return false
    }

    private data class ModifierMaskFlags(
        val hasImagePainter: Boolean = false,
        val hasTextModifier: Boolean = false,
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
            if (name.contains("TextStringSimpleElement") ||
                name.contains("TextAnnotatedStringElement") ||
                name.contains("SelectableTextAnnotatedStringElement")
            ) {
                hasTextModifier = true
            }
            if (hasImagePainter && hasTextModifier) {
                break
            }
        }
        return ModifierMaskFlags(
            hasImagePainter = hasImagePainter,
            hasTextModifier = hasTextModifier,
        )
    }

    private fun getRootLayoutNode(composeView: View): Any? {
        val getRoot = findMethod(composeView.javaClass, "getRoot") ?: return null
        return getRoot.invoke(composeView)
    }

    private fun findMethod(cls: Class<*>, name: String): Method? {
        return try {
            cls.getMethod(name)
        } catch (_: NoSuchMethodException) {
            try {
                cls.getDeclaredMethod(name).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                null
            }
        }
    }
}
