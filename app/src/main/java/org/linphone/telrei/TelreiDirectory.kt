/*
 * Telrei company directory.
 *
 * This file is part of the Telrei Android app, a modified version of linphone-android.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.telrei

import androidx.annotation.WorkerThread
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.WeakHashMap
import org.json.JSONObject
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.Account
import org.linphone.core.AuthInfo
import org.linphone.core.Core
import org.linphone.core.Friend
import org.linphone.core.FriendList
import org.linphone.core.GlobalState
import org.linphone.core.RegistrationState
import org.linphone.core.SubscribePolicy
import org.linphone.core.tools.Log

/**
 * The company directory: every extension of the client's own domain, shown in Contacts,
 * with a light that says who is connected and who is on a call.
 * The app asks the Telrei server the account is connected to, right after it registers,
 * and then about once a minute, only while the app is open on the screen.
 * The password is never sent, only a one time SHA-256 made from it (same as the Windows app).
 */
object TelreiDirectory {
    private const val TAG = "[Telrei Directory]"

    private const val LIST_NAME = "Telrei directory"
    private const val PATH = "/app/telrei_directory/directory.php"
    private const val MIN_SECONDS_BETWEEN_LOADS = 600L
    private const val MIN_SECONDS_WHILE_OPEN = 20L

    private const val FIRST_RETRY_MS = 30000L
    private const val MAX_RETRIES = 6

    private const val REF_KEY = "telrei-"
    private const val STATUS_TOO_OLD_MS = 180000L

    private val lastTries = hashMapOf<String, Long>()

    /** What the light next to a contact shows. */
    enum class Status { OFFLINE, ONLINE, RINGING, ON_A_CALL }

    // All of these are only used on the core thread, except models (locked)
    private val statuses = hashMapOf<String, Status>()
    private val statusTimes = hashMapOf<String, Long>()
    private val refreshSeconds = hashMapOf<String, Long>()
    private val nextRefresh = hashMapOf<String, Int>()
    private val models = WeakHashMap<Any, () -> Unit>()

    private class Answer(val people: Map<String, String>, val statuses: Map<String, Status>?, val refresh: Long)

    private class Request(val key: String, val domain: String, val url: String)

    /** The server owns these contacts, they can't be edited or deleted in the app. */
    @WorkerThread
    fun owns(friend: Friend): Boolean = friend.friendList?.displayName == LIST_NAME

    /** The status of a company contact, or null when this contact isn't one or nothing is known. */
    @WorkerThread
    fun statusOf(friend: Friend): Status? {
        val key = friend.refKey.orEmpty()
        return if (key.startsWith(REF_KEY)) statuses[key.removePrefix(REF_KEY)] else null
    }

    fun isCompanyContact(friend: Friend): Boolean = friend.refKey.orEmpty().startsWith(REF_KEY)

    /** The owner is only held weakly, there is nothing to unregister. The lambda must not hold it either. */
    fun onStatusChanged(owner: Any, changed: () -> Unit) {
        synchronized(models) { models[owner] = changed }
    }

    /** Call when the app comes back on the screen. */
    @WorkerThread
    fun onForeground(core: Core) {
        if (core.globalState != GlobalState.On) return
        for (account in core.accountList) {
            val key = keyOf(account)
            // Not signed in yet: onRegistered loads the list
            if (account.state != RegistrationState.Ok || key !in lastTries) continue
            forgetOldStatuses(domainOf(account))
            load(core, account, 0)
        }
    }

    /** Never show who was connected a long time ago. */
    @WorkerThread
    private fun forgetOldStatuses(domain: String) {
        val time = statusTimes[domain] ?: return
        if (System.currentTimeMillis() - time in 0..STATUS_TOO_OLD_MS) return
        applyStatuses(domain, emptyMap())
        statusTimes.remove(domain)
    }

    @WorkerThread
    private fun applyStatuses(domain: String, received: Map<String, Status>) {
        val before = statuses.filterKeys { it.endsWith("@$domain") }
        val after = received.mapKeys { "${it.key}@$domain" }
        statusTimes[domain] = System.currentTimeMillis()
        if (before == after) return
        statuses.keys.removeAll(before.keys)
        statuses.putAll(after)
        val toUpdate = synchronized(models) { models.values.toList() }
        toUpdate.forEach { it.invoke() }
    }

