package com.robomwm.ai.matrixrobobot;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ImageBurstGateTest {

    @Test
    void allowsFourConsecutiveImagesThenSkips() {
        ImageBurstGate gate = new ImageBurstGate();
        long start = 1_000_000L;
        for (int i = 0; i < 4; i++) {
            assertTrue(gate.allow("!room:x", "$a" + i, "@alice:x", start + i));
        }
        assertFalse(gate.allow("!room:x", "$a4", "@alice:x", start + 4));
        assertFalse(gate.allow("!room:x", "$a5", "@alice:x", start + 5));
    }

    @Test
    void anotherSenderResetsStreak() {
        ImageBurstGate gate = new ImageBurstGate();
        long start = 1_000_000L;
        for (int i = 0; i < 4; i++) {
            assertTrue(gate.allow("!room:x", "$a" + i, "@alice:x", start + i));
        }
        assertFalse(gate.allow("!room:x", "$a4", "@alice:x", start + 4));
        assertTrue(gate.allow("!room:x", "$b0", "@bob:x", start + 5));
        assertTrue(gate.allow("!room:x", "$a5", "@alice:x", start + 6));
    }

    @Test
    void fiveMinuteGapResetsStreak() {
        ImageBurstGate gate = new ImageBurstGate();
        long start = 1_000_000L;
        for (int i = 0; i < 4; i++) {
            assertTrue(gate.allow("!room:x", "$a" + i, "@alice:x", start + i));
        }
        assertFalse(gate.allow("!room:x", "$a4", "@alice:x", start + 4));
        assertTrue(gate.allow("!room:x", "$a5", "@alice:x",
                start + ImageBurstGate.WINDOW_MILLIS + 5_000L));
    }

    @Test
    void duplicateEventIsCountedOnce() {
        ImageBurstGate gate = new ImageBurstGate();
        long start = 1_000_000L;
        assertTrue(gate.allow("!room:x", "$a0", "@alice:x", start));
        assertTrue(gate.allow("!room:x", "$a1", "@alice:x", start + 1));
        assertTrue(gate.allow("!room:x", "$a2", "@alice:x", start + 2));
        assertTrue(gate.allow("!room:x", "$a1", "@alice:x", start + 3));
        assertTrue(gate.allow("!room:x", "$a3", "@alice:x", start + 4));
        assertFalse(gate.allow("!room:x", "$a4", "@alice:x", start + 5));
    }

    @Test
    void unidentifiableImagesAreAllowed() {
        ImageBurstGate gate = new ImageBurstGate();
        assertTrue(gate.allow("!room:x", "$e0", null, 1L));
        assertTrue(gate.allow("!room:x", "$e1", " ", 1L));
        assertTrue(gate.allow(null, "$e2", "@alice:x", 1L));
    }
}
