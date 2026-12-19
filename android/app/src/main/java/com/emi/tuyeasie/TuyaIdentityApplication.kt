package com.emi.tuyeasie

import android.app.Application
import android.content.ComponentCallbacks
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager

class TuyaIdentityApplication(private val real: Application) : Application() {
    private val tuyaPackageManager: PackageManager

    init {
        attachBaseContext(real)
        tuyaPackageManager = TuyaPackageManager(real.packageManager, real.resources, real.packageName)
    }

    override fun getPackageName(): String = TuyaPackageManager.OFFICIAL_PACKAGE_NAME

    override fun getPackageManager(): PackageManager = tuyaPackageManager

    override fun getApplicationContext(): Context = this

    override fun startService(service: Intent): ComponentName? = real.startService(inThisApp(service))

    override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean =
        real.bindService(inThisApp(service), connection, flags)

    // The SDK names its services through this context, so they carry the official package and Android finds none.
    // Only its MQTT service is pointed back at this app: the cloud link needs it. The SDK's LAN services stay
    // unresolved, as they always were, because they would listen on the UDP ports TuyaLanScanner uses.
    private fun inThisApp(intent: Intent): Intent {
        if (intent.component?.className != MQTT_SERVICE) return intent
        return Intent(intent).setComponent(ComponentName(real, MQTT_SERVICE))
    }

    override fun registerActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) =
        real.registerActivityLifecycleCallbacks(callback)

    override fun unregisterActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) =
        real.unregisterActivityLifecycleCallbacks(callback)

    override fun registerComponentCallbacks(callback: ComponentCallbacks) =
        real.registerComponentCallbacks(callback)

    override fun unregisterComponentCallbacks(callback: ComponentCallbacks) =
        real.unregisterComponentCallbacks(callback)

    private companion object {
        const val MQTT_SERVICE = "com.thingclips.smart.mqtt.MqttService"
    }
}
