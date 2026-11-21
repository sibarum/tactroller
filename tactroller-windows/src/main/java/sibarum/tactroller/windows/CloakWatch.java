package sibarum.tactroller.windows;

import java.util.function.LongPredicate;

/**
 * Whether the attached window is cloaked by its own application, read as it changes rather than once at attach: a
 * VexelRay background run uncloaks its windows when the person checks in and cloaks them again when they check out
 * (vexelray-gui docs/plans/check-in.md, step 2). So the real devices reach the window exactly while the person holds
 * the hand, with no switch of this backend's own: the cloak is the one copy of the fact.
 *
 * <p>Asked at most every {@link #RECHECK_NANOS}, from the poll that already runs every frame, so it costs one
 * {@code DwmGetWindowAttribute} a tenth of a second; {@link #now} forces the next ask (a foreground change).
 */
final class CloakWatch {

    /** How stale the answer may be: a check-in feels instant at a tenth of a second. */
    static final long RECHECK_NANOS = 100_000_000L;

    private final LongPredicate cloaked;
    private long hwnd;
    private long askedAt;
    private boolean asked;
    private boolean answer;

    /** @param cloaked whether a window is cloaked by its own application ({@code DWM_CLOAKED_APP}) */
    CloakWatch(LongPredicate cloaked) {
        this.cloaked = cloaked;
    }

    /** Watch {@code window} from now on, answering {@code initially} until the next ask is due. */
    synchronized void attach(long window, boolean initially, long nowNanos) {
        hwnd = window;
        answer = initially;
        asked = true;
        askedAt = nowNanos;
    }

    synchronized void detach() {
        hwnd = 0L;
        answer = false;
        asked = false;
    }

    /** Ask again on the next {@link #unattended}, whatever the time: the foreground moved. */
    synchronized void now() {
        asked = false;
    }

    /** Whether the window is cloaked by its application, asked again when the last answer is old enough. */
    synchronized boolean unattended(long nowNanos) {
        if (hwnd == 0L) {
            return false;
        }
        if (!asked || nowNanos - askedAt >= RECHECK_NANOS) {
            answer = cloaked.test(hwnd);
            askedAt = nowNanos;
            asked = true;
        }
        return answer;
    }
}
