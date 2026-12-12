package com.marco.mlplayer.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceEqProfilesTest {
    private fun route(kind: OutKind, device: String = "", car: Boolean = false, exclusive: Boolean = false, usb: String = "") =
        AudioRoute.of(car, exclusive, usb, kind, device).key

    @Test fun oneProfilePerOutput() {
        assertEquals("speaker", route(OutKind.Speaker, "Telefono"))
        assertEquals("wired", route(OutKind.Wired, "Telefono"))
        assertEquals("bt:Cuffie", route(OutKind.Bluetooth, "Cuffie"))
        assertEquals("usb:DAC", route(OutKind.Usb, "USB-Audio - DAC", usb = "DAC"))
    }

    @Test fun carAndExclusiveDacWin() {
        assertEquals("auto", route(OutKind.Bluetooth, "Auto", car = true))
        assertEquals("usb:DAC", route(OutKind.Speaker, "Telefono", exclusive = true, usb = "DAC"))
    }

    @Test fun jsonRoundTrip() {
        val list = listOf(DeviceEq("bt:Cuffie", "Bluetooth · Cuffie", "Mie", DspSettings(master = true, preampOn = true, preampDb = -3f)))
        assertEquals(list, DeviceEqProfiles.decode(DeviceEqProfiles.encode(list)))
    }
}
