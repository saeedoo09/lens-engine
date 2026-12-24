package com.example.engine.processing

/**
 * Central filter for system/service notices that must never be trained.
 *
 * Plain-text Telegram exports (for example `User 6089024441 changed name from A to B`)
 * pass through [PlainTxtParser] as ordinary lines, while JSON exports usually mark them
 * with `type: "service"`. Applying this filter inside [TextProcessor] covers every format.
 */
object SystemMessageFilter {
    private val SPACE = Regex("""\s+""")
    private val BIDI_AND_FORMAT = Regex("""[\u200B-\u200F\u202A-\u202E\u2060-\u206F\uFEFF\u061C]""")

    private val SYSTEM_EN_PATTERNS = listOf(
        // Telegram plain-text export service lines, with or without a numeric id.
        Regex("""^(?:user|chat)\s+-?\d+\s+.*$"""),
        Regex("""^(?:user|chat)\s+(?:changed|joined|left|added|removed|deleted|pinned|unpinned|created|promoted|demoted|shared|invited|kicked|blocked|unblocked|started|ended|converted|upgraded|was|is)\b.*$"""),
        Regex("""^user\s+(?:changed|joined|left|added|removed|deleted|pinned|unpinned|created|promoted|demoted|shared|invited|kicked|blocked|unblocked|started|ended|converted|upgraded)\b.*$"""),
        Regex("""^chat\s+(?:changed|joined|left|added|removed|deleted|pinned|unpinned|created|promoted|demoted|shared|invited|kicked|blocked|unblocked|started|ended|converted|upgraded)\b.*$"""),
        Regex("""^(?:messages and calls are end-to-end encrypted|messages are end-to-end encrypted|end-to-end encryption).*$"""),
        Regex("""^(?:you\s+)?(?:created|joined|left|were added to|were removed from|added|removed|pinned|unpinned|changed)\b.*\b(?:group|channel|chat|supergroup)\b.*$"""),
        Regex("""^.+?\b(?:joined|left)\s+(?:the\s+)?(?:group|channel|chat|supergroup|community)\b.*$"""),
        Regex("""^.+?\b(?:was\s+)?(?:added|removed|invited|kicked)\s+(?:to|from|by)\s+(?:the\s+)?(?:group|channel|chat|supergroup)\b.*$"""),
        Regex("""^.+?\bwas\s+(?:promoted|demoted)\b.*$"""),
        Regex("""^.+?\bis now (?:an?\s+)?(?:admin|administrator|owner)\b.*$"""),
        Regex("""^.+?\bchanged\s+(?:the\s+)?(?:group|chat|channel)\s+(?:name|subject|photo|icon|description)\b.*$"""),
        Regex("""^.+?\bchanged\s+(?:their|his|her|the)\s+(?:phone number|name|username)\b.*$"""),
        Regex("""^.+?\bchanged\s+(?:name|username|phone number)\s+(?:from|to)\b.*$"""),
        Regex("""^.+?\bpinned\s+(?:a\s+)?message\b.*$"""),
        Regex("""^.+?\bchanged\s+(?:the\s+)?subject\b.*$"""),
        Regex("""^.+?\bcreated\s+(?:this\s+)?(?:group|channel|supergroup)\b.*$"""),
        Regex("""^.+?\b(?:deleted|removed)\s+(?:this\s+)?(?:message|photo|group photo)\b.*$"""),
        Regex("""^(?:this\s+)?message\s+(?:was\s+)?deleted\b.*$"""),
        Regex("""^you\s+deleted\s+this\s+message\b.*$"""),
        Regex("""^.*\b(?:missed|unanswered)\s+(?:voice|video)\s+call\b.*$"""),
        Regex("""^.+?\bsecurity\s+code\s+(?:with\s+.+?\s+)?changed\b.*$"""),
        Regex("""^<media omitted>$|^image omitted$|^video omitted$|^audio omitted$|^sticker omitted$|^document omitted$|^gif omitted$|^null$""")
    )

