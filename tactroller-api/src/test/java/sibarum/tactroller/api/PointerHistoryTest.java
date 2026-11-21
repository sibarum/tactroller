package sibarum.tactroller.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pointer history (vexelray-gui docs/plans/frame-loop.md step 5): with it on, a snapshot carries the points the
 * pointer passed through since the last one; with it off, the backend is not asked.
 */
class PointerHistoryTest {

    /** Screen = client here (no window attached): the path comes back as the backend gave it. */
    private static final class Fake implements InputBackend {
        int x;
        int y;
        boolean historyOn;
        int drains;
        List<PointerSample> next = List.of();

        @Override public String name() {
            return "fake";
        }

        @Override public void initialize() {
        }

        @Override public PointerState pollPointer() {
            return new PointerState(x, y, Set.of());
        }

        @Override public boolean isKeyDown(Key key) {
            return false;
        }

        @Override public void close() {
        }

        @Override public void pointerHistory(boolean on) {
            historyOn = on;
        }

        @Override public List<PointerSample> drainPointerPath() {
            drains++;
            List<PointerSample> out = next;
            next = List.of();
            return out;
        }
    }

    @Test
    void aSnapshotCarriesThePathOnlyWhileHistoryIsOn() throws Exception {
        Fake backend = new Fake();
        Tactroller t = Tactroller.over(backend);
        t.snapshot();                                   // the baseline
        backend.x = 30;
        InputFrame plain = t.snapshot();
        assertEquals(List.of(), plain.pointerPath());
        assertEquals(0, backend.drains, "with history off the backend is not asked");

        t.pointerHistory(true);
        assertEquals(true, backend.historyOn);
        backend.next = new ArrayList<>(List.of(new PointerSample(40, 0, 1L), new PointerSample(50, 0, 2L)));
        backend.x = 60;
        InputFrame f = t.snapshot();
        assertEquals(List.of(new PointerSample(40, 0, 1L), new PointerSample(50, 0, 2L)), f.pointerPath());
        assertEquals(new PointerDelta(30, 0), f.motion(), "the motion is still the whole frame's");

        t.pointerHistory(false);
        assertEquals(false, backend.historyOn);
    }
}
