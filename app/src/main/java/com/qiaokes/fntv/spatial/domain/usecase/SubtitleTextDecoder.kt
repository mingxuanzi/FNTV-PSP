package com.qiaokes.fntv.spatial.domain.usecase

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Decodes raw subtitle bytes across UTF-8, UTF-16/32 (with or without BOM),
 * and common CJK / Western legacy encodings without corrupting valid UTF-8
 * or falling back to GB18030 on already-decoded UTF-8 replacement bytes.
 */
object SubtitleTextDecoder {
    private val utf8: Charset = Charsets.UTF_8
    private val utf16Le: Charset = Charsets.UTF_16LE
    private val utf16Be: Charset = Charsets.UTF_16BE
    private val utf32Le: Charset? = runCatching { Charset.forName("UTF-32LE") }.getOrNull()
    private val utf32Be: Charset? = runCatching { Charset.forName("UTF-32BE") }.getOrNull()

    private val legacyCandidates: List<CandidateCharset> by lazy {
        listOfNotNull(
            resolveCharset("GB18030")?.let { CandidateCharset(it, CharsetFamily.SIMPLIFIED_CHINESE) },
            resolveCharset("Big5")?.let { CandidateCharset(it, CharsetFamily.TRADITIONAL_CHINESE) },
            (resolveCharset("windows-31j") ?: resolveCharset("Shift_JIS"))
                ?.let { CandidateCharset(it, CharsetFamily.JAPANESE) },
            resolveCharset("EUC-KR")?.let { CandidateCharset(it, CharsetFamily.KOREAN) },
            resolveCharset("windows-1252")?.let { CandidateCharset(it, CharsetFamily.WESTERN) },
        )
    }

    // High-frequency dialogue characters that strongly separate GB18030 vs Big5
    // even on short single-line subtitle cues.
    private val commonSimplifiedChars: Set<Char> = (
        "的一是在不了有人这中大为上个国我以要他时来用们生到作地于出就分对成会可主发年动同工也能下过子说产种面而方后多定行学法所民得经" +
            "十三之进着等部度家电力里如水化高自二理起小物现实加量都两体制机当使点从业本去把性好应开它合还因由其些然前外天政四日那社义事平形相" +
            "全表间样与关各重新线内数正心反你明看原又么利比或但质气第向道命此变条只没结解问意建月公无系军很情者最立代想已通并提直题党程展五果" +
            "料象员革位入常文总次品式活设及管特件长求老头基资边流路级少图山统接知较将组见计别她手角期根论运农指几九区强放决西被干做必战先回则" +
            "任取据处队南给色光门即保治北造百规热领七海口东导器压志世金增争济阶油思术极交受联什认六共权收证改清己美再采转更单风切打白教速花带" +
            "安场身车例真务具万每目至达走积示议声报斗完类八离华名确才科张信马节话米整空元况今集温传土许步群广石记需段研界拉林律叫且究观越织装" +
            "影算低持音众书布复容儿须际商非验连断深难近矿千周委素技备半办青省列习响约支般史感劳便团往酸历市克何除消构府称太准精值号率族维划选" +
            "标写存候毛亲快效斯院查江型眼王按格养易置派层片始却专状育厂京识适属圆包火住调满县局照参红细引听该铁价严吗呢吧啊哦呀啦嗯喂请谢对船" +
            "舰贼盗击沉艘剩简字幕"
        ).toSet()

