package sibarum.tactroller.windows;

import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.util.List;
import java.util.Set;

import sibarum.tactroller.api.GamepadButton;
import sibarum.tactroller.api.GamepadState;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class XInputPadsTest {

    @Test
    void anXInputReportDecodesToTheStandardLayout() {
        GamepadState s = XInputPads.decode(1, 0x1000 | 0x8000 | 0x0100 | 0x0001 | 0x0040, 255, 0,
                (short) 32767, (short) -32768, (short) 0, (short) 16384);
        assertEquals(1, s.slot());
        assertEquals(Set.of(GamepadButton.SOUTH, GamepadButton.NORTH, GamepadButton.LEFT_BUMPER,
                GamepadButton.DPAD_UP, GamepadButton.LEFT_STICK), s.buttons());
        assertEquals(1f, s.leftX());
        assertEquals(-1f, s.leftY(), "full down reaches -1");
        assertEquals(0f, s.rightX());
        assertEquals(16384f / 32767f, s.rightY());
        assertEquals(1f, s.leftTrigger());
        assertEquals(0f, s.rightTrigger());
    }

    /** Binds the real library and polls it; on a machine with no pad the list is empty, and stays the same list. */
    @Test
    void theSystemsXInputBindsAndPolls() throws Exception {
        try (Arena arena = Arena.ofConfined()) {
            XInputPads pads = XInputPads.bind(arena);
            assertNotNull(pads, "xinput1_4 ships with every Windows from 8 on");
            long now = System.nanoTime();
            List<GamepadState> first = pads.poll(now);
            if (first.isEmpty()) {
                assertSame(first, pads.poll(now + 1), "empty slots are not probed again within the second");
            }
        }
    }
}
