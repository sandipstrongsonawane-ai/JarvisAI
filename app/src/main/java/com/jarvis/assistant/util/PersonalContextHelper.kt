package com.jarvis.assistant.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Telephony
import androidx.core.content.ContextCompat

/**
 * Siri-like personal context: SMS inbox search, photo library search, Gmail search intent.
 */
class PersonalContextHelper(private val context: Context) {

    fun searchCallLog(kind: String = "missed", limit: Int = 5): String {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return "Call log permission nahi hai. Settings se Jarvis ko Call log access do."
        }
        val selection = when (kind) {
            "missed" -> "${CallLog.Calls.TYPE} = ${CallLog.Calls.MISSED_TYPE}"
            "outgoing" -> "${CallLog.Calls.TYPE} = ${CallLog.Calls.OUTGOING_TYPE}"
            "incoming" -> "${CallLog.Calls.TYPE} = ${CallLog.Calls.INCOMING_TYPE}"
            else -> null
        }
        return try {
            val rows = mutableListOf<String>()
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.DATE,
                    CallLog.Calls.TYPE
                ),
                selection, null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                val iNum = c.getColumnIndex(CallLog.Calls.NUMBER)
                val iName = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
                var n = 0
                while (c.moveToNext() && n < limit) {
                    val num = if (iNum >= 0) c.getString(iNum) ?: "" else ""
                    val name = if (iName >= 0) c.getString(iName) else null
                    val who = name?.takeIf { it.isNotBlank() } ?: contactLabelFor(num) ?: num.takeLast(4)
                    val dateMs = c.getLong(c.getColumnIndexOrThrow(CallLog.Calls.DATE))
                    val ago = ((System.currentTimeMillis() - dateMs) / 60000L).toInt().coerceAtLeast(0)
                    val whenText = if (ago < 1) "abhi" else if (ago < 60) "${ago}m pehle" else "${ago / 60}h pehle"
                    rows += "$who ($whenText)"
                    n++
                }
            }
            val label = when (kind) {
                "missed" -> "Missed calls"
                "outgoing" -> "Outgoing calls"
                "incoming" -> "Incoming calls"
                else -> "Calls"
            }
            if (rows.isEmpty()) "$label: kuch nahi."
            else "$label: " + rows.joinToString(", ")
        } catch (e: SecurityException) {
            "Call log permission denied."
        } catch (e: Exception) {
            "Couldn't read call log: ${e.message}"
        }
    }

    fun searchSms(query: String?): String {
        val q = query?.trim().orEmpty()
        if (q.isBlank()) return "What should I search in your messages?"
        if (!hasSmsPermission()) {
            return "SMS permission is off. Enable it in Settings so I can search messages."
        }
        return try {
            val uri = Telephony.Sms.Inbox.CONTENT_URI
            val projection = arrayOf(
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE
            )
            val results = mutableListOf<String>()
            val contactDigits = resolveContactDigits(q)
            val ql = q.lowercase()
            context.contentResolver.query(
                uri, projection, null, null,
                Telephony.Sms.DEFAULT_SORT_ORDER
            )?.use { c ->
                val iAddr = c.getColumnIndex(Telephony.Sms.ADDRESS)
                val iBody = c.getColumnIndex(Telephony.Sms.BODY)
                var scanned = 0
                while (c.moveToNext() && scanned < 500 && results.size < 6) {
                    scanned++
                    val addr = if (iAddr >= 0) c.getString(iAddr) ?: "" else ""
                    val body = if (iBody >= 0) c.getString(iBody) ?: "" else ""
                    val addrDigits = addr.filter { it.isDigit() }
                    val hit = body.lowercase().contains(ql) ||
                        addr.lowercase().contains(ql) ||
                        contactDigits.any { d -> d.length >= 8 && addrDigits.endsWith(d.takeLast(10)) }
                    if (hit) {
                        val snippet = body.replace(Regex("\\s+"), " ").trim()
                        val short = if (snippet.length > 120) snippet.take(120) + "…" else snippet
                        val who = contactLabelFor(addr) ?: addr
                        results += "From $who: $short"
                    }
                }
            }
            when {
                results.isEmpty() -> "No SMS matched \"$q\"."
                else -> "SMS matches for $q: " + results.joinToString(" | ")
            }
        } catch (e: SecurityException) {
            "SMS permission denied."
        } catch (e: Exception) {
            "Couldn't search SMS: ${e.message}"
        }
    }

    fun searchPhotos(query: String?): String {
        val q = query?.trim().orEmpty()
        if (q.isBlank()) return "What photos should I look for?"
        if (!hasMediaPermission()) {
            return "Photos permission is off. Enable Photos / media access in Settings."
        }
        return try {
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_TAKEN
            )
            val matches = mutableListOf<String>()
            context.contentResolver.query(
                collection, projection, null, null,
                MediaStore.Images.Media.DATE_TAKEN + " DESC"
            )?.use { c ->
                val iName = c.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val ql = q.lowercase()
                var scanned = 0
                while (c.moveToNext() && scanned < 800 && matches.size < 8) {
                    scanned++
                    val name = if (iName >= 0) c.getString(iName) ?: continue else continue
                    if (name.lowercase().contains(ql)) {
                        matches += name
                    }
                }
            }
            when {
                matches.isEmpty() -> {
                    openPhotosApp(q)
                    "No file-name match for \"$q\". Opening gallery."
                }
                else -> "Found ${matches.size} photo(s): " + matches.take(5).joinToString(", ")
            }
        } catch (e: SecurityException) {
            "Media permission denied."
        } catch (e: Exception) {
            "Couldn't search photos: ${e.message}"
        }
    }

    fun searchMail(query: String?): String {
        val q = query?.trim().orEmpty()
        if (q.isBlank()) return "What should I search in mail?"
        return try {
            val intents = listOf(
                Intent(Intent.ACTION_VIEW, Uri.parse("googlegmail://co?q=" + Uri.encode(q))),
                Intent(Intent.ACTION_SEARCH).apply {
                    setPackage("com.google.android.gm")
                    putExtra("query", q)
                    putExtra(android.app.SearchManager.QUERY, q)
                },
                Intent(Intent.ACTION_VIEW, Uri.parse(
                    "https://mail.google.com/mail/mu/mp/#search/" + Uri.encode(q)
                ))
            )
            for (intent in intents) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    if (intent.resolveActivity(context.packageManager) != null) {
                        context.startActivity(intent)
                        return "Mail me \"$q\" search kar rahi hoon."
                    }
                } catch (_: Exception) {}
            }
            val launch = context.packageManager.getLaunchIntentForPackage("com.google.android.gm")
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                return "Opened Gmail. Search for \"$q\" there."
            }
            "Gmail isn't installed."
        } catch (e: Exception) {
            "Couldn't open mail: ${e.message}"
        }
    }

    fun runAgentTask(task: String, runStep: (String) -> String): String {
        val t = task.trim()
        if (t.isBlank()) return "What should I handle?"
        val parts = CommandChainSplitter.split(t) ?: listOf(t)
        if (parts.size == 1) {
            val one = runStep(parts[0])
            return if (one.isNotBlank()) one else "Ho gaya."
        }
        val out = mutableListOf<String>()
        for ((i, step) in parts.withIndex()) {
            try {
                val r = runStep(step).trim()
                if (r.isNotBlank()) out += "Step ${i + 1}: $r"
            } catch (e: Exception) {
                out += "Step ${i + 1} failed: ${e.message}"
                break
            }
        }
        return buildString {
            append("Agent ran ${parts.size} steps. ")
            append(out.joinToString(" "))
        }.trim()
    }

    private fun resolveContactDigits(nameQuery: String): List<String> {
        val q = nameQuery.trim()
        if (q.length < 2) return emptyList()
        if (!hasContactsPermission()) return emptyList()
        val out = mutableListOf<String>()
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                ),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$q%"),
                null
            )?.use { c ->
                val iNum = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (c.moveToNext() && out.size < 5) {
                    val n = if (iNum >= 0) c.getString(iNum)?.filter { it.isDigit() } else null
                    if (!n.isNullOrBlank()) out += n
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun contactLabelFor(address: String): String? {
        if (!hasContactsPermission()) return null
        val digits = address.filter { it.isDigit() }
        if (digits.length < 8) return null
        val tail = digits.takeLast(10)
        return try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null, null
            )?.use { c ->
                val iName = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val iNum = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (c.moveToNext()) {
                    val n = if (iNum >= 0) c.getString(iNum)?.filter { it.isDigit() } ?: "" else ""
                    if (n.endsWith(tail) || tail.endsWith(n.takeLast(10))) {
                        return@use if (iName >= 0) c.getString(iName) else null
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun openPhotosApp(query: String) {
        try {
            val i = Intent(Intent.ACTION_VIEW).apply {
                type = "image/*"
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
        } catch (_: Exception) {
            try {
                val launch = context.packageManager.getLaunchIntentForPackage("com.google.android.apps.photos")
                launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (launch != null) context.startActivity(launch)
            } catch (_: Exception) {}
        }
    }

    private fun hasSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasMediaPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }
}
