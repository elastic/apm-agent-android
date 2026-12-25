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

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.text.InputType
import android.view.SurfaceView
import android.view.View
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.semantics.AccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.MultiParagraph
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextPainter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import co.elastic.otel.android.replay.ElasticSessionReplay
import co.elastic.otel.android.replay.ReplayConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewMaskCollectorTest {

    @Test
    fun `masks TextView, EditText, ImageView, and WebView by default and respects unmask tag`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)

        val textView = TextView(context).apply { text = "Sensitive PII" }
        val unmaskedText = TextView(context).apply {
            text = "Public title"
            ElasticSessionReplay.unmaskView(this)
        }
        val editText = EditText(context).apply { setText("user@example.com") }
        val imageView = ImageView(context).apply { setImageDrawable(ColorDrawable(Color.BLUE)) }
        val webView = WebView(context)
        val hiddenView = TextView(context).apply {
            text = "Hidden"
            visibility = View.GONE
        }

        root.addView(textView)
        root.addView(unmaskedText)
        root.addView(editText)
        root.addView(imageView)
        root.addView(webView)
        root.addView(hiddenView)

        layoutView(root, 0, 0, 400, 800)
        layoutView(textView, 10, 10, 210, 60)
        layoutView(unmaskedText, 10, 70, 210, 120)
        layoutView(editText, 10, 130, 300, 190)
        layoutView(imageView, 10, 200, 110, 300)
        layoutView(webView, 10, 320, 390, 520)
        // Robolectric's ShadowWebView stubs out layout(); assign View frame bounds directly.
        webView.left = 10
        webView.top = 320
        webView.right = 390
        webView.bottom = 520
        layoutView(hiddenView, 10, 530, 200, 580)

        val rects = ViewMaskCollector.collect(root, ReplayConfiguration.builder().setEnabled(true).build())
        assertThat(rects).hasSize(4)
        assertThat(rects).contains(
            Rect(10, 130, 300, 190),
            Rect(10, 200, 110, 300),
            Rect(10, 320, 390, 520),
        )
        // Unmasked TextView rect must NOT appear.
        assertThat(rects).doesNotContain(Rect(10, 70, 210, 120))
    }

    @Test
    fun `always masks password EditText even when maskAllText is false and honors maskView tag`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)

        val normalText = TextView(context).apply { text = "Hello" }
        val passwordField = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val customMasked = FrameLayout(context).apply {
            ElasticSessionReplay.maskView(this)
        }
        val image = ImageView(context).apply { setImageDrawable(ColorDrawable(Color.RED)) }

        root.addView(normalText)
        root.addView(passwordField)
        root.addView(customMasked)
        root.addView(image)

        layoutView(root, 0, 0, 400, 600)
        layoutView(normalText, 0, 0, 100, 50)
        layoutView(passwordField, 0, 60, 200, 120)
        layoutView(customMasked, 0, 140, 150, 240)
        layoutView(image, 0, 260, 100, 360)

        val config = ReplayConfiguration.builder()
            .setEnabled(true)
            .setMaskAllText(false)
            .setMaskAllImages(false)
            .setMaskAllInputs(false)
            .build()
        val rects = ViewMaskCollector.collect(root, config)
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(0, 60, 200, 120),
            Rect(0, 140, 150, 240),
        )
    }

    @Test
    fun `maskAllInputs masks non-password View and Compose inputs independently of maskAllText`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)

        val label = TextView(context).apply { text = "City" }
        val input = EditText(context).apply { setText("Berlin") }
        val password = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(label)
        root.addView(input)
        root.addView(password)

        layoutView(root, 0, 0, 400, 400)
        layoutView(label, 10, 10, 200, 50)
        layoutView(input, 10, 60, 300, 120)
        layoutView(password, 10, 130, 300, 190)

        // maskAllText=false, maskAllInputs=true (default) -> input & password masked, label readable.
        val inputsMaskedConfig = ReplayConfiguration.builder()
            .setEnabled(true)
            .setMaskAllText(false)
            .setMaskAllImages(false)
            .setMaskAllInputs(true)
            .build()
        assertThat(ViewMaskCollector.collect(root, inputsMaskedConfig)).containsExactlyInAnyOrder(
            Rect(10, 60, 300, 120),
            Rect(10, 130, 300, 190),
        )

        // maskAllText=false, maskAllInputs=false -> only password stays masked.
        val inputsUnmaskedConfig = inputsMaskedConfig.toBuilder().setMaskAllInputs(false).build()
        assertThat(ViewMaskCollector.collect(root, inputsUnmaskedConfig)).containsExactly(
            Rect(10, 130, 300, 190),
        )

        // Same contract in ComposeMaskCollector for EditableText vs Text vs Password.
        val composeRoot = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 400f),
            semantics = SemanticsConfiguration(),
            children = listOf(
                FakeComposeNode(
                    bounds = androidx.compose.ui.geometry.Rect(10f, 10f, 200f, 50f),
                    semantics = SemanticsConfiguration().apply {
                        set(SemanticsProperties.Text, listOf(AnnotatedString("Static label")))
                    },
                ),
                FakeComposeNode(
                    bounds = androidx.compose.ui.geometry.Rect(10f, 60f, 300f, 120f),
                    semantics = SemanticsConfiguration().apply {
                        set(SemanticsProperties.EditableText, AnnotatedString("Berlin"))
                    },
                ),
                FakeComposeNode(
                    bounds = androidx.compose.ui.geometry.Rect(10f, 130f, 300f, 190f),
                    semantics = SemanticsConfiguration().apply {
                        set(SemanticsProperties.Password, Unit)
                        set(SemanticsProperties.EditableText, AnnotatedString("secret"))
                    },
                ),
            ),
        )

        val composeInputsMasked = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = composeRoot,
            clipRect = Rect(0, 0, 400, 400),
            rootOriginX = 0,
            rootOriginY = 0,
            config = inputsMaskedConfig,
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = composeInputsMasked,
        )
        assertThat(composeInputsMasked).containsExactlyInAnyOrder(
            Rect(10, 60, 300, 120),
            Rect(10, 130, 300, 190),
        )

        val composeInputsUnmasked = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = composeRoot,
            clipRect = Rect(0, 0, 400, 400),
            rootOriginX = 0,
            rootOriginY = 0,
            config = inputsUnmaskedConfig,
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = composeInputsUnmasked,
        )
        assertThat(composeInputsUnmasked).containsExactly(
            Rect(10, 130, 300, 190),
        )
    }

    @Test
    fun `ComposeMaskCollector fails closed by masking full bounds when root reflection fails`() {
        val context = RuntimeEnvironment.getApplication()
        val fakeComposeView = View(context)
        val bounds = Rect(20, 40, 320, 540)
        val out = mutableListOf<Rect>()

        ComposeMaskCollector.collect(
            composeView = fakeComposeView,
            composeBoundsInRoot = bounds,
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).build(),
            out = out,
        )

        assertThat(out).containsExactly(bounds)
    }

    @Test
    fun `unmasked View container unmasks children except explicitly masked child and password fields`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)

        val defaultMasked = TextView(context).apply { text = "Default masked" }
        val unmaskedContainer = FrameLayout(context).apply {
            ElasticSessionReplay.unmaskView(this)
        }
        val inheritedUnmasked = TextView(context).apply { text = "Readable inside container" }
        val explicitlyMaskedChild = TextView(context).apply {
            text = "Secret inside unmasked container"
            ElasticSessionReplay.maskView(this)
        }
        val passwordInsideUnmasked = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val directlyUnmaskedPassword = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            ElasticSessionReplay.unmaskView(this)
        }

        unmaskedContainer.addView(inheritedUnmasked)
        unmaskedContainer.addView(explicitlyMaskedChild)
        unmaskedContainer.addView(passwordInsideUnmasked)
        unmaskedContainer.addView(directlyUnmaskedPassword)
        root.addView(defaultMasked)
        root.addView(unmaskedContainer)

        layoutView(root, 0, 0, 400, 800)
        layoutView(defaultMasked, 10, 10, 210, 60)
        layoutView(unmaskedContainer, 0, 80, 400, 500)
        layoutView(inheritedUnmasked, 10, 10, 210, 60)
        layoutView(explicitlyMaskedChild, 10, 70, 210, 120)
        layoutView(passwordInsideUnmasked, 10, 130, 300, 190)
        layoutView(directlyUnmaskedPassword, 10, 200, 300, 260)

        val rects = ViewMaskCollector.collect(root, ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).build())
        // Default masked text + explicitly masked child (offset by container top=80) + both password fields.
        assertThat(rects).contains(
            Rect(10, 150, 210, 200),
            Rect(10, 210, 300, 270),
            Rect(10, 280, 300, 340),
        )
        assertThat(rects).hasSize(4)
        // Inherited unmasked text at (10, 90, 210, 140) must NOT be masked.
        assertThat(rects).doesNotContain(Rect(10, 90, 210, 140))
    }

    @Test
    fun `ComposeMaskCollector preserves unmask inheritance while masking explicit mask children and passwords`() {
        val defaultMasked = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 10f, 200f, 50f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(AnnotatedString("Default masked")))
            },
        )
        val inheritedUnmasked = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 110f, 200f, 150f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(AnnotatedString("Public inside container")))
            },
        )
        val explicitMaskChild = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 160f, 200f, 200f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.TestTag, ElasticSessionReplay.MASK_VIEW_TAG)
                set(SemanticsProperties.Text, listOf(AnnotatedString("Secret child")))
            },
        )
        val passwordInsideUnmasked = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 210f, 300f, 260f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Password, Unit)
                set(SemanticsProperties.EditableText, AnnotatedString("s3cr3t"))
            },
        )
        val directlyUnmaskedPassword = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 270f, 300f, 320f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.TestTag, ElasticSessionReplay.UNMASK_VIEW_TAG)
                set(SemanticsProperties.Password, Unit)
            },
        )
        val unmaskedContainer = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(0f, 100f, 400f, 400f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.TestTag, ElasticSessionReplay.UNMASK_VIEW_TAG)
            },
            children = listOf(
                inheritedUnmasked,
                explicitMaskChild,
                passwordInsideUnmasked,
                directlyUnmaskedPassword,
            ),
        )
        val root = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 600f),
            semantics = SemanticsConfiguration(),
            children = listOf(defaultMasked, unmaskedContainer),
        )

        val out = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = root,
            clipRect = Rect(0, 0, 400, 600),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = out,
        )

        assertThat(out).containsExactlyInAnyOrder(
            Rect(10, 10, 200, 50),
            Rect(10, 160, 200, 200),
            Rect(10, 210, 300, 260),
            Rect(10, 270, 300, 320),
        )
    }

    private class FakeComposeNode(
        private val bounds: androidx.compose.ui.geometry.Rect,
        private val semantics: SemanticsConfiguration,
        private val children: List<FakeComposeNode> = emptyList(),
        private val modifiers: List<Any> = emptyList(),
    ) {
        @Suppress("unused")
        fun getSemanticsConfiguration(): SemanticsConfiguration = semantics

        @Suppress("unused")
        fun getChildrenInfo(): List<FakeComposeNode> = children

        @Suppress("unused")
        fun getCoordinates(): LayoutCoordinates = FakeLayoutCoordinates(bounds)

        @Suppress("unused")
        fun getModifierInfo(): List<Any> = modifiers
    }

    private class FakeComposeViewWithRoot(
        context: android.content.Context,
        private val rootNode: Any,
    ) : View(context) {
        @Suppress("unused")
        fun getRoot(): Any = rootNode
    }

    @Test
    fun `ComposeMaskCollector fails closed when reflection accessors are missing or incompatible`() {
        val context = RuntimeEnvironment.getApplication()
        val bounds = Rect(20, 40, 320, 540)

        // Node missing getSemanticsConfiguration / getCollapsedSemantics
        val missingSemanticsNode = object {
            @Suppress("unused")
            fun getChildrenInfo(): List<Any> = emptyList()
            @Suppress("unused")
            fun getCoordinates(): LayoutCoordinates = FakeLayoutCoordinates(
                androidx.compose.ui.geometry.Rect(20f, 40f, 320f, 540f),
            )
            @Suppress("unused")
            fun getModifierInfo(): List<Any> = emptyList()
        }
        val outMissingSemantics = mutableListOf<Rect>()
        ComposeMaskCollector.collect(
            composeView = FakeComposeViewWithRoot(context, missingSemanticsNode),
            composeBoundsInRoot = bounds,
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).build(),
            out = outMissingSemantics,
        )
        assertThat(outMissingSemantics).containsExactly(bounds)

        // Node missing children accessor
        val missingChildrenNode = object {
            @Suppress("unused")
            fun getSemanticsConfiguration(): SemanticsConfiguration = SemanticsConfiguration()
            @Suppress("unused")
            fun getCoordinates(): LayoutCoordinates = FakeLayoutCoordinates(
                androidx.compose.ui.geometry.Rect(20f, 40f, 320f, 540f),
            )
            @Suppress("unused")
            fun getModifierInfo(): List<Any> = emptyList()
        }
        val outMissingChildren = mutableListOf<Rect>()
        ComposeMaskCollector.collect(
            composeView = FakeComposeViewWithRoot(context, missingChildrenNode),
            composeBoundsInRoot = bounds,
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).build(),
            out = outMissingChildren,
        )
        assertThat(outMissingChildren).containsExactly(bounds)

        // Node missing getModifierInfo while maskAllImages=true
        val missingModifierNode = object {
            @Suppress("unused")
            fun getSemanticsConfiguration(): SemanticsConfiguration = SemanticsConfiguration()
            @Suppress("unused")
            fun getChildrenInfo(): List<Any> = emptyList()
            @Suppress("unused")
            fun getCoordinates(): LayoutCoordinates = FakeLayoutCoordinates(
                androidx.compose.ui.geometry.Rect(20f, 40f, 320f, 540f),
            )
        }
        val outMissingModifier = mutableListOf<Rect>()
        ComposeMaskCollector.collect(
            composeView = FakeComposeViewWithRoot(context, missingModifierNode),
            composeBoundsInRoot = bounds,
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllImages(true).build(),
            out = outMissingModifier,
        )
        assertThat(outMissingModifier).containsExactly(bounds)
    }

    @Test
    fun `ViewMaskCollector accounts for view scale and rotation transforms`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val password = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(password)

        layoutView(root, 0, 0, 400, 400)
        layoutView(password, 50, 50, 150, 100)
        password.pivotX = 0f
        password.pivotY = 0f
        password.scaleX = 2f
        password.scaleY = 2f

        val rects = ViewMaskCollector.collect(root, ReplayConfiguration.builder().setEnabled(true).build())
        // 100x50 at (50,50) scaled 2x about (0,0) -> (50,50)-(250,150)
        assertThat(rects).containsExactly(Rect(50, 50, 250, 150))

        // Rotate 90 degrees about center (50, 25): 100x50 -> 50x100 centered at (100, 75) -> (75, 25)-(125, 125)
        password.scaleX = 1f
        password.scaleY = 1f
        password.pivotX = 50f
        password.pivotY = 25f
        password.rotation = 90f
        val rotatedRects = ViewMaskCollector.collect(root, ReplayConfiguration.builder().setEnabled(true).build())
        assertThat(rotatedRects).containsExactly(Rect(75, 25, 125, 125))
    }

    @Test
    fun `ViewMaskCollector honors unclipped child overflow when clipChildren is false`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context).apply {
            clipChildren = false
        }
        val container = FrameLayout(context).apply {
            clipChildren = true
        }
        val overflowingPassword = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(overflowingPassword)
        root.addView(container)

        layoutView(root, 0, 0, 400, 400)
        layoutView(container, 10, 10, 110, 60)
        // Child extends to x=260, well outside container right=110.
        layoutView(overflowingPassword, 0, 0, 250, 50)

        // root.clipChildren=false leaves container unclipped even though container.clipChildren=true.
        val unclippedRects = ViewMaskCollector.collect(root, ReplayConfiguration.builder().setEnabled(true).build())
        assertThat(unclippedRects).containsExactly(Rect(10, 10, 260, 60))

        // With root.clipChildren=true, root clips container (and its child) to container bounds.
        root.clipChildren = true
        val clippedRects = ViewMaskCollector.collect(root, ReplayConfiguration.builder().setEnabled(true).build())
        assertThat(clippedRects).containsExactly(Rect(10, 10, 110, 60))
    }

    @Test
    fun `masks visible TextView hint when text is empty and masks overflowing Compose descendants`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val hintOnlyTextView = TextView(context).apply {
            text = ""
            hint = "Enter SSN"
        }
        root.addView(hintOnlyTextView)
        layoutView(root, 0, 0, 400, 400)
        layoutView(hintOnlyTextView, 20, 30, 220, 80)

        val rects = ViewMaskCollector.collect(root, ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).build())
        assertThat(rects).containsExactly(Rect(20, 30, 220, 80))

        // Compose container tagged MASK with an overflowing child outside container bounds.
        val overflowingChild = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(150f, 20f, 350f, 80f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(AnnotatedString("Overflowing secret")))
            },
        )
        val maskedBox = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 20f, 100f, 80f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.TestTag, ElasticSessionReplay.MASK_VIEW_TAG)
            },
            children = listOf(overflowingChild),
        )
        val composeOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = maskedBox,
            clipRect = Rect(0, 0, 400, 400),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = composeOut,
        )
        assertThat(composeOut).containsExactlyInAnyOrder(
            Rect(10, 20, 100, 80),
            Rect(150, 20, 350, 80),
        )
    }

    private class FakeLayoutCoordinates(
        private val windowBounds: androidx.compose.ui.geometry.Rect,
    ) : LayoutCoordinates {
        override val size: IntSize = IntSize(windowBounds.width.toInt(), windowBounds.height.toInt())
        override val providedAlignmentLines: Set<AlignmentLine> = emptySet()
        override val parentLayoutCoordinates: LayoutCoordinates? = null
        override val parentCoordinates: LayoutCoordinates? = null
        override val isAttached: Boolean = true

        override fun windowToLocal(relativeToWindow: Offset): Offset = relativeToWindow
        override fun localToWindow(relativeToLocal: Offset): Offset =
            Offset(windowBounds.left + relativeToLocal.x, windowBounds.top + relativeToLocal.y)
        override fun localToRoot(relativeToLocal: Offset): Offset = localToWindow(relativeToLocal)
        override fun localPositionOf(sourceCoordinates: LayoutCoordinates, relativeToSource: Offset): Offset =
            relativeToSource
        override fun localBoundingBoxOf(
            sourceCoordinates: LayoutCoordinates,
            clipBounds: Boolean,
        ): androidx.compose.ui.geometry.Rect =
            androidx.compose.ui.geometry.Rect(0f, 0f, windowBounds.width, windowBounds.height)
        override fun get(alignmentLine: AlignmentLine): Int = AlignmentLine.Unspecified
    }

    @Test
    fun `BitmapMasker paints mask rectangles and createSecurePlaceholder paints solid black`() {
        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)

        // Mask top-left quadrant in 200x200 source space -> 0..50 in 100x100 bitmap space.
        BitmapMasker.applyMasks(
            bitmap = bitmap,
            maskRects = listOf(Rect(0, 0, 100, 100)),
            sourceWidth = 200,
            sourceHeight = 200,
        )

        // All four corners and center must be fully opaque (no rounded-corner leakage).
        assertThat(bitmap.getPixel(0, 0)).isNotEqualTo(Color.WHITE)
        assertThat(bitmap.getPixel(49, 0)).isNotEqualTo(Color.WHITE)
        assertThat(bitmap.getPixel(0, 49)).isNotEqualTo(Color.WHITE)
        assertThat(bitmap.getPixel(49, 49)).isNotEqualTo(Color.WHITE)
        assertThat(bitmap.getPixel(25, 25)).isNotEqualTo(Color.WHITE)
        assertThat(bitmap.getPixel(75, 75)).isEqualTo(Color.WHITE)

        // Fractional scaled bounds (101..103 -> 50.5..51.5) must round outward to cover pixels 50 and 51.
        BitmapMasker.applyMasks(
            bitmap = bitmap,
            maskRects = listOf(Rect(101, 101, 103, 103)),
            sourceWidth = 200,
            sourceHeight = 200,
        )
        assertThat(bitmap.getPixel(50, 50)).isNotEqualTo(Color.WHITE)
        assertThat(bitmap.getPixel(51, 51)).isNotEqualTo(Color.WHITE)
        assertThat(bitmap.getPixel(52, 52)).isEqualTo(Color.WHITE)
        bitmap.recycle()

        val secure = BitmapMasker.createSecurePlaceholder(32, 32)
        assertThat(secure.getPixel(16, 16)).isEqualTo(Color.BLACK)
        secure.recycle()
    }

    @Test
    fun `ancestor UNMASK container does not unmask embedded WebView unless directly tagged`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val unmaskedContainer = FrameLayout(context).apply {
            ElasticSessionReplay.unmaskView(this)
        }
        val embeddedWebView = WebView(context)
        val directlyUnmaskedWebView = WebView(context).apply {
            ElasticSessionReplay.unmaskView(this)
        }

        unmaskedContainer.addView(embeddedWebView)
        unmaskedContainer.addView(directlyUnmaskedWebView)
        root.addView(unmaskedContainer)

        layoutView(root, 0, 0, 400, 600)
        layoutView(unmaskedContainer, 0, 0, 400, 600)
        embeddedWebView.left = 10
        embeddedWebView.top = 20
        embeddedWebView.right = 390
        embeddedWebView.bottom = 220
        directlyUnmaskedWebView.left = 10
        directlyUnmaskedWebView.top = 250
        directlyUnmaskedWebView.right = 390
        directlyUnmaskedWebView.bottom = 450

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(false).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        assertThat(rects).containsExactly(Rect(10, 20, 390, 220))
    }

    @Test
    fun `password inputType on plain TextView stays masked inside UNMASK subtree`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val unmaskedContainer = FrameLayout(context).apply {
            ElasticSessionReplay.unmaskView(this)
        }
        val passwordTextView = TextView(context).apply {
            text = "top-secret-pin"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        unmaskedContainer.addView(passwordTextView)
        root.addView(unmaskedContainer)

        layoutView(root, 0, 0, 400, 400)
        layoutView(unmaskedContainer, 0, 0, 400, 400)
        layoutView(passwordTextView, 20, 30, 220, 80)

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(false).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        assertThat(rects).containsExactly(Rect(20, 30, 220, 80))
    }

    @Test
    fun `maskAllImages masks TextView and EditText compound drawables even when text and inputs are unmasked`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val drawable = ColorDrawable(Color.GREEN).apply { setBounds(0, 0, 24, 24) }

        val textWithDrawable = TextView(context).apply {
            text = "Avatar label"
            setCompoundDrawables(drawable, null, null, null)
        }
        val editWithRelativeDrawable = EditText(context).apply {
            setText("Search")
            setCompoundDrawablesRelative(null, null, drawable, null)
        }
        val plainText = TextView(context).apply { text = "No image" }

        root.addView(textWithDrawable)
        root.addView(editWithRelativeDrawable)
        root.addView(plainText)

        layoutView(root, 0, 0, 400, 400)
        layoutView(textWithDrawable, 10, 10, 210, 60)
        layoutView(editWithRelativeDrawable, 10, 80, 260, 140)
        layoutView(plainText, 10, 160, 210, 210)

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(false).setMaskAllImages(true).setMaskAllInputs(false).build(),
        )
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(10, 10, 210, 60),
            Rect(10, 80, 260, 140),
        )
    }

    @Test
    fun `TextView masks full clipped bounds including text shadows`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val shadowed = TextView(context).apply {
            text = "Secret"
            setShadowLayer(8f, 12f, 6f, Color.BLACK)
        }
        root.addView(shadowed)

        layoutView(root, 0, 0, 400, 200)
        layoutView(shadowed, 10, 20, 300, 100)

        val rects = ViewMaskCollector.collect(root, ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).build())
        assertThat(rects).containsExactly(Rect(10, 20, 300, 100))
    }

    @Test
    fun `maskAllImages masks ImageView background and foreground drawables when drawable is null`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)

        val bgImage = ImageView(context).apply { background = ColorDrawable(Color.MAGENTA) }
        val fgImage = ImageView(context).apply { foreground = ColorDrawable(Color.YELLOW) }
        val emptyImage = ImageView(context)

        root.addView(bgImage)
        root.addView(fgImage)
        root.addView(emptyImage)

        layoutView(root, 0, 0, 400, 400)
        layoutView(bgImage, 10, 10, 110, 110)
        layoutView(fgImage, 10, 130, 110, 230)
        layoutView(emptyImage, 10, 250, 110, 350)

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(false).setMaskAllImages(true).setMaskAllInputs(false).build(),
        )
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(10, 10, 110, 110),
            Rect(10, 130, 110, 230),
        )
    }

    @Test
    fun `maskAllImages masks BitmapDrawable backgrounds and foregrounds on any View while ignoring solid ColorDrawables and respecting UNMASK`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val photo = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val photoDrawable = BitmapDrawable(context.resources, photo)

        val bgContainer = FrameLayout(context).apply { background = photoDrawable }
        val fgView = View(context).apply {
            foreground = LayerDrawable(arrayOf(ColorDrawable(Color.TRANSPARENT), photoDrawable))
        }
        val unmaskedPhotoView = View(context).apply {
            background = photoDrawable
            ElasticSessionReplay.unmaskView(this)
        }
        val colorOnlyContainer = FrameLayout(context).apply { background = ColorDrawable(Color.WHITE) }

        root.addView(bgContainer)
        root.addView(fgView)
        root.addView(unmaskedPhotoView)
        root.addView(colorOnlyContainer)

        layoutView(root, 0, 0, 400, 600)
        layoutView(bgContainer, 10, 10, 210, 110)
        layoutView(fgView, 10, 130, 210, 230)
        layoutView(unmaskedPhotoView, 10, 250, 210, 350)
        layoutView(colorOnlyContainer, 10, 370, 210, 470)

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(false).setMaskAllImages(true).setMaskAllInputs(false).build(),
        )
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(10, 10, 210, 110),
            Rect(10, 130, 210, 230),
        )
        photo.recycle()
    }

    private class FakeTextStringSimpleElement(
        @Suppress("unused") val overflow: Int = 1,
        @Suppress("unused") val style: TextStyle = TextStyle.Default,
        @Suppress("unused") val softWrap: Boolean = true,
        @Suppress("unused") val maxLines: Int = Int.MAX_VALUE,
        @Suppress("unused") val text: String = "secret",
    )

    private class FakeTextAnnotatedStringElement(
        @Suppress("unused") val overflow: Int = 1,
        @Suppress("unused") val style: TextStyle = TextStyle.Default,
        @Suppress("unused") val text: AnnotatedString = AnnotatedString(""),
    )

    private class FakeTextStringSimpleElementUnreadable(
        @Suppress("unused") val overflow: Int = 1,
    )
    private class FakePainterElement

    private class FakeModifierInfo(private val mod: Any) {
        @Suppress("unused")
        fun getModifier(): Any = mod
    }

    @Test
    fun `ComposeMaskCollector masks cleared semantics and text drawing modifiers while respecting UNMASK`() {
        val clearedTextNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 10f, 200f, 60f),
            semantics = SemanticsConfiguration().apply { isClearingSemantics = true },
        )
        val unmaskedClearedNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 70f, 200f, 120f),
            semantics = SemanticsConfiguration().apply {
                isClearingSemantics = true
                set(SemanticsProperties.TestTag, ElasticSessionReplay.UNMASK_VIEW_TAG)
            },
        )
        val modifierTextNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 130f, 200f, 180f),
            semantics = SemanticsConfiguration(),
            modifiers = listOf(FakeModifierInfo(FakeTextStringSimpleElement())),
        )
        val root = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 400f),
            semantics = SemanticsConfiguration(),
            children = listOf(clearedTextNode, unmaskedClearedNode, modifierTextNode),
        )

        val out = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = root,
            clipRect = Rect(0, 0, 400, 400),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = out,
        )
        assertThat(out).containsExactlyInAnyOrder(
            Rect(10, 10, 200, 60),
            Rect(10, 130, 200, 180),
        )
    }

    private open class CustomChartView(context: android.content.Context) : View(context)
    private class BarChartView(context: android.content.Context) : CustomChartView(context)
    private class CustomChartContainer(context: android.content.Context) : FrameLayout(context)
    private open class CustomBadgeTextView(context: android.content.Context) : TextView(context)
    private class BrandContainer(context: android.content.Context) : FrameLayout(context)

    @Test
    fun `maskViewClasses matches subclasses, beats unmaskViewClasses and ancestor UNMASK, respects direct UNMASK, and propagates across unclipped ViewGroup`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context).apply {
            clipChildren = false
        }

        val unmaskedAncestor = FrameLayout(context).apply {
            ElasticSessionReplay.unmaskView(this)
        }
        val nestedChart = BarChartView(context) // subclass inside UNMASK ancestor -> still masked
        val directlyUnmaskedChart = CustomChartView(context).apply {
            ElasticSessionReplay.unmaskView(this) // direct UNMASK overrides maskViewClasses
        }
        unmaskedAncestor.addView(nestedChart)
        unmaskedAncestor.addView(directlyUnmaskedChart)

        val unclippedMaskedGroup = CustomChartContainer(context).apply {
            clipChildren = false
        }
        val overflowingChild = View(context)
        unclippedMaskedGroup.addView(overflowingChild)

        root.addView(unmaskedAncestor)
        root.addView(unclippedMaskedGroup)

        layoutView(root, 0, 0, 400, 600)
        layoutView(unmaskedAncestor, 0, 0, 400, 300)
        layoutView(nestedChart, 10, 10, 160, 110)
        layoutView(directlyUnmaskedChart, 10, 130, 160, 230)
        layoutView(unclippedMaskedGroup, 10, 320, 110, 370)
        layoutView(overflowingChild, 0, 60, 140, 120) // overflows to (10, 380, 150, 440) in root

        // Put CustomChartView in both sets to verify maskViewClasses wins on conflict,
        // and mutate the original set afterward to verify defensive copying.
        val mutableMask = mutableSetOf<Class<out View>>(
            CustomChartView::class.java,
            CustomChartContainer::class.java,
        )
        val mutableUnmask = mutableSetOf<Class<out View>>(CustomChartView::class.java)
        val config = ReplayConfiguration.builder()
            .setEnabled(true)
            .setMaskAllText(false)
            .setMaskAllImages(false)
            .setMaskAllInputs(false)
            .setMaskViewClasses(mutableMask)
            .setUnmaskViewClasses(mutableUnmask)
            .build()
        mutableMask.clear()
        mutableUnmask.clear()

        val rects = ViewMaskCollector.collect(root, config)
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(10, 10, 160, 110),
            Rect(10, 320, 110, 370),
            Rect(10, 380, 150, 440),
        )
    }

    @Test
    fun `unmaskViewClasses suppresses default maskAll rules on matched view only and stays fail-closed for passwords, surfaces, and MASK tags`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val photo = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val photoDrawable = BitmapDrawable(context.resources, photo)

        val unmaskedBadge = CustomBadgeTextView(context).apply { text = "Live" }
        val maskedTaggedBadge = CustomBadgeTextView(context).apply {
            text = "Tagged Secret"
            ElasticSessionReplay.maskView(this)
        }
        val passwordBadge = CustomBadgeTextView(context).apply {
            text = "hunter2"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val brandContainer = BrandContainer(context).apply {
            background = photoDrawable
        }
        val childSecretText = TextView(context).apply { text = "Child Secret" }
        brandContainer.addView(childSecretText)

        val surface = SurfaceView(context)

        root.addView(unmaskedBadge)
        root.addView(maskedTaggedBadge)
        root.addView(passwordBadge)
        root.addView(brandContainer)
        root.addView(surface)

        layoutView(root, 0, 0, 400, 600)
        layoutView(unmaskedBadge, 10, 10, 200, 50)
        layoutView(maskedTaggedBadge, 10, 60, 200, 100)
        layoutView(passwordBadge, 10, 110, 200, 150)
        layoutView(brandContainer, 10, 160, 210, 260)
        layoutView(childSecretText, 10, 10, 190, 60) // (20, 170, 200, 220) in root
        layoutView(surface, 10, 280, 210, 380)

        val config = ReplayConfiguration.builder()
            .setEnabled(true)
            .setMaskAllText(true)
            .setMaskAllImages(true)
            .setMaskAllInputs(true)
            .setUnmaskViewClasses(
                setOf(
                    CustomBadgeTextView::class.java,
                    BrandContainer::class.java,
                    SurfaceView::class.java,
                ),
            )
            .build()

        val rects = ViewMaskCollector.collect(root, config)
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(10, 60, 200, 100), // maskedTaggedBadge (MASK_VIEW_TAG beats unmaskViewClasses)
            Rect(10, 110, 200, 150), // passwordBadge (password always fail-closed)
            Rect(20, 170, 200, 220), // childSecretText (unmaskViewClasses does not propagate to children)
            Rect(10, 280, 210, 380), // surface (opaque surface ignores unmaskViewClasses)
        )
        photo.recycle()
    }

    @Test
    fun `inherited MASK stays dominant over directly tagged UNMASK overflowing descendants in Views and Compose`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context).apply {
            clipChildren = false
        }

        val maskedParent = FrameLayout(context).apply {
            clipChildren = false
            ElasticSessionReplay.maskView(this)
        }
        val overflowingUnmaskedChild = TextView(context).apply {
            text = "Overflowing secret"
            ElasticSessionReplay.unmaskView(this)
        }
        maskedParent.addView(overflowingUnmaskedChild)
        root.addView(maskedParent)

        layoutView(root, 0, 0, 400, 400)
        layoutView(maskedParent, 10, 10, 110, 60)
        layoutView(overflowingUnmaskedChild, 0, 70, 240, 120) // (10, 80, 250, 130) in root

        val viewRects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(false).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        assertThat(viewRects).containsExactlyInAnyOrder(
            Rect(10, 10, 110, 60),
            Rect(10, 80, 250, 130),
        )

        // Same contract in Compose: UNMASK child overflowing a MASK container stays masked.
        val overflowingComposeChild = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 150f, 260f, 210f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.TestTag, ElasticSessionReplay.UNMASK_VIEW_TAG)
                set(SemanticsProperties.Text, listOf(AnnotatedString("Overflowing Compose secret")))
            },
        )
        val maskedComposeContainer = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 10f, 110f, 60f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.TestTag, ElasticSessionReplay.MASK_VIEW_TAG)
            },
            children = listOf(overflowingComposeChild),
        )
        val composeRoot = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 400f),
            semantics = SemanticsConfiguration(),
            children = listOf(maskedComposeContainer),
        )

        val composeRects = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = composeRoot,
            clipRect = Rect(0, 0, 400, 400),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(false).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = composeRects,
        )
        assertThat(composeRects).containsExactlyInAnyOrder(
            Rect(10, 10, 110, 60),
            Rect(10, 150, 260, 210),
        )
    }

    @Test
    fun `ComposeMaskCollector expands mask for TextOverflow Visible beyond layout bounds and fails closed without layout result`() {
        val context = RuntimeEnvironment.getApplication()
        val fontFamilyResolver = createFontFamilyResolver(context)
        val secretText = AnnotatedString("SUPER_SECRET_TOKEN_BEYOND_BOX_WIDTH_1234567890")
        val style = TextStyle.Default
        val density = Density(1f)

        // Build a real MultiParagraph measured at unconstrained width, constrained into a narrow 40x30 box
        // (mirrors Compose fixed-width Text(softWrap = false, overflow = TextOverflow.Visible)).
        val multiParagraph = MultiParagraph(
            annotatedString = secretText,
            style = style,
            constraints = Constraints(maxWidth = Constraints.Infinity),
            density = density,
            fontFamilyResolver = fontFamilyResolver,
            maxLines = 1,
            overflow = TextOverflow.Visible,
        )
        val narrowBoxSize = IntSize(40, 30)
        val visibleOverflowResult = TextLayoutResult(
            layoutInput = TextLayoutInput(
                text = secretText,
                style = style,
                placeholders = emptyList(),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Visible,
                density = density,
                layoutDirection = LayoutDirection.Ltr,
                fontFamilyResolver = fontFamilyResolver,
                constraints = Constraints(maxWidth = 40),
            ),
            multiParagraph = multiParagraph,
            size = narrowBoxSize,
        )
        val clippedResult = TextLayoutResult(
            layoutInput = visibleOverflowResult.layoutInput.copy(overflow = TextOverflow.Clip),
            multiParagraph = multiParagraph,
            size = narrowBoxSize,
        )

        val visibleOverflowNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 10f, 50f, 40f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(secretText))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) { list ->
                        list.add(visibleOverflowResult)
                        true
                    },
                )
            },
        )
        val clippedOverflowNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 80f, 50f, 110f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(secretText))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) { list ->
                        list.add(clippedResult)
                        true
                    },
                )
            },
        )
        val root = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 300f),
            semantics = SemanticsConfiguration(),
            children = listOf(visibleOverflowNode, clippedOverflowNode),
        )

        val out = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = root,
            clipRect = Rect(0, 0, 400, 300),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = out,
        )
        assertThat(out).hasSize(2)
        // Visible-overflow text expands horizontally to cover its full single-line intrinsic width
        // without blacking out the entire Compose surface vertically.
        assertThat(out[0].left).isEqualTo(10)
        assertThat(out[0].top).isEqualTo(10)
        assertThat(out[0].bottom).isEqualTo(40)
        assertThat(out[0].right).isGreaterThan(200)
        assertThat(out[0]).isNotEqualTo(Rect(0, 0, 400, 300))
        // Clipped text mask must stay tight to its 40px layout bounds (10..50).
        assertThat(out[1]).isEqualTo(Rect(10, 80, 50, 110))

        // Without GetTextLayoutResult, single-line softWrap=false TextOverflow.Visible bounds to its
        // horizontal row strip (and emits nothing when scrolled off-screen), while unreadable/wrapped
        // visible-overflow without a layout result still fails closed to clipRect.
        val singleLineNoLayoutNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 10f, 50f, 40f),
            semantics = SemanticsConfiguration(),
            modifiers = listOf(
                FakeModifierInfo(
                    FakeTextStringSimpleElement(
                        overflow = 3,
                        softWrap = false,
                        maxLines = 1,
                    ),
                ),
            ),
        )
        val singleLineOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = FakeComposeNode(
                bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 300f),
                semantics = SemanticsConfiguration(),
                children = listOf(singleLineNoLayoutNode),
            ),
            clipRect = Rect(0, 0, 400, 300),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = singleLineOut,
        )
        assertThat(singleLineOut).containsExactly(Rect(0, 10, 400, 40))

        val offScreenSingleLineNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, -60f, 50f, -30f),
            semantics = SemanticsConfiguration(),
            modifiers = listOf(
                FakeModifierInfo(
                    FakeTextStringSimpleElement(
                        overflow = 3,
                        softWrap = false,
                        maxLines = 1,
                    ),
                ),
            ),
        )
        val offScreenOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = FakeComposeNode(
                bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 300f),
                semantics = SemanticsConfiguration(),
                children = listOf(offScreenSingleLineNode),
            ),
            clipRect = Rect(0, 0, 400, 300),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = offScreenOut,
        )
        assertThat(offScreenOut).isEmpty()

        // Rare fallback: when GetTextLayoutResult is unavailable AND softWrap=true (vertical
        // overflow cannot be bounded from modifier fields alone), fail closed to clipRect.
        val noLayoutVisibleNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 10f, 50f, 40f),
            semantics = SemanticsConfiguration(),
            modifiers = listOf(FakeModifierInfo(FakeTextStringSimpleElement(overflow = 3))),
        )
        val failClosedRoot = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 300f),
            semantics = SemanticsConfiguration(),
            children = listOf(noLayoutVisibleNode),
        )
        val failClosedOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = failClosedRoot,
            clipRect = Rect(0, 0, 400, 300),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = failClosedOut,
        )
        assertThat(failClosedOut).containsExactly(Rect(0, 0, 400, 300))
    }

    @Test
    fun `ComposeMaskCollector expands mask for TextStyle and SpanStyle shadows on fitting Clip text and fails closed without layout result`() {
        val context = RuntimeEnvironment.getApplication()
        val fontFamilyResolver = createFontFamilyResolver(context)
        val density = Density(1f)
        val text = AnnotatedString("PIN 4242")
        val styleShadow = Shadow(
            color = ComposeColor.Black,
            offset = Offset(60f, 80f),
            blurRadius = 6f,
        )
        val styleWithShadow = TextStyle(fontSize = 18.sp, shadow = styleShadow)
        val fittingMultiParagraph = MultiParagraph(
            annotatedString = text,
            style = styleWithShadow,
            constraints = Constraints(maxWidth = 120),
            density = density,
            fontFamilyResolver = fontFamilyResolver,
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
        val fittingSize = IntSize(120, 30)
        val fittingStyleShadowResult = TextLayoutResult(
            layoutInput = TextLayoutInput(
                text = text,
                style = styleWithShadow,
                placeholders = emptyList(),
                maxLines = 1,
                softWrap = true,
                overflow = TextOverflow.Clip,
                density = density,
                layoutDirection = LayoutDirection.Ltr,
                fontFamilyResolver = fontFamilyResolver,
                constraints = Constraints.fixed(fittingSize.width, fittingSize.height),
            ),
            multiParagraph = fittingMultiParagraph,
            size = fittingSize,
        )
        assertThat(fittingStyleShadowResult.hasVisualOverflow).isFalse()

        val spanShadow = Shadow(
            color = ComposeColor.Red,
            offset = Offset(-15f, 50f),
            blurRadius = 4f,
        )
        val annotatedWithSpanShadow = buildAnnotatedString {
            withStyle(SpanStyle(shadow = spanShadow)) {
                append("SSN 123")
            }
        }
        val spanMultiParagraph = MultiParagraph(
            annotatedString = annotatedWithSpanShadow,
            style = TextStyle(fontSize = 18.sp),
            constraints = Constraints(maxWidth = 100),
            density = density,
            fontFamilyResolver = fontFamilyResolver,
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
        val spanSize = IntSize(100, 30)
        val spanShadowResult = TextLayoutResult(
            layoutInput = TextLayoutInput(
                text = annotatedWithSpanShadow,
                style = TextStyle(fontSize = 18.sp),
                placeholders = emptyList(),
                maxLines = 1,
                softWrap = true,
                overflow = TextOverflow.Clip,
                density = density,
                layoutDirection = LayoutDirection.Ltr,
                fontFamilyResolver = fontFamilyResolver,
                constraints = Constraints.fixed(spanSize.width, spanSize.height),
            ),
            multiParagraph = spanMultiParagraph,
            size = spanSize,
        )
        assertThat(spanShadowResult.hasVisualOverflow).isFalse()

        // Active shadows always expand past layout bounds even when result.hasVisualOverflow is true
        // on Clip overflow, because ParagraphLayoutCache can report false-positive didOverflowWidth
        // for fitting Text(String) whose draw() does not clip the canvas.
        val overflowingText = AnnotatedString("VERY_LONG_OVERFLOWING_SECRET_TEXT_CLIPPED_BY_COMPOSE")
        val overflowingParagraph = MultiParagraph(
            annotatedString = overflowingText,
            style = styleWithShadow,
            constraints = Constraints(maxWidth = Constraints.Infinity),
            density = density,
            fontFamilyResolver = fontFamilyResolver,
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
        val clippedShadowResult = TextLayoutResult(
            layoutInput = TextLayoutInput(
                text = overflowingText,
                style = styleWithShadow,
                placeholders = emptyList(),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
                density = density,
                layoutDirection = LayoutDirection.Ltr,
                fontFamilyResolver = fontFamilyResolver,
                constraints = Constraints.fixed(40, 30),
            ),
            multiParagraph = overflowingParagraph,
            size = IntSize(40, 30),
        )
        assertThat(clippedShadowResult.hasVisualOverflow).isTrue()

        val styleShadowNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(20f, 10f, 140f, 40f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(text))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) { list ->
                        list.add(fittingStyleShadowResult)
                        true
                    },
                )
            },
        )
        val spanShadowNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(30f, 150f, 130f, 180f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(annotatedWithSpanShadow))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) { list ->
                        list.add(spanShadowResult)
                        true
                    },
                )
            },
        )
        val clippedShadowNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(250f, 10f, 290f, 40f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(overflowingText))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) { list ->
                        list.add(clippedShadowResult)
                        true
                    },
                )
            },
        )
        val root = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 300f),
            semantics = SemanticsConfiguration(),
            children = listOf(styleShadowNode, spanShadowNode, clippedShadowNode),
        )

        val out = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = root,
            clipRect = Rect(0, 0, 400, 300),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = out,
        )
        assertThat(out).hasSize(3)
        // TextStyle.shadow (offset=(60,80), blur=6) on (20,10,140,40) expands to at least (20,10,206,126).
        assertThat(out[0].left).isLessThanOrEqualTo(20)
        assertThat(out[0].top).isLessThanOrEqualTo(10)
        assertThat(out[0].right).isGreaterThanOrEqualTo(206)
        assertThat(out[0].bottom).isGreaterThanOrEqualTo(126)
        // SpanStyle.shadow (offset=(-15,50), blur=4) on (30,150,130,180) expands to at least (11,150,130,234).
        assertThat(out[1].left).isLessThanOrEqualTo(11)
        assertThat(out[1].top).isLessThanOrEqualTo(150)
        assertThat(out[1].right).isGreaterThanOrEqualTo(130)
        assertThat(out[1].bottom).isGreaterThanOrEqualTo(234)
        // Active shadow on (250,10,290,40) with offset=(60,80), blur=6 expands to at least (250,10,356,126).
        assertThat(out[2].left).isLessThanOrEqualTo(250)
        assertThat(out[2].top).isLessThanOrEqualTo(10)
        assertThat(out[2].right).isGreaterThanOrEqualTo(356)
        assertThat(out[2].bottom).isGreaterThanOrEqualTo(126)

        // Non-finite shadow offset fails closed to clipRect.
        val nonFiniteStyle = TextStyle(
            fontSize = 18.sp,
            shadow = Shadow(color = ComposeColor.Black, offset = Offset(Float.POSITIVE_INFINITY, 0f)),
        )
        val nonFiniteResult = TextLayoutResult(
            layoutInput = fittingStyleShadowResult.layoutInput.copy(style = nonFiniteStyle),
            multiParagraph = fittingMultiParagraph,
            size = fittingSize,
        )
        val nonFiniteNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(20f, 10f, 140f, 40f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(text))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) { list ->
                        list.add(nonFiniteResult)
                        true
                    },
                )
            },
        )
        val nonFiniteOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = FakeComposeNode(
                bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 300f),
                semantics = SemanticsConfiguration(),
                children = listOf(nonFiniteNode),
            ),
            clipRect = Rect(0, 0, 400, 300),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = nonFiniteOut,
        )
        assertThat(nonFiniteOut).containsExactly(Rect(0, 0, 400, 300))

        // Fallbacks when GetTextLayoutResult is unavailable (e.g. clearAndSetSemantics):
        // (1) TextStringSimpleElement with active TextStyle.shadow -> fail closed to clipRect.
        val clearedStyleShadowNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(20f, 10f, 140f, 40f),
            semantics = SemanticsConfiguration().apply { isClearingSemantics = true },
            modifiers = listOf(FakeModifierInfo(FakeTextStringSimpleElement(overflow = 1, style = styleWithShadow))),
        )
        val clearedStyleOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = FakeComposeNode(
                bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 300f),
                semantics = SemanticsConfiguration(),
                children = listOf(clearedStyleShadowNode),
            ),
            clipRect = Rect(0, 0, 400, 300),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = clearedStyleOut,
        )
        assertThat(clearedStyleOut).containsExactly(Rect(0, 0, 400, 300))

        // (2) TextAnnotatedStringElement with active SpanStyle.shadow -> fail closed to clipRect.
        val clearedSpanShadowNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(20f, 10f, 140f, 40f),
            semantics = SemanticsConfiguration().apply { isClearingSemantics = true },
            modifiers = listOf(
                FakeModifierInfo(
                    FakeTextAnnotatedStringElement(
                        overflow = 1,
                        style = TextStyle.Default,
                        text = annotatedWithSpanShadow,
                    ),
                ),
            ),
        )
        val clearedSpanOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = FakeComposeNode(
                bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 300f),
                semantics = SemanticsConfiguration(),
                children = listOf(clearedSpanShadowNode),
            ),
            clipRect = Rect(0, 0, 400, 300),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = clearedSpanOut,
        )
        assertThat(clearedSpanOut).containsExactly(Rect(0, 0, 400, 300))

        // (3) Text modifier whose style field cannot be reflected -> fail closed to clipRect.
        val unreadableStyleNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(20f, 10f, 140f, 40f),
            semantics = SemanticsConfiguration(),
            modifiers = listOf(FakeModifierInfo(FakeTextStringSimpleElementUnreadable(overflow = 1))),
        )
        val unreadableOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = FakeComposeNode(
                bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 300f),
                semantics = SemanticsConfiguration(),
                children = listOf(unreadableStyleNode),
            ),
            clipRect = Rect(0, 0, 400, 300),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = unreadableOut,
        )
        assertThat(unreadableOut).containsExactly(Rect(0, 0, 400, 300))
    }

    @Test
    fun `ComposeMaskCollector expands mask for TextStyle shadow when ParagraphLayoutCache reports false-positive didOverflowWidth`() {
        val context = RuntimeEnvironment.getApplication()
        val fontFamilyResolver = createFontFamilyResolver(context)
        val density = Density(1f)
        val text = AnnotatedString("SHADOW_SECRET_4242")
        val styleShadow = Shadow(
            color = ComposeColor.Black,
            offset = Offset(60f, 80f),
            blurRadius = 6f,
        )
        val styleWithShadow = TextStyle(fontSize = 18.sp, shadow = styleShadow)

        // Reproduce ParagraphLayoutCache.slowCreateTextLayoutResultOrNull():
        // MultiParagraph is built with the wider parent constraints (maxWidth = 1000) while
        // TextLayoutResult.size holds the narrower intrinsic layout size (140x30), making
        // multiParagraph.width (1000) > size.width (140) -> false-positive didOverflowWidth/hasVisualOverflow.
        val wideConstraints = Constraints(maxWidth = 1000)
        val wideMultiParagraph = MultiParagraph(
            annotatedString = text,
            style = styleWithShadow,
            constraints = wideConstraints,
            density = density,
            fontFamilyResolver = fontFamilyResolver,
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
        val narrowerLayoutSize = IntSize(140, 30)
        val syntheticResult = TextLayoutResult(
            layoutInput = TextLayoutInput(
                text = text,
                style = styleWithShadow,
                placeholders = emptyList(),
                maxLines = 1,
                softWrap = true,
                overflow = TextOverflow.Clip,
                density = density,
                layoutDirection = LayoutDirection.Ltr,
                fontFamilyResolver = fontFamilyResolver,
                constraints = wideConstraints,
            ),
            multiParagraph = wideMultiParagraph,
            size = narrowerLayoutSize,
        )
        assertThat(syntheticResult.didOverflowWidth).isTrue()
        assertThat(syntheticResult.hasVisualOverflow).isTrue()

        val node = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(20f, 10f, 160f, 40f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(text))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) { list ->
                        list.add(syntheticResult)
                        true
                    },
                )
            },
        )
        val root = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 300f),
            semantics = SemanticsConfiguration(),
            children = listOf(node),
        )

        val out = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = root,
            clipRect = Rect(0, 0, 400, 300),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = out,
        )
        assertThat(out).hasSize(1)
        // Shadow offset=(60,80), blur=6 on (20,10,160,40) expands to at least (20,10,226,126).
        assertThat(out[0].left).isLessThanOrEqualTo(20)
        assertThat(out[0].top).isLessThanOrEqualTo(10)
        assertThat(out[0].right).isGreaterThanOrEqualTo(226)
        assertThat(out[0].bottom).isGreaterThanOrEqualTo(126)
    }

    @Test
    fun `rendered regression - Compose TextStyle and SpanStyle shadows do not leak pixels outside mask`() {
        val context = RuntimeEnvironment.getApplication()
        val fontFamilyResolver = createFontFamilyResolver(context)
        val density = Density(1f)
        val surfaceWidth = 400
        val surfaceHeight = 260
        val maskColor = 0xFF1F2329.toInt()

        val styleShadow = Shadow(
            color = ComposeColor(0xFFFF0000),
            offset = Offset(45f, 80f),
            blurRadius = 16f,
        )
        val textStyle = TextStyle(
            color = ComposeColor.Black,
            fontSize = 24.sp,
            shadow = styleShadow,
        )
        val secretText = AnnotatedString("SECRET 9876")
        val multiParagraph = MultiParagraph(
            annotatedString = secretText,
            style = textStyle,
            constraints = Constraints(maxWidth = 220),
            density = density,
            fontFamilyResolver = fontFamilyResolver,
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
        val layoutW = kotlin.math.ceil(multiParagraph.width).toInt().coerceAtLeast(1)
        val layoutH = kotlin.math.ceil(multiParagraph.height).toInt().coerceAtLeast(1)
        val textLayoutResult = TextLayoutResult(
            layoutInput = TextLayoutInput(
                text = secretText,
                style = textStyle,
                placeholders = emptyList(),
                maxLines = 1,
                softWrap = true,
                overflow = TextOverflow.Clip,
                density = density,
                layoutDirection = LayoutDirection.Ltr,
                fontFamilyResolver = fontFamilyResolver,
                constraints = Constraints(maxWidth = layoutW, maxHeight = layoutH),
            ),
            multiParagraph = multiParagraph,
            size = IntSize(layoutW, layoutH),
        )
        assertThat(textLayoutResult.hasVisualOverflow).isFalse()

        val spanShadow = Shadow(
            color = ComposeColor(0xFF0000FF),
            offset = Offset(-20f, 60f),
            blurRadius = 12f,
        )
        val spanSecretText = buildAnnotatedString {
            withStyle(SpanStyle(color = ComposeColor.Black, shadow = spanShadow)) {
                append("SPAN 555")
            }
        }
        val spanParagraph = MultiParagraph(
            annotatedString = spanSecretText,
            style = TextStyle(fontSize = 22.sp),
            constraints = Constraints(maxWidth = 180),
            density = density,
            fontFamilyResolver = fontFamilyResolver,
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
        val spanW = kotlin.math.ceil(spanParagraph.width).toInt().coerceAtLeast(1)
        val spanH = kotlin.math.ceil(spanParagraph.height).toInt().coerceAtLeast(1)
        val spanLayoutResult = TextLayoutResult(
            layoutInput = TextLayoutInput(
                text = spanSecretText,
                style = TextStyle(fontSize = 22.sp),
                placeholders = emptyList(),
                maxLines = 1,
                softWrap = true,
                overflow = TextOverflow.Clip,
                density = density,
                layoutDirection = LayoutDirection.Ltr,
                fontFamilyResolver = fontFamilyResolver,
                constraints = Constraints(maxWidth = spanW, maxHeight = spanH),
            ),
            multiParagraph = spanParagraph,
            size = IntSize(spanW, spanH),
        )
        assertThat(spanLayoutResult.hasVisualOverflow).isFalse()

        val originX = 20
        val originY = 20
        val layoutRect = Rect(originX, originY, originX + layoutW, originY + layoutH)
        val spanOriginX = 240
        val spanOriginY = 20
        val spanLayoutRect = Rect(spanOriginX, spanOriginY, spanOriginX + spanW, spanOriginY + spanH)

        // Render both Compose texts (with their offset shadows) onto a white bitmap.
        val bitmap = Bitmap.createBitmap(surfaceWidth, surfaceHeight, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        val androidCanvas = Canvas(bitmap)
        androidCanvas.save()
        androidCanvas.translate(originX.toFloat(), originY.toFloat())
        TextPainter.paint(ComposeCanvas(androidCanvas), textLayoutResult)
        androidCanvas.restore()
        androidCanvas.save()
        androidCanvas.translate(spanOriginX.toFloat(), spanOriginY.toFloat())
        TextPainter.paint(ComposeCanvas(androidCanvas), spanLayoutResult)
        androidCanvas.restore()

        // Sanity check: shadow pixels genuinely paint outside both layout bounds before masking.
        var preMaskShadowPixelsOutsideLayout = 0
        for (y in 0 until surfaceHeight) {
            for (x in 0 until surfaceWidth) {
                if (!layoutRect.contains(x, y) &&
                    !spanLayoutRect.contains(x, y) &&
                    bitmap.getPixel(x, y) != Color.WHITE
                ) {
                    preMaskShadowPixelsOutsideLayout++
                }
            }
        }
        assertThat(preMaskShadowPixelsOutsideLayout).isGreaterThan(0)

        // Collect mask rectangles via ComposeMaskCollector and apply BitmapMasker.
        val textNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(
                layoutRect.left.toFloat(),
                layoutRect.top.toFloat(),
                layoutRect.right.toFloat(),
                layoutRect.bottom.toFloat(),
            ),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(secretText))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) { list ->
                        list.add(textLayoutResult)
                        true
                    },
                )
            },
        )
        val spanNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(
                spanLayoutRect.left.toFloat(),
                spanLayoutRect.top.toFloat(),
                spanLayoutRect.right.toFloat(),
                spanLayoutRect.bottom.toFloat(),
            ),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(spanSecretText))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) { list ->
                        list.add(spanLayoutResult)
                        true
                    },
                )
            },
        )
        val masks = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = FakeComposeNode(
                bounds = androidx.compose.ui.geometry.Rect(0f, 0f, surfaceWidth.toFloat(), surfaceHeight.toFloat()),
                semantics = SemanticsConfiguration(),
                children = listOf(textNode, spanNode),
            ),
            clipRect = Rect(0, 0, surfaceWidth, surfaceHeight),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = masks,
        )
        BitmapMasker.applyMasks(bitmap, masks, surfaceWidth, surfaceHeight)

        // Verify zero text or shadow pixels leak anywhere outside the mask, while unrelated background stays unmasked.
        var leakedPixels = 0
        for (y in 0 until surfaceHeight) {
            for (x in 0 until surfaceWidth) {
                val pixel = bitmap.getPixel(x, y)
                if (pixel != Color.WHITE && pixel != maskColor) {
                    leakedPixels++
                }
            }
        }
        assertThat(leakedPixels).isEqualTo(0)
        assertThat(bitmap.getPixel(surfaceWidth - 10, surfaceHeight - 10)).isEqualTo(Color.WHITE)
        bitmap.recycle()
    }

    @Test
    fun `masks TextView inline ImageSpan in text and hint when maskAllImages is enabled without maskAllText`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val textSpanView = TextView(context).apply {
            text = android.text.SpannableString("inline [img]").apply {
                setSpan(
                    android.text.style.ImageSpan(context, bmp),
                    7,
                    12,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        val hintSpanView = TextView(context).apply {
            hint = android.text.SpannableString("hint [img]").apply {
                setSpan(
                    android.text.style.ImageSpan(context, bmp),
                    5,
                    10,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        val plainTextView = TextView(context).apply {
            text = "Plain text without spans"
        }
        root.addView(textSpanView)
        root.addView(hintSpanView)
        root.addView(plainTextView)

        layoutView(root, 0, 0, 400, 300)
        layoutView(textSpanView, 10, 10, 210, 50)
        layoutView(hintSpanView, 10, 70, 210, 110)
        layoutView(plainTextView, 10, 130, 210, 170)

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder()
                .setEnabled(true)
                .setMaskAllText(false)
                .setMaskAllImages(true)
                .setMaskAllInputs(false)
                .build(),
        )
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(10, 10, 210, 50),
            Rect(10, 70, 210, 110),
        )
        bmp.recycle()
    }

    @Test
    fun `fails closed when background drawable nesting exceeds inspection depth budget`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        var deepBitmapDrawable: android.graphics.drawable.Drawable =
            android.graphics.drawable.BitmapDrawable(context.resources, bmp)
        repeat(8) {
            deepBitmapDrawable = android.graphics.drawable.InsetDrawable(deepBitmapDrawable, 0)
        }
        val deepImageView = View(context).apply {
            background = deepBitmapDrawable
        }
        var shallowColorDrawable: android.graphics.drawable.Drawable =
            android.graphics.drawable.ColorDrawable(Color.LTGRAY)
        repeat(3) {
            shallowColorDrawable = android.graphics.drawable.InsetDrawable(shallowColorDrawable, 0)
        }
        val shallowColorView = View(context).apply {
            background = shallowColorDrawable
        }
        root.addView(deepImageView)
        root.addView(shallowColorView)

        layoutView(root, 0, 0, 400, 300)
        layoutView(deepImageView, 10, 10, 110, 110)
        layoutView(shallowColorView, 130, 10, 230, 110)

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder()
                .setEnabled(true)
                .setMaskAllText(false)
                .setMaskAllImages(true)
                .setMaskAllInputs(false)
                .build(),
        )
        assertThat(rects).containsExactly(Rect(10, 10, 110, 110))
        bmp.recycle()
    }

    @Test
    fun `masks StateListDrawable background containing a BitmapDrawable even when ColorDrawable state is active`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val stateListWithBitmap = android.graphics.drawable.StateListDrawable().apply {
            setExitFadeDuration(500)
            addState(
                intArrayOf(android.R.attr.state_pressed),
                android.graphics.drawable.BitmapDrawable(context.resources, bmp),
            )
            addState(
                android.util.StateSet.WILD_CARD,
                android.graphics.drawable.ColorDrawable(Color.WHITE),
            )
            // Transition from pressed (BitmapDrawable) to default (ColorDrawable) so exit fade is active.
            state = intArrayOf(android.R.attr.state_pressed)
            state = intArrayOf()
        }
        val colorOnlyStateList = android.graphics.drawable.StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                android.graphics.drawable.ColorDrawable(Color.GRAY),
            )
            addState(
                android.util.StateSet.WILD_CARD,
                android.graphics.drawable.ColorDrawable(Color.WHITE),
            )
            state = intArrayOf()
        }
        val fadingImageView = View(context).apply { background = stateListWithBitmap }
        val colorOnlyView = View(context).apply { background = colorOnlyStateList }
        root.addView(fadingImageView)
        root.addView(colorOnlyView)

        layoutView(root, 0, 0, 400, 300)
        layoutView(fadingImageView, 10, 10, 110, 110)
        layoutView(colorOnlyView, 130, 10, 230, 110)

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder()
                .setEnabled(true)
                .setMaskAllText(false)
                .setMaskAllImages(true)
                .setMaskAllInputs(false)
                .build(),
        )
        assertThat(rects).containsExactly(Rect(10, 10, 110, 110))
        bmp.recycle()
    }

    @Test
    fun `ComposeMaskCollector traverses children of automatically masked containers so overflowing sensitive descendants are masked`() {
        val overflowingPasswordChild = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 120f, 220f, 170f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Password, Unit)
            },
        )
        val overflowingTextChild = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 180f, 220f, 220f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(AnnotatedString("Overflowing secret")))
            },
        )
        val imageContainer = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 10f, 110f, 60f),
            semantics = SemanticsConfiguration(),
            modifiers = listOf(FakeModifierInfo(FakePainterElement())),
            children = listOf(overflowingPasswordChild, overflowingTextChild),
        )
        val root = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 400f, 300f),
            semantics = SemanticsConfiguration(),
            children = listOf(imageContainer),
        )

        val rects = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = root,
            clipRect = Rect(0, 0, 400, 300),
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(true).setMaskAllInputs(true).build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = rects,
        )
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(10, 10, 110, 60),
            Rect(10, 120, 220, 170),
            Rect(10, 180, 220, 220),
        )
    }

    @Test
    fun `masks TextView and explicitly masked views hosted in ViewGroupOverlay`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val overlayText = TextView(context).apply { text = "OVERLAY_SECRET_99" }
        val overlayTagged = View(context).apply { tag = ElasticSessionReplay.MASK_VIEW_TAG }
        val overlayBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val overlayDrawable = android.graphics.drawable.BitmapDrawable(context.resources, overlayBitmap).apply {
            setBounds(250, 20, 320, 90)
        }

        layoutView(root, 0, 0, 400, 300)
        layoutView(overlayText, 20, 30, 180, 70)
        layoutView(overlayTagged, 20, 110, 120, 160)
        root.overlay.add(overlayText)
        root.overlay.add(overlayTagged)
        root.overlay.add(overlayDrawable)

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(true).setMaskAllInputs(false).build(),
        )
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(20, 30, 180, 70),
            Rect(20, 110, 120, 160),
            Rect(250, 20, 320, 90),
        )
        overlayBitmap.recycle()
    }

    @Test
    fun `masks rendered TextView with active or fillAfter TranslateAnimation across enclosing clip bounds while keeping AlphaAnimation tight`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.WHITE)
        }
        val container = FrameLayout(context)
        val animatedText = TextView(context).apply {
            text = "ANIM_SECRET_77"
            setTextColor(Color.BLACK)
            textSize = 20f
        }
        container.addView(animatedText)
        root.addView(container)

        layoutView(root, 0, 0, 400, 200)
        layoutView(container, 10, 10, 380, 180)
        layoutView(animatedText, 10, 20, 140, 70)

        // Start a TranslateAnimation that shifts the rendered text right by +180px (well outside 20..150).
        val translateAnim = android.view.animation.TranslateAnimation(0f, 180f, 0f, 0f).apply {
            duration = 500L
            fillAfter = true
            initialize(animatedText.width, animatedText.height, container.width, container.height)
            startTime = 0L
        }
        animatedText.animation = translateAnim

        // Advance the animation to completion (still latched by fillAfter = true) and render onto a bitmap.
        val transform = android.view.animation.Transformation()
        translateAnim.getTransformation(1_000L, transform)
        assertThat(translateAnim.hasEnded()).isTrue()

        val bitmap = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val canvas = Canvas(bitmap)
        canvas.save()
        canvas.translate(container.left.toFloat(), container.top.toFloat())
        canvas.clipRect(0, 0, container.width, container.height)
        canvas.translate(animatedText.left.toFloat(), animatedText.top.toFloat())
        canvas.concat(transform.matrix)
        animatedText.draw(canvas)
        canvas.restore()

        // Sanity check: translated text genuinely painted outside un-animated layout bounds (20, 30, 150, 80).
        val unAnimatedRect = Rect(20, 30, 150, 80)
        var preMaskTranslatedPixels = 0
        for (y in 0 until 200) {
            for (x in 0 until 400) {
                if (!unAnimatedRect.contains(x, y) && bitmap.getPixel(x, y) != Color.WHITE) {
                    preMaskTranslatedPixels++
                }
            }
        }
        assertThat(preMaskTranslatedPixels).isGreaterThan(0)

        val masks = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        // Must expand to container clip bounds (10, 10, 380, 180) so translated pixels are fully masked.
        assertThat(masks).containsExactly(Rect(10, 10, 380, 180))

        val maskColor = 0xFF1F2329.toInt()
        BitmapMasker.applyMasks(bitmap, masks, 400, 200)
        var leakedPixels = 0
        for (y in 0 until 200) {
            for (x in 0 until 400) {
                val pixel = bitmap.getPixel(x, y)
                if (pixel != Color.WHITE && pixel != maskColor) {
                    leakedPixels++
                }
            }
        }
        assertThat(leakedPixels).isEqualTo(0)
        bitmap.recycle()

        // Pure AlphaAnimation never transforms geometry, so mask stays tight to layout bounds (20, 30, 150, 80).
        val alphaAnim = android.view.animation.AlphaAnimation(0.5f, 1f).apply {
            duration = 500L
            startTime = 0L
        }
        animatedText.animation = alphaAnim
        val alphaMasks = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        assertThat(alphaMasks).containsExactly(Rect(20, 30, 150, 80))
    }

    @Test
    fun `masks Switch and SwitchCompat-like textOn and textOff labels even when TextView text and hint are empty`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val labeledSwitch = android.widget.Switch(context).apply {
            text = ""
            hint = null
            showText = true
            textOn = "SECRET_ON"
            textOff = "SECRET_OFF"
        }
        val emptySwitch = android.widget.Switch(context).apply {
            text = ""
            hint = null
            textOn = ""
            textOff = ""
        }
        val customSwitchCompatLike = object : android.widget.CompoundButton(context) {
            @Suppress("unused")
            fun getTextOn(): CharSequence = "COMPAT_SECRET"

            @Suppress("unused")
            fun getTextOff(): CharSequence = ""
        }.apply {
            text = ""
            hint = null
        }
        root.addView(labeledSwitch)
        root.addView(emptySwitch)
        root.addView(customSwitchCompatLike)

        layoutView(root, 0, 0, 400, 300)
        layoutView(labeledSwitch, 10, 10, 180, 60)
        layoutView(emptySwitch, 10, 80, 180, 130)
        layoutView(customSwitchCompatLike, 10, 150, 180, 200)

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(10, 10, 180, 60),
            Rect(10, 150, 180, 200),
        )
    }

    @Test
    fun `masks rendered TextView retained during startViewTransition removal until endViewTransition`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.WHITE)
        }
        val secretText = TextView(context).apply {
            text = "TRANSITION_SECRET_88"
            setTextColor(Color.BLACK)
            textSize = 20f
        }
        root.addView(secretText)

        layoutView(root, 0, 0, 400, 200)
        layoutView(secretText, 20, 30, 280, 90)

        // Remove child while a view transition retains it for drawing (childCount == 0).
        root.startViewTransition(secretText)
        root.removeView(secretText)
        assertThat(root.childCount).isEqualTo(0)

        // Render root onto a bitmap and verify the transition-retained child actually drew pixels.
        val bitmap = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        root.draw(Canvas(bitmap))
        var preMaskNonWhite = 0
        for (y in 0 until 200) {
            for (x in 0 until 400) {
                if (bitmap.getPixel(x, y) != Color.WHITE) {
                    preMaskNonWhite++
                }
            }
        }
        assertThat(preMaskNonWhite).isGreaterThan(0)

        // ViewMaskCollector must still mask the transition-retained child.
        val masks = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        assertThat(masks).containsExactly(Rect(20, 30, 280, 90))

        val maskColor = 0xFF1F2329.toInt()
        BitmapMasker.applyMasks(bitmap, masks, 400, 200)
        var leakedPixels = 0
        for (y in 0 until 200) {
            for (x in 0 until 400) {
                val pixel = bitmap.getPixel(x, y)
                if (pixel != Color.WHITE && pixel != maskColor) {
                    leakedPixels++
                }
            }
        }
        assertThat(leakedPixels).isEqualTo(0)
        bitmap.recycle()

        // Once the transition ends, the removed child is no longer masked.
        root.endViewTransition(secretText)
        val postTransitionMasks = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        assertThat(postTransitionMasks).isEmpty()
    }

    @Test
    fun `masks unlabeled CheckBox and RadioButton with image-bearing buttonDrawable when maskAllImages is enabled`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val bitmapCheckBox = android.widget.CheckBox(context).apply {
            text = ""
            buttonDrawable = android.graphics.drawable.BitmapDrawable(context.resources, bmp)
        }
        val bitmapRadioButton = android.widget.RadioButton(context).apply {
            text = ""
            buttonDrawable = android.graphics.drawable.BitmapDrawable(context.resources, bmp)
        }
        val colorCheckBox = android.widget.CheckBox(context).apply {
            text = ""
            buttonDrawable = android.graphics.drawable.ColorDrawable(Color.GRAY)
        }
        root.addView(bitmapCheckBox)
        root.addView(bitmapRadioButton)
        root.addView(colorCheckBox)

        layoutView(root, 0, 0, 400, 300)
        layoutView(bitmapCheckBox, 10, 10, 70, 70)
        layoutView(bitmapRadioButton, 10, 90, 70, 150)
        layoutView(colorCheckBox, 10, 170, 70, 230)

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(false).setMaskAllImages(true).setMaskAllInputs(false).build(),
        )
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(10, 10, 70, 70),
            Rect(10, 90, 70, 150),
        )
        bmp.recycle()
    }

    @Test
    fun `masks rendered INVISIBLE or GONE TextView retained by active fade-out AlphaAnimation`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.WHITE)
        }
        val fadingHiddenText = TextView(context).apply {
            text = "FADE_OUT_SECRET_33"
            setTextColor(Color.BLACK)
            textSize = 20f
        }
        root.addView(fadingHiddenText)

        layoutView(root, 0, 0, 400, 200)
        layoutView(fadingHiddenText, 20, 30, 280, 90)

        // Start a fade-out AlphaAnimation and immediately hide the view (INVISIBLE) before the animation ends.
        val fadeOut = android.view.animation.AlphaAnimation(1f, 0f).apply {
            duration = 500L
            initialize(fadingHiddenText.width, fadingHiddenText.height, root.width, root.height)
            startTime = 0L
        }
        fadingHiddenText.animation = fadeOut
        fadingHiddenText.visibility = View.INVISIBLE

        // Mid-fade at t=100ms, ViewGroup still draws the INVISIBLE child with its active animation.
        val transform = android.view.animation.Transformation()
        assertThat(fadeOut.getTransformation(100L, transform)).isTrue()
        assertThat(fadeOut.hasEnded()).isFalse()

        val bitmap = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val canvas = Canvas(bitmap)
        canvas.save()
        canvas.translate(fadingHiddenText.left.toFloat(), fadingHiddenText.top.toFloat())
        fadingHiddenText.draw(canvas)
        canvas.restore()

        var preMaskNonWhite = 0
        for (y in 0 until 200) {
            for (x in 0 until 400) {
                if (bitmap.getPixel(x, y) != Color.WHITE) {
                    preMaskNonWhite++
                }
            }
        }
        assertThat(preMaskNonWhite).isGreaterThan(0)

        val masks = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        assertThat(masks).containsExactly(Rect(20, 30, 280, 90))

        val maskColor = 0xFF1F2329.toInt()
        BitmapMasker.applyMasks(bitmap, masks, 400, 200)
        var leakedPixels = 0
        for (y in 0 until 200) {
            for (x in 0 until 400) {
                val pixel = bitmap.getPixel(x, y)
                if (pixel != Color.WHITE && pixel != maskColor) {
                    leakedPixels++
                }
            }
        }
        assertThat(leakedPixels).isEqualTo(0)
        bitmap.recycle()

        // Once the fade-out animation ends (fillAfter=false), the hidden view is no longer masked.
        fadeOut.getTransformation(1_000L, transform)
        assertThat(fadeOut.hasEnded()).isTrue()
        assertThat(
            ViewMaskCollector.collect(
                root,
                ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
            ),
        ).isEmpty()
    }

    @Test
    fun `PasswordTransformationMethod stays masked inside UNMASK subtrees and with unmaskViewClasses`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        ElasticSessionReplay.unmaskView(root)

        val passwordEdit = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            setText("hunter2")
        }
        ElasticSessionReplay.unmaskView(passwordEdit)

        val passwordText = TextView(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            text = "pin-9876"
        }

        root.addView(passwordEdit)
        root.addView(passwordText)
        layoutView(root, 0, 0, 300, 200)
        layoutView(passwordEdit, 10, 10, 200, 60)
        layoutView(passwordText, 10, 80, 200, 130)

        val masks = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder()
                .setEnabled(true)
                .setMaskAllText(false)
                .setMaskAllImages(false)
                .setMaskAllInputs(false)
                .setUnmaskViewClasses(setOf(TextView::class.java))
                .build(),
        )
        assertThat(masks).containsExactlyInAnyOrder(
            Rect(10, 10, 200, 60),
            Rect(10, 80, 200, 130),
        )
    }

    @Test
    fun `invisible transition-retained child without legacy animation stays masked`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val fadingSecret = TextView(context).apply {
            text = "SECRET_DISAPPEARING"
            visibility = View.GONE
            alpha = 0.6f
        }
        root.addView(fadingSecret)
        layoutView(root, 0, 0, 300, 200)
        layoutView(fadingSecret, 20, 30, 220, 80)

        // Simulate LayoutTransition / startViewTransition retaining a GONE child without view.animation.
        root.startViewTransition(fadingSecret)
        root.removeView(fadingSecret)

        val masks = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        assertThat(masks).containsExactly(Rect(20, 30, 220, 80))

        // Also cover a GONE child still inside childCount while retained in mTransitioningViews.
        root.endViewTransition(fadingSecret)
        root.addView(fadingSecret)
        layoutView(fadingSecret, 20, 30, 220, 80)
        root.startViewTransition(fadingSecret)

        val stillAttachedMasks = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        assertThat(stillAttachedMasks).containsExactly(Rect(20, 30, 220, 80))
    }

    @Test
    fun `native TextView shadow painted outside layout bounds in unclipped parent has zero leaked pixels`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        val textView = TextView(context).apply {
            text = "PIN 9876"
            textSize = 20f
            setTextColor(Color.RED)
            setShadowLayer(6f, 70f, 55f, Color.BLUE)
        }
        root.addView(textView)
        layoutView(root, 0, 0, 400, 220)
        layoutView(textView, 10, 10, 140, 60)

        val bitmap = Bitmap.createBitmap(400, 220, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        root.draw(canvas)

        val layoutBox = Rect(10, 10, 140, 60)
        var shadowOutsidePixels = 0
        for (y in 0 until 220) {
            for (x in 0 until 400) {
                if (!layoutBox.contains(x, y) && bitmap.getPixel(x, y) != Color.WHITE) {
                    shadowOutsidePixels++
                }
            }
        }
        assertThat(shadowOutsidePixels).isGreaterThan(0)

        val masks = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).setMaskAllImages(false).setMaskAllInputs(false).build(),
        )
        val maskPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        for (rect in masks) {
            canvas.drawRect(rect, maskPaint)
        }

        var leakedPixels = 0
        for (y in 0 until 220) {
            for (x in 0 until 400) {
                if (bitmap.getPixel(x, y) != Color.WHITE) {
                    leakedPixels++
                }
            }
        }
        assertThat(leakedPixels).isEqualTo(0)
        bitmap.recycle()
    }

    @Test
    fun `ImageView with ScaleType MATRIX overflowing unclipped parent has zero leaked pixels`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        val imageBitmap = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.RED)
        }
        val imageView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.MATRIX
            setImageBitmap(imageBitmap)
            imageMatrix = Matrix().apply {
                setTranslate(90f, 70f)
            }
        }
        root.addView(imageView)
        layoutView(root, 0, 0, 300, 220)
        layoutView(imageView, 10, 10, 60, 50)

        val bitmap = Bitmap.createBitmap(300, 220, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        root.draw(canvas)

        val layoutBox = Rect(10, 10, 60, 50)
        var overflowingPixels = 0
        for (y in 0 until 220) {
            for (x in 0 until 300) {
                if (!layoutBox.contains(x, y) && bitmap.getPixel(x, y) != Color.WHITE) {
                    overflowingPixels++
                }
            }
        }
        assertThat(overflowingPixels).isGreaterThan(0)

        val masks = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(false).setMaskAllImages(true).setMaskAllInputs(false).build(),
        )
        val maskPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        for (rect in masks) {
            canvas.drawRect(rect, maskPaint)
        }

        var leakedPixels = 0
        for (y in 0 until 220) {
            for (x in 0 until 300) {
                if (bitmap.getPixel(x, y) != Color.WHITE) {
                    leakedPixels++
                }
            }
        }
        assertThat(leakedPixels).isEqualTo(0)
        bitmap.recycle()
        imageBitmap.recycle()
    }

    @Test
    fun `blocked ViewOverlay hidden API fields never lazily allocate overlay or emit full-screen blackout`() {
        val context = RuntimeEnvironment.getApplication()
        val untouchedRoot = FrameLayout(context)
        layoutView(untouchedRoot, 0, 0, 300, 200)

        // When mOverlay is blocked, readViewOverlay returns null without calling public view.overlay
        // (which would lazily allocate an empty ViewOverlay on every walked view).
        assertThat(ViewMaskCollector.readViewOverlay(untouchedRoot, field = null)).isNull()
        assertThat(ViewMaskCollector.readViewOverlay(untouchedRoot)).isNull()

        // When a view has an empty or ripple overlay and mOverlayViewGroup is blocked on API 28+,
        // walkViewOverlay must not emit a full-screen Rect(clipRect) blackout.
        val rootWithOverlay = FrameLayout(context)
        val overlaySecret = TextView(context).apply { text = "OVERLAY_SECRET" }
        layoutView(rootWithOverlay, 0, 0, 300, 200)
        layoutView(overlaySecret, 15, 25, 180, 75)
        val overlay = rootWithOverlay.overlay
        overlay.add(overlaySecret)
        val clipRect = Rect(0, 0, 300, 200)
        val config = ReplayConfiguration.builder().setEnabled(true).build()

        val blockedGroupRects = mutableListOf<Rect>()
        ViewMaskCollector.walkViewOverlay(
            overlay = overlay,
            viewMatrix = Matrix(),
            clipRect = clipRect,
            rootOriginX = 0,
            rootOriginY = 0,
            config = config,
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            hasActiveLegacyTransform = false,
            out = blockedGroupRects,
            overlayViewGroupFieldOverride = null,
        )
        assertThat(blockedGroupRects).isEmpty()

        // When mOverlayViewGroup succeeds but mDrawables is blocked, do not black out clipRect,
        // while still masking child Views added to ViewGroupOverlay via public ViewGroup APIs.
        val blockedDrawablesRects = mutableListOf<Rect>()
        ViewMaskCollector.walkViewOverlay(
            overlay = overlay,
            viewMatrix = Matrix(),
            clipRect = clipRect,
            rootOriginX = 0,
            rootOriginY = 0,
            config = config,
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            hasActiveLegacyTransform = false,
            out = blockedDrawablesRects,
            overlayDrawablesFieldOverride = null,
        )
        assertThat(blockedDrawablesRects).containsExactly(Rect(15, 25, 180, 75))
    }

    @Test
    fun `explicit MASK tag masks non-image overlay drawables even when maskAllImages is false`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)
        val maskedView = View(context)
        root.addView(maskedView)
        ElasticSessionReplay.maskView(maskedView)
        layoutView(root, 0, 0, 300, 200)
        layoutView(maskedView, 20, 20, 100, 80)

        // Overlay drawable extending past maskedView's own layout bounds (non-image ColorDrawable).
        val badgeDrawable = ColorDrawable(Color.RED).apply { setBounds(60, 0, 160, 90) }
        maskedView.overlay.add(badgeDrawable)

        val config = ReplayConfiguration.builder()
            .setEnabled(true)
            .setMaskAllImages(false)
            .setMaskAllText(false)
            .build()

        val rects = ViewMaskCollector.collect(root, config)
        // Own bounds (20,20,100,80) plus overlay drawable translated by view origin (80,20,180,110).
        assertThat(rects).contains(Rect(20, 20, 100, 80))
        assertThat(rects).contains(Rect(80, 20, 180, 110))
    }

    @Test
    fun `programmatic keyed mask tag preserves untyped view tag, supports XML android tag fallback, and overrides XML tag`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)

        val xmlMasked = View(context).apply { tag = ElasticSessionReplay.MASK_VIEW_TAG }
        val xmlMaskedThenProgrammaticallyUnmasked = TextView(context).apply {
            text = "Visible override"
            tag = ElasticSessionReplay.MASK_VIEW_TAG
            ElasticSessionReplay.unmaskView(this)
        }
        val appTaggedAndMasked = View(context).apply {
            tag = "app-custom-holder"
            ElasticSessionReplay.maskView(this)
        }

        root.addView(xmlMasked)
        root.addView(xmlMaskedThenProgrammaticallyUnmasked)
        root.addView(appTaggedAndMasked)
        layoutView(root, 0, 0, 400, 300)
        layoutView(xmlMasked, 10, 10, 100, 60)
        layoutView(xmlMaskedThenProgrammaticallyUnmasked, 10, 70, 200, 120)
        layoutView(appTaggedAndMasked, 10, 130, 150, 180)

        assertThat(appTaggedAndMasked.tag).isEqualTo("app-custom-holder")
        assertThat(xmlMaskedThenProgrammaticallyUnmasked.tag).isEqualTo(ElasticSessionReplay.MASK_VIEW_TAG)

        val rects = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).build(),
        )
        assertThat(rects).containsExactlyInAnyOrder(
            Rect(10, 10, 100, 60),
            Rect(10, 130, 150, 180),
        )
    }

    @Test
    fun `ComposeMaskCollector skips GetTextLayoutResult fast path for clipped text without shadow and still inspects visible overflow or shadow`() {
        class FakeTextStringSimpleElement(
            @JvmField val overflow: Int,
            @JvmField val style: TextStyle,
        ) : androidx.compose.ui.Modifier.Element

        class FakeModifierInfo(val modifier: Any)

        var clippedLayoutCalls = 0
        val clippedNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 10f, 160f, 50f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(AnnotatedString("Normal clipped text")))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) {
                        clippedLayoutCalls++
                        false
                    },
                )
            },
            modifiers = listOf(FakeModifierInfo(FakeTextStringSimpleElement(overflow = 1, style = TextStyle.Default))),
        )

        var visibleOverflowLayoutCalls = 0
        val visibleOverflowNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 70f, 160f, 110f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(AnnotatedString("Visible overflow text")))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) {
                        visibleOverflowLayoutCalls++
                        false
                    },
                )
            },
            modifiers = listOf(
                FakeModifierInfo(
                    FakeTextStringSimpleElement(
                        overflow = ComposeMaskCollector.TEXT_OVERFLOW_VISIBLE_VALUE,
                        style = TextStyle.Default,
                    ),
                ),
            ),
        )

        var shadowedLayoutCalls = 0
        val shadowedNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 130f, 160f, 170f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Text, listOf(AnnotatedString("Shadowed text")))
                set(
                    SemanticsActions.GetTextLayoutResult,
                    AccessibilityAction(null) {
                        shadowedLayoutCalls++
                        false
                    },
                )
            },
            modifiers = listOf(
                FakeModifierInfo(
                    FakeTextStringSimpleElement(
                        overflow = 1,
                        style = TextStyle(shadow = Shadow(color = ComposeColor.Black, offset = Offset(4f, 4f), blurRadius = 2f)),
                    ),
                ),
            ),
        )

        val clipRect = Rect(0, 0, 300, 300)
        val config = ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).build()

        val clippedOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = clippedNode,
            clipRect = clipRect,
            rootOriginX = 0,
            rootOriginY = 0,
            config = config,
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = clippedOut,
        )
        assertThat(clippedLayoutCalls).isEqualTo(0)
        assertThat(clippedOut).containsExactly(Rect(10, 10, 160, 50))

        val visibleOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = visibleOverflowNode,
            clipRect = clipRect,
            rootOriginX = 0,
            rootOriginY = 0,
            config = config,
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = visibleOut,
        )
        assertThat(visibleOverflowLayoutCalls).isEqualTo(1)
        assertThat(visibleOut).containsExactly(clipRect)

        val shadowOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = shadowedNode,
            clipRect = clipRect,
            rootOriginX = 0,
            rootOriginY = 0,
            config = config,
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = shadowOut,
        )
        assertThat(shadowedLayoutCalls).isEqualTo(1)
        assertThat(shadowOut).containsExactly(clipRect)
    }

    @Test
    fun `consumer-rules keeps CompoundButton and TextInputLayout getters for minified releases`() {
        val rulesFile = java.io.File("consumer-rules.pro").takeIf { it.exists() }
            ?: java.io.File("instrumentation/replay/library/consumer-rules.pro")
        val content = rulesFile.readText()
        assertThat(content).contains("extends android.widget.CompoundButton")
        assertThat(content).contains("getTextOn()")
        assertThat(content).contains("getTextOff()")
        assertThat(content).contains("com.google.android.material.textfield.TextInputLayout")
        assertThat(content).contains("isHintEnabled()")
        assertThat(content).contains("getHint()")
        assertThat(content).contains("getEditText()")
    }

    @Test
    fun `ComposeMaskCollector masks Role Image and ContentDescription via public Semantics without private modifiers`() {
        val imageRoleNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 10f, 90f, 90f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.Role, Role.Image)
                set(SemanticsProperties.ContentDescription, listOf("User avatar"))
            },
        )
        val contentDescNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 110f, 220f, 150f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.ContentDescription, listOf("Account balance $4,200"))
            },
        )
        val blankDescNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 160f, 220f, 190f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.ContentDescription, listOf("   "))
            },
        )
        val unmaskedDescNode = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(10f, 200f, 220f, 240f),
            semantics = SemanticsConfiguration().apply {
                set(SemanticsProperties.TestTag, ElasticSessionReplay.UNMASK_VIEW_TAG)
                set(SemanticsProperties.ContentDescription, listOf("Public status"))
            },
        )
        val root = FakeComposeNode(
            bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 300f, 300f),
            semantics = SemanticsConfiguration(),
            children = listOf(imageRoleNode, contentDescNode, blankDescNode, unmaskedDescNode),
        )
        val clip = Rect(0, 0, 300, 300)

        // Images-only config masks Role.Image and non-image ContentDescription via Semantics alone.
        val imagesOnlyOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = root,
            clipRect = clip,
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder()
                .setMaskAllText(false)
                .setMaskAllInputs(false)
                .setMaskAllImages(true)
                .build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = imagesOnlyOut,
        )
        assertThat(imagesOnlyOut).containsExactlyInAnyOrder(
            Rect(10, 10, 90, 90),
            Rect(10, 110, 220, 150),
        )

        // Text-only config does NOT misclassify Role.Image (even with ContentDescription) as text,
        // while still masking non-image ContentDescription nodes.
        val textOnlyOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = root,
            clipRect = clip,
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder()
                .setMaskAllText(true)
                .setMaskAllInputs(false)
                .setMaskAllImages(false)
                .build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = textOnlyOut,
        )
        assertThat(textOnlyOut).containsExactly(Rect(10, 110, 220, 150))

        // Disabling both maskAllText and maskAllImages unmasks both Semantics nodes.
        val noneOut = mutableListOf<Rect>()
        ComposeMaskCollector.walkNode(
            node = root,
            clipRect = clip,
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder()
                .setMaskAllText(false)
                .setMaskAllInputs(false)
                .setMaskAllImages(false)
                .build(),
            inheritedTag = ViewMaskCollector.TagOverride.NONE,
            out = noneOut,
        )
        assertThat(noneOut).isEmpty()
    }

    @Test
    fun `ComposeMaskCollector fails closed to full AndroidComposeView bounds on reflection errors even inside UNMASK`() {
        val context = RuntimeEnvironment.getApplication()
        val bounds = Rect(12, 24, 312, 424)

        val throwingRootView = object : View(context) {
            @Suppress("unused")
            fun getRoot(): Any {
                throw IllegalStateException("Compose internals changed")
            }
        }
        val nullRootView = object : View(context) {
            @Suppress("unused")
            fun getRoot(): Any? = null
        }

        val throwingOut = mutableListOf<Rect>()
        ComposeMaskCollector.collect(
            composeView = throwingRootView,
            composeBoundsInRoot = bounds,
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder()
                .setMaskAllText(false)
                .setMaskAllImages(false)
                .setMaskAllInputs(false)
                .build(),
            out = throwingOut,
            initialTag = ViewMaskCollector.TagOverride.UNMASK,
        )
        assertThat(throwingOut).containsExactly(bounds)

        val nullOut = mutableListOf<Rect>()
        ComposeMaskCollector.collect(
            composeView = nullRootView,
            composeBoundsInRoot = bounds,
            rootOriginX = 0,
            rootOriginY = 0,
            config = ReplayConfiguration.builder().build(),
            out = nullOut,
            initialTag = ViewMaskCollector.TagOverride.UNMASK,
        )
        assertThat(nullOut).containsExactly(bounds)

        // AbstractComposeView hosting an unrecognized child (e.g. renamed AndroidComposeView)
        // must also fail closed to the ComposeView bounds.
        val root = FrameLayout(context)
        val futureComposeHost = object : androidx.compose.ui.platform.AbstractComposeView(context) {
            @androidx.compose.runtime.Composable
            override fun Content() = Unit

            fun attachRenamedChild(child: View) {
                val field = androidx.compose.ui.platform.AbstractComposeView::class.java
                    .getDeclaredField("creatingComposition")
                    .apply { isAccessible = true }
                field.setBoolean(this, true)
                try {
                    super.addView(child, LayoutParams(200, 120))
                } finally {
                    field.setBoolean(this, false)
                }
            }
        }
        val unknownRoot = View(context)
        futureComposeHost.attachRenamedChild(unknownRoot)
        root.addView(futureComposeHost)
        root.layout(0, 0, 300, 200)
        futureComposeHost.layout(20, 30, 220, 150)
        unknownRoot.layout(0, 0, 200, 120)

        val hostMasks = ViewMaskCollector.collect(root, ReplayConfiguration.builder().build())
        assertThat(hostMasks).contains(Rect(20, 30, 220, 150))
    }

    @Test
    fun `ViewMaskCollector masks Material TextInputLayout collapsed floating hint without leaking sliver or over-masking siblings`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)

        // Unrelated sibling positioned directly above TextInputLayout.
        val siblingAbove = View(context).apply {
            setBackgroundColor(Color.GREEN)
        }
        val til = com.google.android.material.textfield.TextInputLayout(context).apply {
            setHint("Email")
            setHintEnabled(true)
        }
        val editText = EditText(context).apply {
            setText("demo@demo.com")
            setPadding(16, 20, 16, 16)
        }
        til.attachEditText(editText, labelMarginTopPx = 14)

        root.addView(siblingAbove)
        root.addView(til)

        layoutView(root, 0, 0, 400, 300)
        layoutView(siblingAbove, 20, 20, 360, 70)
        layoutView(til, 20, 80, 360, 180)
        val inputFrame = til.getChildAt(0) as FrameLayout
        layoutView(inputFrame, 0, 14, 340, 94)
        layoutView(editText, 0, 0, 340, 80)

        val bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        root.draw(canvas)

        // Confirm the collapsed floating hint actually painted red pixels above EditText's top (y = 80..94).
        var sliverPixelsBefore = 0
        for (y in 80 until 94) {
            for (x in 20 until 360) {
                if (bitmap.getPixel(x, y) == Color.RED) {
                    sliverPixelsBefore++
                }
            }
        }
        assertThat(sliverPixelsBefore).isGreaterThan(0)

        val masks = ViewMaskCollector.collect(root, ReplayConfiguration.builder().build())
        // Floating hint band covers top of TextInputLayout [20, 80, 360, 114] (14px margin + 20px EditText paddingTop)
        // and does not intersect siblingAbove [20, 20, 360, 70].
        assertThat(masks).contains(Rect(20, 80, 360, 114))
        assertThat(masks).noneMatch { Rect.intersects(it, Rect(20, 20, 360, 70)) }

        val maskPaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        for (rect in masks) {
            canvas.drawRect(rect, maskPaint)
        }

        // Zero red floating-hint sliver pixels remain anywhere in TextInputLayout,
        // and siblingAbove remains completely untouched (green).
        var leakedHintPixels = 0
        for (y in 80 until 180) {
            for (x in 20 until 360) {
                if (bitmap.getPixel(x, y) == Color.RED) {
                    leakedHintPixels++
                }
            }
        }
        assertThat(leakedHintPixels).isEqualTo(0)
        assertThat(bitmap.getPixel(100, 45)).isEqualTo(Color.GREEN)

        // No extra floating-hint mask when maskAllText=false, hintEnabled=false, hint is blank, or UNMASKed.
        val noTextMasks = ViewMaskCollector.collect(
            root,
            ReplayConfiguration.builder().setMaskAllText(false).setMaskAllInputs(true).build(),
        )
        assertThat(noTextMasks).doesNotContain(Rect(20, 80, 360, 114))

        til.setHintEnabled(false)
        assertThat(ViewMaskCollector.collect(root, ReplayConfiguration.builder().build()))
            .doesNotContain(Rect(20, 80, 360, 114))

        til.setHintEnabled(true)
        til.setHint("   ")
        assertThat(ViewMaskCollector.collect(root, ReplayConfiguration.builder().build()))
            .doesNotContain(Rect(20, 80, 360, 114))

        // UNMASK on TextInputLayout skips the hint label while still protecting a password EditText child.
        til.setHint("Password")
        editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        ElasticSessionReplay.unmaskView(til)
        val unmaskedTilMasks = ViewMaskCollector.collect(root, ReplayConfiguration.builder().build())
        assertThat(unmaskedTilMasks).doesNotContain(Rect(20, 80, 360, 114))
        assertThat(unmaskedTilMasks).contains(Rect(20, 94, 360, 174))
    }

    @Test
    fun `nested container with clipChildren true inside unclipped root masks password painted outside container`() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        val nestedContainer = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = false
        }
        val passwordChild = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText("SECRET-9876")
            textSize = 22f
            setTextColor(Color.RED)
            background = null
        }
        nestedContainer.addView(passwordChild)
        root.addView(nestedContainer)

        layoutView(root, 0, 0, 400, 120)
        layoutView(nestedContainer, 10, 10, 110, 90)
        // Positioned entirely outside nestedContainer's [10, 10, 110, 90] bounds -> [140, 10, 360, 90] in root.
        layoutView(passwordChild, 130, 0, 350, 80)

        val bitmap = Bitmap.createBitmap(400, 120, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        root.draw(canvas)

        val containerRect = Rect(10, 10, 110, 90)
        var drawnOutsideContainer = 0
        for (y in 0 until 120) {
            for (x in 0 until 400) {
                if (!containerRect.contains(x, y) && bitmap.getPixel(x, y) != Color.WHITE) {
                    drawnOutsideContainer++
                }
            }
        }
        assertThat(drawnOutsideContainer).isGreaterThan(0)

        val config = ReplayConfiguration.builder()
            .setEnabled(true)
            .setMaskAllText(false)
            .setMaskAllInputs(false)
            .setMaskAllImages(false)
            .build()
        val masks = ViewMaskCollector.collect(root, config)
        assertThat(masks).containsExactly(Rect(140, 10, 360, 90))

        val maskPaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        for (rect in masks) {
            canvas.drawRect(rect, maskPaint)
        }

        var leakedPixels = 0
        for (y in 0 until 120) {
            for (x in 0 until 400) {
                val px = bitmap.getPixel(x, y)
                if (px != Color.WHITE && px != Color.BLACK) {
                    leakedPixels++
                }
            }
        }
        assertThat(leakedPixels).isEqualTo(0)

        // When root clips its children, Android clips nestedContainer to its own bounds and nothing renders outside.
        root.clipChildren = true
        val clippedBitmap = Bitmap.createBitmap(400, 120, Bitmap.Config.ARGB_8888)
        val clippedCanvas = Canvas(clippedBitmap)
        clippedCanvas.drawColor(Color.WHITE)
        root.draw(clippedCanvas)
        var clippedOutsidePixels = 0
        for (y in 0 until 120) {
            for (x in 0 until 400) {
                if (!containerRect.contains(x, y) && clippedBitmap.getPixel(x, y) != Color.WHITE) {
                    clippedOutsidePixels++
                }
            }
        }
        assertThat(clippedOutsidePixels).isEqualTo(0)
        assertThat(ViewMaskCollector.collect(root, config)).isEmpty()
    }

    private fun layoutView(view: View, left: Int, top: Int, right: Int, bottom: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(right - left, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(bottom - top, View.MeasureSpec.EXACTLY),
        )
        view.layout(left, top, right, bottom)
    }
}
