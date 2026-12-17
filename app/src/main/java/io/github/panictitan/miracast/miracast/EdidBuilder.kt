package io.github.panictitan.miracast.miracast

/**
 * Generates compliant 256-byte (2 x 128-byte blocks: VESA EDID 1.4 + CTA-861 Extension)
 * display descriptors for `wfd_display_edid` so Windows configures the virtual monitor
 * up to 4K / 3840x2400 / 2560x1600 @ 30..120Hz VRR without hitting the legacy 165 MHz DVI clock cap.
 */
object EdidBuilder {

    fun buildWfdEdidParam(
        width: Int,
        height: Int,
        refreshHz: Int = 60,
        monitorName: String = "MiracastWeb",
        vrrEnabled: Boolean = true
    ): String {
        val w = width.coerceIn(640, 4096)
        val h = height.coerceIn(480, 2400)
        val hz = refreshHz.coerceIn(24, 144)
        val block0 = buildBaseBlock(w, h, hz, monitorName, vrrEnabled)
        val block1 = buildCtaExtensionBlock(w, h, hz)
        val combined = block0 + block1
        val hex = StringBuilder(combined.size * 2)
        for (b in combined) {
            hex.append(HEX_CHARS[(b.toInt() ushr 4) and 0x0F])
            hex.append(HEX_CHARS[b.toInt() and 0x0F])
        }
        return "0002 $hex"
    }

