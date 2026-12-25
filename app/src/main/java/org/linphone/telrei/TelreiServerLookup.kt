/*
 * Telrei server lookup.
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

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.os.Build
import androidx.annotation.AnyThread
import androidx.annotation.RequiresApi
import androidx.annotation.WorkerThread
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.Factory
import org.linphone.core.TransportType
import org.linphone.core.tools.Log

/**
 * The client only types their domain (for example laaa.telrei.com).
 * DNS says which Telrei server that domain lives on:
 *  1. SRV record _sips._tcp.<domain>
 *  2. CNAME record of <domain>
 * The answer must be a host under .telrei.com. There is no built-in server.
 * The app then connects to that host by name over TLS, so each server keeps its own certificate.
 */
object TelreiServerLookup {
    private const val TAG = "[Telrei Server Lookup]"

    const val DEFAULT_PORT = 5061
    private const val ALLOWED_SUFFIX = ".telrei.com"

    private const val TYPE_A = 1
    private const val TYPE_CNAME = 5
    private const val TYPE_SRV = 33
    private const val CLASS_IN = 1
    private const val TIMEOUT_MS = 4000L

    data class Server(val host: String, val port: Int)

    private class Record(
        val owner: String,
        val type: Int,
        val target: String,
        val priority: Int,
        val weight: Int,
        val port: Int
    )

    /**
     * Removes every space, line break and invisible character, wherever it is in the text.
     * Extensions, domains and Telrei passwords never contain any.
     */
    @AnyThread
    fun stripInvisible(raw: String): String {
        return raw.filterNot {
            it.isWhitespace() || it.category == CharCategory.FORMAT ||
                it.category == CharCategory.CONTROL || it == '\u2800' || it == '\u3164'
        }
    }

    @AnyThread
    fun clean(raw: String): String {
        var value = stripInvisible(raw).lowercase(Locale.US)
        if (value.startsWith("sips:")) value = value.substring(5)
        if (value.startsWith("sip:")) value = value.substring(4)
        if (value.contains("@")) value = value.substringAfter("@")
        if (value.contains(":")) value = value.substringBefore(":")
        return value.trim().trimEnd('.')
    }

    @AnyThread
    fun isTelreiHost(host: String): Boolean = allowed(host)

    @AnyThread
    private fun allowed(host: String): Boolean {
        return host.endsWith(ALLOWED_SUFFIX) && host.length > ALLOWED_SUFFIX.length
    }

    @WorkerThread
    fun find(context: Context, domainRaw: String): Server? {
        val domain = clean(domainRaw)
        if (domain.isEmpty() || !domain.contains(".")) return null

        try {
            val srvAnswer = query(context, "_sips._tcp.$domain", TYPE_SRV)
            if (srvAnswer != null) {
                val best = parse(srvAnswer)
                    .filter { it.type == TYPE_SRV && allowed(it.target) }
                    .sortedWith(compareBy<Record> { it.priority }.thenByDescending { it.weight })
                    .firstOrNull()
                if (best != null) {
                    val port = if (best.port in 1..65535) best.port else DEFAULT_PORT
                    Log.i("$TAG SRV record for [$domain] names server [${best.target}:$port]")
                    return Server(best.target, port)
                }
            }

            val aAnswer = query(context, domain, TYPE_A)
            if (aAnswer != null) {
                val cname = parse(aAnswer).firstOrNull {
                    it.type == TYPE_CNAME && it.owner == domain && allowed(it.target)
                }
                if (cname != null) {
                    Log.i("$TAG CNAME record for [$domain] names server [${cname.target}]")
                    return Server(cname.target, DEFAULT_PORT)
                }
            }
        } catch (e: Exception) {
            Log.e("$TAG Lookup for [$domain] failed: $e")
        }

        Log.w("$TAG DNS names no Telrei server for [$domain]")
        return null
    }

    /**
     * Checks every Telrei account again, in case a client domain was moved to another server.
     * If DNS does not answer, the account keeps the server it used last time.
     */
    @AnyThread
    fun refreshAccounts() {
        coreContext.postOnCoreThread { core ->
            val domains = arrayListOf<String>()
            for (account in core.accountList) {
                val serverHost = account.params.serverAddress?.domain.orEmpty().lowercase(Locale.US)
                val domain = account.params.identityAddress?.domain.orEmpty().lowercase(Locale.US)
                if (allowed(serverHost) && domain.isNotEmpty() && !domains.contains(domain)) {
                    domains.add(domain)
                }
            }
            if (domains.isEmpty()) return@postOnCoreThread

            Thread {
                for (domain in domains) {
                    val server = find(coreContext.context, domain) ?: continue
                    coreContext.postOnCoreThread { core2 ->
                        for (account in core2.accountList) {
                            val accountDomain = account.params.identityAddress?.domain.orEmpty().lowercase(
                                Locale.US
                            )
                            if (accountDomain != domain) continue
                            val current = account.params.serverAddress
                            val currentHost = current?.domain.orEmpty().lowercase(Locale.US)
                            if (!allowed(currentHost)) continue
                            if (currentHost == server.host && current?.port == server.port) continue

                            val address = createServerAddress(server) ?: continue
                            Log.i(
                                "$TAG [$domain] moved from [$currentHost] to [${server.host}:${server.port}], updating account"
                            )
                            val params = account.params.clone()
                            params.serverAddress = address
                            params.routesAddresses = arrayOf(address)
                            account.params = params
                        }
                    }
                }
            }.start()
        }
    }

