package com.emi.tuyeasie.data

import android.content.Context
import com.alibaba.fastjson.JSON
import com.thingclips.sdk.core.PluginManager
import com.thingclips.sdk.home.bean.InviteMessageBean
import com.thingclips.smart.android.user.api.IBooleanCallback
import com.thingclips.smart.android.user.api.ILoginCallback
import com.thingclips.smart.android.user.bean.User
import com.thingclips.smart.home.sdk.ThingHomeSdk
import com.thingclips.smart.home.sdk.bean.HomeBean
import com.thingclips.smart.home.sdk.bean.MemberBean
import com.thingclips.smart.home.sdk.callback.IThingGetHomeListCallback
import com.thingclips.smart.home.sdk.callback.IThingGetMemberListCallback
import com.thingclips.smart.home.sdk.callback.IThingHomeResultCallback
import com.thingclips.smart.interior.api.IThingUserPlugin
import com.thingclips.smart.interior.callback.ILogoutSuccessListener
import com.thingclips.smart.sdk.api.IResultCallback
import com.thingclips.smart.sdk.api.IThingDataCallback
import com.thingclips.smart.sdk.api.wifibackup.api.bean.CurrentWifiInfoBean
import com.thingclips.smart.sdk.api.wifibackup.api.bean.SwitchWifiResultBean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

enum class TuyaAccountKind(val label: String) {
    TEMPORARY("Temporary account"),
    USER("User account")
}

data class SavedTuyaAccount(val kind: TuyaAccountKind, val account: TuyaAccount)

data class TuyaManagedDevice(
    val deviceId: String,
    val name: String,
    val productId: String,
    val homeName: String,
    val capabilities: DeviceCapabilities,
    val activated: ActivatedDevice
)

sealed interface AccountSwitchOutcome {
    data class Switched(val account: TuyaAccount, val movedDeviceCount: Int) : AccountSwitchOutcome
    data class CrossRegionConflict(
        val targetAccount: TuyaAccount,
        val targetRegion: String,
        val guestRegion: String,
        val guestDeviceCount: Int
    ) : AccountSwitchOutcome
}

class TuyaSdkException(val stage: String, val code: String, message: String) :
    RuntimeException(if (message.isBlank()) "$stage failed ($code)" else "$stage failed ($code): $message")

// Device beans from activation and home detail carry no schemaMap; the SDK's data cache holds the schema.
fun deviceCapabilities(bean: com.thingclips.smart.sdk.bean.DeviceBean): DeviceCapabilities {
    val schema = checkNotNull(ThingHomeSdk.getDataInstance().getSchema(bean.devId)) {
        "Tuya SDK has no schema for ${bean.devId}"
    }
    return DeviceCapabilities(
        dataPoints = schema.values.map {
            val id = checkNotNull(it.id) { "DP schema on ${bean.devId} has no id" }
            val code = checkNotNull(it.code) { "DP schema $id on ${bean.devId} has no code" }
            val mode = checkNotNull(it.mode) { "DP schema $id ($code) on ${bean.devId} has no mode" }
            val type = checkNotNull(it.type) { "DP schema $id ($code) on ${bean.devId} has no type" }
            TuyaDataPointSchema(
                id = id,
                code = code,
                // Tuya omits name, property, and schemaType on some DPs (e.g. raw/file DPs).
                name = it.name.orEmpty(),
                mode = mode,
                type = type,
                propertyJson = it.property.orEmpty(),
                schemaType = it.schemaType.orEmpty()
            )
        },
        mac = bean.mac,
        tuyaLan = bean.isHasLanCommunication()
    )
}

// ThingHomeSdk holds one process-wide signed-in session; every sign-in, logout, home query and prepare serializes on this.
val tuyaSdkLock = Mutex()
@Volatile var lastSignedInTuyaUid: String? = null
private const val REGISTER_CODE_TYPE = 1

fun isSessionExpiredError(code: String): Boolean =
    code == "105" || code == "USER_SESSION_INVALID" || code == "USER_SESSION_LOSS"

