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
package com.google.android.material.textfield

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * Minimal test-only stand-in for Material Components' Outlined Box TextInputLayout that draws
 * its collapsed floating hint onto TextInputLayout's own Canvas above the child EditText.
 */
open class TextInputLayout(context: Context) : LinearLayout(context) {
    private var hintEnabled: Boolean = true
    private var hintText: CharSequence? = null
    private var editTextRef: EditText? = null
    private val inputFrame = FrameLayout(context)

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
        addView(inputFrame)
    }

    fun attachEditText(editText: EditText, labelMarginTopPx: Int = 14) {
        editTextRef = editText
        inputFrame.removeAllViews()
        inputFrame.addView(editText)
        val params = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = labelMarginTopPx
        }
        inputFrame.layoutParams = params
    }

    fun setHintEnabled(enabled: Boolean) {
        hintEnabled = enabled
    }

    fun isHintEnabled(): Boolean = hintEnabled

    fun setHint(hint: CharSequence?) {
        hintText = hint
    }

    fun getHint(): CharSequence? = hintText

    fun getEditText(): EditText? = editTextRef

    override fun draw(canvas: Canvas) {
        super.draw(canvas)
        val label = hintText
        if (hintEnabled && !label.isNullOrBlank()) {
            // Paint the collapsed floating hint across the top outline notch (y = 2..20),
            // matching Material Outlined Box CollapsingTextHelper straddling EditText's top bound.
            val paint = Paint().apply {
                color = Color.RED
                style = Paint.Style.FILL
            }
            canvas.drawRect(16f, 2f, 120f, 20f, paint)
        }
    }
}