    /** Asks again after the time the server wants, as long as the app is open on the screen. */
    @WorkerThread
    private fun scheduleRefresh(key: String) {
        val turn = (nextRefresh[key] ?: 0) + 1
        nextRefresh[key] = turn
        if (!coreContext.isAppInForeground()) return
        coreContext.postOnCoreThreadDelayed({ core ->
            if (nextRefresh[key] == turn && coreContext.isAppInForeground() && core.globalState == GlobalState.On) {
                val account = core.accountList.find { keyOf(it) == key }
                if (account != null) {
                    forgetOldStatuses(domainOf(account))
                    if (account.state == RegistrationState.Ok) {
                        load(core, account, 0)
                    } else {
                        scheduleRefresh(key)
                    }
                }
            }
        }, (refreshSeconds[key] ?: 60L) * 1000)
    }

    /** Call when an account is registered. */
    @WorkerThread
    fun onRegistered(core: Core, account: Account) {
        val key = keyOf(account)
        val now = System.currentTimeMillis() / 1000
        val last = lastTries[key]
        val minimum = if (coreContext.isAppInForeground()) MIN_SECONDS_WHILE_OPEN else MIN_SECONDS_BETWEEN_LOADS
        if (last != null && now - last in 0 until minimum) return
        load(core, account, 0)
    }

    @WorkerThread
    private fun load(core: Core, account: Account, retries: Int) {
        val request = prepare(core, account) ?: return
        lastTries[request.key] = System.currentTimeMillis() / 1000
        // Any refresh that was waiting is replaced by this one
        nextRefresh[request.key] = (nextRefresh[request.key] ?: 0) + 1
        Thread {
            val answer = download(request)
            if (answer != null) {
                coreContext.postOnCoreThread { readyCore ->
                    refreshSeconds[request.key] = answer.refresh
                    if (readyCore.globalState == GlobalState.On && readyCore.accountList.any { keyOf(it) == request.key }) {
                        // First the lights, so new contacts start with the right one
                        if (answer.statuses != null) applyStatuses(request.domain, answer.statuses)
                        apply(readyCore, request.domain, answer.people)
                        scheduleRefresh(request.key)
                    }
                }
            } else if (retries < MAX_RETRIES) {
                // 30 seconds, then 1, 2, 4, 8 and 16 minutes
                coreContext.postOnCoreThreadDelayed({ readyCore ->
                    val same = readyCore.accountList.find { keyOf(it) == request.key }
                    if (readyCore.globalState == GlobalState.On && same != null) {
                        forgetOldStatuses(request.domain)
                        load(readyCore, same, retries + 1)
                    }
                }, FIRST_RETRY_MS shl retries)
            }
        }.start()
    }

    /** Call when an account is removed: the contacts of a company nobody is signed in to go away. */
    @WorkerThread
    fun onAccountRemoved(core: Core) {
        val domains = core.accountList.map { domainOf(it) }
        lastTries.keys.removeAll { key -> key.substringAfter("@") !in domains }
        statuses.keys.removeAll { key -> key.substringAfter("@") !in domains }
        val list = core.getFriendListByName(LIST_NAME) ?: return
        var changed = false
        for (friend in list.friends) {
            if (friend.address?.domain.orEmpty().lowercase(Locale.US) !in domains) {
                list.removeFriend(friend)
                coreContext.contactsManager.contactRemoved(friend)
                changed = true
            }
        }
        if (changed) coreContext.contactsManager.notifyContactsListChanged()
    }

    private fun keyOf(account: Account): String {
        return account.params.identityAddress?.username.orEmpty().lowercase(Locale.US) + "@" + domainOf(account)
    }

    private fun domainOf(account: Account): String {
        return account.params.identityAddress?.domain.orEmpty().lowercase(Locale.US)
    }

    @WorkerThread
    private fun prepare(core: Core, account: Account): Request? {
        val username = account.params.identityAddress?.username.orEmpty()
        val ext = username.lowercase(Locale.US)
        val domain = domainOf(account)
        val host = account.params.serverAddress?.domain.orEmpty().lowercase(Locale.US)
        if (ext.isEmpty() || domain.isEmpty() || !TelreiServerLookup.isTelreiHost(host)) return null

        val authInfo = core.authInfoList.firstOrNull {
            it.username.equals(username, ignoreCase = true) && (
                it.domain.equals(domain, ignoreCase = true) ||
                    it.realm.equals(domain, ignoreCase = true)
                )
        }
        if (authInfo == null) {
            Log.w("$TAG No sign in details found for [$ext@$domain]")
            return null
        }
        val (secret, kind) = secretOf(authInfo, domain) ?: return null

        val ts = System.currentTimeMillis() / 1000
        val token = sha256("$ext:$domain:$ts:$secret")
        val url = "https://$host$PATH?v=1&domain=${encode(domain)}&ext=${encode(ext)}&ts=$ts&token=$token$kind"
        return Request("$ext@$domain", domain, url)
    }