/**
 * Ends the SDK's session without the cloud `loginout`, which invalidates the account's sid. removeUser() clears the
 * local session and the SDK's logout listeners clear their caches, leaving every saved sid usable for loginSuccess().
 */
fun clearSessionLocally() {
    val user = ThingHomeSdk.getUserInstance()
    if (!user.isLogin) return
    user.removeUser()
    PluginManager.service(IThingUserPlugin::class.java).logoutSuccessListeners.forEach(ILogoutSuccessListener::logoutSuccess)
    lastSignedInTuyaUid = null
}

/** Restores a saved SDK User JSON locally without a cloud login. */
fun restoreUserSession(userJson: String) {
    val restored = JSON.parseObject(userJson, User::class.java)
    val user = ThingHomeSdk.getUserInstance()
    val current = if (user.isLogin) checkNotNull(user.user) { "Signed-in Tuya session has no user" } else null
    if (current == null || current.uid != restored.uid || current.sid != restored.sid) {
        clearSessionLocally()
        user.loginSuccess(restored)
    }
}

class TuyaAccountRepository(context: Context, private val store: SecureSettingsStore) {
    private val appContext = context.applicationContext

    fun savedAccount(): SavedTuyaAccount? = store.loadTuyaAccount()

    /** Signs in to an existing email account during initial setup and saves it as the single active account. */
    suspend fun signInInitialAccount(email: String, password: String): TuyaAccount {
        clearSessionLocally()
        val user = loginEmail(CountryCodeProvider.current(appContext), email, password)
        val account = TuyaAccount(email, password, checkNotNull(user.phoneCode) { "Signed-in Tuya user has no country code" })
        store.saveTuyaAccount(SavedTuyaAccount(TuyaAccountKind.USER, account))
        recordDataCenter(account)
        return account
    }

    /**
     * Switches to an existing email account as the single app account. If the active temporary guest account has
     * paired devices in the same data center, transfers ownership of its homes to the existing account and drops
     * the guest. If the data centers differ, returns [AccountSwitchOutcome.CrossRegionConflict] unless
     * [forceCrossRegion] is true (in which case the guest account is dropped).
     */
    suspend fun switchToExistingAccount(
        email: String,
        password: String,
        forceCrossRegion: Boolean = false
    ): AccountSwitchOutcome = withContext(NonCancellable) {
        val existing = store.loadTuyaAccount()
        var guestJson: String? = null
        var guestUid: String? = null
        var guestRegion: String? = null
        var nonEmptyHomeIds = emptyList<Long>()
        var guestDeviceCount = 0

        if (existing != null && existing.kind == TuyaAccountKind.TEMPORARY) {
            val savedJson = checkNotNull(store.loadTuyaUserJson()) { "Saved temporary account has no guest session" }
            restoreUserSession(savedJson)
            guestJson = savedJson
            guestUid = existing.account.uid
            guestRegion = checkNotNull(ThingHomeSdk.getUserInstance().user) { "No signed-in guest user" }.domain?.regionCode
            val homeCounts = homes().map { it.homeId to homeDetail(it.homeId).deviceList.orEmpty().size }
            nonEmptyHomeIds = homeCounts.filter { it.second > 0 }.map { it.first }
            guestDeviceCount = homeCounts.sumOf { it.second }
        }

        clearSessionLocally()
        val targetUser = loginEmail(CountryCodeProvider.current(appContext), email, password)
        val targetUid = checkNotNull(targetUser.uid) { "Signed-in Tuya user has no uid" }
        val targetAccount = TuyaAccount(
            uid = email,
            password = password,
            countryCode = checkNotNull(targetUser.phoneCode) { "Signed-in Tuya user has no country code" }
        )
        val targetRegion = targetUser.domain?.regionCode

        if (guestDeviceCount == 0) {
            store.saveTuyaAccount(SavedTuyaAccount(TuyaAccountKind.USER, targetAccount))
            recordDataCenter(targetAccount)
            return@withContext AccountSwitchOutcome.Switched(targetAccount, movedDeviceCount = 0)
        }

        if (guestRegion != targetRegion) {
            if (!forceCrossRegion) {
                restoreUserSession(checkNotNull(guestJson))
                lastSignedInTuyaUid = checkNotNull(guestUid)
                return@withContext AccountSwitchOutcome.CrossRegionConflict(
                    targetAccount = targetAccount,
                    targetRegion = targetRegion.orEmpty(),
                    guestRegion = guestRegion.orEmpty(),
                    guestDeviceCount = guestDeviceCount
                )
            }
            store.saveTuyaAccount(SavedTuyaAccount(TuyaAccountKind.USER, targetAccount))
            recordDataCenter(targetAccount)
            return@withContext AccountSwitchOutcome.Switched(targetAccount, movedDeviceCount = 0)
        }

        val targetJson = JSON.toJSONString(targetUser)
        val activeGuestJson = checkNotNull(guestJson)
        val activeGuestUid = checkNotNull(guestUid)
        for (homeId in nonEmptyHomeIds) {
            restoreUserSession(activeGuestJson)
            val code = getInvitationCode(homeId)
            restoreUserSession(targetJson)
            joinHomeByInviteCode(code)
            restoreUserSession(activeGuestJson)
            val members = queryMemberList(homeId)
            val targetMemberId = members.single { it.uid == targetUid }.memberId
            val guestMemberId = members.single { it.uid == activeGuestUid }.memberId
            transferOwner(homeId, targetMemberId)
            removeMember(guestMemberId)
        }
        restoreUserSession(targetJson)
        lastSignedInTuyaUid = targetAccount.uid
        store.saveTuyaAccount(SavedTuyaAccount(TuyaAccountKind.USER, targetAccount))
        recordDataCenter(targetAccount)
        AccountSwitchOutcome.Switched(targetAccount, movedDeviceCount = guestDeviceCount)
    }

