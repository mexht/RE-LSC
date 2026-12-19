package com.emi.tuyeasie.data

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceWifiTest {
    @Test
    fun supportIsBit12OfTheDeviceAttribute() {
        // 0x3043 is what a real camera that supports it reports; 3, 515 and 579 are common on devices that do not.
        assertEquals(true, DeviceWifi.supported(0x3043))
        assertEquals(true, DeviceWifi.supported(0x1000))
        assertEquals(false, DeviceWifi.supported(3))
        assertEquals(false, DeviceWifi.supported(515))
        assertEquals(false, DeviceWifi.supported(579))
        assertEquals(false, DeviceWifi.supported(0x2043))
    }

    @Test
    fun network0AlwaysSwitchesAndOtherNetworksNeedTheDirectSwitchFlag() {
        // The shape a real air quality monitor answered with: network 0 and no flags at all.
        assertEquals(true, DeviceWifi.canSwitch(0, """{"hash":"h","network":0,"signal":-43,"ssid":"home","version":1}"""))
        assertEquals(true, DeviceWifi.canSwitch(1, """{"ssid":"home","flags":2}"""))
        assertEquals(true, DeviceWifi.canSwitch(1, """{"ssid":"home","flags":3}"""))
        assertEquals(false, DeviceWifi.canSwitch(1, """{"ssid":"home","flags":1}"""))
        assertEquals(false, DeviceWifi.canSwitch(1, """{"ssid":"home","flags":0}"""))
        assertEquals(false, DeviceWifi.canSwitch(1, """{"ssid":"home"}"""))
    }

    @Test
    fun aMoveIsOfferedOnlyToASwitchableDeviceOnAnotherNamedWifi() {
        assertEquals(true, DeviceWifi("old", -50, canSwitch = true).differsFrom("home"))
        assertEquals(false, DeviceWifi("home", -50, canSwitch = true).differsFrom("home"))
        assertEquals(false, DeviceWifi("old", -50, canSwitch = false).differsFrom("home"))
        assertEquals(false, DeviceWifi("old", -50, canSwitch = true).differsFrom(""))
        assertEquals(false, DeviceWifi(null, 0, canSwitch = true).differsFrom("home"))
        assertEquals(false, DeviceWifi("", 0, canSwitch = true).differsFrom("home"))
    }
}
