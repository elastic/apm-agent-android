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
import android.graphics.RectF

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal object BitmapMasker {

    private const val MASK_COLOR = 0xFF1F2329.toInt()
    private const val CORNER_RADIUS_PX = 6f

    /**
     * Paints solid rounded mask rectangles onto [bitmap] on a background thread.
     * Coordinates in [maskRects] are in [sourceWidth] x [sourceHeight] view-root space.
     */
    fun applyMasks(
        bitmap: Bitmap,
        maskRects: List<Rect>,
        sourceWidth: Int,
        sourceHeight: Int,
    ) {
        if (maskRects.isEmpty() || sourceWidth <= 0 || sourceHeight <= 0) {
            return
        }
        val scaleX = bitmap.width.toFloat() / sourceWidth.toFloat()
        val scaleY = bitmap.height.toFloat() / sourceHeight.toFloat()
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = MASK_COLOR
            style = Paint.Style.FILL
        }
        val scaledRect = RectF()
        for (rect in maskRects) {
            if (rect.isEmpty) {
                continue
            }
            scaledRect.set(
                (rect.left * scaleX).coerceIn(0f, bitmap.width.toFloat()),
                (rect.top * scaleY).coerceIn(0f, bitmap.height.toFloat()),
                (rect.right * scaleX).coerceIn(0f, bitmap.width.toFloat()),
                (rect.bottom * scaleY).coerceIn(0f, bitmap.height.toFloat()),
            )
            if (scaledRect.width() > 0f && scaledRect.height() > 0f) {
                val radius = minOf(CORNER_RADIUS_PX, scaledRect.width() / 4f, scaledRect.height() / 4f)
                canvas.drawRoundRect(scaledRect, radius, radius, paint)
            }
        }
    }

    /**
     * Creates a solid black frame used when a window has FLAG_SECURE set.
     */
    fun createSecurePlaceholder(width: Int, height: Int): Bitmap {
        val safeWidth = width.coerceAtLeast(2)
        val safeHeight = height.coerceAtLeast(2)
        val bitmap = Bitmap.createBitmap(safeWidth, safeHeight, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLACK)
        return bitmap
    }
}
