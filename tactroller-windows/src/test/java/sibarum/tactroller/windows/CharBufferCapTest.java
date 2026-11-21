package sibarum.tactroller.windows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import sibarum.tactroller.api.InputBackend;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Typed text waiting for a drain is bounded (vexelray-gui docs/plans/frame-loop.md step 4): the text path hears the
 * whole desktop, and a backend nobody drains would otherwise keep every keystroke for as long as it lives. The oldest
 * go, they are counted, and a surrogate pair is never split.
 */
@EnabledOnOs(OS.WINDOWS)
class CharBufferCapTest {

    @Test
    void theOldestGoAndAreCounted() {
        WindowsInputBackend backend = new WindowsInputBackend();
        backend.acceptChars("a".repeat(InputBackend.CHAR_BUFFER_LIMIT));
        backend.acceptChars("bc");
        assertEquals(2, backend.charsDropped());
        int[] cps = backend.drainChars();
        assertEquals(InputBackend.CHAR_BUFFER_LIMIT, cps.length);
        assertEquals('c', cps[cps.length - 1]);
        assertEquals(0, backend.drainChars().length);
    }

    @Test
    void aSurrogatePairIsNotSplit() {
        WindowsInputBackend backend = new WindowsInputBackend();
        String pair = new String(Character.toChars(0x1F600));
        backend.acceptChars(pair);
        backend.acceptChars("a".repeat(InputBackend.CHAR_BUFFER_LIMIT - 1));   // one unit over: the high half
        assertEquals(2, backend.charsDropped());                              // and its low half with it
        int[] cps = backend.drainChars();
        assertEquals(InputBackend.CHAR_BUFFER_LIMIT - 1, cps.length);
        assertEquals('a', cps[0]);
    }
}
