/*
 * Copyright (c) 2010-2023 Belledonne Communications SARL.
 *
 * This file is part of linphone-android
 * (see https://www.linphone.org).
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
package org.linphone.ui.assistant.viewmodel

import androidx.annotation.UiThread
import androidx.annotation.WorkerThread
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.MutableLiveData
import java.util.Locale
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.R
import org.linphone.core.Account
import org.linphone.core.AuthInfo
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.MediaEncryption
import org.linphone.core.Reason
import org.linphone.core.RegistrationState
import org.linphone.core.TransportType
import org.linphone.core.tools.Log
import org.linphone.telrei.TelreiServerLookup
import org.linphone.ui.GenericViewModel
import org.linphone.utils.AppUtils
import org.linphone.utils.Event

class ThirdPartySipAccountLoginViewModel
    @UiThread
    constructor() : GenericViewModel() {
    companion object {
        private const val TAG = "[Third Party SIP Account Login ViewModel]"
    }

    val username = MutableLiveData<String>()

    val authId = MutableLiveData<String>()

    val password = MutableLiveData<String>()

    val domain = MutableLiveData<String>()

    val displayName = MutableLiveData<String>()

    val transport = MutableLiveData<String>()

    val internationalPrefix = MutableLiveData<String>()

    val internationalPrefixIsoCountryCode = MutableLiveData<String>()

    val showPassword = MutableLiveData<Boolean>()

    val expandAdvancedSettings = MutableLiveData<Boolean>()

    val proxy = MutableLiveData<String>()

    val outboundProxy = MutableLiveData<String>()

    val loginEnabled = MediatorLiveData<Boolean>()

    val registrationInProgress = MutableLiveData<Boolean>()

    val accountLoggedInEvent: MutableLiveData<Event<Boolean>> by lazy {
        MutableLiveData()
    }

    val accountLoginErrorEvent: MutableLiveData<Event<String>> by lazy {
        MutableLiveData()
    }

    val defaultTransportIndexEvent: MutableLiveData<Event<Int>> by lazy {
        MutableLiveData()
    }

    val availableTransports = arrayListOf<String>()

    private lateinit var newlyCreatedAuthInfo: AuthInfo
    private lateinit var newlyCreatedAccount: Account

    private val coreListener = object : CoreListenerStub() {
        @WorkerThread
        override fun onAccountRegistrationStateChanged(
            core: Core,
            account: Account,
            state: RegistrationState?,
            message: String
        ) {
            if (account == newlyCreatedAccount) {
                Log.i("$TAG Newly created account registration state is [$state] ($message)")

                if (state == RegistrationState.Ok) {
                    registrationInProgress.postValue(false)
                    core.removeListener(this)

                    // Set new account as default
                    core.defaultAccount = newlyCreatedAccount
                    accountLoggedInEvent.postValue(Event(true))
                } else if (state == RegistrationState.Failed) {
                    registrationInProgress.postValue(false)
                    core.removeListener(this)

                    val error = when (account.error) {
                        Reason.Forbidden -> {
                            AppUtils.getString(R.string.assistant_account_login_forbidden_error)
                        }
                        else -> {
                            AppUtils.getFormattedString(
                                R.string.assistant_account_login_error,
                                account.error.toString()
                            )
                        }
                    }
                    accountLoginErrorEvent.postValue(Event(error))

                    Log.e("$TAG Account failed to REGISTER [$message], removing it")
                    core.removeAuthInfo(newlyCreatedAuthInfo)
                    core.removeAccount(newlyCreatedAccount)
                    forgetSavedPasswords(
                        core,
                        newlyCreatedAuthInfo.username.orEmpty(),
                        newlyCreatedAuthInfo.domain.orEmpty()
                    )
                }
            }
        }
    }

    init {
        showPassword.value = false
        expandAdvancedSettings.value = false
        registrationInProgress.value = false

        loginEnabled.addSource(username) {
            loginEnabled.value = isLoginButtonEnabled()
        }
        loginEnabled.addSource(domain) {
            loginEnabled.value = isLoginButtonEnabled()
        }

        // TODO: handle formatting errors ?

        availableTransports.add(TransportType.Udp.name.uppercase(Locale.getDefault()))
        availableTransports.add(TransportType.Tcp.name.uppercase(Locale.getDefault()))
        availableTransports.add(TransportType.Tls.name.uppercase(Locale.getDefault()))

        coreContext.postOnCoreThread {
            domain.postValue(corePreferences.thirdPartySipAccountDefaultDomain)

            val defaultTransport = corePreferences.thirdPartySipAccountDefaultTransport.uppercase(
                Locale.getDefault()
            )
            val index = if (defaultTransport.isNotEmpty()) {
                availableTransports.indexOf(defaultTransport)
            } else {
                availableTransports.size - 1
            }
            defaultTransportIndexEvent.postValue(Event(index))
        }
    }

    @UiThread
    fun login() {
        // Telrei: the client only types the domain, DNS says which server it lives on
        val typedDomain = TelreiServerLookup.clean(domain.value.orEmpty())
        var user = TelreiServerLookup.stripInvisible(username.value.orEmpty())
        if (user.startsWith("sips:")) {
            user = user.substring("sips:".length)
        } else if (user.startsWith("sip:")) {
            user = user.substring("sip:".length)
        }
        if (user.contains("@")) {
            user = user.split("@")[0]
        }
        // Pasted or typed text can carry spaces or characters nobody can see, even in the middle
        val pwd = TelreiServerLookup.stripInvisible(password.value.orEmpty())

        registrationInProgress.value = true
        Thread {
            val server = TelreiServerLookup.find(coreContext.context, typedDomain)
            if (server == null) {
                registrationInProgress.postValue(false)
                accountLoginErrorEvent.postValue(
                    Event(AppUtils.getString(R.string.telrei_domain_not_found))
                )
                return@Thread
            }
            coreContext.postOnCoreThread { core ->
                loginOnServer(core, user, pwd, typedDomain, server)
            }
        }.start()
    }

    /**
     * Telrei: removes every saved password for this extension. Once a server has answered, the SDK
     * can keep an entry with the realm filled in, and it prefers that one over a newer entry.
     */
    @WorkerThread
    private fun forgetSavedPasswords(core: Core, user: String, domain: String) {
        for (authInfo in core.authInfoList) {
            val sameUser = authInfo.username.orEmpty() == user
            val sameDomain = authInfo.domain.orEmpty().equals(domain, ignoreCase = true) ||
                authInfo.realm.orEmpty().equals(domain, ignoreCase = true)
            if (sameUser && sameDomain) {
                Log.w("$TAG Removing a saved password left for extension [$user] on [$domain]")
                core.removeAuthInfo(authInfo)
            }
        }
    }

    @WorkerThread
    private fun loginOnServer(
        core: Core,
        user: String,
        pwd: String,
        domain: String,
        server: TelreiServerLookup.Server
    ) {
        core.loadConfigFromXml(corePreferences.thirdPartyDefaultValuesPath)

        // Telrei is encrypted only: TLS for signaling, SRTP for audio
        core.mediaEncryption = MediaEncryption.SRTP
        core.isMediaEncryptionMandatory = true

        val identity = "sip:$user@$domain"
        val identityAddress = Factory.instance().createAddress(identity)
        if (identityAddress == null) {
            Log.e("$TAG Can't parse [$identity] as Address!")
            registrationInProgress.postValue(false)
            showRedToast(R.string.assistant_login_cant_parse_address_toast, R.drawable.warning_circle)
            return
        }
        Log.i("$TAG Computed SIP identity is [${identityAddress.asStringUriOnly()}]")

        val found = core.accountList.find {
            it.params.identityAddress?.weakEqual(identityAddress) == true
        }
        if (found != null) {
            Log.w("$TAG An account with the same identity address already exists, do not add it again!")
            registrationInProgress.postValue(false)
            showRedToast(R.string.assistant_account_login_already_connected_error, R.drawable.warning_circle)
            return
        }

        val serverAddress = TelreiServerLookup.createServerAddress(server)
        if (serverAddress == null) {
            Log.e("$TAG Can't create server address for [${server.host}:${server.port}]")
            registrationInProgress.postValue(false)
            showRedToast(R.string.assistant_login_cant_parse_address_toast, R.drawable.warning_circle)
            return
        }
        Log.i("$TAG Telrei server for [$domain] is [${serverAddress.asStringUriOnly()}]")

        // Telrei: always use the password that was just entered, never one left from an earlier try
        forgetSavedPasswords(core, user, domain)

        newlyCreatedAuthInfo = Factory.instance().createAuthInfo(
            user,
            "",
            pwd,
            null,
            null,
            domain
        )
        core.addAuthInfo(newlyCreatedAuthInfo)

        val accountParams = core.createAccountParams()
        accountParams.identityAddress = identityAddress
        accountParams.serverAddress = serverAddress
        accountParams.routesAddresses = arrayOf(serverAddress)

        newlyCreatedAccount = core.createAccount(accountParams)

        core.addListener(coreListener)
        core.addAccount(newlyCreatedAccount)
    }

    @UiThread
    fun toggleShowPassword() {
        showPassword.value = showPassword.value == false
    }

    @UiThread
    private fun isLoginButtonEnabled(): Boolean {
        // Password isn't mandatory as authentication could be Bearer
        return username.value.orEmpty().isNotEmpty() && domain.value.orEmpty().isNotEmpty()
    }

    @UiThread
    fun toggleAdvancedSettingsExpand() {
        expandAdvancedSettings.value = expandAdvancedSettings.value == false
    }
}
