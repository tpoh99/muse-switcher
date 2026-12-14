package com.fallahibagaskara.museswitcher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Models and on-disk stores, ported from the iOS app (Models.swift,
 * AccountStore.swift, GroupChatModels.swift, GroupChatStore.swift,
 * Quota.swift). JSON files in the app's private files dir, written
 * atomically (temp file + rename). The backup cookie format is the Mac /
 * iOS PlainCookieBackup format byte for byte in field names, so backups
 * move between all three apps.
 */

// Theme E palette: neon pink family.
val accountPalette = listOf(
    "#FF0080", "#FF2E88", "#FF5CA8", "#D9046C",
    "#FF7AB8", "#B537F2", "#FF4D6D", "#8A2BE2"
)

fun newId(): String = UUID.randomUUID().toString()

/** One stored cookie; JSON keys match the Mac app's CookieSpec exactly. */
data class StoredCookie(
    var name: String,
    var value: String,
    var domain: String,
    var path: String = "/",
    /** Seconds since epoch, like the Mac/iOS `expirationDate`. */
    var expirationDate: Double? = null,
    var secure: Boolean = false,
    var httpOnly: Boolean = false,
    var sameSite: String? = null,
    var hostOnly: Boolean? = null,
    var session: Boolean? = null
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("name", name); o.put("value", value); o.put("domain", domain)
        o.put("path", path)
        expirationDate?.let { o.put("expirationDate", it) }
        o.put("secure", secure); o.put("httpOnly", httpOnly)
        sameSite?.let { o.put("sameSite", it) }
        hostOnly?.let { o.put("hostOnly", it) }
        session?.let { o.put("session", it) }
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): StoredCookie? {
            val name = o.optString("name")
            if (name.isEmpty()) return null
            return StoredCookie(
                name = name,
                value = o.optString("value"),
                domain = o.optString("domain").ifEmpty { ".muse.ai" },
                path = o.optString("path").ifEmpty { "/" },
                expirationDate = if (o.has("expirationDate") && !o.isNull("expirationDate"))
                    o.optDouble("expirationDate").takeIf { it > 0 } else null,
                secure = o.optBoolean("secure"),
                httpOnly = o.optBoolean("httpOnly"),
                sameSite = o.optString("sameSite").ifEmpty { null },
                hostOnly = if (o.has("hostOnly") && !o.isNull("hostOnly")) o.optBoolean("hostOnly") else null,
                session = if (o.has("session") && !o.isNull("session")) o.optBoolean("session") else null
            )
        }
    }
}

/**
 * One Muse account. The login itself lives in the account's AndroidX
 * WebKit profile (named by this UUID, never reused); [cookies] is only a
 * guarded mirror kept for backup export, exactly as on iOS.
 */
data class MuseAccount(
    var id: String = newId(),
    var name: String,
    var email: String? = null,
    var colorHex: String,
    var cookies: MutableList<StoredCookie> = mutableListOf(),
    var createdAt: Long = System.currentTimeMillis(),
    var lastOpenedAt: Long? = null,
    /** Setuju Otomatis: auto-click approval buttons in this account's
     *  chat. Off by default; the user enables it per account. */
    var autoApprove: Boolean = false,
    /** Avatar image file name inside filesDir/avatars, if the user set one. */
    var avatarFile: String? = null,
    /** Unread incoming replies while this account was in background. */
    var unreadCount: Int = 0,
    /** Card gradient theme index 0..5 for the slot/deck card. */
    var cardTheme: Int = 0
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id); o.put("name", name)
        email?.let { o.put("email", it) }
        o.put("colorHex", colorHex)
        o.put("cookies", JSONArray().also { a -> cookies.forEach { a.put(it.toJson()) } })
        o.put("createdAt", createdAt)
        lastOpenedAt?.let { o.put("lastOpenedAt", it) }
        o.put("autoApprove", autoApprove)
        avatarFile?.let { o.put("avatarFile", it) }
        o.put("unreadCount", unreadCount)
        o.put("cardTheme", cardTheme)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): MuseAccount? {
            val id = o.optString("id"); if (id.isEmpty()) return null
            val cookies = mutableListOf<StoredCookie>()
            o.optJSONArray("cookies")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { c ->
                    StoredCookie.fromJson(c)?.let { cookies.add(it) }
                }
            }
            return MuseAccount(
                id = id,
                name = o.optString("name").ifEmpty { "Account" },
                email = o.optString("email").ifEmpty { null },
                colorHex = o.optString("colorHex").ifEmpty { accountPalette[0] },
                cookies = cookies,
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                lastOpenedAt = if (o.has("lastOpenedAt")) o.optLong("lastOpenedAt") else null,
                autoApprove = o.optBoolean("autoApprove"),
                avatarFile = o.optString("avatarFile").ifEmpty { null },
                unreadCount = o.optInt("unreadCount"),
                cardTheme = o.optInt("cardTheme")
            )
        }
    }
}

