package com.marco.mlplayer.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private val store = HashMap<String, String>()
    private fun profiles() = DeviceEqProfiles({ store[it] }, { k, v -> store[k] = v })
    private val flat = DspSettings(master = true)
    private val loud = DspSettings(master = true, preampOn = true, preampDb = -3f)
    private val phone = AudioRoute("speaker", "Altoparlante")
    private val buds = AudioRoute("bt:Cuffie", "Bluetooth", "Cuffie")

    @Test fun savedAndReloaded() {
        val p = profiles()
        p.switchTo(phone, flat)
        val id = p.create("Notte", loud)
        p.assign("speaker", id)
        val again = profiles()
        assertEquals(p.devices, again.devices)
        assertEquals(p.customs, again.customs)
    }

    @Test fun sharedProfileChangesForEveryone() {
        val p = profiles()
        p.switchTo(phone, flat)
        val id = p.create("Notte", flat)
        p.assign("speaker", id)
        p.switchTo(buds, flat)
        p.assign("bt:Cuffie", id)
        p.remember(loud)
        assertEquals(loud, p.custom(id)?.dsp)
        assertEquals(loud, p.dspOf(p.device("speaker")!!))
        // eliminato il profilo ognuno torna al suo
        assertEquals(flat, p.deleteCustom(id))
    }

    @Test fun editingADisconnectedDevice() {
        val p = profiles()
        p.switchTo(phone, flat)
        p.switchTo(buds, flat)
        p.switchTo(phone, flat)
        p.edit(EqTarget(false, "bt:Cuffie"))
        p.remember(loud)
        assertEquals(loud, p.device("bt:Cuffie")?.dsp)
        assertEquals(flat, p.device("speaker")?.dsp)
        assertEquals(flat, p.stopEditing())
        assertNull(p.stopEditing())
    }

    @Test fun newOutputEndsEditing() {
        val p = profiles()
        p.switchTo(phone, flat)
        val id = p.create("Notte", loud)
        p.edit(EqTarget(true, id))
        p.switchTo(buds, flat)
        assertNull(p.editing)
    }
}
