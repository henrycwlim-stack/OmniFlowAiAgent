package com.omniflow.aiagent.agent

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.omniflow.aiagent.workflow.TextBox
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * On-device OCR (ML Kit, bundled Latin model: no network, no Google Play download).
 * Used only as a fallback when an app does not expose its text to accessibility.
 */
object OcrReader {
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** Text lines with their pixel boxes (same coordinates as the screenshot = the screen). */
    suspend fun read(bitmap: Bitmap): List<TextBox> = suspendCancellableCoroutine { cont ->
        try {
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { text ->
                    val lines = text.textBlocks.flatMap { block ->
                        block.lines.mapNotNull { line ->
                            val b = line.boundingBox ?: return@mapNotNull null
                            TextBox(line.text, b.left, b.top, b.right, b.bottom)
                        }
                    }
                    if (cont.isActive) cont.resume(lines)
                }
                .addOnFailureListener { if (cont.isActive) cont.resume(emptyList()) }
        } catch (e: Exception) {
            if (cont.isActive) cont.resume(emptyList())
        }
    }
}
