package com.jeffers.phonediary.media

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.Result
import com.google.zxing.common.HybridBinarizer

/**
 * Turns a camera frame into the text of a QR square, and nothing else.
 *
 * Kept apart from the camera sheet on purpose: this is the part that can be tested with a
 * plain `IntArray` of pixels (no device, no camera, no Android types beyond the frame's
 * planes), and the sheet is the part that cannot. The decoder is ZXing's rather than a
 * hand-written one, so the geometry, masking and error correction are someone else's
 * well-tested problem; what is ours is the policy below.
 *
 * Policy:
 * - **Luminance only.** A QR is a two-colour grid; colour adds nothing and costs a
 *   conversion per frame.
 * - **One format.** [DecodeHintType.POSSIBLE_FORMATS] is QR_CODE, so a barcode on a
 *   cereal box is refused rather than returned as a "code".
 * - **Try, don't retry forever.** A frame that holds no square throws [NotFoundException]
 *   in the normal course of pointing a camera at a wall; [analyze] returns null for it.
 * - **Each square once.** [onText] fires for a decoded text, and not again for the same
 *   one: a scanner that kept calling back while the code was still in view would fill the
 *   field twice. It keeps looking afterwards, because a sheet that stays open -- a refused
 *   code, a scan that lost a race -- must still be able to read the next square.
 */
class QrFrameReader(
    private val onText: (String) -> Unit,
) : ImageAnalysis.Analyzer {
    /**
     * The last square reported. Frames are analyzed on the one executor the sheet owns, so
     * this needs no synchronization; it is what keeps a square in view from being reported
     * again on every frame while still letting a different one through.
     */
    private var reported: String? = null
    private val reader =
        MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(com.google.zxing.BarcodeFormat.QR_CODE),
                    DecodeHintType.TRY_HARDER to true,
                    DecodeHintType.CHARACTER_SET to "UTF-8",
                ),
            )
        }

    override fun analyze(image: ImageProxy) {
        try {
            val text = decodeLuminance(luminance(image), image.width, image.height) ?: return
            if (text == reported) return
            reported = text
            onText(text)
        } finally {
            image.close()
        }
    }

    /**
     * The frame's luminance plane as one byte per pixel, row-major.
     *
     * YUV_420_888 hands Y over as a plane that may be padded per row
     * ([ImageProxy.PlaneProxy.getRowStride]) and interleaved with U/V
     * ([ImageProxy.PlaneProxy.getPixelStride]); copying it naively reads garbage from the
     * padding, which is exactly the kind of bug a scanner shows as "never scans".
     */
    private fun luminance(image: ImageProxy): ByteArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val width = image.width
        val height = image.height
        val out = ByteArray(width * height)
        val row = ByteArray(rowStride)
        for (y in 0 until height) {
            val read = minOf(rowStride, buffer.remaining())
            buffer.get(row, 0, read)
            for (x in 0 until width) {
                out[y * width + x] = row[x * pixelStride]
            }
        }
        return out
    }

    companion object {
        /**
         * Decodes a QR from luminance pixels, or null when the frame holds none.
         *
         * @param pixels one byte per pixel, row-major, [width] * [height] long.
         */
        fun decodeLuminance(
            pixels: ByteArray,
            width: Int,
            height: Int,
        ): String? {
            if (width <= 0 || height <= 0 || pixels.size < width * height) return null
            val source = PlanarYUVLuminanceSource(pixels, width, height, 0, 0, width, height, false)
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val result: Result =
                try {
                    MultiFormatReader()
                        .apply {
                            setHints(
                                mapOf(
                                    DecodeHintType.POSSIBLE_FORMATS to listOf(com.google.zxing.BarcodeFormat.QR_CODE),
                                    DecodeHintType.TRY_HARDER to true,
                                    DecodeHintType.CHARACTER_SET to "UTF-8",
                                ),
                            )
                        }.decodeWithState(bitmap)
                } catch (_: NotFoundException) {
                    return null
                }
            return result.text
        }
    }
}
