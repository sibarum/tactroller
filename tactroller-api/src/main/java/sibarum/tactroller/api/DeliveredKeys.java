package sibarum.tactroller.api;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/**
 * The keys the event loop's listeners were told are down, so that a gate on delivery never leaves them believing a key
 * is held forever.
 *
 * <p>While the attached window lacks focus, the loop delivers no key edges, the release of a key held as focus left
 * included. Left there, a listener keeps that key down for good: a modifier that latches, a hold that never ends. So
 * when the gate closes, every key a listener believes is down is released as {@link Release#UNWOUND}: the key may still
 * be down in another window, and a release that ends a hold must cancel it rather than fire it. This is
 * {@code InputPublisher}'s focus unwind, for the listeners that do not read the bus.
 *
 * <p>And a release is never invented: a key is released to the listeners only if they were told it went down. The one
 * unwound at the gate is not released again when it really comes up after focus returns, and a key held since before
 * anyone listened is not released at all.
 *
 * <p>Not thread-safe: the loop's thread only.
 */
final class DeliveredKeys {

    private final EnumSet<Key> down = EnumSet.noneOf(Key.class);
    private boolean gated;

    /** A press was delivered. */
    void pressed(Key key) {
        down.add(key);
    }

    /** Whether a release of {@code key} may be delivered: only if its press was, and then it is no longer down. */
    boolean released(Key key) {
        return down.remove(key);
    }

    /**
     * The gate as it is this tick. When it has just closed, the releases owed for every key still believed down, each
     * {@link Release#UNWOUND} at {@code now}, and none of them is believed down any more. Otherwise none.
     */
    List<InputEvent.KeyReleased> gate(boolean gatedNow, long now) {
        boolean closing = gatedNow && !gated;
        gated = gatedNow;
        if (!closing || down.isEmpty()) {
            return List.of();
        }
        List<InputEvent.KeyReleased> owed = new ArrayList<>(down.size());
        for (Key k : down) {
            owed.add(new InputEvent.KeyReleased(k, Release.UNWOUND, now));
        }
        down.clear();
        return owed;
    }
}