    fun buildBaseBlock(
        width: Int,
        height: Int,
        refreshHz: Int = 60,
        monitorName: String = "MiracastWeb",
        vrrEnabled: Boolean = true
    ): ByteArray {
        val w = width.coerceIn(640, 4096)
        val h = height.coerceIn(480, 2400)
        val hz = refreshHz.coerceIn(24, 144)
        val b = ByteArray(128)
        // Header 00 FF FF FF FF FF FF 00
        b[0] = 0x00
        for (i in 1..6) b[i] = 0xFF.toByte()
        b[7] = 0x00

        // Manufacturer "MWS" (13='M', 23='W', 19='S' -> big-endian 16-bit compressed)
        val id = ((('M' - '@') and 0x1F) shl 10) or ((('W' - '@') and 0x1F) shl 5) or (('S' - '@') and 0x1F)
        b[8] = ((id ushr 8) and 0xFF).toByte()
        b[9] = (id and 0xFF).toByte()
        // Product code & serial
        b[10] = 0x01; b[11] = 0x00
        b[12] = 0x01; b[13] = 0x00; b[14] = 0x00; b[15] = 0x00
        // Week / Year (2024)
        b[16] = 1
        b[17] = 34
        // EDID 1.4: Required so byte 24 bit 0 unambiguously signals Continuous Frequency / VRR support.
        b[18] = 1
        b[19] = 4

        // Digital input (10b color bit depth optional = 0x80), gamma 2.2, feature support
        b[20] = 0x80.toByte()
        if (h > w) {
            b[21] = 16 // Portrait width in cm
            b[22] = ((16 * h) / w).coerceIn(16, 40).toByte()
        } else {
            b[21] = 26 // Landscape width in cm
            b[22] = ((26 * h) / w).coerceIn(10, 40).toByte()
        }
        b[23] = 0x78 // gamma 2.2
        b[24] = if (vrrEnabled) 0x0B else 0x0A // RGB color + Preferred Timing (bit 1) + Continuous Frequency (bit 0 in EDID 1.4)

        // Standard chromaticity (sRGB approx)
        val chroma = byteArrayOf(0xEE.toByte(), 0x91.toByte(), 0xA3.toByte(), 0x54, 0x4C, 0x99.toByte(), 0x26, 0x0F, 0x50, 0x54)
        System.arraycopy(chroma, 0, b, 25, 10)

        // Established timings: standard VESA 640x480..1280x1024 timings
        b[35] = 0xFF.toByte()
        b[36] = 0xFF.toByte()
        b[37] = 0x80.toByte()

        val prefer16x9 = (w * 100 >= h * 169)
        // Standard timings (0xD1=1920, 0xB3=1680, 0xA9=1600, 0x95=1440, 0x81=1280; ratio 00=16:10, C0=16:9 @ 60/90/120 Hz)
        val stdTimings = if (prefer16x9) {
            intArrayOf(
                0xD1, 0xC0, // 1920x1080 @ 60 (16:9)
                0xD1, 0xDE, // 1920x1080 @ 90 (16:9)
                0xD1, 0xFC, // 1920x1080 @ 120 (16:9)
                0xA9, 0xC0, // 1600x900  @ 60 (16:9)
                0x81, 0xC0, // 1280x720  @ 60 (16:9)
                0xD1, 0x00, // 1920x1200 @ 60 (16:10)
                0xB3, 0x00, // 1680x1050 @ 60 (16:10)
                0x81, 0x00  // 1280x800  @ 60 (16:10)
            )
        } else {
            intArrayOf(
                0xD1, 0x00, // 1920x1200 @ 60 (16:10)
                0xD1, 0x1E, // 1920x1200 @ 90 (16:10)
                0xD1, 0x3C, // 1920x1200 @ 120 (16:10)
                0xD1, 0xC0, // 1920x1080 @ 60 (16:9)
                0xB3, 0x00, // 1680x1050 @ 60 (16:10)
                0x95, 0x00, // 1440x900  @ 60 (16:10)
                0x81, 0x00, // 1280x800  @ 60 (16:10)
                0x81, 0xC0  // 1280x720  @ 60 (16:9)
            )
        }
        for (i in stdTimings.indices) {
            b[38 + i] = stdTimings[i].toByte()
        }

        // Descriptor 1 (offset 54..71): Preferred Detailed Timing Descriptor at requested primary resolution & Hz
        val primaryHz = if (hz in 24..144) hz else 60
        val pixClk10kHz = writeDtd(b, 54, w, h, primaryHz)

        // Descriptor 2 (offset 72..89): Monitor Range Limits (24..120/144 Hz VRR or locked at primaryHz, up to 600 MHz pixel clock)
        val minHz = if (vrrEnabled) 24 else primaryHz.coerceIn(24, 144)
        val maxHz = if (vrrEnabled) maxOf(120, primaryHz).coerceAtMost(144) else primaryHz.coerceIn(24, 144)
        val maxPixClk = writeDtd(ByteArray(18), 0, w, h, maxHz)
        b[72] = 0x00; b[73] = 0x00; b[74] = 0x00; b[75] = 0xFD.toByte(); b[76] = 0x00
        b[77] = minHz.toByte()
        b[78] = maxHz.toByte()
        b[79] = 15
        b[80] = 240.toByte() // H freq 15..240 kHz (covers 4K60, 3840x2400, 1200p120)
        b[81] = maxOf(60, (maxOf(pixClk10kHz, maxPixClk) + 999) / 1000).coerceAtMost(65).toByte() // >= 600 MHz
        b[82] = 0x01 // EDID 1.4: Range Limits Only (no GTF/CVT secondary curve restrictions)
        b[83] = 0x0A
        for (i in 84..89) b[i] = 0x20

        // Descriptor 3 (offset 90..107): Monitor Name ASCII (0xFC)
        b[90] = 0x00; b[91] = 0x00; b[92] = 0x00; b[93] = 0xFC.toByte(); b[94] = 0x00
        val ascii = monitorName.take(12).toByteArray(Charsets.US_ASCII)
        for (i in 0 until 13) {
            b[95 + i] = when {
                i < ascii.size -> ascii[i]
                i == ascii.size -> 0x0A
                else -> 0x20
            }
        }

        // Descriptor 4 (offset 108..125): Secondary DTD in Block 0 (60Hz if primary != 60, else 120Hz)
        val altHzBlock0 = if (primaryHz == 60) 120 else 60
        writeDtd(b, 108, w, h, altHzBlock0)

        // Extension flag & checksum
        b[126] = 1
        b[127] = computeChecksum(b)
        return b
    }

    fun buildCtaExtensionBlock(): ByteArray = buildCtaExtensionBlock(1920, 1200, 60)