    /** Sends an email verification code (`codeType = 1`) for upgrading the active guest account in place. */
    suspend fun sendGuestUpgradeCode(email: String) = withContext(NonCancellable) {
        val saved = checkNotNull(store.loadTuyaAccount()) { "No temporary account to upgrade" }
        check(saved.kind == TuyaAccountKind.TEMPORARY) { "Active account is already registered" }
        val guestJson = checkNotNull(store.loadTuyaUserJson()) { "Saved temporary account has no guest session" }
        restoreUserSession(guestJson)
        val regionCode = checkNotNull(ThingHomeSdk.getUserInstance().user) { "No signed-in guest user" }.domain?.regionCode.orEmpty()
        suspendCancellableCoroutine { cont ->
            ThingHomeSdk.getUserInstance().sendVerifyCodeWithUserName(
                email,
                regionCode,
                saved.account.countryCode,
                REGISTER_CODE_TYPE,
                object : IResultCallback {
                    override fun onSuccess() = cont.resume(Unit)
                    // Tuya SDK callbacks can report a failure with a null error message.
                    override fun onError(code: String, error: String?) =
                        cont.resumeWithException(TuyaSdkException("Verification code", code, error.orEmpty()))
                }
            )
        }
    }

    /** Upgrades the active temporary guest account in place to a permanent email/password account, keeping all devices. */
    suspend fun upgradeGuestToEmail(email: String, password: String, code: String): TuyaAccount = withContext(NonCancellable) {
        val saved = checkNotNull(store.loadTuyaAccount()) { "No temporary account to upgrade" }
        check(saved.kind == TuyaAccountKind.TEMPORARY) { "Active account is already registered" }
        val guestJson = checkNotNull(store.loadTuyaUserJson()) { "Saved temporary account has no guest session" }
        restoreUserSession(guestJson)
        suspendCancellableCoroutine { cont ->
            ThingHomeSdk.getUserInstance().touristBindWithUserName(
                saved.account.countryCode,
                email,
                code,
                password,
                object : IBooleanCallback {
                    override fun onSuccess() = cont.resume(Unit)
                    override fun onError(errCode: String, error: String?) =
                        cont.resumeWithException(TuyaSdkException("Account upgrade", errCode, error.orEmpty()))
                }
            )
        }
        clearSessionLocally()
        val user = loginEmail(saved.account.countryCode, email, password)
        val permanent = TuyaAccount(
            uid = email,
            password = password,
            countryCode = checkNotNull(user.phoneCode) { "Upgraded Tuya user has no country code" }
        )
        store.remapAccountData(saved.account.uid, permanent.uid)
        store.saveTuyaAccount(SavedTuyaAccount(TuyaAccountKind.USER, permanent))
        recordDataCenter(permanent)
        permanent
    }

