package com.mobileskydive.app

// The safety rules. Pure, so they are unit tested.

private val SENSITIVE = Regex(
    "\\b(send|pay|buy|purchase|checkout|check out|place (your )?order|order now|book now|donate|transfer|subscribe|" +
        "delete|erase|remove|uninstall|install|reset|post|publish|share|submit|confirm|call|allow|approve|grant|" +
        "sign out|log ?out|password for|use (saved )?password)\\b", // the last two fill in a saved password
    RegexOption.IGNORE_CASE,
)
private val SENSITIVE_IDS = setOf("send", "pay", "buy", "purchase", "checkout", "delete")
private val GENERIC_YES = Regex("^(ok|okay|yes|continue|done|proceed|agree|accept)\\W*$", RegexOption.IGNORE_CASE)
private val CAMEL = Regex("([a-z])([A-Z])")

/** [own] is this app: Claude must not pair computers or edit its own blocked list. */
fun isBlocked(pkg: String, parts: List<String>, own: String) =
    pkg == own || parts.any { pkg.contains(it, ignoreCase = true) }

/** True if tapping [e] probably sends, pays, deletes or similar. [others]: what else its window shows. */
fun isSensitive(e: Element, others: List<Element> = emptyList()): Boolean {
    if ("input" in e.flags) return false // tapping a text field only focuses it
    val m = SENSITIVE.find(e.label)
    // In long labels (a chat row, a paragraph) the word only counts at the very start.
    if (m != null && (e.label.length <= 40 || m.range.first == 0)) return true
    if (e.resId.replace(CAMEL, "$1_$2").lowercase().split("_").any { it in SENSITIVE_IDS }) return true
    // "OK" in a small dialog that says "Delete this chat?"
    return GENERIC_YES.containsMatchIn(e.label) && others.size <= 15 && others.any { SENSITIVE.containsMatchIn(it.label) }
}

/** Is this android.text.InputType a password or PIN field, also when the password is shown? */
fun isSecretField(inputType: Int): Boolean {
    val variation = inputType and 0xFF0
    return when (inputType and 0xF) {
        1 -> variation in setOf(0x80, 0x90, 0xE0) // text: password, visible password, web password
        2 -> variation == 0x10                    // number: password
        else -> false
    }
}

/** The IME action to run for Enter, or null when it might send something. */
fun safeEnterAction(imeOptions: Int): Int? =
    (imeOptions and 0xFF).takeIf { it in setOf(2, 3, 5, 6, 7) } // go, search, next, done, previous

/** Strictly a web address, so no intent:, tel:, content: and so on. */
fun isWebUrl(url: String) = Regex("https?://[^\\s/?#]+\\S*", RegexOption.IGNORE_CASE).matches(url)