    fun buildCtaExtensionBlock(width: Int, height: Int, refreshHz: Int = 60): ByteArray {
        val w = width.coerceIn(640, 4096)
        val h = height.coerceIn(480, 2400)

        val b = ByteArray(128)
        b[0] = 0x02 // CTA-861 Extension Tag
        b[1] = 0x03 // Revision 3
        b[2] = 0x25 // DTD starts at offset 37 after 33-byte Data Block Collection (4..36)
        b[3] = 0x75 // Underscan + Basic Audio + YCbCr 4:4:4 + 4:2:2 + 5 native DTDs

        // CTA Audio Data Block (tag=1, len=3, bytes 4..7): LPCM 2ch 32/44.1/48kHz 16/20/24-bit
        b[4] = 0x23 // (1 << 5) | 3
        b[5] = 0x09 // LPCM, max 2ch
        b[6] = 0x07 // 32/44.1/48 kHz
        b[7] = 0x07 // 16/20/24 bit

        // CTA Video Data Block (tag=2, len=8, bytes 8..16): 1080p60/120/50/30, 720p60/120, 4K60, 4K30
        b[8] = 0x48 // (2 << 5) | 8
        b[9] = 0x90.toByte() // VIC 16 (native): 1920x1080p60
        b[10] = 0x3F // VIC 63: 1920x1080p120
        b[11] = 0x1F // VIC 31: 1920x1080p50
        b[12] = 0x22 // VIC 34: 1920x1080p30
        b[13] = 0x04 // VIC 4: 1280x720p60
        b[14] = 0x2F // VIC 47: 1280x720p120
        b[15] = 0x61 // VIC 97: 3840x2160p60
        b[16] = 0x5F // VIC 95: 3840x2160p30

        // CTA Speaker Allocation Data Block (tag=4, len=3, bytes 17..20): FL/FR stereo
        b[17] = 0x83.toByte() // (4 << 5) | 3
        b[18] = 0x01 // FL/FR
        b[19] = 0x00
        b[20] = 0x00

        // HDMI 1.4 Vendor-Specific Data Block (OUI 00-0C-03, tag=3, len=7, bytes 21..28):
        // Declares Sink Max_TMDS_Clock = 0x44 * 5 = 340 MHz so Windows HDMI/CTA timing parser does not
        // reject modes above the 165 MHz base DVI limit (e.g. 2560x1600@60, 2000x1200@90/120).
        b[21] = 0x67 // (3 << 5) | 7
        b[22] = 0x03; b[23] = 0x0C; b[24] = 0x00
        b[25] = 0x10; b[26] = 0x00 // Source Physical Address 1.0.0.0
        b[27] = 0x80.toByte() // Supports_AI
        b[28] = 0x44 // 68 * 5 MHz = 340 MHz

        // HDMI Forum Vendor-Specific Data Block (OUI C4-5D-D8, tag=3, len=7, bytes 29..36):
        // Declares HDMI 2.0 Max_TMDS_Character_Rate = 0x78 * 5 = 600 MHz so Windows Display Manager unlocks
        // 3840x2160@60, 3840x2400@60, and high-refresh modes above 340 MHz.
        b[29] = 0x67 // (3 << 5) | 7
        b[30] = 0xD8.toByte(); b[31] = 0x5D; b[32] = 0xC4.toByte()
        b[33] = 0x01 // HDMI Forum VSDB Version 1
        b[34] = 0x78 // 120 * 5 MHz = 600 MHz Max_TMDS_Char_Rate
        b[35] = 0x80.toByte() // SCDC_Present = 1
        b[36] = 0x00

        // Detailed Timing Descriptors inside CTA block (offsets 37, 55, 73, 91, 109):
        // Block 0 already covers (w, h, primaryHz) and (w, h, altHzBlock0); CTA adds the remaining native
        // refresh rates plus alternate high-resolution modes so Windows Display Settings exposes every option.
        val primaryHz = if (refreshHz in 24..144) refreshHz else 60
        val altHzBlock0 = if (primaryHz == 60) 120 else 60
        val extraRates = listOf(120, 90, 60, 50, 30).filter { it != primaryHz && it != altHzBlock0 }
        writeDtd(b, 37, w, h, extraRates.getOrElse(0) { 90 })
        writeDtd(b, 55, w, h, extraRates.getOrElse(1) { 50 })
        writeDtd(b, 73, w, h, extraRates.getOrElse(2) { 30 })
        val prefer16x9 = (w * 100 >= h * 169)
        if (prefer16x9) {
            val altResW = if (w == 2560 && h == 1440) 1920 else 2560
            val altResH = if (w == 2560 && h == 1440) 1080 else 1440
            val altResHz = if (w == 2560 && h == 1440) 120 else 60
            writeDtd(b, 91, altResW, altResH, altResHz)
            val altRes2W = if (w == 1920 && h == 1080) 1280 else 1920
            val altRes2H = if (w == 1920 && h == 1080) 720 else 1080
            writeDtd(b, 109, altRes2W, altRes2H, 60)
        } else {
            val altResW = if (w == 2560 && h == 1600) 1920 else 2560
            val altResH = if (w == 2560 && h == 1600) 1200 else 1600
            writeDtd(b, 91, altResW, altResH, 60)
            val altRes2W = if (w == 2560 && h == 1440) 1920 else 2560
            val altRes2H = if (w == 2560 && h == 1440) 1080 else 1440
            val altRes2Hz = if (w == 2560 && h == 1440) 120 else 60
            writeDtd(b, 109, altRes2W, altRes2H, altRes2Hz)
        }

        b[127] = computeChecksum(b)
        return b
    }

