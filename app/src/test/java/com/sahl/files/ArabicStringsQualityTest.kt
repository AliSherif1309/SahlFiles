package com.sahl.files

import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Test
import org.w3c.dom.Element

class ArabicStringsQualityTest {
    private fun strings(locale: String): Map<String, String> {
        val base = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .flatMap { sequenceOf(File(it, "src/main/res"), File(it, "app/src/main/res")) }
            .first { File(it, "values/strings.xml").isFile }
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }
        val nodes = factory.newDocumentBuilder().parse(File(base, "$locale/strings.xml"))
            .getElementsByTagName("string")
        val result = linkedMapOf<String, String>()
        for (i in 0 until nodes.length) {
            val element = nodes.item(i) as Element
            val key = element.getAttribute("name")
            check(key.isNotBlank() && !result.containsKey(key)) { "$locale: duplicate or empty key $key" }
            result[key] = element.textContent
        }
        return result
    }

    private val placeholder = Regex("%(?:(\\d+)\\$)?([-#+ 0,(<]*)(\\d*)(?:\\.(\\d+))?([tT][a-zA-Z]|[a-zA-Z%])")
    private fun formats(value: String): List<String> {
        var next = 1
        var previous = 0
        return placeholder.findAll(value).map {
            val conversion = it.groupValues[5]
            if (conversion == "%" || conversion == "n") conversion
            else {
                val index = if ('<' in it.groupValues[2]) previous else it.groupValues[1].toIntOrNull() ?: next++
                previous = index
                "$index:$conversion"
            }
        }.sorted().toList()
    }

    private val corrections = mapOf(
        "اعدادات" to "إعدادات", "اشعارات" to "إشعارات", "اضافة" to "إضافة",
        "الغاء" to "إلغاء", "اغلاق" to "إغلاق", "انشاء" to "إنشاء",
        "ايقاف" to "إيقاف", "اظهار" to "إظهار", "اخفاء" to "إخفاء",
        "اعادة" to "إعادة", "ارسال" to "إرسال", "اذن" to "إذن",
        "امس" to "أمس", "او" to "أو", "اكثر" to "أكثر", "اقل" to "أقل",
        "افضل" to "أفضل", "اسبوع" to "أسبوع", "اخرى" to "أخرى",
        "إضافه" to "إضافة", "اضافه" to "إضافة", "المشاركه" to "المشاركة",
        "إعاده" to "إعادة", "اعاده" to "إعادة",
        "أخري" to "أخرى", "اخري" to "أخرى", "الي" to "إلى",
        "الإعدادت" to "الإعدادات", "داكنه" to "داكنة"
    )

    private fun issues(value: String): List<String> {
        val problems = mutableListOf<String>()
        val arabicWords = Regex("[\\p{IsArabic}&&\\p{L}]+")
        for (match in arabicWords.findAll(value)) {
            val word = match.value
            val candidates = listOf(word, word.removePrefix("ال"), word.removePrefix("و"),
                word.removePrefix("و").removePrefix("ال"))
            val wrong = candidates.firstOrNull { it in corrections }
            if (wrong != null) problems.add("$word: use " + corrections[wrong])
        }
        val prose = value.replace(Regex("https?://\\S+"), "")
        if (Regex("[\\p{IsArabic}&&\\p{L}]\\s*[,;?]|[,;?]\\s*[\\p{IsArabic}&&\\p{L}]").containsMatchIn(prose)) {
            problems.add("Use Arabic punctuation (، ؛ ؟) next to Arabic prose")
        }
        return problems
    }

    @Test
    fun arabicStringsMatchEnglishKeysAndFormats() {
        val english = strings("values")
        val arabic = strings("values-ar")
        check(english.keys == arabic.keys) {
            "Missing Arabic: " + (english.keys - arabic.keys) + "; extra Arabic: " + (arabic.keys - english.keys)
        }
        for ((key, value) in arabic) {
            check(value.isNotBlank()) { "$key: empty Arabic translation" }
            check(formats(english.getValue(key)) == formats(value)) { "$key: format placeholders differ" }
        }
    }

    @Test
    fun arabicStringsUseStandardOrthographyAndPunctuation() {
        val errors = strings("values-ar").flatMap { (key, value) ->
            issues(value).map { "$key: $it" }
        }
        check(errors.isEmpty()) { errors.joinToString("\n") }
    }

    @Test
    fun qualityRulesDetectRegressions() {
        check(issues("اعدادات، اضافه؟").isNotEmpty())
        check(issues("إعدادات, إضافة?").isNotEmpty())
        check(issues("الإعدادات، إضافة؛ أخرى؟").isEmpty())
        check(formats("%1\$s %2\$d") == formats("%2\$d %1\$s"))
        check(formats("%1\$s") != formats("%1\$d"))
    }
}
