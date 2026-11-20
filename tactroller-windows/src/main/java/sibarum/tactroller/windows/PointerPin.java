package sibarum.tactroller.windows;

/**
 * The arithmetic of a {@link sibarum.tactroller.api.PointerLockMode#RAW RAW} lock's pin, apart from the calls that
 * act on it, so it can be tested without a window or a cursor.
 *
 * <p>Under {@code RAW} the reported absolute position stays where the pointer was when the lock was taken, kept in
 * client coordinates so that moving the window carries it along, and inside the client rect so that shrinking the
 * window cannot leave it outside. The hidden OS cursor is clipped to the same rect, so it cannot reach another window
 * either; only the deltas move.
 *
 * <p>A point travels as one {@code long} (x in the high word, y in the low), so the pump thread can read the pin the
 * loop thread last wrote as a single volatile value, never an x from one write and a y from another.
 */
final class PointerPin {

    private PointerPin() {
    }

    static long pack(int x, int y) {
        return ((long) x << 32) | (y & 0xFFFF_FFFFL);
    }

    static int x(long packed) {
        return (int) (packed >> 32);
    }

    static int y(long packed) {
        return (int) packed;
    }

    /**
     * {@code (x, y)} moved to the nearest point of the rect {@code [left, right) × [top, bottom)}: right and bottom are
     * exclusive, as in a Win32 {@code RECT}. An empty rect (a minimised window's) holds only its top left corner.
     */
    static long clampInto(int x, int y, int left, int top, int right, int bottom) {
        int cx = Math.max(left, Math.min(x, right - 1));
        int cy = Math.max(top, Math.min(y, bottom - 1));
        return pack(cx, cy);
    }

    /**
     * Where the pin is on the screen: the client point {@code pinned}, moved inside a {@code width × height} client
     * area, offset by that area's screen origin.
     */
    static long onScreen(long pinned, int originX, int originY, int width, int height) {
        long inside = clampInto(x(pinned), y(pinned), 0, 0, width, height);
        return pack(originX + x(inside), originY + y(inside));
    }
}