    /**
     * Encodes an 18-byte VESA Detailed Timing Descriptor using CVT Reduced Blanking (CVT-RB: hBlank=80)
     * so high-bandwidth modes (3840x2400@60 = 575 MHz, 3840x2160@60 = 517 MHz, 2560x1600@120 = 521 MHz)
     * stay safely within the 600 MHz HDMI 2.0 TMDS budget.
     */
    private fun writeDtd(b: ByteArray, off: Int, width: Int, height: Int, refreshHz: Int): Int {
        val hBlank = 80
        val vBlank = maxOf(15, ((height * 3) / 100).coerceIn(15, 45))
        val hSyncOff = 24
        val hSyncWidth = 32
        val vSyncOff = 3
        val vSyncWidth = 6
        val pixClk10kHz = (((width + hBlank).toLong() * (height + vBlank).toLong() * refreshHz) / 10000L).toInt()
            .coerceIn(2500, 62000)

        b[off] = (pixClk10kHz and 0xFF).toByte()
        b[off + 1] = ((pixClk10kHz ushr 8) and 0xFF).toByte()
        b[off + 2] = (width and 0xFF).toByte()
        b[off + 3] = (hBlank and 0xFF).toByte()
        b[off + 4] = ((((width ushr 8) and 0x0F) shl 4) or ((hBlank ushr 8) and 0x0F)).toByte()
        b[off + 5] = (height and 0xFF).toByte()
        b[off + 6] = (vBlank and 0xFF).toByte()
        b[off + 7] = ((((height ushr 8) and 0x0F) shl 4) or ((vBlank ushr 8) and 0x0F)).toByte()
        b[off + 8] = (hSyncOff and 0xFF).toByte()
        b[off + 9] = (hSyncWidth and 0xFF).toByte()
        b[off + 10] = (((vSyncOff and 0x0F) shl 4) or (vSyncWidth and 0x0F)).toByte()
        b[off + 11] = 0x00
        val wMm = 260
        val hMm = ((260 * height) / width).coerceIn(100, 350)
        b[off + 12] = (wMm and 0xFF).toByte()
        b[off + 13] = (hMm and 0xFF).toByte()
        b[off + 14] = ((((wMm ushr 8) and 0x0F) shl 4) or ((hMm ushr 8) and 0x0F)).toByte()
        b[off + 15] = 0x00
        b[off + 16] = 0x00
        b[off + 17] = 0x1A // CVT-RB digital separate sync (+H, -V)
        return pixClk10kHz
    }

    fun computeChecksum(block128: ByteArray): Byte {
        var sum = 0
        for (i in 0 until 127) {
            sum += block128[i].toInt() and 0xFF
        }
        return ((256 - (sum and 0xFF)) and 0xFF).toByte()
    }

    private const val HEX_CHARS = "0123456789abcdef"
}