/** Quota reading: base plan plus optional additional-token row (iOS QuotaSnapshot). */
data class QuotaSnapshot(
    var planLabel: String,
    var planValue: String,
    var planSubtext: String? = null,
    var planUsedPercent: Int? = null,
    var extraLabel: String? = null,
    var extraValue: String? = null,
    var extraSubtext: String? = null,
    var extraUsedPercent: Int? = null,
    var checkedAt: Long = System.currentTimeMillis()
) {
    val planRemainingPercent: Int? get() = planUsedPercent?.let { (100 - it).coerceIn(0, 100) }
    val extraRemainingPercent: Int? get() = extraUsedPercent?.let { (100 - it).coerceIn(0, 100) }

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("planLabel", planLabel); o.put("planValue", planValue)
        planSubtext?.let { o.put("planSubtext", it) }
        planUsedPercent?.let { o.put("planUsedPercent", it) }
        extraLabel?.let { o.put("extraLabel", it) }
        extraValue?.let { o.put("extraValue", it) }
        extraSubtext?.let { o.put("extraSubtext", it) }
        extraUsedPercent?.let { o.put("extraUsedPercent", it) }
        o.put("checkedAt", checkedAt)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): QuotaSnapshot = QuotaSnapshot(
            planLabel = o.optString("planLabel"),
            planValue = o.optString("planValue"),
            planSubtext = o.optString("planSubtext").ifEmpty { null },
            planUsedPercent = if (o.has("planUsedPercent")) o.optInt("planUsedPercent") else null,
            extraLabel = o.optString("extraLabel").ifEmpty { null },
            extraValue = o.optString("extraValue").ifEmpty { null },
            extraSubtext = o.optString("extraSubtext").ifEmpty { null },
            extraUsedPercent = if (o.has("extraUsedPercent")) o.optInt("extraUsedPercent") else null,
            checkedAt = o.optLong("checkedAt", 0L)
        )
    }
}

// ---- Group chat models (iOS GroupChatModels.swift) ----

enum class GroupChatStatus(val label: String) {
    QUEUED("Queued"), PREPARING("Preparing"), SENDING("Sending"),
    WAITING("Waiting for reply"), DONE("Done"), FAILED("Failed"),
    NEEDS_LOGIN("Needs sign-in"), TIMED_OUT("Timed out"), CANCELLED("Cancelled");

    val isTerminal: Boolean
        get() = this == DONE || this == FAILED || this == NEEDS_LOGIN ||
            this == TIMED_OUT || this == CANCELLED

    companion object {
        fun of(s: String): GroupChatStatus =
            values().firstOrNull { it.name == s } ?: DONE
    }
}

enum class GroupWorkflowMode(val raw: String, val label: String) {
    PARALLEL("parallel", "Parallel"),
    REVIEW("review", "Review"),
    A2A_RELAY("a2a_relay", "A2A relay");

    companion object {
        fun of(s: String): GroupWorkflowMode =
            values().firstOrNull { it.raw == s } ?: PARALLEL
    }
}

data class GroupChatMember(var accountId: String, var role: String? = null) {
    fun toJson() = JSONObject().also { o ->
        o.put("accountId", accountId); role?.let { o.put("role", it) }
    }
    companion object {
        fun fromJson(o: JSONObject) = GroupChatMember(
            o.optString("accountId"), o.optString("role").ifEmpty { null }
        )
    }
}

data class GroupSharedSkill(
    var id: String = newId(),
    var name: String = "",
    var description: String = "",
    var content: String = "",
    var enabled: Boolean = true
) {
    fun toJson() = JSONObject().also { o ->
        o.put("id", id); o.put("name", name); o.put("description", description)
        o.put("content", content); o.put("enabled", enabled)
    }
    companion object {
        fun fromJson(o: JSONObject) = GroupSharedSkill(
            o.optString("id").ifEmpty { newId() }, o.optString("name"),
            o.optString("description"), o.optString("content"),
            if (o.has("enabled")) o.optBoolean("enabled") else true
        )
    }
}