    // Called right after `account` signed in, so the SDK's current user is that account. The login response
    // carries a domain only sometimes (the SDK itself copies it only when present), so its absence records nothing.
    fun recordDataCenter(account: TuyaAccount) {
        val user = checkNotNull(ThingHomeSdk.getUserInstance().user) { "No signed-in Tuya user after signing in" }
        val regionCode = user.domain?.regionCode ?: return
        store.saveDataCenter(account.uid, regionCode)
    }

    fun forgetAccount(saved: SavedTuyaAccount) {
        val user = ThingHomeSdk.getUserInstance()
        val activeUid = if (user.isLogin) checkNotNull(user.user) { "Signed-in Tuya session has no user" }.uid else null
        if (lastSignedInTuyaUid == saved.account.uid || activeUid == saved.account.uid) clearSessionLocally()
        store.deleteTuyaAccount(saved.account.uid)
    }

    suspend fun listDevices(account: TuyaAccount, forceRefresh: Boolean = false): List<TuyaManagedDevice> {
        signIn(account, forceRefresh)
        return homes().flatMap { home ->
            homeDetail(home.homeId).deviceList.orEmpty().map {
                val deviceId = checkNotNull(it.devId) { "Device in home ${home.homeId} has no devId" }
                val localKey = checkNotNull(it.localKey) { "Device $deviceId has no localKey" }
                // Device/home names and productId are optional in Tuya cloud responses.
                val name = it.name.orEmpty()
                val productId = it.productId.orEmpty()
                TuyaManagedDevice(
                    deviceId = deviceId,
                    name = name,
                    productId = productId,
                    homeName = home.name.orEmpty(),
                    capabilities = deviceCapabilities(it),
                    activated = ActivatedDevice(
                        deviceId = deviceId,
                        localKey = localKey,
                        name = name,
                        productId = productId,
                        // Home-list beans leave `category` empty; `deviceCategory` carries the code (e.g. "sp").
                        category = it.deviceCategory,
                        ip = it.ip,
                        iconUrl = it.iconUrl
                    )
                )
            }
        }
    }

    suspend fun removeDevice(account: TuyaAccount, deviceId: String) {
        withDeviceSessionRetry(account, deviceId) {
            suspendCancellableCoroutine { cont ->
                ThingHomeSdk.newDeviceInstance(deviceId).removeDevice(object : IResultCallback {
                    override fun onSuccess() = cont.resume(Unit)
                    override fun onError(code: String, error: String?) =
                        cont.resumeWithException(TuyaSdkException("Remove device", code, error.orEmpty()))
                })
            }
        }
    }

    suspend fun renameDevice(account: TuyaAccount, deviceId: String, name: String) {
        withDeviceSessionRetry(account, deviceId) {
            suspendCancellableCoroutine { cont ->
                ThingHomeSdk.newDeviceInstance(deviceId).renameDevice(name, object : IResultCallback {
                    override fun onSuccess() = cont.resume(Unit)
                    override fun onError(code: String, error: String?) =
                        cont.resumeWithException(TuyaSdkException("Rename device", code, error.orEmpty()))
                })
            }
        }
    }

