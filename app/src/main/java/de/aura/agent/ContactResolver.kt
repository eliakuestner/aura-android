package de.aura.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

data class ResolvedContact(
    val displayName: String,
    val phoneRaw: String,
    val phoneWhatsApp: String,
    val score: Int
)

sealed class ContactSearchResult {
    object PermissionMissing : ContactSearchResult()
    object NotFound : ContactSearchResult()
    data class Found(val contact: ResolvedContact) : ContactSearchResult()
    data class Ambiguous(val candidates: List<ResolvedContact>) : ContactSearchResult()
}

object ContactResolver {

    // Strips emojis, symbols, punctuation, extra whitespace — keeps German umlauts & letters
    private fun normalizeName(raw: String): String {
        return raw.lowercase()
            .replace(Regex("[^a-zäöüß0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    // Converts German/international phone numbers to digits-only format for WhatsApp deep links
    private fun normalizePhoneForWhatsApp(raw: String, defaultCountryCode: String = "49"): String {
        var digits = raw.replace(Regex("[^0-9+]"), "")
        if (digits.startsWith("+")) {
            digits = digits.substring(1)
        } else if (digits.startsWith("00")) {
            digits = digits.substring(2)
        } else if (digits.startsWith("0")) {
            digits = defaultCountryCode + digits.substring(1)
        }
        return digits.replace(Regex("[^0-9]"), "")
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, b.length + 1)
        }
        return prev[b.length]
    }

    private fun fuzzyTokenMatch(query: String, tokens: List<String>): Boolean {
        if (query.length < 3) return false
        val maxDist = if (query.length <= 5) 1 else 2
        return tokens.any { t ->
            t.length >= 3 && kotlin.math.abs(t.length - query.length) <= maxDist && levenshtein(query, t) <= maxDist
        }
    }

    fun hasContactsPermission(ctx: Context): Boolean {
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    }

    fun findPhoneContact(ctx: Context, query: String): ContactSearchResult {
        if (!hasContactsPermission(ctx)) return ContactSearchResult.PermissionMissing
        val qNorm = normalizeName(query)
        if (qNorm.isBlank()) return ContactSearchResult.NotFound
        val qTokens = qNorm.split(" ").filter { it.isNotBlank() }

        val matches = mutableListOf<ResolvedContact>()
        val seenKeys = mutableSetOf<String>()

        try {
            val cursor = ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null, null
            )
            cursor?.use { c ->
                val idxName = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val idxNum = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (c.moveToNext()) {
                    val displayName = if (idxName >= 0) c.getString(idxName).orEmpty().trim() else continue
                    val rawNum = if (idxNum >= 0) c.getString(idxNum).orEmpty().trim() else continue
                    if (displayName.isBlank() || rawNum.isBlank()) continue

                    val nameNorm = normalizeName(displayName)
                    if (nameNorm.isBlank()) continue
                    val nameTokens = nameNorm.split(" ")

                    val score = when {
                        nameNorm == qNorm -> 100
                        nameTokens.any { it == qNorm } -> 90
                        qTokens.size > 1 && qTokens.all { qt -> nameTokens.any { it.startsWith(qt) } } -> 88
                        nameNorm.startsWith(qNorm) -> 84
                        nameTokens.any { it.startsWith(qNorm) } -> 78
                        nameNorm.contains(qNorm) -> 68
                        fuzzyTokenMatch(qNorm, nameTokens) -> 64
                        qTokens.any { qt -> qt.length >= 3 && (nameNorm.contains(qt) || fuzzyTokenMatch(qt, nameTokens)) } -> 52
                        else -> 0
                    }

                    if (score > 0) {
                        val waNum = normalizePhoneForWhatsApp(rawNum)
                        if (waNum.length >= 7) {
                            val dedupKey = "${nameNorm}|${waNum.takeLast(8)}"
                            if (seenKeys.add(dedupKey)) {
                                matches.add(ResolvedContact(displayName, rawNum, waNum, score))
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            return ContactSearchResult.NotFound
        }

        if (matches.isEmpty()) return ContactSearchResult.NotFound

        val sorted = matches.sortedWith(compareByDescending<ResolvedContact> { it.score }.thenBy { it.displayName.length })
        val best = sorted.first()
        // Check if multiple DIFFERENT contacts share nearly the same top score
        val closeTies = sorted
            .distinctBy { normalizeName(it.displayName) }
            .filter { it.score >= best.score - 6 }

        return if (closeTies.size > 1 && best.score < 100) {
            ContactSearchResult.Ambiguous(closeTies.take(4))
        } else {
            ContactSearchResult.Found(best)
        }
    }

    fun findEmailAddress(ctx: Context, query: String): String? {
        if (query.contains("@")) return query.trim()
        if (!hasContactsPermission(ctx)) return null
        val qNorm = normalizeName(query)
        if (qNorm.isBlank()) return null

        var bestEmail: String? = null
        var bestScore = 0
        try {
            val cursor = ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Email.ADDRESS
                ),
                null, null, null
            )
            cursor?.use { c ->
                val idxName = c.getColumnIndex(ContactsContract.CommonDataKinds.Email.DISPLAY_NAME)
                val idxMail = c.getColumnIndex(ContactsContract.CommonDataKinds.Email.ADDRESS)
                while (c.moveToNext()) {
                    val name = if (idxName >= 0) c.getString(idxName).orEmpty() else continue
                    val mail = if (idxMail >= 0) c.getString(idxMail).orEmpty().trim() else continue
                    if (mail.isBlank()) continue
                    val nameNorm = normalizeName(name)
                    val score = when {
                        nameNorm == qNorm -> 100
                        nameNorm.split(" ").any { it == qNorm } -> 90
                        nameNorm.contains(qNorm) -> 70
                        else -> 0
                    }
                    if (score > bestScore) {
                        bestScore = score
                        bestEmail = mail
                    }
                }
            }
        } catch (_: Exception) {}
        return bestEmail
    }
}
