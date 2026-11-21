package sibarum.tactroller.windows;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cloak read as it changes (vexelray-gui docs/plans/check-in.md step 2): a window that is uncloaked is attended
 * within a tenth of a second, and the window is not asked more often than that. A real window is not cloaked and
 * uncloaked here: an uncloaked window is on the desk, and an agent may not put one there.
 */
class CloakWatchTest {

    @Test
    void aChangeOfCloakIsSeenWithinATenthOfASecondAndNoSooner() {
        AtomicBoolean cloaked = new AtomicBoolean(true);
        AtomicInteger asks = new AtomicInteger();
        CloakWatch watch = new CloakWatch(hwnd -> {
            asks.incrementAndGet();
            return cloaked.get();
        });
        long t = 1_000_000_000L;
        watch.attach(42L, true, t);
        assertTrue(watch.unattended(t + 1));
        cloaked.set(false);                                    // the person checked in
        assertTrue(watch.unattended(t + CloakWatch.RECHECK_NANOS - 1), "not asked again yet");
        assertEquals(0, asks.get());
        assertFalse(watch.unattended(t + CloakWatch.RECHECK_NANOS), "asked again, and attended now");
        assertEquals(1, asks.get());
        cloaked.set(true);                                     // and checked out
        watch.now();                                           // a foreground change asks at once
        assertTrue(watch.unattended(t + CloakWatch.RECHECK_NANOS + 1));
        watch.detach();
        assertFalse(watch.unattended(t + 10 * CloakWatch.RECHECK_NANOS), "no window, nobody to be unattended");
    }
}