    private val commonTraditionalChars: Set<Char> = (
        "這說會時來國們對為還樣沒個點著裡過開當經現麼實動問學發應進體見長關電頭機處認與從業給後難將張帶變話種邊聲寫讀聽讓請謝妳嗎呢吧啊喔" +
            "啦囉愛戰艦隊擊兩敵盜賊裝備獨棟築傭歡簡繁體字幕無氣頭樣點進運遠還選達過道邊關開門間電雲靈風飛食馬魚鳥龍龜車軍轉輕載輪輸農醫藥鏡鐵" +
            "銀銅鋼錢錄錯鍵鎮鐘長門閃閉問閒開關聞閣閱讀課誰談調論請諸諾謝謹識警譯議護讓貝財貢貨責貴買費貼賀資賈賞賢賣質賴賺賽贈贏贊起趕趙趣趨" +
            "足跃跑跟跡路跳踏踐躍身車軌軍軒軟較輔輕輛輝輩輪輯輸轉辦辭農近返這進遠違連週運過達違遙適遭遮遲遷選遺避還邁邊邏那邦邪郵鄰鄉鄭鄧配酒" +
            "酷酸醉醒醜醫醬釋里重野量金針釣鈴銀銅銘銜銷錄錢錦錫錯鍋鍵鍾鎖鎮鏡鐘鐵鑒鑑長門閉開閏閒間閣閱闆闊關闡防阻阿附降限院陣除陪陰陳陸陽" +
            "隆隊階隔際障隨險隱隻雄雅集雇雙雜雞離難雨雪雲零雷電需震霜霧露霸霹靈青靜非靠面革鞋鞏韓音韻響頁頂頃項順須預頑頒頓頗領頭頰頸頻顆題" +
            "額顏願顛類顧顯風飄飛食飯飲飽飾養餐餘館首香馬駐駕駿騎騙騷驅驗驚骨體高髮鬆鬥鬧鬱鬼魂魅魔魚魯鮮鯉鳥鳳鳴鴨鴻鵝鷹鹽鹿麥麵麻黃黎黑默" +
            "點黨鼓鼠齊齋齒齡龍龐龜"
        ).toSet()

    private val commonKoreanHangul: Set<Char> = (
        "이가은는을를에의로도만와과하다서지나너우리그저것수있없안못네요죠습니세해했합겠보오말알잘더아어우으여야유" +
            "안녕감사사랑미안죄송잠깐기다려주세요정말진짜그래맞아아니왜뭐어디누구언제어떻무슨지금여기거기저기사람시간" +
            "세상마음생각이야기문제사실이유방법결과상태정도부분경우전부모두하나둘셋넷다섯여섯일곱여덟아홉열백천만억" +
            "들께부터까지처럼보다마다조차마저밖에뿐대로만큼동안때문위해대한통해따라함께같이다시또매우아주너무조금많이"
        ).toSet()

    private val assDrawingTagPattern = Regex("""\\p([0-9]+)(?![A-Za-z])""")
    private val htmlEntityPattern = Regex("""&(?:#(\d{1,7})|#x([0-9a-fA-F]{1,6})|([a-zA-Z]+));""")

