package live.geargrid.phone.sms

import org.junit.Assert.assertEquals
import org.junit.Test

class SmsSegmenterTest {

    @Test
    fun detectsGsm7AndSplitsAt160And153() {
        val exact160 = "A".repeat(160)
        assertEquals(SmsSegmenter.Encoding.GSM7, SmsSegmenter.detectEncoding(exact160))
        assertEquals(1, SmsSegmenter.segmentCount(exact160))
        assertEquals(1, SmsSegmenter.split(exact160).size)

        val chars161 = "A".repeat(161)
        assertEquals(2, SmsSegmenter.segmentCount(chars161))
        val parts = SmsSegmenter.split(chars161)
        assertEquals(2, parts.size)
        assertEquals(153, parts[0].length)
        assertEquals(8, parts[1].length)
    }

    @Test
    fun detectsSinhalaAsUcs2AndSplitsAt70And67() {
        val shortSinhala = "ආයුබෝවන්, ඔබගේ යන්ත්‍ර කුලී බිල්පත පිළිබඳ මතක් කිරීමකි."
        assertEquals(SmsSegmenter.Encoding.UCS2, SmsSegmenter.detectEncoding(shortSinhala))
        assertEquals(1, SmsSegmenter.segmentCount(shortSinhala))
        assertEquals(listOf(shortSinhala), SmsSegmenter.split(shortSinhala))

        val exact70 = "අ".repeat(70)
        assertEquals(1, SmsSegmenter.segmentCount(exact70))
        assertEquals(1, SmsSegmenter.split(exact70).size)

        val chars71 = "අ".repeat(71)
        assertEquals(2, SmsSegmenter.segmentCount(chars71))
        val twoParts = SmsSegmenter.split(chars71)
        assertEquals(2, twoParts.size)
        assertEquals(67, twoParts[0].length)
        assertEquals(4, twoParts[1].length)

        // 3 segments in Sinhala: 67 + 67 + 16 = 150 chars
        val chars150 = "අ".repeat(150)
        assertEquals(3, SmsSegmenter.segmentCount(chars150))
        val threeParts = SmsSegmenter.split(chars150)
        assertEquals(3, threeParts.size)
        assertEquals(chars150, threeParts.joinToString(""))
    }
}
