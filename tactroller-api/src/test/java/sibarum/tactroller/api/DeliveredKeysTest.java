package sibarum.tactroller.api;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The event loop's listeners are never left holding a key: the gate closing releases what they believe is down, as
 * unwound, and no release reaches them for a press they were not told of.
 */
class DeliveredKeysTest {

    /** Held as focus leaves: the gate would drop the release, so it is made up now, and says it was. */
    @Test
    void theGateClosingUnwindsWhatTheListenersBelieveIsDown() {
        DeliveredKeys keys = new DeliveredKeys();
        keys.gate(false, 0);
        keys.pressed(Key.LEFT_CONTROL);
        keys.pressed(Key.SPACE);

        List<InputEvent.KeyReleased> owed = keys.gate(true, 7);

        assertEquals(2, owed.size(), owed.toString());
        assertTrue(owed.contains(new InputEvent.KeyReleased(Key.SPACE, Release.UNWOUND, 7)));
        assertTrue(owed.contains(new InputEvent.KeyReleased(Key.LEFT_CONTROL, Release.UNWOUND, 7)));
    }

    /** Once: a gate that stays closed owes nothing more, and neither does one that opens. */
    @Test
    void onlyTheClosingOwesAnything() {
        DeliveredKeys keys = new DeliveredKeys();
        keys.gate(false, 0);
        keys.pressed(Key.A);
        keys.gate(true, 1);

        assertEquals(List.of(), keys.gate(true, 2));
        assertEquals(List.of(), keys.gate(false, 3));
    }

    /** A key released as focus left is not released again when it really comes up after focus returns. */
    @Test
    void anUnwoundKeyIsNotReleasedTwice() {
        DeliveredKeys keys = new DeliveredKeys();
        keys.gate(false, 0);
        keys.pressed(Key.SPACE);
        keys.gate(true, 1);
        keys.gate(false, 2);

        assertFalse(keys.released(Key.SPACE), "its release was already delivered, unwound");
    }

    /** A key held since before anyone listened was never pressed to them, so its release is nobody's business. */
    @Test
    void aReleaseIsNotInventedForAPressNeverDelivered() {
        DeliveredKeys keys = new DeliveredKeys();
        assertFalse(keys.released(Key.Q));
    }

    /** The ordinary case is unchanged: a press delivered, then its release. */
    @Test
    void aDeliveredPressIsReleasedOnce() {
        DeliveredKeys keys = new DeliveredKeys();
        keys.pressed(Key.Q);
        assertTrue(keys.released(Key.Q));
        assertFalse(keys.released(Key.Q));
    }

    /** Nothing held, nothing owed: losing focus with empty hands makes up no traffic. */
    @Test
    void nothingHeldOwesNothing() {
        DeliveredKeys keys = new DeliveredKeys();
        keys.gate(false, 0);
        assertEquals(List.of(), keys.gate(true, 1));
    }
}
