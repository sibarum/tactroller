package sibarum.tactroller.api;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GamepadDeadZoneTest {

    private static final float EPS = 1e-5f;
    private final GamepadDeadZone dz = new GamepadDeadZone(0.2f, 0.2f, 0.1f);

    private static GamepadState sticks(float lx, float ly, float lt) {
        return new GamepadState(0, Set.of(), lx, ly, 0f, 0f, lt, 0f);
    }

    @Test
    void aStickInsideTheZoneReadsZero() {
        GamepadState s = dz.apply(sticks(0.1f, -0.1f, 0f));
        assertEquals(0f, s.leftX());
        assertEquals(0f, s.leftY());
    }

    @Test
    void outsideTheZoneTheLengthIsRescaledAndTheDirectionKept() {
        GamepadState s = dz.apply(sticks(0.6f, 0f, 0f));
        assertEquals(0.5f, s.leftX(), EPS);   // (0.6 - 0.2) / 0.8
        GamepadState d = dz.apply(sticks(0.6f, 0.6f, 0f));
        assertEquals(d.leftX(), d.leftY(), EPS);   // a diagonal stays a diagonal
    }

    @Test
    void aSquareGateCornerIsClampedToFullTilt() {
        GamepadState s = dz.apply(sticks(1f, 1f, 0f));
        assertEquals(1.0, Math.hypot(s.leftX(), s.leftY()), EPS);
    }

    @Test
    void triggersHaveAThresholdAndAreRescaledAboveIt() {
        assertEquals(0f, dz.apply(sticks(0f, 0f, 0.05f)).leftTrigger());
        assertEquals(0.5f, dz.apply(sticks(0f, 0f, 0.55f)).leftTrigger(), EPS);
        assertEquals(1f, dz.apply(sticks(0f, 0f, 1f)).leftTrigger(), EPS);
    }

    @Test
    void noneLeavesTheStateAlone() {
        GamepadState raw = sticks(0.01f, 0.02f, 0.03f);
        assertSame(raw, GamepadDeadZone.NONE.apply(raw));
    }

    @Test
    void aZoneOfOneOrMoreIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new GamepadDeadZone(1f, 0f, 0f));
        assertThrows(IllegalArgumentException.class, () -> new GamepadDeadZone(0f, Float.NaN, 0f));
    }
}