    /** Fast, allocation-free strict UTF-8 validation on a byte range. */
    fun isValidUtf8(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Boolean {
        if (offset < 0 || length < 0 || offset + length > bytes.size) return false
        var i = offset
        val limit = offset + length
        while (i < limit) {
            val b0 = bytes[i].toInt() and 0xFF
            when {
                b0 < 0x80 -> i++
                b0 in 0xC2..0xDF -> {
                    if (i + 1 >= limit) return false
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    if ((b1 and 0xC0) != 0x80) return false
                    i += 2
                }
                b0 in 0xE0..0xEF -> {
                    if (i + 2 >= limit) return false
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80) return false
                    if (b0 == 0xE0 && b1 < 0xA0) return false // overlong
                    if (b0 == 0xED && b1 >= 0xA0) return false // UTF-16 surrogate
                    i += 3
                }
                b0 in 0xF0..0xF4 -> {
                    if (i + 3 >= limit) return false
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    val b3 = bytes[i + 3].toInt() and 0xFF
                    if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80 || (b3 and 0xC0) != 0x80) return false
                    if (b0 == 0xF0 && b1 < 0x90) return false // overlong
                    if (b0 == 0xF4 && b1 > 0x8F) return false // > U+10FFFF
                    i += 4
                }
                else -> return false
            }
        }
        return true
    }

    fun decode(bytes: ByteArray, declaredCharset: Charset? = null, languageHint: String? = null): String =
        decode(bytes, 0, bytes.size, declaredCharset, languageHint)

    fun decode(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        declaredCharset: Charset? = null,
        languageHint: String? = null,
    ): String {
        if (length <= 0 || offset < 0 || offset + length > bytes.size) return ""

        // 1. Deterministic BOM detection (check 4-byte UTF-32 before 2-byte UTF-16).
        if (length >= 3 &&
            (bytes[offset].toInt() and 0xFF) == 0xEF &&
            (bytes[offset + 1].toInt() and 0xFF) == 0xBB &&
            (bytes[offset + 2].toInt() and 0xFF) == 0xBF
        ) {
            return String(bytes, offset + 3, length - 3, utf8)
        }
        if (length >= 4 &&
            (bytes[offset].toInt() and 0xFF) == 0xFF &&
            (bytes[offset + 1].toInt() and 0xFF) == 0xFE &&
            bytes[offset + 2] == 0.toByte() &&
            bytes[offset + 3] == 0.toByte() &&
            utf32Le != null
        ) {
            return String(bytes, offset + 4, length - 4, utf32Le)
        }
        if (length >= 4 &&
            bytes[offset] == 0.toByte() &&
            bytes[offset + 1] == 0.toByte() &&
            (bytes[offset + 2].toInt() and 0xFF) == 0xFE &&
            (bytes[offset + 3].toInt() and 0xFF) == 0xFF &&
            utf32Be != null
        ) {
            return String(bytes, offset + 4, length - 4, utf32Be)
        }
        if (length >= 2 &&
            (bytes[offset].toInt() and 0xFF) == 0xFF &&
            (bytes[offset + 1].toInt() and 0xFF) == 0xFE
        ) {
            return String(bytes, offset + 2, length - 2, utf16Le)
        }
        if (length >= 2 &&
            (bytes[offset].toInt() and 0xFF) == 0xFE &&
            (bytes[offset + 1].toInt() and 0xFF) == 0xFF
        ) {
            return String(bytes, offset + 2, length - 2, utf16Be)
        }

        // 2. BOM-less UTF-16 heuristic (NUL-byte parity in ASCII headers/timestamps/spaces).
        detectBomlessUtf16(bytes, offset, length)?.let { detected ->
            return String(bytes, offset, length, detected)
        }

        // 3. Strict UTF-8 (never re-decode valid UTF-8 as GB18030 even if it contains U+FFFD).
        if (isValidUtf8(bytes, offset, length) && !containsNul(bytes, offset, length)) {
            return String(bytes, offset, length, utf8)
        }

        // 4. Respect an explicit non-default HTTP/container charset if it decodes cleanly.
        if (declaredCharset != null &&
            declaredCharset != utf8 &&
            declaredCharset != Charsets.US_ASCII &&
            declaredCharset != Charsets.ISO_8859_1
        ) {
            decodeStrict(bytes, offset, length, declaredCharset)?.let { return it }
        }

        // 5. Score legacy CJK / Western encodings on strictness, byte ranges, and script plausibility.
        val preferredFamily = familyFromLanguage(languageHint)
        val gb2312Level1Bonus = countGb2312Level1Pairs(bytes, offset, length)
        val big5Level1Bonus = countBig5Level1Pairs(bytes, offset, length)
        var bestText: String? = null
        var bestScore = Long.MIN_VALUE
        for (candidate in legacyCandidates) {
            val strict = decodeStrict(bytes, offset, length, candidate.charset)
            val text = strict ?: runCatching { String(bytes, offset, length, candidate.charset) }.getOrNull() ?: continue
            var score = scoreDecodedText(text, candidate.family, strictSuccess = strict != null)
            if (strict != null) {
                when (candidate.family) {
                    CharsetFamily.SIMPLIFIED_CHINESE -> score += gb2312Level1Bonus * 6L
                    CharsetFamily.TRADITIONAL_CHINESE -> score += big5Level1Bonus * 4L
                    else -> Unit
                }
            }
            if (preferredFamily != null && candidate.family == preferredFamily && strict != null) {
                score += 60L
            }
            if (score > bestScore) {
                bestScore = score
                bestText = text
            }
        }
        return bestText ?: String(bytes, offset, length, utf8)
    }

    /**
     * Removes ASS vector drawing payloads (`{\p1}m 0 0 l 100 0...{\p0}`) while
     * preserving ordinary dialogue text and non-drawing override tags (e.g. `\an8`).
     */
    fun stripAssDrawings(text: String): String {
        if (!text.contains("\\p", ignoreCase = false)) return text
        val out = StringBuilder(text.length)
        var i = 0
        var drawingMode = false
        while (i < text.length) {
            if (text[i] == '{') {
                val close = text.indexOf('}', i + 1)
                if (close < 0) {
                    if (!drawingMode) out.append(text, i, text.length)
                    break
                }
                val block = text.substring(i + 1, close)
                var lastP: Int? = null
                for (match in assDrawingTagPattern.findAll(block)) {
                    lastP = match.groupValues[1].toIntOrNull()
                }
                if (lastP != null) {
                    drawingMode = lastP > 0
                    val cleanedBlock = assDrawingTagPattern.replace(block, "")
                    if (!drawingMode && cleanedBlock.isNotEmpty()) {
                        out.append('{').append(cleanedBlock).append('}')
                    }
                } else if (!drawingMode) {
                    out.append(text, i, close + 1)
                }
                i = close + 1
            } else {
                val nextBrace = text.indexOf('{', i)
                val end = if (nextBrace < 0) text.length else nextBrace
                if (!drawingMode) {
                    out.append(text, i, end)
                }
                i = end
            }
        }
        return out.toString()
    }

    /** Decodes common HTML/WebVTT entities (`&amp;`, `&lt;`, `&nbsp;`, `&#...;`). */
    fun decodeHtmlEntities(text: String): String {
        if (!text.contains('&')) return text
        return htmlEntityPattern.replace(text) { match ->
            val dec = match.groupValues[1]
            val hex = match.groupValues[2]
            val named = match.groupValues[3]
            when {
                dec.isNotEmpty() -> dec.toIntOrNull()?.takeIf { it in 1..0x10FFFF }
                    ?.let { String(Character.toChars(it)) } ?: match.value
                hex.isNotEmpty() -> hex.toIntOrNull(16)?.takeIf { it in 1..0x10FFFF }
                    ?.let { String(Character.toChars(it)) } ?: match.value
                else -> when (named.lowercase()) {
                    "amp" -> "&"
                    "lt" -> "<"
                    "gt" -> ">"
                    "quot" -> "\""
                    "apos" -> "'"
                    "nbsp" -> " "
                    "lrm", "rlm" -> ""
                    else -> match.value
                }
            }
        }
    }

    /** Strips NUL and stray non-whitespace C0/C1 control characters. */
    fun stripControlChars(text: String): String {
        var needsClean = false
        for (ch in text) {
            val c = ch.code
            if ((c < 0x20 && c != '\n'.code && c != '\r'.code && c != '\t'.code) ||
                c == 0x7F || c in 0x80..0x9F || c == 0xFEFF
            ) {
                needsClean = true
                break
            }
        }
        if (!needsClean) return text
        val out = StringBuilder(text.length)
        for (ch in text) {
            val c = ch.code
            if ((c < 0x20 && c != '\n'.code && c != '\r'.code && c != '\t'.code) ||
                c == 0x7F || c in 0x80..0x9F || c == 0xFEFF
            ) {
                continue
            }
            out.append(ch)
        }
        return out.toString()
    }

    private fun containsNul(bytes: ByteArray, offset: Int, length: Int): Boolean {
        val end = offset + length
        for (i in offset until end) {
            if (bytes[i] == 0.toByte()) return true
        }
        return false
    }

    private fun detectBomlessUtf16(bytes: ByteArray, offset: Int, length: Int): Charset? {
        if (length < 4 || (length and 1) != 0) return null
        val samplePairs = minOf(length, 4096) / 2
        if (samplePairs < 2) return null
        var evenNulls = 0
        var oddNulls = 0
        for (pair in 0 until samplePairs) {
            val idx = offset + pair * 2
            if (bytes[idx] == 0.toByte()) evenNulls++
            if (bytes[idx + 1] == 0.toByte()) oddNulls++
        }
        val evenRatio = evenNulls.toFloat() / samplePairs
        val oddRatio = oddNulls.toFloat() / samplePairs
        return when {
            oddRatio >= 0.20f && evenRatio <= 0.05f -> utf16Le
            evenRatio >= 0.20f && oddRatio <= 0.05f -> utf16Be
            else -> null
        }
    }

    private fun decodeStrict(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? =
        runCatching {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
        }.getOrNull()

    private fun familyFromLanguage(language: String?): CharsetFamily? {
        val norm = language?.trim()?.lowercase()?.replace('_', '-').orEmpty()
        if (norm.isEmpty()) return null
        return when {
            norm.startsWith("zh-tw") || norm.startsWith("zh-hk") || norm.startsWith("zh-hant") ->
                CharsetFamily.TRADITIONAL_CHINESE
            norm.startsWith("zh") || norm == "chi" || norm == "zho" || norm == "chs" || norm == "sc" ->
                CharsetFamily.SIMPLIFIED_CHINESE
            norm == "cht" || norm == "tc" -> CharsetFamily.TRADITIONAL_CHINESE
            norm.startsWith("ja") || norm == "jpn" -> CharsetFamily.JAPANESE
            norm.startsWith("ko") || norm == "kor" -> CharsetFamily.KOREAN
            else -> null
        }
    }

    /** Counts byte pairs falling in GB2312 Level-1 (the 3,755 most common Simplified Chinese chars). */
    private fun countGb2312Level1Pairs(bytes: ByteArray, offset: Int, length: Int): Int {
        var count = 0
        var i = offset
        val limit = offset + minOf(length, 8192)
        while (i < limit) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 < 0x80) {
                i++
            } else if (i + 1 < limit) {
                val b1 = bytes[i + 1].toInt() and 0xFF
                if (b0 in 0xB0..0xD7 && b1 in 0xA1..0xFE) count++
                i += 2
            } else {
                break
            }
        }
        return count
    }

    /** Counts byte pairs in Big5 common Traditional Chinese range (especially trail 0x40..0x7E unique to Big5). */
    private fun countBig5Level1Pairs(bytes: ByteArray, offset: Int, length: Int): Int {
        var count = 0
        var i = offset
        val limit = offset + minOf(length, 8192)
        while (i < limit) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 < 0x80) {
                i++
            } else if (i + 1 < limit) {
                val b1 = bytes[i + 1].toInt() and 0xFF
                if (b0 in 0xA4..0xC6 && (b1 in 0x40..0x7E || b1 in 0xA1..0xFE)) {
                    count += if (b1 in 0x40..0x7E) 2 else 1
                }
                i += 2
            } else {
                break
            }
        }
        return count
    }

    private fun scoreDecodedText(text: String, family: CharsetFamily, strictSuccess: Boolean): Long {
        var score = if (strictSuccess) 1000L else 0L
        var consecutiveLatinHigh = 0
        var nonAsciiCount = 0
        var koreanHanjaCount = 0
        var koreanHangulCount = 0
        val limit = minOf(text.length, 8192)
        for (i in 0 until limit) {
            val ch = text[i]
            val code = ch.code
            if (code < 0x80) {
                consecutiveLatinHigh = 0
                if (code < 0x20 && ch != '\n' && ch != '\r' && ch != '\t') score -= 40
                continue
            }
            nonAsciiCount++
            when {
                ch == '\uFFFD' -> {
                    consecutiveLatinHigh = 0
                    score -= 200
                }
                code in 0x0080..0x009F -> {
                    consecutiveLatinHigh = 0
                    score -= 40
                }
                code in 0xE000..0xF8FF -> {
                    consecutiveLatinHigh = 0
                    score -= 30
                }
                code in 0x3040..0x30FF -> { // Hiragana & Katakana
                    consecutiveLatinHigh = 0
                    score += if (family == CharsetFamily.JAPANESE) 14 else 4
                }
                code in 0xAC00..0xD7AF -> { // Hangul syllables
                    consecutiveLatinHigh = 0
                    koreanHangulCount++
                    score += if (family == CharsetFamily.KOREAN) {
                        if (ch in commonKoreanHangul) 16 else 2
                    } else {
                        2
                    }
                }
                code in 0x3000..0x303F || code in 0xFF01..0xFF5E ||
                    ch == '…' || ch == '—' || ch == '“' || ch == '”' || ch == '‘' || ch == '’' -> {
                    consecutiveLatinHigh = 0
                    score += 8
                }
                code in 0x4E00..0x9FFF -> { // CJK Unified Ideographs
                    consecutiveLatinHigh = 0
                    if (family == CharsetFamily.KOREAN) {
                        // Modern Korean subtitles almost never mix Hanja with Hangul;
                        // GBK/Big5 bytes decoded as EUC-KR produce dense Hangul+Hanja noise.
                        koreanHanjaCount++
                        score -= 10
                    } else {
                        score += when {
                            family == CharsetFamily.SIMPLIFIED_CHINESE && ch in commonSimplifiedChars -> 12
                            family == CharsetFamily.TRADITIONAL_CHINESE && ch in commonTraditionalChars -> 12
                            ch in commonSimplifiedChars || ch in commonTraditionalChars -> 6
                            else -> 1
                        }
                    }
                }
                code in 0xFF61..0xFF9F || code in 0x3400..0x4DBF || code in 0x2E80..0x2FDF ||
                    code in 0x2500..0x25FF || code in 0xF900..0xFAFF -> {
                    consecutiveLatinHigh = 0
                    score -= 10
                }
                code in 0x00A0..0x024F || code in 0x2013..0x203A -> {
                    consecutiveLatinHigh++
                    if (family == CharsetFamily.WESTERN) {
                        // Real Western prose uses isolated accented letters; raw CJK bytes
                        // decoded as Windows-1252 form dense runs of consecutive high bytes.
                        score += if (consecutiveLatinHigh == 1) 4 else -12
                    } else {
                        score -= 6
                    }
                }
                else -> {
                    consecutiveLatinHigh = 0
                    score -= 4
                }
            }
        }
        if (family == CharsetFamily.KOREAN && koreanHanjaCount > 0 && koreanHangulCount > 0) {
            score -= koreanHanjaCount * 16L
        }
        // If Western only survived because Windows-1252 rarely throws, avoid beating
        // a valid CJK decode when non-ASCII bytes are dense mojibake.
        if (family == CharsetFamily.WESTERN && nonAsciiCount > 0) {
            score -= 20
        }
        return score
    }

    private fun resolveCharset(name: String): Charset? =
        runCatching { Charset.forName(name) }.getOrNull()

    private enum class CharsetFamily {
        SIMPLIFIED_CHINESE,
        TRADITIONAL_CHINESE,
        JAPANESE,
        KOREAN,
        WESTERN,
    }

    private data class CandidateCharset(
        val charset: Charset,
        val family: CharsetFamily,
    )
}
