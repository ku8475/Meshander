package com.meshand.app.domain.recovery

import io.nayuki.qrcodegen.QrCode
import io.nayuki.qrcodegen.QrSegment

/**
 * Offline QR encoder backed by `io.nayuki:qrcodegen` (MIT license, zero transitive dependencies).
 * Emits UTF-8 ECI (26) segments whenever non-ASCII characters appear so Unicode labels round-trip
 * cleanly on offline scanners.
 */
object RecoveryQrEncoder {
    const val QR_QUIET_ZONE_MODULES = 4
    private const val ECI_UTF8 = 26

    fun encode(text: String): QrMatrix {
        val qr = if (text.all { it.code <= 0x7F }) {
            QrCode.encodeText(text, QrCode.Ecc.MEDIUM)
        } else {
            val segments = listOf(
                QrSegment.makeEci(ECI_UTF8),
                QrSegment.makeBytes(text.toByteArray(Charsets.UTF_8)),
            )
            QrCode.encodeSegments(segments, QrCode.Ecc.MEDIUM)
        }
        val size = qr.size
        val modules = BooleanArray(size * size)
        for (y in 0 until size) {
            val rowOffset = y * size
            for (x in 0 until size) {
                modules[rowOffset + x] = qr.getModule(x, y)
            }
        }
        return QrMatrix(size = size, quietZoneModules = QR_QUIET_ZONE_MODULES, modules = modules)
    }
}