    private val SYSTEM_AR_PATTERNS = listOf(
        Regex("""(?:المستخدم|الدردشة|المجموعة)\s+-?\d+"""),
        Regex("""(?:قام|قامت)\s+.{1,40}?(?:تغيير|تعديل)\s+(?:الاسم|اسم المستخدم|الصورة|الوصف|الموضوع|النص)"""),
        Regex("""(?:تغيير|تعديل)\s+(?:الاسم|اسم المستخدم|الصورة|الوصف|الموضوع|النص)"""),
        Regex("""(?:غيّر|غير|غيّرت|غيرت)\s+(?:الاسم|اسم المستخدم|اسمه|اسمها|صورته|صورتها|صورة|وصف)"""),
        Regex("""(?:انضم|انضمت|انضم\s+إلى|انضم\s+الى).*(?:المجموعة|القناة|الدردشة|الرابط)"""),
        Regex("""(?:غادر|غادرت|خرج|خرجت)\s+.*?(?:المجموعة|القناة|الدردشة)"""),
        Regex("""(?:تم|تمت)\s+(?:إضافة|اضافة|إزالة|ازالة|ترقية|تخفيض|تثبيت|حذف|تغيير|تعديل)(?:\s|$)"""),
        Regex("""الرسائل\s+والمكالمات\s+مشفرة"""),
        Regex("""(?:هذه\s+الرسالة|الرسالة)\s+محذوفة|تم\s+حذف\s+هذه\s+الرسالة"""),
        Regex("""(?:وسائط|الوسائط)\s+غير\s+مضمنة"""),
        Regex("""أصبح\s+.*(?:مشرفا|مشرفًا|مالكا|مالكًا)"""),
        Regex("""(?:دعوة|رابط\s+الدعوة).*(?:انضم|انضمت)""")
    )

    // N-gram marker phrases that should never appear together in seed_*.tsv / trained_*.tsv.
    private val EN_NGRAM_MARKERS = listOf(
        "changed name", "changed username", "name from", "username from",
        "changed the group", "changed group", "changed this group", "changed the subject",
        "group photo", "group icon", "group description",
        "pinned message", "pinned a message", "pinned the message",
        "joined the group", "joined group", "joined the chat", "joined the channel",
        "left the group", "left group", "left the chat", "left the channel",
        "added to group", "added to the group", "removed from group", "removed from the group",
        "was promoted", "was demoted", "is now admin",
        "now an admin", "now admin", "created group", "created this group",
        "end to end encrypted", "end-to-end encrypted", "messages and calls",
        "message was deleted", "this message was deleted", "deleted this message",
        "media omitted", "invite link", "changed phone",
        "security code", "security code changed", "promoted to admin",
        "missed voice call", "missed video call"
    )

    private val AR_NGRAM_MARKERS = listOf(
        "تم حذف", "تمت إضافة", "تم إضافة", "تم تثبيت", "تمت ترقية",
        "غادر المجموعة", "غادرت المجموعة", "انضم إلى", "انضم الى",
        "تغيير الاسم", "غير الاسم", "غيّر الاسم", "تغيير اسم", "اسم المستخدم",
        "الرسائل والمكالمات", "مشفرة تماما", "مشفرة تمامًا", "رابط الدعوة",
        "قام بتغيير", "تم تغيير", "هذه الرسالة محذوفة", "الوسائط غير مضمنة"
    )

    /** Returns true when [raw] is a platform/system/service notice rather than a human message. */
    fun isSystemMessage(raw: String): Boolean {
        if (raw.isBlank()) return false
        val text = TextProcessor.decodeHtmlEntities(raw)
            .replace(BIDI_AND_FORMAT, "")
            .replace(SPACE, " ")
            .trim()
            .trim('"', '\'', '“', '”', '«', '»')
        if (text.isEmpty()) return false
        val low = text.lowercase()
        if (SYSTEM_EN_PATTERNS.any { it.matches(low) }) return true
        if (SYSTEM_AR_PATTERNS.any { it.containsMatchIn(text) }) return true
        return false
    }

    /**
     * Checks n-gram tokens from a TSV output line. Used by both the training output filter and
     * the post-training quality report so a system phrase can never slip into seed_*.tsv.
     */
    fun isSystemTrainedTokens(lang: String, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return false
        val cleaned = tokens.map { it.trim().lowercase() }.filter { it.isNotEmpty() && it != TextProcessor.START_MARKER }
        if (cleaned.isEmpty()) return false
        val joined = cleaned.joinToString(" ")
        if (isSystemMessage(joined)) return true
        val spaced = " $joined "
        val markers = if (lang == "ar") AR_NGRAM_MARKERS else EN_NGRAM_MARKERS
        if (markers.any { marker -> spaced.contains(" $marker ") || joined == marker }) return true
        // Catch `User 123 changed ...` / `Chat 123 ...` fragments even if split into tokens.
        if (Regex("""(?:^|\s)(?:user|chat)\s+-?\d+(?:\s|$)""").containsMatchIn(joined)) return true
        return false
    }
}