    /** The app keeps the SIP digest (HA1) instead of the password once it has signed in. */
    private fun secretOf(authInfo: AuthInfo, domain: String): Pair<String, String>? {
        val password = authInfo.password.orEmpty()
        if (password.isNotEmpty()) return Pair(password, "")
        val ha1 = authInfo.ha1.orEmpty().lowercase(Locale.US)
        val realm = authInfo.realm.orEmpty()
        if (ha1.isEmpty() || (realm.isNotEmpty() && !realm.equals(domain, ignoreCase = true))) return null
        return when (ha1.length) {
            32 -> Pair(ha1, "&h=md5")
            64 -> Pair(ha1, "&h=sha256")
            else -> null
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun sha256(value: String): String {
        return MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** Null when the server didn't give a usable answer. */
    @WorkerThread
    private fun download(request: Request): Answer? {
        var connection: HttpURLConnection? = null
        try {
            connection = URL(request.url).openConnection() as HttpURLConnection
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", "TelreiAndroid")
            val code = connection.responseCode
            if (code != 200) {
                Log.w("$TAG Server answered [$code] for [${request.key}]")
                return null
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val items = json.optJSONArray("items") ?: return null
            val people = linkedMapOf<String, String>()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val number = item.optString("number").trim()
                if (number.isEmpty()) continue
                people[number] = item.optString("name").trim().ifEmpty { number }
            }
            // Missing when the phone system couldn't be asked: the lights then stay as they were
            val presence = json.optJSONArray("presence")
            var lights: MutableMap<String, Status>? = null
            if (presence != null) {
                lights = hashMapOf()
                for (i in 0 until presence.length()) {
                    val item = presence.optJSONObject(i) ?: continue
                    val number = item.optString("number").trim()
                    if (number.isEmpty()) continue
                    lights[number] = when (item.optString("status")) {
                        "online" -> Status.ONLINE
                        "phone" -> Status.ON_A_CALL
                        "ring" -> Status.RINGING
                        else -> Status.OFFLINE
                    }
                }
            }
            Log.i("$TAG Loaded [${people.size}] contacts and [${lights?.size ?: 0}] lights for [${request.key}]")
            return Answer(people, lights, json.optLong("refresh", 60L).coerceIn(30L, 3600L))
        } catch (e: Exception) {
            Log.w("$TAG Can't load contacts for [${request.key}]: ${e.javaClass.simpleName}")
            return null
        } finally {
            connection?.disconnect()
        }
    }

    @WorkerThread
    private fun apply(core: Core, domain: String, people: Map<String, String>) {
        if (core.globalState != GlobalState.On) return
        // Signed out while the list was loading
        if (core.accountList.none { domainOf(it) == domain }) return

        var list = core.getFriendListByName(LIST_NAME)
        if (list == null) {
            list = core.createFriendList()
            list.isDatabaseStorageEnabled = false // the server has the list, it is loaded again at each start
            list.type = FriendList.Type.Default
            list.displayName = LIST_NAME
            core.addFriendList(list)
        }

        val missing = LinkedHashMap(people)
        var changed = false
        for (friend in list.friends) {
            val address = friend.address ?: continue
            if (address.domain.orEmpty().lowercase(Locale.US) != domain) continue
            val number = address.username.orEmpty()
            if (missing[number] == friend.name) {
                missing.remove(number)
            } else {
                list.removeFriend(friend)
                coreContext.contactsManager.contactRemoved(friend)
                changed = true
            }
        }

        for ((number, name) in missing) {
            val address = core.interpretUrl("sip:$number@$domain", false) ?: continue
            val friend = core.createFriend()
            friend.refKey = "$REF_KEY$number@$domain"
            friend.name = name
            friend.isSubscribesEnabled = false
            friend.incSubscribePolicy = SubscribePolicy.SPDeny
            friend.addAddress(address)
            list.addLocalFriend(friend)
            coreContext.contactsManager.newContactAdded(friend)
            changed = true
        }
        if (changed) {
            Log.i("$TAG Contacts of [$domain] updated")
            coreContext.contactsManager.notifyContactsListChanged()
        }
    }
}
