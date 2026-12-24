package org.willcodes.bitbrains.ui.comment

import org.willcodes.bitbrains.core.model.User

/**
 * Display names for the mentions in comment bodies. Bitbucket keeps a mention as written: `@{account id}`,
 * `@{uuid}` or `@nickname`. A mention of a person known here is shown as a mention of their display name.
 */
internal fun interface MentionDirectory {
    /** The display name of the user with Atlassian account id [accountId], or null when unknown. */
    fun displayName(accountId: String): String?

    /** The display name of the user with Bitbucket uuid [uuid] (with or without braces, any letter case), or null. */
    fun nameOfUuid(uuid: String): String? = null

    /**
     * The person whose nickname is written in [text] from [start] (just after an `@`), as their display name and the
     * nickname's length there; the longest known nickname wins, ignoring case, and it must end at a word's end. Null
     * when no known nickname is written there, or when it is the nickname of more than one person known here.
     */
    fun nicknameAt(text: CharSequence, start: Int): Pair<String, Int>? = null

    /**
     * This directory, falling back to [other] for people it does not know. Two directories of people ([of]) become one
     * of all of them, so a nickname two of them share is known to be ambiguous.
     */
    fun orElse(other: MentionDirectory): MentionDirectory {
        if (this is People && other is People) return of(people + other.people)
        val first = this
        return object : MentionDirectory {
            override fun displayName(accountId: String): String? = first.displayName(accountId) ?: other.displayName(accountId)
            override fun nameOfUuid(uuid: String): String? = first.nameOfUuid(uuid) ?: other.nameOfUuid(uuid)
            override fun nicknameAt(text: CharSequence, start: Int): Pair<String, Int>? {
                val mine = first.nicknameAt(text, start)
                val theirs = other.nicknameAt(text, start)
                return if (theirs != null && (mine == null || theirs.second > mine.second)) theirs else mine
            }
        }
    }

    companion object {
        /** Knows no one: every mention stays as written. */
        val NONE: MentionDirectory = MentionDirectory { null }

        /**
         * Names from [users] (pull request participants, comment authors), by account id, uuid and nickname; each person
         * once, by uuid. A nickname that two different people have (also differing only in letter case) names no one.
         */
        fun of(users: Iterable<User>): MentionDirectory {
            val people = users.distinctBy { uuidKey(it.uuid) }.filter { cleanName(it.displayName).isNotEmpty() }
            return if (people.isEmpty()) NONE else People(people)
        }

        /** True when [text] has the form of an Atlassian account id: `number:hex-with-dashes`, or 24 hex digits. */
        fun isAccountId(text: String): Boolean = ACCOUNT_ID.matches(text)

        private val ACCOUNT_ID = Regex("""\d{1,10}:[0-9a-fA-F-]{8,64}|[0-9a-fA-F]{24}""")

        /** Marks a nickname more than one person has. */
        private const val AMBIGUOUS = ""

        private class People(val people: List<User>) : MentionDirectory {
            private val byAccount = HashMap<String, String>()
            private val byUuid = HashMap<String, String>()
            private val byNickname = HashMap<String, Pair<String, String>>()
            private val nicknameLengths: List<Int>

            init {
                for (user in people) {
                    val name = cleanName(user.displayName)
                    val uuid = uuidKey(user.uuid)
                    user.accountId?.let { byAccount[it] = name }
                    byUuid[uuid] = name
                    val nickname = user.nickname?.let(::cleanName)?.takeIf { it.isNotEmpty() && it.length <= MAX_NAME_LENGTH }?.lowercase() ?: continue
                    val known = byNickname[nickname]
                    byNickname[nickname] = if (known == null || known.first == uuid) uuid to name else uuid to AMBIGUOUS
                }
                nicknameLengths = byNickname.keys.map { it.length }.distinct().sortedDescending()
            }

            override fun displayName(accountId: String): String? = byAccount[accountId]

            override fun nameOfUuid(uuid: String): String? = byUuid[uuidKey(uuid)]

            override fun nicknameAt(text: CharSequence, start: Int): Pair<String, Int>? {
                for (length in nicknameLengths) {
                    val end = start + length
                    if (end > text.length || isNicknameChar(text.getOrNull(end))) continue
                    val (_, name) = byNickname[text.substring(start, end).lowercase()] ?: continue
                    // An ambiguous nickname is not read as a shorter one either: the mention stays as written.
                    return if (name == AMBIGUOUS) null else name to length
                }
                return null
            }
        }

        /** True when [text] has the form of a Bitbucket uuid, with or without braces. */
        fun isUuid(text: String): Boolean = UUID.matches(text.removeSurrounding("{", "}"))

        private fun uuidKey(uuid: String): String = uuid.trim().removeSurrounding("{", "}").lowercase()

        /** Characters that continue a nickname: a nickname mention must not stop in the middle of a longer word. */
        private fun isNicknameChar(c: Char?): Boolean = c != null && (c.isLetterOrDigit() || c == '_' || c == '-')

        private val UUID = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")

        /**
         * Names read from Bitbucket's own rendering of a comment ([org.willcodes.bitbrains.core.model.RichText.html]),
         * which writes each resolved mention as an element carrying `data-atlassian-id` around `@name`. Only the names
         * are taken, as text; nothing else of that rendering is used.
         */
        fun fromRenderedHtml(html: String?): MentionDirectory {
            if (html.isNullOrEmpty()) return NONE
            val names = RENDERED_MENTION.findAll(html.take(MAX_RENDERED_LENGTH)).mapNotNull { match ->
                val name = cleanName(decodeBasicEntities(match.groupValues[2]))
                if (name.isEmpty()) null else match.groupValues[1] to name
            }.toMap()
            return if (names.isEmpty()) NONE else MentionDirectory { names[it] }
        }

        private const val MAX_NAME_LENGTH = 80
        private const val MAX_RENDERED_LENGTH = 200_000
        private val RENDERED_MENTION = Regex("""data-atlassian-id="([^"<>]{1,128})"[^<>]*>@([^<>]{1,100})</span>""")

        /** Names are text: control characters become spaces, runs of spaces collapse, and length is bounded. Callers escape them. */
        private fun cleanName(name: String): String =
            name.map { if (it.isISOControl()) ' ' else it }.joinToString("").replace(SPACES, " ").trim().take(MAX_NAME_LENGTH).trimEnd()

        private val SPACES = Regex(" {2,}")

        private fun decodeBasicEntities(text: String): String =
            text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
    }
}
