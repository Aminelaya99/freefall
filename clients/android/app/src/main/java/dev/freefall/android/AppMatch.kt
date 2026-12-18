package dev.freefall.android

import java.text.Normalizer

/** Finds an installed app by the name the model or the user said. */
object AppMatch {
    /** Common spoken names for apps whose label differs (Arabic and Darija included). */
    private val ALIASES = mapOf(
        "واتساب" to "whatsapp", "الواتساب" to "whatsapp", "واتس" to "whatsapp",
        "يوتيوب" to "youtube", "فيسبوك" to "facebook", "انستغرام" to "instagram", "انستا" to "instagram",
        "تيك توك" to "tiktok", "خرائط" to "maps", "الخرائط" to "maps", "كروم" to "chrome", "جيميل" to "gmail",
        "الكاميرا" to "camera", "كاميرا" to "camera", "الإعدادات" to "settings", "الاعدادات" to "settings",
        "الرسائل" to "messages", "رسائل" to "messages", "الهاتف" to "phone", "تيليغرام" to "telegram",
        "المنبه" to "clock", "الساعة" to "clock", "الحاسبة" to "calculator", "الصور" to "photos",
        "paramètres" to "settings", "réglages" to "settings", "appareil photo" to "camera", "horloge" to "clock",
        "calculatrice" to "calculator",
    )

    fun normalize(s: String): String =
        Normalizer.normalize(s.lowercase().trim(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^\\p{L}\\p{N} ]"), "").replace(Regex("\\s+"), " ").trim()

    /** (label, package) of the best match, or null. Exact label first, then prefix, then contains. */
    fun best(name: String, apps: List<Pair<String, String>>): Pair<String, String>? {
        val raw = normalize(name)
        val wanted = ALIASES[name.trim().lowercase()]?.let { normalize(it) } ?: raw
        if (wanted.isEmpty()) return null
        val scored = apps.mapNotNull { app ->
            val l = normalize(app.first)
            val score = when {
                l == wanted -> 4
                l.startsWith(wanted) || wanted.startsWith(l) && l.length >= 3 -> 3
                l.contains(wanted) -> 2
                app.second.lowercase().contains(wanted.replace(" ", "")) -> 1
                else -> 0
            }
            if (score > 0) Triple(app, score, l.length) else null
        }
        return scored.sortedWith(compareByDescending<Triple<Pair<String, String>, Int, Int>> { it.second }.thenBy { it.third })
            .firstOrNull()?.first
    }
}
