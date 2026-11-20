package sibarum.tactroller.windows;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The arithmetic of a {@code RAW} lock's pin: where the pointer is reported while the hidden cursor is clipped. The
 * native half ({@code ClipCursor} on the real cursor) cannot be exercised from a test without taking the desk's
 * cursor, so it is not; this pins what the reported position is.
 */
class PointerPinTest {

    @Test
    void aPointPacksAndUnpacksWithItsSign() {
        long p = PointerPin.pack(-1920, -7);
        assertEquals(-1920, PointerPin.x(p));
        assertEquals(-7, PointerPin.y(p));
        long q = PointerPin.pack(Integer.MAX_VALUE, Integer.MIN_VALUE);
        assertEquals(Integer.MAX_VALUE, PointerPin.x(q));
        assertEquals(Integer.MIN_VALUE, PointerPin.y(q));
    }

    @Test
    void aPointInsideTheRectStaysAndOneOutsideComesToItsNearestEdge() {
        long in = PointerPin.clampInto(30, 40, 0, 0, 100, 50);
        assertEquals(30, PointerPin.x(in));
        assertEquals(40, PointerPin.y(in));
        long out = PointerPin.clampInto(-5, 80, 0, 0, 100, 50);
        assertEquals(0, PointerPin.x(out));
        assertEquals(49, PointerPin.y(out), "right and bottom are exclusive, as in a RECT");
    }

    @Test
    void anEmptyRectHoldsOnlyItsCorner() {
        long p = PointerPin.clampInto(30, 40, 10, 20, 10, 20);
        assertEquals(10, PointerPin.x(p));
        assertEquals(20, PointerPin.y(p));
    }

    @Test
    void thePinMovesWithTheWindowAndStaysInsideItWhenItShrinks() {
        long pin = PointerPin.pack(150, 60);
        long at = PointerPin.onScreen(pin, 1000, 500, 400, 300);
        assertEquals(1150, PointerPin.x(at));
        assertEquals(560, PointerPin.y(at));
        long moved = PointerPin.onScreen(pin, -800, 20, 400, 300);
        assertEquals(-650, PointerPin.x(moved), "kept in client coordinates, so a moved window carries it");
        assertEquals(80, PointerPin.y(moved));
        long shrunk = PointerPin.onScreen(pin, 1000, 500, 100, 40);
        assertEquals(1099, PointerPin.x(shrunk), "a window shrunk past the pin keeps it inside");
        assertEquals(539, PointerPin.y(shrunk));
    }
}
