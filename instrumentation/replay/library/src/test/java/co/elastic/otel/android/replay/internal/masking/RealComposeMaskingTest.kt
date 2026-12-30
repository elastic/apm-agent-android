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
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composer
import androidx.compose.runtime.collection.MutableVector
import androidx.compose.runtime.internal.composableLambdaInstance
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.ModifierInfo
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.fragment.app.FragmentActivity
import co.elastic.otel.android.replay.ElasticSessionReplay
import co.elastic.otel.android.replay.ReplayConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RealComposeMaskingTest {

    @Test
    fun `visible overflow plain String text inside 70dp Box masks overflow tightly without full blackout`() {
        val secret = "OVERFLOW-SECRET 4111-1111-2222-3333 CVV 987"
        val result = renderAndMaskCompose(widthPx = 600, heightPx = 200) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBox(modifier = Modifier.width(70.dp), composer = outer) { inner, _ ->
                    composeBasicText(
                        text = secret,
                        style = TextStyle(
                            color = androidx.compose.ui.graphics.Color.Red,
                            fontSize = 16.sp,
                        ),
                        overflow = TextOverflow.Visible,
                        softWrap = false,
                        composer = inner,
                    )
                }
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(result.paintedPixelsOutsideBox(Rect(0, 0, 70, 200))).isGreaterThan(0)
        assertThat(result.masks).isNotEmpty()
        assertThat(result.masks).doesNotContain(result.composeBounds)
        assertThat(result.masks.maxOf { it.bottom }).isLessThan(100)
        assertThat(result.leakedPixelsAfterMask).isEqualTo(0)
    }

    @Test
    fun `visible overflow plain String text in tall fillMaxHeight Box masks overflow tightly without full blackout`() {
        val secret = "OVERFLOW-SECRET 4111-1111-2222-3333 CVV 987"
        val result = renderAndMaskCompose(widthPx = 600, heightPx = 260) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBox(
                    modifier = Modifier
                        .padding(top = 80.dp)
                        .size(70.dp, 120.dp),
                    composer = outer,
                ) { inner, _ ->
                    composeBasicText(
                        text = secret,
                        modifier = Modifier.fillMaxHeight(),
                        style = TextStyle(
                            color = androidx.compose.ui.graphics.Color.Red,
                            fontSize = 16.sp,
                        ),
                        overflow = TextOverflow.Visible,
                        softWrap = false,
                        composer = inner,
                    )
                }
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(result.paintedPixelsOutsideBox(Rect(0, 80, 70, 200))).isGreaterThan(0)
        assertThat(result.masks).isNotEmpty()
        assertThat(result.masks).doesNotContain(result.composeBounds)
        assertThat(result.masks.minOf { it.top }).isGreaterThanOrEqualTo(80)
        assertThat(result.leakedPixelsAfterMask).isEqualTo(0)
    }

    @Test
    fun `visible overflow AnnotatedString text inside 70dp Box masks overflow tightly without full blackout`() {
        val secret = AnnotatedString("OVERFLOW-SECRET 4111-1111-2222-3333 CVV 987")
        val result = renderAndMaskCompose(widthPx = 600, heightPx = 200) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBox(modifier = Modifier.width(70.dp), composer = outer) { inner, _ ->
                    composeBasicAnnotatedText(
                        text = secret,
                        style = TextStyle(
                            color = androidx.compose.ui.graphics.Color.Red,
                            fontSize = 16.sp,
                        ),
                        overflow = TextOverflow.Visible,
                        softWrap = false,
                        composer = inner,
                    )
                }
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(result.paintedPixelsOutsideBox(Rect(0, 0, 70, 200))).isGreaterThan(0)
        assertThat(result.masks).isNotEmpty()
        assertThat(result.masks).doesNotContain(result.composeBounds)
        assertThat(result.masks.maxOf { it.bottom }).isLessThan(100)
        assertThat(result.leakedPixelsAfterMask).isEqualTo(0)
    }

    @Test
    fun `vertical visible overflow text masks all overflowing lines via vertical strip without full blackout`() {
        val result = renderAndMaskCompose(widthPx = 400, heightPx = 200) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBox(modifier = Modifier.size(200.dp, 12.dp), composer = outer) { inner, _ ->
                    composeBasicText(
                        text = "LINE1\nLINE2\nSECRET_CVV_987",
                        style = TextStyle(
                            color = androidx.compose.ui.graphics.Color.Red,
                            fontSize = 16.sp,
                        ),
                        overflow = TextOverflow.Visible,
                        softWrap = true,
                        composer = inner,
                    )
                }
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(result.paintedPixelsOutsideBox(Rect(0, 0, 200, 12))).isGreaterThan(0)
        assertThat(result.masks).isNotEmpty()
        assertThat(result.masks).doesNotContain(result.composeBounds)
        assertThat(result.masks.maxOf { it.right }).isLessThanOrEqualTo(200)
        assertThat(result.leakedPixelsAfterMask).isEqualTo(0)
    }

    @Test
    fun `softWrap true oversized single glyph in narrow visible-overflow box masks overflow without full blackout`() {
        val result = renderAndMaskCompose(widthPx = 300, heightPx = 200) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBox(modifier = Modifier.width(1.dp), composer = outer) { inner, _ ->
                    composeBasicText(
                        text = "W",
                        style = TextStyle(
                            color = androidx.compose.ui.graphics.Color.Red,
                            fontSize = 40.sp,
                        ),
                        overflow = TextOverflow.Visible,
                        softWrap = true,
                        composer = inner,
                    )
                }
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(result.paintedPixelsOutsideBox(Rect(0, 0, 1, 200))).isGreaterThan(0)
        assertThat(result.masks).isNotEmpty()
        assertThat(result.masks).doesNotContain(result.composeBounds)
        assertThat(result.masks.maxOf { it.bottom }).isLessThan(120)
        assertThat(result.leakedPixelsAfterMask).isEqualTo(0)
    }

    @Test
    fun `softWrap true wrapping visible-overflow text in fixed-width column stays horizontally tight`() {
        val result = renderAndMaskCompose(widthPx = 400, heightPx = 200) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBox(modifier = Modifier.width(120.dp), composer = outer) { inner, _ ->
                    composeBasicText(
                        text = "Hello world wraps cleanly across multiple lines",
                        modifier = Modifier.width(120.dp),
                        style = TextStyle(
                            color = androidx.compose.ui.graphics.Color.Red,
                            fontSize = 16.sp,
                        ),
                        overflow = TextOverflow.Visible,
                        softWrap = true,
                        composer = inner,
                    )
                }
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(result.masks).isNotEmpty()
        assertThat(result.masks).doesNotContain(result.composeBounds)
        assertThat(result.masks.maxOf { it.right }).isLessThanOrEqualTo(120)
        assertThat(result.leakedPixelsAfterMask).isEqualTo(0)
    }

    @Test
    fun `short fitting visible overflow text stays tightly masked without full clipRect blackout`() {
        val result = renderAndMaskCompose(widthPx = 600, heightPx = 200) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBox(modifier = Modifier.width(200.dp), composer = outer) { inner, _ ->
                    composeBasicText(
                        text = "OK",
                        style = TextStyle(
                            color = androidx.compose.ui.graphics.Color.Red,
                            fontSize = 16.sp,
                        ),
                        overflow = TextOverflow.Visible,
                        softWrap = false,
                        composer = inner,
                    )
                }
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(result.masks).isNotEmpty()
        assertThat(result.masks).doesNotContain(result.composeBounds)
        assertThat(result.leakedPixelsAfterMask).isEqualTo(0)
    }

    @Test
    fun `plain String text with TextStyle shadow expands mask over rendered shadow with zero leaked pixels`() {
        val result = renderAndMaskCompose(widthPx = 400, heightPx = 200) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBasicText(
                    text = "SHADOW_SECRET_4242",
                    style = TextStyle(
                        color = androidx.compose.ui.graphics.Color.Red,
                        fontSize = 16.sp,
                        shadow = Shadow(
                            color = androidx.compose.ui.graphics.Color.Blue,
                            offset = Offset(40f, 30f),
                            blurRadius = 6f,
                        ),
                    ),
                    overflow = TextOverflow.Clip,
                    softWrap = true,
                    composer = outer,
                )
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        // Shadow offset (40, 30) paints well below the single-line text height (~20px).
        assertThat(result.paintedPixelsOutsideBox(Rect(0, 0, 400, 25))).isGreaterThan(0)
        assertThat(result.masks).isNotEmpty()
        assertThat(result.masks).doesNotContain(result.composeBounds)
        assertThat(result.leakedPixelsAfterMask).isEqualTo(0)
    }

    @Test
    fun `Compose reflection contract matches real Compose classes, fields, methods, and TextOverflow constant`() {
        // 1. TextOverflow.Visible constant matches ComposeMaskCollector.TEXT_OVERFLOW_VISIBLE_VALUE.
        val valueField = TextOverflow::class.java.getDeclaredField("value").apply { isAccessible = true }
        assertThat(valueField.getInt(TextOverflow.Visible))
            .isEqualTo(ComposeMaskCollector.TEXT_OVERFLOW_VISIBLE_VALUE)
        assertThat(valueField.getInt(TextOverflow.Clip))
            .isNotEqualTo(ComposeMaskCollector.TEXT_OVERFLOW_VISIBLE_VALUE)
        assertThat(valueField.getInt(TextOverflow.Ellipsis))
            .isNotEqualTo(ComposeMaskCollector.TEXT_OVERFLOW_VISIBLE_VALUE)

        // 2. AndroidComposeView & LayoutNode reflection hooks exist with expected return types.
        val acvClass = Class.forName(ComposeMaskCollector.ANDROID_COMPOSE_VIEW_CLASS)
        val getRoot = acvClass.getMethod("getRoot")
        val layoutNodeClass = Class.forName("androidx.compose.ui.node.LayoutNode")
        assertThat(getRoot.returnType).isEqualTo(layoutNodeClass)
        assertThat(LayoutInfo::class.java.isAssignableFrom(layoutNodeClass)).isTrue()
        assertThat(layoutNodeClass.getMethod("isTransparent").returnType)
            .isEqualTo(Boolean::class.javaPrimitiveType)
        assertThat(layoutNodeClass.getMethod("getSemanticsConfiguration").returnType)
            .isEqualTo(SemanticsConfiguration::class.java)
        assertThat(List::class.java.isAssignableFrom(layoutNodeClass.getMethod("getChildrenInfo").returnType))
            .isTrue()
        assertThat(layoutNodeClass.getMethod("getZSortedChildren").returnType)
            .isEqualTo(MutableVector::class.java)
        assertThat(List::class.java.isAssignableFrom(MutableVector::class.java.getMethod("asMutableList").returnType))
            .isTrue()
        assertThat(ModifierInfo::class.java.getMethod("getModifier").returnType)
            .isEqualTo(Modifier::class.java)

        // 3. PainterElement & all three Compose text modifier elements exist with expected fields.
        assertThat(Class.forName("androidx.compose.ui.draw.PainterElement")).isNotNull()

        val simpleClass = Class.forName("androidx.compose.foundation.text.modifiers.TextStringSimpleElement")
        val annotatedClass = Class.forName("androidx.compose.foundation.text.modifiers.TextAnnotatedStringElement")
        val selectableClass =
            Class.forName("androidx.compose.foundation.text.modifiers.SelectableTextAnnotatedStringElement")

        for (cls in listOf(simpleClass, annotatedClass, selectableClass)) {
            assertThat(cls.getDeclaredField("overflow").type)
                .describedAs("${cls.simpleName}.overflow")
                .isEqualTo(Int::class.javaPrimitiveType)
            assertThat(cls.getDeclaredField("style").type)
                .describedAs("${cls.simpleName}.style")
                .isEqualTo(TextStyle::class.java)
        }
        for (cls in listOf(annotatedClass, selectableClass)) {
            assertThat(cls.getDeclaredField("text").type)
                .describedAs("${cls.simpleName}.text")
                .isEqualTo(AnnotatedString::class.java)
        }

        // 4. Exercise ComposeMaskCollector's reflective helpers directly on real modifier instances
        // so any field rename fails loudly (assertFalse catches fail-closed true fallback).
        val clipSimple = collectTextModifiers { composer, _ ->
            composeBasicText(text = "plain", overflow = TextOverflow.Clip, composer = composer)
        }.single()
        assertThat(ComposeMaskCollector.isTextModifierOverflowVisible(clipSimple)).isFalse()
        assertThat(ComposeMaskCollector.hasTextModifierPaintOutsetOrUnreadable(clipSimple, isAnnotated = false))
            .isFalse()

        val visibleSimple = collectTextModifiers { composer, _ ->
            composeBasicText(text = "visible", overflow = TextOverflow.Visible, composer = composer)
        }.single()
        assertThat(ComposeMaskCollector.isTextModifierOverflowVisible(visibleSimple)).isTrue()

        val shadowedSimple = collectTextModifiers { composer, _ ->
            composeBasicText(
                text = "shadow",
                style = TextStyle(shadow = Shadow(color = androidx.compose.ui.graphics.Color.Black, offset = Offset(4f, 4f))),
                composer = composer,
            )
        }.single()
        assertThat(ComposeMaskCollector.hasTextModifierPaintOutsetOrUnreadable(shadowedSimple, isAnnotated = false))
            .isTrue()

        val strokedSimple = collectTextModifiers { composer, _ ->
            composeBasicText(
                text = "stroke",
                style = TextStyle(drawStyle = Stroke(width = 20f)),
                composer = composer,
            )
        }.single()
        assertThat(ComposeMaskCollector.hasTextModifierPaintOutsetOrUnreadable(strokedSimple, isAnnotated = false))
            .isTrue()

        val plainAnnotated = collectTextModifiers { composer, _ ->
            composeBasicAnnotatedText(text = AnnotatedString("plain"), overflow = TextOverflow.Clip, composer = composer)
        }.single()
        assertThat(ComposeMaskCollector.isTextModifierOverflowVisible(plainAnnotated)).isFalse()
        assertThat(ComposeMaskCollector.hasTextModifierPaintOutsetOrUnreadable(plainAnnotated, isAnnotated = true))
            .isFalse()

        val spanShadowAnnotated = collectTextModifiers { composer, _ ->
            val spanned = buildAnnotatedString {
                withStyle(SpanStyle(shadow = Shadow(color = androidx.compose.ui.graphics.Color.Black, offset = Offset(4f, 4f)))) {
                    append("span-shadow")
                }
            }
            composeBasicAnnotatedText(text = spanned, overflow = TextOverflow.Visible, composer = composer)
        }.single()
        assertThat(ComposeMaskCollector.isTextModifierOverflowVisible(spanShadowAnnotated)).isTrue()
        assertThat(ComposeMaskCollector.hasTextModifierPaintOutsetOrUnreadable(spanShadowAnnotated, isAnnotated = true))
            .isTrue()
    }

    @Test
    fun `wide stroke Compose text masks all painted outline pixels`() {
        val result = renderAndMaskCompose(widthPx = 300, heightPx = 140) { composer, _ ->
            composeBox(
                modifier = Modifier.fillMaxSize().padding(30.dp),
                composer = composer,
            ) { c, _ ->
                composeBasicText(
                    text = "SECRET",
                    modifier = Modifier.size(width = 140.dp, height = 40.dp),
                    overflow = TextOverflow.Clip,
                    style = TextStyle(
                        color = androidx.compose.ui.graphics.Color.Black,
                        fontSize = 24.sp,
                        drawStyle = Stroke(width = 24f),
                    ),
                    composer = c,
                )
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(result.leakedPixelsAfterMask)
            .describedAs("All wide-stroke Compose text outline pixels must be covered by masks")
            .isEqualTo(0)
    }

    @Test
    fun `narrow ComposeView in unclipped native parent masks overflowing Compose text outside host bounds`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val activity = controller.get()

        val parentWidth = 360
        val parentHeight = 120
        val hostWidth = 60
        val hostHeight = 80

        val parent = FrameLayout(activity).apply {
            clipChildren = false
            clipToPadding = false
        }
        val composeView = ComposeView(activity).apply {
            clipChildren = false
            clipToPadding = false
        }
        setComposeContent(composeView) { composer, _ ->
            composeBasicText(
                text = "CONFIDENTIAL OVERFLOW OUTSIDE HOST",
                modifier = Modifier.width(40.dp),
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Visible,
                style = TextStyle(
                    color = androidx.compose.ui.graphics.Color.Black,
                    fontSize = 18.sp,
                ),
                composer = composer,
            )
        }
        parent.addView(composeView, FrameLayout.LayoutParams(hostWidth, hostHeight))
        activity.setContentView(parent, ViewGroup.LayoutParams(parentWidth, parentHeight))
        parent.measure(
            View.MeasureSpec.makeMeasureSpec(parentWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(parentHeight, View.MeasureSpec.EXACTLY),
        )
        parent.layout(0, 0, parentWidth, parentHeight)
        Shadows.shadowOf(activity.mainLooper).idle()
        composeView.clipChildren = false
        (composeView.getChildAt(0) as? ViewGroup)?.clipChildren = false

        val bitmap = Bitmap.createBitmap(parentWidth, parentHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        parent.draw(canvas)

        val rawCopy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        val hostRect = Rect(0, 0, hostWidth, hostHeight)
        var overflowPixels = 0
        for (y in 0 until rawCopy.height) {
            for (x in 0 until rawCopy.width) {
                if (!hostRect.contains(x, y) && rawCopy.getPixel(x, y) != Color.WHITE) {
                    overflowPixels++
                }
            }
        }
        assertThat(overflowPixels)
            .describedAs("Overflowing Compose text must actually paint outside narrow host bounds")
            .isGreaterThan(0)

        val masks = ViewMaskCollector.collect(parent, ReplayConfiguration.builder().build())
        val maskPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        for (rect in masks) {
            canvas.drawRect(rect, maskPaint)
        }
        val leakedAfter = countNonWhitePixels(bitmap)
        assertThat(leakedAfter)
            .describedAs("Effective native clip must mask overflowing Compose pixels outside host layout rect")
            .isEqualTo(0)
    }

    @Test
    fun `Compose BasicTextField with TextFieldState masks rendered input with zero leaked pixels`() {
        val state = TextFieldState(initialText = "user@secret.example")
        val inputOnlyConfig = ReplayConfiguration.builder()
            .setMaskAllText(false)
            .setMaskAllImages(false)
            .setMaskAllInputs(true)
            .build()

        val result = renderAndMaskCompose(
            widthPx = 320,
            heightPx = 100,
            config = inputOnlyConfig,
        ) { composer, _ ->
            composeBox(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                composer = composer,
            ) { c, _ ->
                composeBasicTextFieldState(
                    state = state,
                    modifier = Modifier.size(width = 260.dp, height = 44.dp),
                    style = TextStyle(
                        color = androidx.compose.ui.graphics.Color.Black,
                        fontSize = 18.sp,
                    ),
                    composer = c,
                )
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(result.masks).isNotEmpty()
        assertThat(result.leakedPixelsAfterMask)
            .describedAs("BasicTextField(TextFieldState) pixels must be fully masked when maskAllInputs=true")
            .isEqualTo(0)

        // When both maskAllInputs and maskAllText are false, non-password BasicTextField is unmasked.
        val unmaskedConfig = ReplayConfiguration.builder()
            .setMaskAllText(false)
            .setMaskAllImages(false)
            .setMaskAllInputs(false)
            .build()
        val unmaskedResult = renderAndMaskCompose(
            widthPx = 320,
            heightPx = 100,
            config = unmaskedConfig,
        ) { composer, _ ->
            composeBasicTextFieldState(
                state = TextFieldState(initialText = "public-query"),
                modifier = Modifier.size(width = 260.dp, height = 44.dp),
                style = TextStyle(
                    color = androidx.compose.ui.graphics.Color.Black,
                    fontSize = 18.sp,
                ),
                composer = composer,
            )
        }
        assertThat(unmaskedResult.masks).isEmpty()
    }

    @Test
    fun `Compose BasicTextField with TextFieldState shadow and stroke masks all painted pixels`() {
        val state = TextFieldState(initialText = "PIN_4242")
        val result = renderAndMaskCompose(widthPx = 340, heightPx = 160) { composer, _ ->
            composeBox(
                modifier = Modifier.fillMaxSize().padding(30.dp),
                composer = composer,
            ) { c, _ ->
                composeBasicTextFieldState(
                    state = state,
                    modifier = Modifier.size(width = 200.dp, height = 48.dp),
                    style = TextStyle(
                        color = androidx.compose.ui.graphics.Color.Black,
                        fontSize = 22.sp,
                        shadow = Shadow(
                            color = androidx.compose.ui.graphics.Color.Red,
                            offset = Offset(40f, 35f),
                            blurRadius = 4f,
                        ),
                        drawStyle = Stroke(width = 16f),
                    ),
                    composer = c,
                )
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(result.leakedPixelsAfterMask)
            .describedAs("BasicTextField(TextFieldState) shadow and stroke pixels must be fully masked")
            .isEqualTo(0)
    }

    @Test
    fun `Compose BasicSecureTextField cannot be bypassed by UNMASK or disabled maskAll flags`() {
        val relaxedConfig = ReplayConfiguration.builder()
            .setMaskAllText(false)
            .setMaskAllImages(false)
            .setMaskAllInputs(false)
            .build()

        for (mode in listOf(
            TextObfuscationMode.Hidden,
            TextObfuscationMode.RevealLastTyped,
            TextObfuscationMode.Visible,
        )) {
            val state = TextFieldState(initialText = "SuperSecret!99")
            val result = renderAndMaskCompose(
                widthPx = 320,
                heightPx = 100,
                config = relaxedConfig,
            ) { composer, _ ->
                composeBox(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(ElasticSessionReplay.UNMASK_VIEW_TAG)
                        .padding(12.dp),
                    composer = composer,
                ) { c, _ ->
                    composeBasicSecureTextField(
                        state = state,
                        modifier = Modifier
                            .size(width = 260.dp, height = 44.dp)
                            .testTag(ElasticSessionReplay.UNMASK_VIEW_TAG),
                        style = TextStyle(
                            color = androidx.compose.ui.graphics.Color.Black,
                            fontSize = 18.sp,
                        ),
                        textObfuscationMode = mode,
                        composer = c,
                    )
                }
            }

            assertThat(result.paintedPixelsBeforeMask)
                .describedAs("BasicSecureTextField ($mode) should paint visible pixels")
                .isGreaterThan(0)
            assertThat(result.masks)
                .describedAs("BasicSecureTextField ($mode) must emit password mask despite UNMASK")
                .isNotEmpty()
            assertThat(result.leakedPixelsAfterMask)
                .describedAs("BasicSecureTextField ($mode) must have zero leaked pixels even when UNMASKed")
                .isEqualTo(0)
        }
    }

    @Test
    fun `Compose Modifier graphicsLayer scale, rotation, translation, and alpha are masked accurately`() {
        val transformResult = renderAndMaskCompose(widthPx = 360, heightPx = 220) { composer, _ ->
            composeBox(
                modifier = Modifier.fillMaxSize().padding(40.dp),
                composer = composer,
            ) { c, _ ->
                composeBasicText(
                    text = "ROTATED_SECRET",
                    modifier = Modifier
                        .size(width = 160.dp, height = 36.dp)
                        .graphicsLayer(
                            scaleX = 1.3f,
                            scaleY = 1.25f,
                            rotationZ = 22f,
                            translationX = 40f,
                            translationY = 20f,
                        ),
                    style = TextStyle(
                        color = androidx.compose.ui.graphics.Color.Black,
                        fontSize = 18.sp,
                    ),
                    composer = c,
                )
            }
        }

        val untransformedBox = Rect(40, 40, 200, 76)
        assertThat(transformResult.paintedPixelsOutsideBox(untransformedBox))
            .describedAs("graphicsLayer-transformed text must paint outside its untransformed layout box")
            .isGreaterThan(0)
        assertThat(transformResult.leakedPixelsAfterMask)
            .describedAs("graphicsLayer scale/rotation/translation text must have zero leaked pixels")
            .isEqualTo(0)

        // Parent Box carrying graphicsLayer transform must also expand child text mask accurately.
        val parentTransformResult = renderAndMaskCompose(widthPx = 360, heightPx = 220) { composer, _ ->
            composeBox(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(40.dp)
                    .graphicsLayer(
                        scaleX = 1.25f,
                        scaleY = 1.25f,
                        rotationZ = -18f,
                        translationX = 30f,
                        translationY = 25f,
                    ),
                composer = composer,
            ) { c, _ ->
                composeBasicText(
                    text = "PARENT_LAYER_SECRET",
                    modifier = Modifier.size(width = 180.dp, height = 36.dp),
                    style = TextStyle(
                        color = androidx.compose.ui.graphics.Color.Black,
                        fontSize = 18.sp,
                    ),
                    composer = c,
                )
            }
        }
        assertThat(parentTransformResult.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(parentTransformResult.leakedPixelsAfterMask)
            .describedAs("Child text inside graphicsLayer-transformed parent must have zero leaked pixels")
            .isEqualTo(0)

        // Translucent alpha (0.35f) paints readable pixels and must be masked completely.
        val translucentResult = renderAndMaskCompose(widthPx = 240, heightPx = 80) { composer, _ ->
            composeBasicText(
                text = "FAINT_SECRET",
                modifier = Modifier
                    .size(width = 200.dp, height = 40.dp)
                    .graphicsLayer(alpha = 0.35f),
                style = TextStyle(
                    color = androidx.compose.ui.graphics.Color.Black,
                    fontSize = 18.sp,
                ),
                composer = composer,
            )
        }
        assertThat(translucentResult.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(translucentResult.leakedPixelsAfterMask).isEqualTo(0)

        // Fully transparent alpha (0f) paints no pixels and must not leak.
        val zeroAlphaResult = renderAndMaskCompose(widthPx = 240, heightPx = 80) { composer, _ ->
            composeBasicText(
                text = "INVISIBLE_SECRET",
                modifier = Modifier
                    .size(width = 200.dp, height = 40.dp)
                    .graphicsLayer(alpha = 0f),
                style = TextStyle(
                    color = androidx.compose.ui.graphics.Color.Black,
                    fontSize = 18.sp,
                ),
                composer = composer,
            )
        }
        assertThat(zeroAlphaResult.paintedPixelsBeforeMask).isEqualTo(0)
        assertThat(zeroAlphaResult.leakedPixelsAfterMask).isEqualTo(0)
    }

    @Test
    fun `Compose public Semantics Role Image and ContentDescription mask custom-drawn composables without private modifiers`() {
        val roleImageResult = renderAndMaskCompose(
            widthPx = 200,
            heightPx = 120,
            config = ReplayConfiguration.builder()
                .setMaskAllText(false)
                .setMaskAllInputs(false)
                .setMaskAllImages(true)
                .build(),
        ) { composer, _ ->
            composeBox(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp),
                composer = composer,
            ) { c, _ ->
                composeBox(
                    modifier = Modifier
                        .size(80.dp)
                        .semantics {
                            role = Role.Image
                            contentDescription = "Profile photo"
                        }
                        .drawBehind {
                            drawRect(androidx.compose.ui.graphics.Color.Red)
                        },
                    composer = c,
                ) { _, _ -> }
            }
        }
        assertThat(roleImageResult.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(roleImageResult.leakedPixelsAfterMask).isEqualTo(0)

        val contentDescResult = renderAndMaskCompose(
            widthPx = 200,
            heightPx = 120,
            config = ReplayConfiguration.builder()
                .setMaskAllText(true)
                .setMaskAllInputs(false)
                .setMaskAllImages(false)
                .build(),
        ) { composer, _ ->
            composeBox(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp),
                composer = composer,
            ) { c, _ ->
                composeBox(
                    modifier = Modifier
                        .size(100.dp, 40.dp)
                        .semantics {
                            contentDescription = "Balance $9,876.54"
                        }
                        .drawBehind {
                            drawRect(androidx.compose.ui.graphics.Color.Blue)
                        },
                    composer = c,
                ) { _, _ -> }
            }
        }
        assertThat(contentDescResult.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(contentDescResult.leakedPixelsAfterMask).isEqualTo(0)
    }

    @Test
    fun `visible overflow row in ScrollView with native views and Compose sibling never blacks out frame on-screen or scrolled off-screen`() {
        val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        val widthPx = 540
        val viewportHeightPx = 320

        val scrollView = android.widget.ScrollView(activity)
        val container = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }

        val nativeHeader = View(activity).apply {
            setBackgroundColor(Color.GREEN)
            ElasticSessionReplay.unmaskView(this)
        }
        container.addView(nativeHeader, android.widget.LinearLayout.LayoutParams(widthPx, 70))

        val composeView = ComposeView(activity)
        val secret = "OVERFLOW-SECRET 4111-1111-2222-3333 CVV 987"
        setComposeContent(composeView) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBox(
                    modifier = Modifier
                        .padding(start = 10.dp, top = 12.dp)
                        .width(70.dp),
                    composer = outer,
                ) { inner, _ ->
                    composeBasicText(
                        text = secret,
                        style = TextStyle(
                            color = androidx.compose.ui.graphics.Color.Red,
                            fontSize = 16.sp,
                        ),
                        overflow = TextOverflow.Visible,
                        softWrap = false,
                        composer = inner,
                    )
                }
                composeBox(
                    modifier = Modifier
                        .padding(start = 10.dp, top = 120.dp)
                        .size(220.dp, 40.dp)
                        .testTag(ElasticSessionReplay.UNMASK_VIEW_TAG)
                        .drawBehind {
                            drawRect(androidx.compose.ui.graphics.Color.Blue)
                        },
                    composer = outer,
                ) { _, _ -> }
            }
        }
        container.addView(composeView, android.widget.LinearLayout.LayoutParams(widthPx, 220))

        val nativeFooter = View(activity).apply {
            setBackgroundColor(Color.CYAN)
            ElasticSessionReplay.unmaskView(this)
        }
        container.addView(nativeFooter, android.widget.LinearLayout.LayoutParams(widthPx, 300))

        scrollView.addView(
            container,
            ViewGroup.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        activity.setContentView(scrollView, ViewGroup.LayoutParams(widthPx, viewportHeightPx))
        scrollView.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(viewportHeightPx, View.MeasureSpec.EXACTLY),
        )
        scrollView.layout(0, 0, widthPx, viewportHeightPx)
        Shadows.shadowOf(activity.mainLooper).idle()

        val config = ReplayConfiguration.builder().build()
        val maskPaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }

        // 1. On-screen: overflowing secret text is 100% masked while native header above,
        //    unmasked Compose sibling below, and native footer below stay 100% unmasked.
        val onScreenBitmap = Bitmap.createBitmap(widthPx, viewportHeightPx, Bitmap.Config.ARGB_8888)
        val onScreenCanvas = Canvas(onScreenBitmap)
        onScreenCanvas.drawColor(Color.WHITE)
        scrollView.draw(onScreenCanvas)

        var redOverflowOutside70 = 0
        for (y in 70 until 150) {
            for (x in 90 until widthPx) {
                if (Color.red(onScreenBitmap.getPixel(x, y)) > 200 &&
                    Color.green(onScreenBitmap.getPixel(x, y)) < 80
                ) {
                    redOverflowOutside70++
                }
            }
        }
        assertThat(redOverflowOutside70).isGreaterThan(0)

        val onScreenMasks = ViewMaskCollector.collect(scrollView, config)
        assertThat(onScreenMasks).isNotEmpty()
        assertThat(onScreenMasks).noneMatch { it.height() >= 100 }
        for (rect in onScreenMasks) {
            onScreenCanvas.drawRect(rect, maskPaint)
        }

        var leakedRedOnScreen = 0
        for (y in 0 until viewportHeightPx) {
            for (x in 0 until widthPx) {
                val px = onScreenBitmap.getPixel(x, y)
                if (Color.red(px) > 150 && Color.green(px) < 100 && Color.blue(px) < 100) {
                    leakedRedOnScreen++
                }
            }
        }
        assertThat(leakedRedOnScreen).isEqualTo(0)
        // Native header (green), unmasked Compose sibling (blue), and native footer (cyan) untouched.
        assertThat(onScreenBitmap.getPixel(100, 35)).isEqualTo(Color.GREEN)
        assertThat(onScreenBitmap.getPixel(100, 205)).isEqualTo(Color.BLUE)
        assertThat(onScreenBitmap.getPixel(100, 305)).isEqualTo(Color.CYAN)

        // 2. Partially scrolled off the top: only the peeking sliver at the top edge is masked.
        scrollView.scrollTo(0, 90)
        Shadows.shadowOf(activity.mainLooper).idle()
        val partialMasks = ViewMaskCollector.collect(scrollView, config)
        assertThat(partialMasks).isNotEmpty()
        assertThat(partialMasks.maxOf { it.bottom }).isLessThan(30)

        // 3. Completely scrolled off the top of the viewport: overflow row sits above y=0, so zero
        //    masks are emitted and both the Compose sibling and native footer stay completely visible.
        scrollView.scrollTo(0, 140)
        Shadows.shadowOf(activity.mainLooper).idle()
        val scrolledMasks = ViewMaskCollector.collect(scrollView, config)
        assertThat(scrolledMasks).isEmpty()

        val scrolledBitmap = Bitmap.createBitmap(widthPx, viewportHeightPx, Bitmap.Config.ARGB_8888)
        val scrolledCanvas = Canvas(scrolledBitmap)
        scrolledCanvas.drawColor(Color.WHITE)
        scrolledCanvas.save()
        scrolledCanvas.translate(-scrollView.scrollX.toFloat(), -scrollView.scrollY.toFloat())
        scrollView.draw(scrolledCanvas)
        scrolledCanvas.restore()
        for (rect in scrolledMasks) {
            scrolledCanvas.drawRect(rect, maskPaint)
        }
        assertThat(scrolledBitmap.getPixel(100, 65)).isEqualTo(Color.BLUE)
        assertThat(scrolledBitmap.getPixel(100, 200)).isEqualTo(Color.CYAN)
    }

    @Test
    fun `right-aligned and centered visible overflow text masks leftward overflow without blacking out sibling`() {
        val result = renderAndMaskCompose(widthPx = 500, heightPx = 220) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBox(
                    modifier = Modifier
                        .padding(start = 360.dp, top = 12.dp)
                        .width(70.dp),
                    composer = outer,
                ) { inner, _ ->
                    composeBasicAnnotatedText(
                        text = AnnotatedString("LEFT-OVERFLOW-SECRET-9876543210"),
                        style = TextStyle(
                            color = androidx.compose.ui.graphics.Color.Red,
                            fontSize = 16.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Right,
                        ),
                        overflow = TextOverflow.Visible,
                        softWrap = false,
                        composer = inner,
                    )
                }
                composeBox(
                    modifier = Modifier
                        .padding(start = 20.dp, top = 120.dp)
                        .size(160.dp, 40.dp)
                        .testTag(ElasticSessionReplay.UNMASK_VIEW_TAG)
                        .drawBehind {
                            drawRect(androidx.compose.ui.graphics.Color.Green)
                        },
                    composer = outer,
                ) { _, _ -> }
            }
        }

        val maskedBitmap = result.rawBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(maskedBitmap)
        val paint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        for (rect in result.masks) {
            canvas.drawRect(rect, paint)
        }
        var leakedRed = 0
        for (y in 0 until maskedBitmap.height) {
            for (x in 0 until maskedBitmap.width) {
                val px = maskedBitmap.getPixel(x, y)
                if (Color.red(px) > 150 && Color.green(px) < 100 && Color.blue(px) < 100) {
                    leakedRed++
                }
            }
        }
        assertThat(leakedRed).isEqualTo(0)
        assertThat(result.masks).doesNotContain(result.composeBounds)
        assertThat(maskedBitmap.getPixel(80, 140)).isEqualTo(Color.GREEN)
    }

    @Test
    @Config(qualifiers = "420dpi")
    fun `high-density 420dpi ScrollView ComposeView visible overflow with default fontSize masks entire line without blackout`() {
        val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        val widthPx = 1080
        val viewportHeightPx = 1200

        val scrollView = android.widget.ScrollView(activity)
        val container = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }

        val nativeHeader = View(activity).apply {
            setBackgroundColor(Color.GREEN)
            ElasticSessionReplay.unmaskView(this)
        }
        container.addView(nativeHeader, android.widget.LinearLayout.LayoutParams(widthPx, 160))

        val composeView = ComposeView(activity)
        val secret = "OVERFLOW-SECRET 4111-1111-2222-3333 CVV 987"
        setComposeContent(composeView) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBox(
                    modifier = Modifier
                        .padding(start = 16.dp, top = 16.dp)
                        .width(70.dp),
                    composer = outer,
                ) { inner, _ ->
                    // Deliberately omit fontSize (TextUnit.Unspecified) to match Text(...) default style,
                    // where Compose's ParagraphLayoutCache.slowCreateTextLayoutResultOrNull skips resolveDefaults.
                    composeBasicText(
                        text = secret,
                        style = TextStyle(color = androidx.compose.ui.graphics.Color.Red),
                        overflow = TextOverflow.Visible,
                        softWrap = false,
                        composer = inner,
                    )
                }
                composeBox(
                    modifier = Modifier
                        .padding(start = 16.dp, top = 96.dp)
                        .size(220.dp, 36.dp)
                        .testTag(ElasticSessionReplay.UNMASK_VIEW_TAG)
                        .drawBehind {
                            drawRect(androidx.compose.ui.graphics.Color.Blue)
                        },
                    composer = outer,
                ) { _, _ -> }
            }
        }
        container.addView(composeView, android.widget.LinearLayout.LayoutParams(widthPx, 500))

        val nativeFooter = View(activity).apply {
            setBackgroundColor(Color.CYAN)
            ElasticSessionReplay.unmaskView(this)
        }
        container.addView(nativeFooter, android.widget.LinearLayout.LayoutParams(widthPx, 1200))

        scrollView.addView(
            container,
            ViewGroup.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        activity.setContentView(scrollView, ViewGroup.LayoutParams(widthPx, viewportHeightPx))
        scrollView.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(viewportHeightPx, View.MeasureSpec.EXACTLY),
        )
        scrollView.layout(0, 0, widthPx, viewportHeightPx)
        Shadows.shadowOf(activity.mainLooper).idle()

        val config = ReplayConfiguration.builder().build()
        val maskPaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }

        val bitmap = Bitmap.createBitmap(widthPx, viewportHeightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        scrollView.draw(canvas)

        // Confirm overflowing red glyph pixels exist far past 70.dp (~184px) + 16.dp (~42px) = 226px.
        var redFarRight = 0
        for (y in 160 until 320) {
            for (x in 450 until widthPx) {
                val px = bitmap.getPixel(x, y)
                if (Color.red(px) > 150 && Color.green(px) < 100 && Color.blue(px) < 100) {
                    redFarRight++
                }
            }
        }
        assertThat(redFarRight).isGreaterThan(0)

        val masks = ViewMaskCollector.collect(scrollView, config)
        assertThat(masks).isNotEmpty()
        assertThat(masks).noneMatch { it.height() >= 200 }
        for (rect in masks) {
            canvas.drawRect(rect, maskPaint)
        }

        var leakedRed = 0
        for (y in 0 until viewportHeightPx) {
            for (x in 0 until widthPx) {
                val px = bitmap.getPixel(x, y)
                if (Color.red(px) > 150 && Color.green(px) < 100 && Color.blue(px) < 100) {
                    leakedRed++
                }
            }
        }
        assertThat(leakedRed)
            .describedAs("Masks=%s must cover full overflowing line at 420dpi with default fontSize", masks)
            .isEqualTo(0)
        // Native header (green), unmasked Compose sibling (blue), and native footer (cyan) stay untouched.
        assertThat(bitmap.getPixel(100, 80)).isEqualTo(Color.GREEN)
        assertThat(bitmap.getPixel(100, 460)).isEqualTo(Color.BLUE)
        assertThat(bitmap.getPixel(100, 760)).isEqualTo(Color.CYAN)

        // Scrolled completely off-screen: emits zero masks and leaves siblings visible.
        scrollView.scrollTo(0, 320)
        Shadows.shadowOf(activity.mainLooper).idle()
        assertThat(ViewMaskCollector.collect(scrollView, config)).isEmpty()
    }

    @Test
    @Config(qualifiers = "420dpi")
    fun `high-density 420dpi vertical visible overflow with default fontSize masks all lines via vertical strip`() {
        val result = renderAndMaskCompose(widthPx = 900, heightPx = 500) { composer, _ ->
            composeBox(modifier = Modifier.fillMaxSize(), composer = composer) { outer, _ ->
                composeBox(
                    modifier = Modifier
                        .padding(start = 16.dp, top = 16.dp)
                        .size(200.dp, 12.dp),
                    composer = outer,
                ) { inner, _ ->
                    // Omit fontSize so ParagraphLayoutCache.slowCreateTextLayoutResultOrNull under-measures height.
                    composeBasicText(
                        text = "LINE1\nLINE2\nSECRET_CVV_987",
                        style = TextStyle(color = androidx.compose.ui.graphics.Color.Red),
                        overflow = TextOverflow.Visible,
                        softWrap = true,
                        composer = inner,
                    )
                }
            }
        }

        assertThat(result.paintedPixelsBeforeMask).isGreaterThan(0)
        assertThat(result.masks).isNotEmpty()
        assertThat(result.masks).doesNotContain(result.composeBounds)
        assertThat(result.masks.maxOf { it.right }).isLessThan(700)
        assertThat(result.leakedPixelsAfterMask).isEqualTo(0)
    }

    private data class ComposeMaskRenderResult(
        val composeBounds: Rect,
        val masks: List<Rect>,
        val rawBitmap: Bitmap,
        val paintedPixelsBeforeMask: Int,
        val leakedPixelsAfterMask: Int,
    ) {
        fun paintedPixelsOutsideBox(box: Rect): Int {
            var count = 0
            for (y in 0 until rawBitmap.height) {
                for (x in 0 until rawBitmap.width) {
                    if (!box.contains(x, y) && rawBitmap.getPixel(x, y) != Color.WHITE) {
                        count++
                    }
                }
            }
            return count
        }
    }

    private fun renderAndMaskCompose(
        widthPx: Int,
        heightPx: Int,
        config: ReplayConfiguration = ReplayConfiguration.builder().build(),
        content: (Composer, Int) -> Unit,
    ): ComposeMaskRenderResult {
        val composeView = mountComposeView(widthPx, heightPx, content)

        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        composeView.draw(canvas)

        val rawCopy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        val paintedBefore = countNonWhitePixels(bitmap)

        val masks = ViewMaskCollector.collect(composeView, config)
        val maskPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        for (rect in masks) {
            canvas.drawRect(rect, maskPaint)
        }

        val leakedAfter = countNonWhitePixels(bitmap)
        return ComposeMaskRenderResult(
            composeBounds = Rect(0, 0, composeView.width, composeView.height),
            masks = masks,
            rawBitmap = rawCopy,
            paintedPixelsBeforeMask = paintedBefore,
            leakedPixelsAfterMask = leakedAfter,
        )
    }

    private fun collectTextModifiers(content: (Composer, Int) -> Unit): List<Any> {
        val composeView = mountComposeView(300, 100, content)
        val acv = (composeView as ViewGroup).getChildAt(0)
        val rootNode = acv.javaClass.getMethod("getRoot").invoke(acv)
        val found = mutableListOf<Any>()
        fun walk(node: Any?) {
            if (node == null) return
            val layoutInfo = node as? LayoutInfo
            layoutInfo?.getModifierInfo()?.forEach { info ->
                val name = info.modifier.javaClass.name
                if (name.contains("TextStringSimpleElement") ||
                    name.contains("TextAnnotatedStringElement") ||
                    name.contains("SelectableTextAnnotatedStringElement")
                ) {
                    found.add(info.modifier)
                }
            }
            val children = node.javaClass.getMethod("getChildrenInfo").invoke(node) as List<*>
            for (child in children) {
                walk(child)
            }
        }
        walk(rootNode)
        return found
    }

    private fun mountComposeView(
        widthPx: Int,
        heightPx: Int,
        content: (Composer, Int) -> Unit,
    ): ComposeView {
        val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        val composeView = ComposeView(activity)
        composeView.layoutParams = ViewGroup.LayoutParams(widthPx, heightPx)
        setComposeContent(composeView, content)
        activity.setContentView(composeView)
        Shadows.shadowOf(activity.mainLooper).idle()

        composeView.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        composeView.layout(0, 0, widthPx, heightPx)
        Shadows.shadowOf(activity.mainLooper).idle()
        return composeView
    }

    private fun countNonWhitePixels(bitmap: Bitmap): Int {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        var count = 0
        for (pixel in pixels) {
            if (pixel != Color.WHITE) {
                count++
            }
        }
        return count
    }

    private fun setComposeContent(
        composeView: ComposeView,
        content: (Composer, Int) -> Unit,
    ) {
        val lambda = composableLambdaInstance(
            key = 1001,
            tracked = false,
            block = object : Function2<Composer, Int, Unit> {
                override fun invoke(composer: Composer, changed: Int) {
                    content(composer, changed)
                }
            },
        )
        ComposeView::class.java.getMethod("setContent", Function2::class.java).invoke(composeView, lambda)
    }

    private fun composeBox(
        modifier: Modifier,
        composer: Composer,
        content: (Composer, Int) -> Unit,
    ) {
        val boxLambda = composableLambdaInstance(
            key = 1002,
            tracked = false,
            block = object : Function3<BoxScope, Composer, Int, Unit> {
                override fun invoke(scope: BoxScope, c: Composer, changed: Int) {
                    content(c, changed)
                }
            },
        )
        val boxKt = Class.forName("androidx.compose.foundation.layout.BoxKt")
        boxKt.getMethod(
            "Box",
            Modifier::class.java,
            Alignment::class.java,
            Boolean::class.javaPrimitiveType,
            Function3::class.java,
            Composer::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).invoke(null, modifier, Alignment.TopStart, false, boxLambda, composer, 0, 0)
    }

    private fun composeBasicText(
        text: String,
        modifier: Modifier = Modifier,
        style: TextStyle = TextStyle.Default,
        onTextLayout: ((TextLayoutResult) -> Unit)? = null,
        overflow: TextOverflow = TextOverflow.Clip,
        softWrap: Boolean = true,
        maxLines: Int = Int.MAX_VALUE,
        minLines: Int = 1,
        composer: Composer,
    ) {
        val overflowValue = TextOverflow::class.java.getDeclaredField("value").apply {
            isAccessible = true
        }.getInt(overflow)
        val basicTextKt = Class.forName("androidx.compose.foundation.text.BasicTextKt")
        val method = basicTextKt.declaredMethods.first {
            it.name.startsWith("BasicText-") &&
                it.parameterTypes.size == 12 &&
                it.parameterTypes[0] == String::class.java
        }
        method.invoke(
            null,
            text,
            modifier,
            style,
            onTextLayout,
            overflowValue,
            softWrap,
            maxLines,
            minLines,
            null,
            composer,
            0,
            0,
        )
    }

    private fun composeBasicAnnotatedText(
        text: AnnotatedString,
        modifier: Modifier = Modifier,
        style: TextStyle = TextStyle.Default,
        onTextLayout: ((TextLayoutResult) -> Unit)? = null,
        overflow: TextOverflow = TextOverflow.Clip,
        softWrap: Boolean = true,
        maxLines: Int = Int.MAX_VALUE,
        minLines: Int = 1,
        composer: Composer,
    ) {
        val overflowValue = TextOverflow::class.java.getDeclaredField("value").apply {
            isAccessible = true
        }.getInt(overflow)
        val basicTextKt = Class.forName("androidx.compose.foundation.text.BasicTextKt")
        val method = basicTextKt.declaredMethods.first {
            it.name.startsWith("BasicText-") &&
                it.parameterTypes.size == 13 &&
                it.parameterTypes[0] == AnnotatedString::class.java
        }
        method.invoke(
            null,
            text,
            modifier,
            style,
            onTextLayout,
            overflowValue,
            softWrap,
            maxLines,
            minLines,
            emptyMap<String, Any>(),
            null,
            composer,
            0,
            0,
        )
    }

    private fun composeBasicTextFieldState(
        state: TextFieldState,
        modifier: Modifier = Modifier,
        style: TextStyle = TextStyle.Default,
        composer: Composer,
    ) {
        val basicTextFieldKt = Class.forName("androidx.compose.foundation.text.BasicTextFieldKt")
        val method = basicTextFieldKt.declaredMethods.first {
            it.name == "BasicTextField" &&
                it.parameterTypes.size == 19 &&
                it.parameterTypes[0] == TextFieldState::class.java
        }
        // Defaults bitmask: skip optional params (enabled=true, readOnly=false, keyboardOptions, cursorBrush, etc.)
        // Parameters: 0:state, 1:modifier, 2:enabled, 3:readOnly, 4:inputTransformation, 5:textStyle,
        // 6:keyboardOptions, 7:onKeyboardAction, 8:lineLimits, 9:onTextLayout, 10:interactionSource,
        // 11:cursorBrush, 12:outputTransformation, 13:decorator, 14:scrollState, 15:composer, 16:changed, 17:changed1, 18:default
        val defaultMask = (1 shl 2) or (1 shl 3) or (1 shl 4) or (1 shl 6) or (1 shl 7) or
            (1 shl 9) or (1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 13) or (1 shl 14)
        method.invoke(
            null,
            state,
            modifier,
            true,
            false,
            null,
            style,
            null,
            null,
            TextFieldLineLimits.SingleLine,
            null,
            null,
            null,
            null,
            null,
            null,
            composer,
            0,
            0,
            defaultMask,
        )
    }

    private fun composeBasicSecureTextField(
        state: TextFieldState,
        modifier: Modifier = Modifier,
        style: TextStyle = TextStyle.Default,
        textObfuscationMode: TextObfuscationMode = TextObfuscationMode.RevealLastTyped,
        composer: Composer,
    ) {
        val modeValue = TextObfuscationMode::class.java.getDeclaredField("value").apply {
            isAccessible = true
        }.getInt(textObfuscationMode)
        val secureKt = Class.forName("androidx.compose.foundation.text.BasicSecureTextFieldKt")
        val method = secureKt.declaredMethods.first {
            it.name.startsWith("BasicSecureTextField-") &&
                it.parameterTypes.size == 18 &&
                it.parameterTypes[0] == TextFieldState::class.java
        }
        // Parameters: 0:state, 1:modifier, 2:enabled, 3:readOnly, 4:inputTransformation, 5:textStyle,
        // 6:keyboardOptions, 7:onKeyboardAction, 8:onTextLayout, 9:interactionSource, 10:cursorBrush,
        // 11:decorator, 12:textObfuscationMode, 13:textObfuscationCharacter, 14:composer, 15:changed, 16:changed1, 17:default
        val defaultMask = (1 shl 2) or (1 shl 3) or (1 shl 4) or (1 shl 6) or (1 shl 7) or
            (1 shl 8) or (1 shl 9) or (1 shl 10) or (1 shl 11) or (1 shl 13)
        method.invoke(
            null,
            state,
            modifier,
            true,
            false,
            null,
            style,
            null,
            null,
            null,
            null,
            null,
            null,
            modeValue,
            '\u2022',
            composer,
            0,
            0,
            defaultMask,
        )
    }
}
