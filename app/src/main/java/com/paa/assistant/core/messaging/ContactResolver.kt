package com.paa.assistant.core.messaging

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

/** A phone contact matched from a spoken name ("Riya", "riya ece"). */
data class Contact(val name: String, val phoneE164: String)

/**
 * Finds the contact the owner means. Exact name first, then names starting with / containing the
 * spoken words. Returns several when ambiguous so the popup can ask.
 */
object ContactResolver {
    fun hasPermission(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** "me", "me now", "myself", "mujhe", "mere ko": the owner himself, never a contact. */
    fun isSelf(spoken: String): Boolean =
        Regex("^(me|myself|i|mujhe|muje|mujhko|mereko|mere ko|apne aap|khud)(\\s+(now|back|abhi|right now|later|in|at|after)\\b.*)?$", RegexOption.IGNORE_CASE)
            .matches(spoken.trim().trimEnd('.', '!', '?'))

    fun find(context: Context, spoken: String): List<Contact> {
        if (!hasPermission(context) || isSelf(spoken)) return emptyList()
        val all = mutableListOf<Contact>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                val number = c.getString(1)?.let(::toE164) ?: continue
                all += Contact(name, number)
            }
        }
        return rank(all.distinctBy { it.phoneE164 }, spoken)
    }

    /** Every saved number (last 10 digits) → contact name, for naming UPI payees like "919800000001@axl". */
    fun byNumber(context: Context): Map<String, String> {
        if (!hasPermission(context)) return emptyMap()
        val out = HashMap<String, String>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)?.takeIf { it.isNotBlank() } ?: continue
                val d = c.getString(1)?.filter { it.isDigit() }?.takeIf { it.length >= 10 } ?: continue
                out.putIfAbsent(d.takeLast(10), name)
            }
        }
        return out
    }

    /** Best matches first; only the top tier is returned. */
    fun rank(contacts: List<Contact>, spoken: String): List<Contact> {
        val q = spoken.lowercase().trim()
        if (q.isBlank()) return emptyList()
        val words = q.split(Regex("\\s+"))
        fun score(c: Contact): Int {
            val n = c.name.lowercase()
            return when {
                n == q -> 4
                n.startsWith(q) -> 3
                words.all { w -> n.split(Regex("\\s+")).any { it.startsWith(w) } } -> 2
                n.contains(q) -> 1
                else -> 0
            }
        }
        val scored = contacts.map { it to score(it) }.filter { it.second > 0 }
        val best = scored.maxOfOrNull { it.second } ?: return emptyList()
        return scored.filter { it.second == best }.map { it.first }.sortedBy { it.name.length }
    }

    /** Who the owner meant: one contact, several to choose from (ask!), or nobody. */
    sealed class Pick {
        data class One(val contact: Contact) : Pick()
        data class Many(val spokenName: String, val options: List<Contact>) : Pick()
        data object None : Pick()
    }

    private val FILLER = setOf("from", "my", "the", "as", "who", "is", "in", "at", "of", "wala", "wali", "wale", "vala", "vali",
        "waala", "waali", "ka", "ki", "ke", "se", "that", "one", "contact", "mera", "meri", "mere", "named", "called", "a", "an")

    /** "Sarthak my brother" finds "Sarthak Bhai"; company, nickname, notes and labels are searched too. */
    private val SYNONYMS: Map<String, List<String>> = run {
        val groups = listOf(
            listOf("brother", "bro", "bhai", "bhaiya", "bhaii", "bhau", "dada"),
            listOf("sister", "sis", "didi", "di", "behen", "behan"),
            listOf("mom", "mum", "mummy", "maa", "mother", "mumma", "mommy"),
            listOf("dad", "papa", "father", "pappa", "daddy", "pitaji"),
            listOf("uncle", "chacha", "mama", "tau", "fufa", "mausa"),
            listOf("aunt", "aunty", "auntie", "chachi", "mami", "bua", "mausi"),
            listOf("cousin", "cuz"),
            listOf("friend", "frnd", "dost"),
            listOf("college", "clg", "uni", "university"),
            listOf("office", "work", "colleague"),
            listOf("sir", "prof", "professor", "teacher", "faculty"),
            listOf("maam", "mam", "madam", "prof", "teacher", "faculty"),
        )
        val m = HashMap<String, List<String>>()
        groups.forEach { g -> g.forEach { w -> m[w] = (m[w].orEmpty() + g).distinct() } }
        m
    }

    private fun words(s: String) = s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() }

    /**
     * Resolves what the owner said: "Sarthak", "Sarthak from SRM", "Sarthak my brother", "Naman ECE".
     * The first word is the name; the rest are hints matched against the saved name, company, job title,
     * nickname, notes and contact labels. Two or more left → [Pick.Many], so PA asks which one.
     */
    fun resolve(context: Context, spoken: String): Pick {
        if (!hasPermission(context) || isSelf(spoken)) return Pick.None
        val ws = words(spoken).filter { it != "my" }
        if (ws.isEmpty()) return Pick.None
        val first = ws.first()
        val hints = ws.drop(1).filter { it !in FILLER }
        data class Row(val id: Long, val contact: Contact)
        val rows = ArrayList<Row>()
        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.CONTACT_ID, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$first%"), null
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    val number = c.getString(2)?.let(::toE164) ?: continue
                    if (words(name).none { it.startsWith(first) }) continue      // the name must start a word, not sit inside one
                    rows += Row(c.getLong(0), Contact(name, number))
                }
            }
        }
        val people = rows.distinctBy { it.contact.phoneE164 }.distinctBy { it.id }
        if (people.isEmpty()) return Pick.None
        // the exact word beats "starts with" (Naman over Namandeep)
        val exact = people.filter { words(it.contact.name).any { w -> w == first } }
        val pool = exact.ifEmpty { people }
        if (hints.isEmpty()) return if (pool.size == 1) Pick.One(pool[0].contact)
            else Pick.Many(first, pool.map { it.contact }.sortedBy { it.name.length })
        val tags = tagsOf(context, pool.map { it.id })
        fun matches(r: Row): Boolean {
            val hay = words(r.contact.name + " " + (tags[r.id] ?: ""))
            return hints.all { h -> (SYNONYMS[h] ?: listOf(h)).any { s -> hay.any { it == s || (s.length >= 3 && it.startsWith(s)) } } }
        }
        val hit = pool.filter(::matches)
        return when (hit.size) {
            1 -> Pick.One(hit[0].contact)
            0 -> if (pool.size == 1) Pick.One(pool[0].contact) else Pick.Many(first, pool.map { it.contact })
            else -> Pick.Many(first, hit.map { it.contact })
        }
    }

    /** Company, job title, nickname, notes, relation and label names of these contacts (for "Sarthak from SRM"). */
    private fun tagsOf(context: Context, ids: List<Long>): Map<Long, String> {
        val out = HashMap<Long, StringBuilder>()
        if (ids.isEmpty()) return emptyMap()
        val groupsOf = HashMap<Long, MutableList<Long>>()
        runCatching {
            context.contentResolver.query(ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.Data.CONTACT_ID, ContactsContract.Data.MIMETYPE, ContactsContract.Data.DATA1, ContactsContract.Data.DATA4),
                "${ContactsContract.Data.CONTACT_ID} IN (${ids.joinToString(",")})", null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val mime = c.getString(1) ?: continue
                    val sb = out.getOrPut(id) { StringBuilder() }
                    when (mime) {
                        ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE ->
                            sb.append(' ').append(c.getString(2) ?: "").append(' ').append(c.getString(3) ?: "")
                        ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE,
                        ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE,
                        ContactsContract.CommonDataKinds.Relation.CONTENT_ITEM_TYPE -> sb.append(' ').append(c.getString(2) ?: "")
                        ContactsContract.CommonDataKinds.GroupMembership.CONTENT_ITEM_TYPE ->
                            c.getString(2)?.toLongOrNull()?.let { groupsOf.getOrPut(id) { mutableListOf() } += it }
                    }
                }
            }
            val gids = groupsOf.values.flatten().distinct()
            if (gids.isNotEmpty()) {
                val title = HashMap<Long, String>()
                context.contentResolver.query(ContactsContract.Groups.CONTENT_URI, arrayOf(ContactsContract.Groups._ID, ContactsContract.Groups.TITLE),
                    "${ContactsContract.Groups._ID} IN (${gids.joinToString(",")})", null, null)?.use { c ->
                    while (c.moveToNext()) title[c.getLong(0)] = c.getString(1) ?: ""
                }
                groupsOf.forEach { (id, gs) -> gs.forEach { g -> out.getOrPut(id) { StringBuilder() }.append(' ').append(title[g] ?: "") } }
            }
        }
        return out.mapValues { it.value.toString() }
    }

    /** The question PA asks when a name fits several contacts. */
    fun whichOne(p: Pick.Many): String {
        val names = p.options.take(5).map { it.name }
        val list = if (names.size <= 2) names.joinToString(" or ") else names.dropLast(1).joinToString(", ") + " or " + names.last()
        return "Which ${p.spokenName.replaceFirstChar { it.uppercase() }} do you mean: $list?"
    }

    /**
     * What PA calls a person in a message or on a call: the first name only ("Naman ECE" → "Naman",
     * "Dr. Riya Sharma" → "Riya"). Labels saved after the name are for the owner, not for the person.
     */
    fun firstName(saved: String): String {
        val titles = setOf("dr", "mr", "mrs", "ms", "miss", "prof", "er", "adv", "ca", "smt", "shri")
        val ws = saved.split(Regex("\\s+")).map { it.trim(',', '.', '-', '_', '(', ')') }.filter { w -> w.any { it.isLetter() } }
        val name = ws.firstOrNull { it.lowercase().trimEnd('.') !in titles } ?: return saved.trim()
        return name.filter { it.isLetter() || it == '-' }.ifBlank { saved.trim() }
    }

    /** "098765 43210" / "+91 98765-43210" → "+919876543210" (Indian numbers by default). */
    fun toE164(raw: String): String? {
        val digits = raw.filter { it.isDigit() || it == '+' }
        return when {
            digits.startsWith("+") && digits.length >= 11 -> digits
            digits.startsWith("00") -> "+" + digits.drop(2)
            digits.startsWith("0") && digits.length == 11 -> "+91" + digits.drop(1)
            digits.length == 10 -> "+91$digits"
            digits.startsWith("91") && digits.length == 12 -> "+$digits"
            else -> null
        }
    }
}
