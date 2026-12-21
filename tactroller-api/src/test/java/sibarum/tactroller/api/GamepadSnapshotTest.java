package sibarum.tactroller.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Gamepads through {@link Tactroller}: the dead zone, snapshot edges, and the event loop. */
class GamepadSnapshotTest {

    private static final class Fake implements InputBackend {
        volatile List<GamepadState> pads = List.of();
        final List<float[]> rumbles = new ArrayList<>();

        @Override public String name() {
            return "fake";
        }

        @Override public void initialize() {
        }

        @Override public PointerState pollPointer() {
            return new PointerState(0, 0, Set.of());
        }

        @Override public boolean isKeyDown(Key key) {
            return false;
        }

        @Override public boolean supportsGamepads() {
            return true;
        }

        @Override public List<GamepadState> pollGamepads() {
            return pads;
        }

        @Override public boolean supportsRumble() {
            return true;
        }

        @Override public void rumble(int slot, float low, float high) {
            rumbles.add(new float[] {slot, low, high});
        }

        @Override public void close() {
        }
    }

    private static GamepadState pad(int slot, float leftX, GamepadButton... held) {
        return new GamepadState(slot, Set.of(held), leftX, 0f, 0f, 0f, 0f, 0f);
    }

    @Test
    void theDeadZoneIsAppliedAndAnUnchangedPadIsNotRemade() throws Exception {
        Fake backend = new Fake();
        Tactroller t = Tactroller.over(backend);
        backend.pads = List.of(pad(0, 0.1f));
        List<GamepadState> first = t.pollGamepads();
        assertEquals(0f, first.get(0).leftX(), "inside the default zone");
        assertSame(first, t.pollGamepads(), "the same raw list gives back the same zoned one");

        t.setGamepadDeadZone(GamepadDeadZone.NONE);
        assertEquals(0.1f, t.pollGamepads().get(0).leftX());
    }

    @Test
    void aSnapshotReportsGamepadEdgesAgainstThePreviousOne() throws Exception {
        Fake backend = new Fake();
        Tactroller t = Tactroller.over(backend);
        backend.pads = List.of(pad(0, 0f, GamepadButton.SOUTH));
        InputFrame baseline = t.snapshot();
        assertFalse(baseline.wasPressed(0, GamepadButton.SOUTH), "the first snapshot is the baseline");
        assertTrue(baseline.isDown(0, GamepadButton.SOUTH));

        backend.pads = List.of(pad(0, 0f, GamepadButton.NORTH), pad(1, 0f, GamepadButton.START));
        InputFrame f = t.snapshot();
        assertTrue(f.wasReleased(0, GamepadButton.SOUTH));
        assertTrue(f.wasPressed(0, GamepadButton.NORTH));
        assertTrue(f.wasConnected(1));
        assertTrue(f.wasPressed(1, GamepadButton.START), "a pad that connects has what it holds pressed");

        backend.pads = List.of(pad(1, 0f, GamepadButton.START));
        InputFrame g = t.snapshot();
        assertTrue(g.wasDisconnected(0));
        assertTrue(g.wasReleased(0, GamepadButton.NORTH));
        assertFalse(g.wasPressed(1, GamepadButton.START), "held, not pressed again");
    }

    @Test
    void theEventLoopDeliversGamepadEvents() throws Exception {
        Fake backend = new Fake();
        Tactroller t = Tactroller.over(backend);
        List<InputEvent> heard = new CopyOnWriteArrayList<>();
        t.addListener(heard::add);
        t.start(500);
        try {
            backend.pads = List.of(pad(3, 0f));
            waitFor(() -> has(heard, InputEvent.GamepadConnected.class));
            backend.pads = List.of(pad(3, 0f, GamepadButton.WEST));
            waitFor(() -> has(heard, InputEvent.GamepadButtonPressed.class));
            backend.pads = List.of();
            waitFor(() -> has(heard, InputEvent.GamepadDisconnected.class));
        } finally {
            t.stop();
        }
        List<Class<?>> kinds = heard.stream().<Class<?>>map(Object::getClass).toList();
        assertEquals(List.of(InputEvent.GamepadConnected.class, InputEvent.GamepadButtonPressed.class,
                InputEvent.GamepadButtonReleased.class, InputEvent.GamepadDisconnected.class), kinds);
        InputEvent.GamepadButtonReleased r = (InputEvent.GamepadButtonReleased) heard.get(2);
        assertEquals(Release.UNWOUND, r.why(), "pulled out while held");
    }

    @Test
    void rumbleIsPassedOnAndOutOfRangeStrengthsAreRefused() throws Exception {
        Fake backend = new Fake();
        Tactroller t = Tactroller.over(backend);
        t.rumble(2, 0.25, 1.0);
        assertEquals(1, backend.rumbles.size());
        assertEquals(0.25f, backend.rumbles.get(0)[1]);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> t.rumble(0, 1.5, 0));
    }

    private static boolean has(List<InputEvent> events, Class<?> kind) {
        return events.stream().anyMatch(kind::isInstance);
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out");
            }
            Thread.sleep(2);
        }
    }
}
