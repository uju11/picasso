package com.drawingbuddy.feature.viewer

import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.drawingbuddy.core.network.NetworkJson
import com.drawingbuddy.core.network.PairingPayload
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.atomic.AtomicBoolean

class BarcodeScannerAnalyzer(
    private val onPayloadDetected: (PairingPayload) -> Unit,
) : ImageAnalysis.Analyzer {

    private val options = BarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .build()

    private val scanner = BarcodeScanning.getClient(options)
    private val isBusy = AtomicBoolean(false)
    private val hasEmitted = AtomicBoolean(false)

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        val mediaImage = imageProxy.image
        if (mediaImage == null || hasEmitted.get() || !isBusy.compareAndSet(false, true)) {
            imageProxy.close()
            return
        }

        val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        scanner.process(input)
            .addOnSuccessListener { barcodes ->
                if (hasEmitted.get()) return@addOnSuccessListener
                for (barcode in barcodes) {
                    val raw = barcode.rawValue ?: continue
                    val payload = parsePayload(raw) ?: continue
                    if (hasEmitted.compareAndSet(false, true)) {
                        onPayloadDetected(payload)
                        break
                    }
                }
            }
            .addOnCompleteListener {
                isBusy.set(false)
                imageProxy.close()
            }
    }

    fun reset() {
        hasEmitted.set(false)
    }

    fun close() {
        runCatching { scanner.close() }
    }

    private fun parsePayload(raw: String): PairingPayload? {
        val parsed = runCatching {
            NetworkJson.decodeFromString<PairingPayload>(raw)
        }.getOrNull() ?: return null

        val valid = parsed.ssid.isNotBlank() &&
            parsed.password.isNotBlank() &&
            parsed.ip.isNotBlank() &&
            parsed.port in 1..65535 &&
            parsed.token.isNotBlank()

        return if (valid) parsed else null
    }
}