    /**
     * The network the device is on. Null when it cannot be asked: its firmware cannot change Wi-Fi networks without
     * being paired again, or it is offline in Tuya's cloud, which is how the question reaches it.
     */
    suspend fun deviceWifi(account: TuyaAccount, deviceId: String): DeviceWifi? {
        ensureDeviceLoaded(account, deviceId)
        val bean = checkNotNull(ThingHomeSdk.getDataInstance().getDeviceBean(deviceId)) { "Tuya SDK has no device bean for $deviceId" }
        if (!DeviceWifi.supported(bean.devAttribute) || !bean.isCloudOnline) return null
        val manager = ThingHomeSdk.getWifiSwitchManager(deviceId)
        try {
            val info = suspendCancellableCoroutine { cont ->
                manager.getCurrentWifiInfo(object : IThingDataCallback<CurrentWifiInfoBean> {
                    override fun onSuccess(result: CurrentWifiInfoBean) = cont.resume(result)
                    override fun onError(code: String, error: String?) =
                        cont.resumeWithException(TuyaSdkException("Read device Wi-Fi", code, error.orEmpty()))
                })
            }
            return DeviceWifi(info.ssid, info.signal, DeviceWifi.canSwitch(info.network, info.originJSONString))
        } finally {
            // The manager listens on the SDK's MQTT channel from the moment it is created.
            manager.onDestroy()
        }
    }

    /** Asks the device to join another Wi-Fi network. It answers through Tuya's cloud, so it has to be online there. */
    suspend fun switchDeviceWifi(account: TuyaAccount, deviceId: String, ssid: String, password: String) {
        ensureDeviceLoaded(account, deviceId)
        val manager = ThingHomeSdk.getWifiSwitchManager(deviceId)
        try {
            suspendCancellableCoroutine { cont ->
                manager.switchToNewWifi(ssid, password, object : IThingDataCallback<SwitchWifiResultBean> {
                    override fun onSuccess(result: SwitchWifiResultBean) = cont.resume(Unit)
                    override fun onError(code: String, error: String?) =
                        cont.resumeWithException(TuyaSdkException("Change device Wi-Fi", code, error.orEmpty()))
                })
            }
        } finally {
            manager.onDestroy()
        }
    }

    suspend fun signIn(requested: TuyaAccount, forceRefresh: Boolean = false) {
        val saved = checkNotNull(savedAccount()) { "No Tuya account saved" }
        check(saved.account.uid == requested.uid) { "Requested account ${requested.uid} is not the saved account" }
        val account = saved.account
        val user = ThingHomeSdk.getUserInstance()
        if (!forceRefresh && user.isLogin && lastSignedInTuyaUid == account.uid) return
        if (saved.kind == TuyaAccountKind.TEMPORARY) {
            val userJson = checkNotNull(store.loadTuyaUserJson()) { "Saved temporary account has no guest session" }
            restoreUserSession(userJson)
            lastSignedInTuyaUid = account.uid
            recordDataCenter(account)
            return
        }
        clearSessionLocally()
        loginEmail(account.countryCode, account.uid, account.password)
        recordDataCenter(account)
    }

    /** Signs into `account` and loads its home detail if `deviceId` is missing from the SDK's in-memory device cache. */
    suspend fun ensureDeviceLoaded(account: TuyaAccount, deviceId: String, forceRefresh: Boolean = false) {
        signIn(account, forceRefresh)
        if (ThingHomeSdk.getDataInstance().getDeviceBean(deviceId) != null) return
        try {
            loadDeviceFromHomes(deviceId)
        } catch (e: TuyaSdkException) {
            if (forceRefresh || !shouldRetryWithFreshLogin(e.code)) throw e
            signIn(account, forceRefresh = true)
            loadDeviceFromHomes(deviceId)
        }
    }

    private suspend fun withDeviceSessionRetry(account: TuyaAccount, deviceId: String, action: suspend () -> Unit) {
        ensureDeviceLoaded(account, deviceId)
        try {
            action()
        } catch (e: TuyaSdkException) {
            if (!shouldRetryWithFreshLogin(e.code)) throw e
            ensureDeviceLoaded(account, deviceId, forceRefresh = true)
            action()
        }
    }

    private fun shouldRetryWithFreshLogin(code: String): Boolean {
        if (code != "102" && !isSessionExpiredError(code)) return false
        return savedAccount()?.kind == TuyaAccountKind.USER
    }

    private suspend fun loadDeviceFromHomes(deviceId: String) {
        for (home in homes()) {
            homeDetail(home.homeId)
            if (ThingHomeSdk.getDataInstance().getDeviceBean(deviceId) != null) return
        }
    }