/** Prompt and reply text only — never cookies or tokens. */
data class GroupChatMessage(
    var id: String = newId(),
    var isUser: Boolean = false,
    var accountId: String? = null,
    var senderName: String = "",
    var colorHex: String? = null,
    var content: String = "",
    var date: Long = System.currentTimeMillis(),
    var status: GroupChatStatus = GroupChatStatus.DONE,
    var targets: MutableList<String> = mutableListOf(),
    var error: String? = null,
    var stageLabel: String? = null,
    var hopDepth: Int? = null,
    var autoRouted: Boolean = false,
    /** Attachment file names shown on the user message (names only;
     *  the bytes are sent to each account, never stored here). */
    var attachments: MutableList<String> = mutableListOf()
) {
    fun toJson() = JSONObject().also { o ->
        o.put("id", id); o.put("isUser", isUser)
        accountId?.let { o.put("accountId", it) }
        o.put("senderName", senderName)
        colorHex?.let { o.put("colorHex", it) }
        o.put("content", content); o.put("date", date); o.put("status", status.name)
        o.put("targets", JSONArray(targets))
        error?.let { o.put("error", it) }
        stageLabel?.let { o.put("stageLabel", it) }
        hopDepth?.let { o.put("hopDepth", it) }
        o.put("autoRouted", autoRouted)
        o.put("attachments", JSONArray(attachments))
    }
    companion object {
        fun fromJson(o: JSONObject): GroupChatMessage {
            val targets = mutableListOf<String>()
            o.optJSONArray("targets")?.let { a ->
                for (i in 0 until a.length()) targets.add(a.optString(i))
            }
            val attachments = mutableListOf<String>()
            o.optJSONArray("attachments")?.let { a ->
                for (i in 0 until a.length()) attachments.add(a.optString(i))
            }
            return GroupChatMessage(
                id = o.optString("id").ifEmpty { newId() },
                isUser = o.optBoolean("isUser"),
                accountId = o.optString("accountId").ifEmpty { null },
                senderName = o.optString("senderName"),
                colorHex = o.optString("colorHex").ifEmpty { null },
                content = o.optString("content"),
                date = o.optLong("date", 0L),
                status = GroupChatStatus.of(o.optString("status")),
                targets = targets,
                error = o.optString("error").ifEmpty { null },
                stageLabel = o.optString("stageLabel").ifEmpty { null },
                hopDepth = if (o.has("hopDepth")) o.optInt("hopDepth") else null,
                autoRouted = o.optBoolean("autoRouted"),
                attachments = attachments
            )
        }
    }
}

data class GroupChatGroup(
    var id: String = newId(),
    var name: String = "",
    var members: MutableList<GroupChatMember> = mutableListOf(),
    var sharedContext: String = "",
    var skills: MutableList<GroupSharedSkill> = mutableListOf(),
    var workflowMode: GroupWorkflowMode = GroupWorkflowMode.PARALLEL,
    var maxRelayHops: Int = 2,
    var messages: MutableList<GroupChatMessage> = mutableListOf(),
    var createdAt: Long = System.currentTimeMillis()
) {
    fun toJson() = JSONObject().also { o ->
        o.put("id", id); o.put("name", name)
        o.put("members", JSONArray().also { a -> members.forEach { a.put(it.toJson()) } })
        o.put("sharedContext", sharedContext)
        o.put("skills", JSONArray().also { a -> skills.forEach { a.put(it.toJson()) } })
        o.put("workflowMode", workflowMode.raw); o.put("maxRelayHops", maxRelayHops)
        o.put("messages", JSONArray().also { a -> messages.forEach { a.put(it.toJson()) } })
        o.put("createdAt", createdAt)
    }
    companion object {
        fun fromJson(o: JSONObject): GroupChatGroup {
            val g = GroupChatGroup(
                id = o.optString("id").ifEmpty { newId() },
                name = o.optString("name"),
                sharedContext = o.optString("sharedContext").take(8000),
                workflowMode = GroupWorkflowMode.of(o.optString("workflowMode")),
                maxRelayHops = o.optInt("maxRelayHops", 2).coerceIn(1, 3),
                createdAt = o.optLong("createdAt", 0L)
            )
            o.optJSONArray("members")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { g.members.add(GroupChatMember.fromJson(it)) }
            }
            o.optJSONArray("skills")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { g.skills.add(GroupSharedSkill.fromJson(it)) }
            }
            o.optJSONArray("messages")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { g.messages.add(GroupChatMessage.fromJson(it)) }
            }
            return g
        }
    }
}

