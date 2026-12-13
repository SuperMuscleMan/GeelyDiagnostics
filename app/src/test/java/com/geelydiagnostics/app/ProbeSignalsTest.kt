package com.geelydiagnostics.app

import org.junit.Assert.*
import org.junit.Test

class ProbeSignalsTest {
    @Test fun includesTargetedPowerProperties() {
        assertTrue(ProbeSignals.vhal(0x21401DA3))
        assertTrue(ProbeSignals.vhal(0x21401DA0))
        assertTrue(ProbeSignals.vhal(0x21401DBF))
        assertTrue(ProbeSignals.vhal(0x11400401))
        assertTrue(ProbeSignals.vhal(0x21403196))
    }
    @Test fun excludesUnrelatedAndObdProperties() {
        assertFalse(ProbeSignals.vhal(0x21100104))
        assertFalse(ProbeSignals.vhal(0x21401DC0))
        assertFalse(ProbeSignals.vhal(0x11E00D03))
        assertFalse(ProbeSignals.vhal(0x21403015))
    }
}