    @WorkerThread
    fun createServerAddress(server: Server): org.linphone.core.Address? {
        val address = Factory.instance().createAddress("sip:${server.host}:${server.port}")
        address?.transport = TransportType.Tls
        return address
    }

    // ---- DNS plumbing ----

    @WorkerThread
    private fun query(context: Context, name: String, type: Int): ByteArray? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val answer = querySystem(name, type)
            if (answer != null) return answer
        }
        return queryUdp(context, name, type)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @WorkerThread
    private fun querySystem(name: String, type: Int): ByteArray? {
        return try {
            val latch = CountDownLatch(1)
            var result: ByteArray? = null
            val executor = Executor { it.run() }
            DnsResolver.getInstance().rawQuery(
                null,
                name,
                CLASS_IN,
                type,
                DnsResolver.FLAG_EMPTY,
                executor,
                null,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        result = answer
                        latch.countDown()
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        Log.w("$TAG System DNS query for [$name] failed: $error")
                        latch.countDown()
                    }
                }
            )
            latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            result
        } catch (e: Exception) {
            Log.w("$TAG System DNS query for [$name] threw: $e")
            null
        }
    }

    @WorkerThread
    private fun queryUdp(context: Context, name: String, type: Int): ByteArray? {
        val servers = arrayListOf<InetAddress>()
        try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val properties = manager.getLinkProperties(manager.activeNetwork)
            if (properties != null) servers.addAll(properties.dnsServers)
        } catch (e: Exception) {
            Log.w("$TAG Can't read this network's DNS servers: $e")
        }
        if (servers.isEmpty()) return null

        val request = buildQuery(name, type)
        for (server in servers) {
            try {
                DatagramSocket().use { socket ->
                    socket.soTimeout = 2000
                    socket.send(DatagramPacket(request, request.size, server, 53))
                    val buffer = ByteArray(1500)
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    if (packet.length >= 12 && buffer[0] == request[0] && buffer[1] == request[1]) {
                        return buffer.copyOf(packet.length)
                    }
                }
            } catch (e: Exception) {
                Log.w("$TAG DNS query to [$server] for [$name] failed: $e")
            }
        }
        return null
    }

    private fun buildQuery(name: String, type: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val id = (System.nanoTime() and 0xFFFF).toInt()
        out.write(id shr 8)
        out.write(id and 0xFF)
        out.write(0x01) // recursion desired
        out.write(0x00)
        out.write(0); out.write(1) // one question
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        for (label in name.split(".")) {
            if (label.isEmpty()) continue
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes, 0, bytes.size)
        }
        out.write(0)
        out.write(type shr 8)
        out.write(type and 0xFF)
        out.write(0)
        out.write(CLASS_IN)
        return out.toByteArray()
    }

    private fun u8(data: ByteArray, at: Int): Int = data[at].toInt() and 0xFF

    private fun u16(data: ByteArray, at: Int): Int = (u8(data, at) shl 8) or u8(data, at + 1)

    /** Reads a DNS name at [start]. Returns the name and the offset right after it. */
    private fun readName(data: ByteArray, start: Int): Pair<String, Int> {
        val builder = StringBuilder()
        var position = start
        var end = -1
        var jumps = 0
        while (true) {
            val length = u8(data, position)
            if (length == 0) {
                if (end == -1) end = position + 1
                break
            }
            if ((length and 0xC0) == 0xC0) {
                if (end == -1) end = position + 2
                position = ((length and 0x3F) shl 8) or u8(data, position + 1)
                jumps++
                if (jumps > 20) throw IllegalStateException("DNS name loops")
                continue
            }
            position++
            if (builder.isNotEmpty()) builder.append('.')
            builder.append(String(data, position, length, Charsets.US_ASCII))
            position += length
        }
        return Pair(builder.toString().lowercase(Locale.US), end)
    }

    private fun parse(data: ByteArray): List<Record> {
        val records = arrayListOf<Record>()
        try {
            if (data.size < 12) return records
            val questions = u16(data, 4)
            val answers = u16(data, 6)
            var position = 12
            repeat(questions) {
                position = readName(data, position).second + 4
            }
            repeat(answers) {
                val (owner, afterName) = readName(data, position)
                val type = u16(data, afterName)
                val length = u16(data, afterName + 8)
                val rdata = afterName + 10
                when (type) {
                    TYPE_CNAME -> {
                        val target = readName(data, rdata).first
                        records.add(Record(owner, type, target, 0, 0, 0))
                    }
                    TYPE_SRV -> {
                        val target = readName(data, rdata + 6).first
                        records.add(
                            Record(owner, type, target, u16(data, rdata), u16(data, rdata + 2), u16(data, rdata + 4))
                        )
                    }
                }
                position = rdata + length
            }
        } catch (e: Exception) {
            Log.w("$TAG Can't read DNS answer: $e")
        }
        return records
    }
}