// ---- Store ----

class AppStore(context: Context) {
    private val dir: File = context.filesDir
    val accounts = mutableListOf<MuseAccount>()
    val groups = mutableListOf<GroupChatGroup>()
    val quota = mutableMapOf<String, QuotaSnapshot>()

    init {
        readJson("accounts.json")?.optJSONArray("accounts")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
                MuseAccount.fromJson(o)?.let { accounts.add(it) }
            }
        }
        readJson("groups.json")?.optJSONArray("groups")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { groups.add(GroupChatGroup.fromJson(it)) }
        }
        // A round interrupted by process death must not come back "waiting"
        // forever: anything non-terminal is honestly marked failed.
        var repaired = false
        for (g in groups) for (m in g.messages) {
            if (!m.isUser && !m.status.isTerminal) {
                m.status = GroupChatStatus.FAILED
                m.error = "The app closed while this round was running. The prompt may already have been sent — open the account to check the chat."
                repaired = true
            }
        }
        if (repaired) saveGroups()
        readJson("quota-cache.json")?.let { o ->
            for (key in o.keys()) o.optJSONObject(key)?.let { quota[key] = QuotaSnapshot.fromJson(it) }
        }
    }

    fun account(id: String?): MuseAccount? = accounts.firstOrNull { it.id == id }
    fun group(id: String?): GroupChatGroup? = groups.firstOrNull { it.id == id }

    fun saveAccounts() = writeJson("accounts.json", JSONObject().also { o ->
        o.put("accounts", JSONArray().also { a -> accounts.forEach { a.put(it.toJson()) } })
    })

    fun saveGroups() = writeJson("groups.json", JSONObject().also { o ->
        o.put("groups", JSONArray().also { a -> groups.forEach { a.put(it.toJson()) } })
    })

    fun saveQuota() = writeJson("quota-cache.json", JSONObject().also { o ->
        for ((k, v) in quota) o.put(k, v.toJson())
    })

    /**
     * Guarded cookie mirror update (iOS AccountStore.updateCookies):
     * never empty-over-good, never lose every auth cookie at once — one
     * partial read must not destroy a good backup mirror.
     */
    fun updateCookieMirror(id: String, fresh: List<StoredCookie>) {
        val acc = account(id) ?: return
        if (fresh.isEmpty() && acc.cookies.isNotEmpty()) return
        val hadAuth = acc.cookies.any { CookieLogic.isAuthCookieName(it.name) }
        val hasAuth = fresh.any { CookieLogic.isAuthCookieName(it.name) }
        if (hadAuth && !hasAuth) return
        val sorted = fresh.sortedWith(compareBy({ it.domain }, { it.path }, { it.name }))
        if (sorted != acc.cookies) {
            acc.cookies = sorted.toMutableList()
            saveAccounts()
        }
    }

    // Pending profile deletions: ProfileStore.deleteProfile only works
    // cleanly when the profile was not touched this process, so deleted
    // UUIDs are recorded and processed at the next startup, before any
    // profile is touched.
    fun pendingProfileDeletions(): List<String> {
        val f = File(dir, "pending-profile-deletions.json")
        if (!f.exists()) return emptyList()
        return try {
            val a = JSONArray(f.readText())
            (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() }
        } catch (e: Exception) { emptyList() }
    }

    fun setPendingProfileDeletions(ids: List<String>) {
        val f = File(dir, "pending-profile-deletions.json")
        if (ids.isEmpty()) { f.delete(); return }
        writeAtomic(f, JSONArray(ids.distinct()).toString())
    }

    fun addPendingProfileDeletions(ids: List<String>) =
        setPendingProfileDeletions(pendingProfileDeletions() + ids)

    private fun readJson(name: String): JSONObject? = try {
        val f = File(dir, name)
        if (f.exists()) JSONObject(f.readText()) else null
    } catch (e: Exception) { null }

    private fun writeJson(name: String, o: JSONObject) = writeAtomic(File(dir, name), o.toString())

    private fun writeAtomic(f: File, text: String) {
        try {
            val tmp = File(dir, f.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) { f.writeText(text); tmp.delete() }
        } catch (e: Exception) {
            // A failed save must never crash the UI; the next mutation retries.
        }
    }
}
