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
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.view.View
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.IntSize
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

        val rects = ViewMaskCollector.collect(root, ReplayConfiguration(enabled = true))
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

        val config = ReplayConfiguration(
            enabled = true,
            maskAllText = false,
            maskAllImages = false,
            maskAllInputs = false,
        )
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
        val inputsMaskedConfig = ReplayConfiguration(
            enabled = true,
            maskAllText = false,
            maskAllImages = false,
            maskAllInputs = true,
        )
        assertThat(ViewMaskCollector.collect(root, inputsMaskedConfig)).containsExactlyInAnyOrder(
            Rect(10, 60, 300, 120),
            Rect(10, 130, 300, 190),
        )

        // maskAllText=false, maskAllInputs=false -> only password stays masked.
        val inputsUnmaskedConfig = inputsMaskedConfig.copy(maskAllInputs = false)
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
            config = ReplayConfiguration(enabled = true),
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

        val rects = ViewMaskCollector.collect(root, ReplayConfiguration(enabled = true, maskAllText = true))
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
            config = ReplayConfiguration(enabled = true, maskAllText = true),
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
    ) {
        @Suppress("unused")
        fun getSemanticsConfiguration(): SemanticsConfiguration = semantics

        @Suppress("unused")
        fun getChildrenInfo(): List<FakeComposeNode> = children

        @Suppress("unused")
        fun getCoordinates(): LayoutCoordinates = FakeLayoutCoordinates(bounds)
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

        assertThat(bitmap.getPixel(25, 25)).isNotEqualTo(Color.WHITE)
        assertThat(bitmap.getPixel(75, 75)).isEqualTo(Color.WHITE)
        bitmap.recycle()

        val secure = BitmapMasker.createSecurePlaceholder(32, 32)
        assertThat(secure.getPixel(16, 16)).isEqualTo(Color.BLACK)
        secure.recycle()
    }

    private fun layoutView(view: View, left: Int, top: Int, right: Int, bottom: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(right - left, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(bottom - top, View.MeasureSpec.EXACTLY),
        )
        view.layout(left, top, right, bottom)
    }
}
