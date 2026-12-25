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
import org.json.JSONObject
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.Account
import org.linphone.core.AuthInfo
import org.linphone.core.Core
import org.linphone.core.Friend
import org.linphone.core.FriendList
import org.linphone.core.GlobalState
import org.linphone.core.SubscribePolicy
import org.linphone.core.tools.Log

/**
 * The company directory: every extension of the client's own domain, shown in Contacts.
 * The app asks the Telrei server the account is connected to, right after it registers.
 * The password is never sent, only a one time SHA-256 made from it (same as the Windows app).
 */
object TelreiDirectory {
    private const val TAG = "[Telrei Directory]"

    private const val LIST_NAME = "Telrei directory"
    private const val PATH = "/app/telrei_directory/directory.php"
    private const val MIN_SECONDS_BETWEEN_LOADS = 600L

    private const val FIRST_RETRY_MS = 30000L
    private const val MAX_RETRIES = 6

    private val lastTries = hashMapOf<String, Long>()

    private class Request(val key: String, val domain: String, val url: String)

    /** The server owns these contacts, they can't be edited or deleted in the app. */
    @WorkerThread
    fun owns(friend: Friend): Boolean = friend.friendList?.displayName == LIST_NAME

    /** Call when an account is registered. */
    @WorkerThread
    fun onRegistered(core: Core, account: Account) {
        val key = keyOf(account)
        val now = System.currentTimeMillis() / 1000
        val last = lastTries[key]
        if (last != null && now - last in 0 until MIN_SECONDS_BETWEEN_LOADS) return
        lastTries[key] = now
        load(core, account, 0)
    }

    @WorkerThread
    private fun load(core: Core, account: Account, retries: Int) {
        val request = prepare(core, account) ?: return
        Thread {
            val people = download(request)
            if (people != null) {
                coreContext.postOnCoreThread { readyCore ->
                    apply(readyCore, request.domain, people)
                }
            } else if (retries < MAX_RETRIES) {
                // 30 seconds, then 1, 2, 4, 8 and 16 minutes
                coreContext.postOnCoreThreadDelayed({ readyCore ->
                    val same = readyCore.accountList.find { keyOf(it) == request.key }
                    if (readyCore.globalState == GlobalState.On && same != null) {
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

    /** Extension to name, or null when the server didn't give a usable answer. */
    @WorkerThread
    private fun download(request: Request): Map<String, String>? {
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
            val items = JSONObject(body).optJSONArray("items") ?: return null
            val people = linkedMapOf<String, String>()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val number = item.optString("number").trim()
                if (number.isEmpty()) continue
                people[number] = item.optString("name").trim().ifEmpty { number }
            }
            Log.i("$TAG Loaded [${people.size}] contacts for [${request.key}]")
            return people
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
            friend.refKey = "telrei-$number@$domain"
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