    private suspend fun loginEmail(countryCode: String, email: String, password: String): User =
        withContext(NonCancellable) {
            suspendCancellableCoroutine { cont ->
                ThingHomeSdk.getUserInstance().loginWithEmail(
                    countryCode, email, password,
                    object : ILoginCallback {
                        override fun onSuccess(user: User) {
                            lastSignedInTuyaUid = email
                            cont.resume(user)
                        }
                        override fun onError(code: String, error: String?) =
                            cont.resumeWithException(TuyaSdkException("Tuya account sign-in", code, error.orEmpty()))
                    }
                )
            }
        }

    private suspend fun homes(): List<HomeBean> = withContext(NonCancellable) {
        suspendCancellableCoroutine { cont ->
            ThingHomeSdk.getHomeManagerInstance().queryHomeList(object : IThingGetHomeListCallback {
                // SDK list callbacks may pass null for an empty list.
                override fun onSuccess(homes: List<HomeBean>?) = cont.resume(homes.orEmpty())
                override fun onError(code: String, error: String?) =
                    cont.resumeWithException(TuyaSdkException("Home query", code, error.orEmpty()))
            })
        }
    }

    private suspend fun homeDetail(homeId: Long): HomeBean = withContext(NonCancellable) {
        suspendCancellableCoroutine { cont ->
            ThingHomeSdk.newHomeInstance(homeId).getHomeDetail(object : IThingHomeResultCallback {
                override fun onSuccess(home: HomeBean) = cont.resume(home)
                override fun onError(code: String, error: String?) =
                    cont.resumeWithException(TuyaSdkException("Home detail", code, error.orEmpty()))
            })
        }
    }

    private suspend fun getInvitationCode(homeId: Long): String = withContext(NonCancellable) {
        suspendCancellableCoroutine { cont ->
            ThingHomeSdk.getMemberInstance().getInvitationMessage(homeId, object : IThingDataCallback<InviteMessageBean> {
                override fun onSuccess(result: InviteMessageBean) =
                    cont.resume(checkNotNull(result.invitationCode) { "Home invitation has no code" })
                override fun onError(code: String, error: String?) =
                    cont.resumeWithException(TuyaSdkException("Create home invite", code, error.orEmpty()))
            })
        }
    }

    private suspend fun joinHomeByInviteCode(code: String) = withContext(NonCancellable) {
        suspendCancellableCoroutine { cont ->
            ThingHomeSdk.getHomeManagerInstance().joinHomeByInviteCode(code, object : IResultCallback {
                override fun onSuccess() = cont.resume(Unit)
                override fun onError(errCode: String, error: String?) =
                    cont.resumeWithException(TuyaSdkException("Join temporary home", errCode, error.orEmpty()))
            })
        }
    }

    private suspend fun queryMemberList(homeId: Long): List<MemberBean> = withContext(NonCancellable) {
        suspendCancellableCoroutine { cont ->
            ThingHomeSdk.getMemberInstance().queryMemberList(homeId, object : IThingGetMemberListCallback {
                // SDK list callbacks may pass null for an empty list.
                override fun onSuccess(members: List<MemberBean>?) = cont.resume(members.orEmpty())
                override fun onError(code: String, error: String?) =
                    cont.resumeWithException(TuyaSdkException("Home members", code, error.orEmpty()))
            })
        }
    }

    private suspend fun transferOwner(homeId: Long, memberId: Long) = withContext(NonCancellable) {
        suspendCancellableCoroutine { cont ->
            ThingHomeSdk.getMemberInstance().transferOwner(homeId, memberId, object : IResultCallback {
                override fun onSuccess() = cont.resume(Unit)
                override fun onError(code: String, error: String?) =
                    cont.resumeWithException(TuyaSdkException("Transfer home ownership", code, error.orEmpty()))
            })
        }
    }

    private suspend fun removeMember(memberId: Long) = withContext(NonCancellable) {
        suspendCancellableCoroutine { cont ->
            ThingHomeSdk.getMemberInstance().removeMember(memberId, object : IResultCallback {
                override fun onSuccess() = cont.resume(Unit)
                override fun onError(code: String, error: String?) =
                    cont.resumeWithException(TuyaSdkException("Leave temporary home", code, error.orEmpty()))
            })
        }
    }
}
