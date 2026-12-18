package dev.freefall.android

/** How much the agent may do on its own. */
enum class Mode(val key: String) {
    /** Shows the first step it would take, with a marker, and acts nowhere. */
    DRY_RUN("dry"),
    /** Asks before every step. */
    ASK_EACH("ask"),
    /** Acts; asks first only for steps that send, pay, delete, call... */
    ACT("act");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: DRY_RUN
    }
}

/** What the gate decides for one step. */
sealed class Verdict {
    object Allow : Verdict()
    data class Confirm(val why: String) : Verdict()
    data class Refuse(val why: String) : Verdict()
}

/**
 * The safety gate, as Freefall's brain has one: steps that cannot be taken
 * back ask first, typing into a password field is refused, and the agent
 * never touches Freefall itself or the system's settings for accessibility.
 */
object Safety {
    /** Words on a control that mean "this cannot be taken back" (English, French, Arabic, Darija, Spanish). */
    private val RISKY = listOf(
        "send", "pay", "buy", "purchase", "order", "checkout", "check out", "place order", "delete", "remove",
        "uninstall", "transfer", "confirm", "call", "dial", "publish", "post", "share", "subscribe", "reset",
        "erase", "format", "wipe", "log out", "logout", "sign out", "submit", "book", "reserve", "donate", "withdraw",
        "envoyer", "payer", "acheter", "commander", "supprimer", "effacer", "virement", "confirmer", "appeler",
        "publier", "partager", "valider", "réserver",
        "إرسال", "ارسال", "أرسل", "ارسل", "ادفع", "دفع", "شراء", "اشتر", "حذف", "احذف", "مسح", "امسح", "تحويل",
        "تأكيد", "تاكيد", "أكد", "اتصال", "اتصل", "نشر", "انشر", "مشاركة", "شارك", "اشترك", "خلص", "صيفط",
        "enviar", "pagar", "comprar", "eliminar", "borrar", "llamar",
    )

    /** Packages the agent never acts in: its own app and the screens that grant permissions. */
    val PROTECTED_PACKAGES = setOf("dev.freefall.android", "com.android.settings.accessibility")

    fun riskyWord(label: String): String? {
        val l = label.lowercase()
        return RISKY.firstOrNull { w ->
            val i = l.indexOf(w)
            // Whole words for Latin script ("post" not in "postcode"); Arabic matches inside words (prefixes).
            i >= 0 && (w.first().code > 0x7f || (boundary(l, i - 1) && boundary(l, i + w.length)))
        }
    }

    private fun boundary(s: String, i: Int) = i < 0 || i >= s.length || !s[i].isLetterOrDigit()

    /** The element an action points at, if any. */
    fun target(action: Action, elements: List<UiElement>): UiElement? = when (action) {
        is Action.Tap -> action.id?.let { id -> elements.firstOrNull { it.id == id } }
            ?: if (action.x != null && action.y != null) Protocol.elementAt(elements, action.x, action.y) else null
        is Action.LongPress -> action.id?.let { id -> elements.firstOrNull { it.id == id } }
            ?: if (action.x != null && action.y != null) Protocol.elementAt(elements, action.x, action.y) else null
        is Action.Type -> action.id?.let { id -> elements.firstOrNull { it.id == id } } ?: elements.firstOrNull { it.focused && it.editable }
        is Action.Scroll -> action.id?.let { id -> elements.firstOrNull { it.id == id } }
        else -> null
    }

    fun check(action: Action, elements: List<UiElement>, mode: Mode, packageName: String?): Verdict {
        if (packageName != null && packageName in PROTECTED_PACKAGES && action !is Action.Done && action !is Action.Ask &&
            action !is Action.Global && action !is Action.OpenApp && action !is Action.Wait
        ) {
            return Verdict.Refuse("Freefall does not act inside $packageName")
        }
        val target = target(action, elements)
        val pointedId = when (action) {
            is Action.Tap -> action.id
            is Action.LongPress -> action.id
            is Action.Type -> action.id
            is Action.Scroll -> action.id
            else -> null
        }
        if (pointedId != null && target == null) return Verdict.Refuse("there is no element [$pointedId] on this screen")
        if (action is Action.Type && target?.password == true) {
            return Verdict.Refuse("typing into a password field is not allowed; type it yourself")
        }
        val risky = when (action) {
            is Action.Tap, is Action.LongPress -> target?.let { riskyWord(it.label) }?.let { "\"${clip(target.label, 40)}\" ($it)" }
            is Action.Type -> if (action.submit) "pressing Enter after typing can send it" else null
            else -> null
        }
        if (action is Action.Done || action is Action.Ask || action is Action.Wait) return Verdict.Allow
        return when {
            risky != null -> Verdict.Confirm("${action.describe()}: $risky")
            mode == Mode.ASK_EACH -> Verdict.Confirm(action.describe() + (target?.let { " on \"${clip(it.label, 40)}\"" } ?: ""))
            else -> Verdict.Allow
        }
    }
}
