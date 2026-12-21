package sibarum.tactroller.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The gamepad half of the focus gate: a listener never believes a button held, or a stick tilted, that is not. */
class GamepadTrackerTest {

    private final GamepadTracker tracker = new GamepadTracker();
    private final List<InputEvent> out = new ArrayList<>();

    private static GamepadState pad(int slot, float leftX, GamepadButton... held) {
        Set<GamepadButton> b = held.length == 0 ? Set.of() : EnumSet.of(held[0], held);
        return new GamepadState(slot, b, leftX, 0f, 0f, 0f, 0f, 0f);
    }

    private List<InputEvent> update(boolean gated, long ts, GamepadState... pads) {
        out.clear();
        tracker.update(List.of(pads), gated, ts, out::add);
        return List.copyOf(out);
    }

    @Test
    void aPadThereFromTheStartIsConnectedButWhatItHoldsIsNotPressed() {
        assertEquals(List.of(
                new InputEvent.GamepadConnected(0, 1),
                new InputEvent.GamepadAxisMoved(0, GamepadAxis.LEFT_X, 0.5f, 1)),
                update(false, 1, pad(0, 0.5f, GamepadButton.SOUTH)));
        // Lifting a button whose press nobody was told of releases nothing.
        assertEquals(List.of(), update(false, 2, pad(0, 0.5f)));
        assertEquals(List.of(new InputEvent.GamepadButtonPressed(0, GamepadButton.SOUTH, 3)),
                update(false, 3, pad(0, 0.5f, GamepadButton.SOUTH)));
        assertEquals(List.of(new InputEvent.GamepadButtonReleased(0, GamepadButton.SOUTH, Release.LIFTED, 4)),
                update(false, 4, pad(0, 0.5f)));
    }

    @Test
    void aPadConnectedLaterHasWhatItHoldsPressed() {
        update(false, 1);
        assertEquals(List.of(
                new InputEvent.GamepadConnected(2, 2),
                new InputEvent.GamepadButtonPressed(2, GamepadButton.START, 2)),
                update(false, 2, pad(2, 0f, GamepadButton.START)));
    }

    @Test
    void focusLeavingUnwindsButtonsAndRestsAxesAndComingBackWithholdsWhatIsStillHeld() {
        update(false, 1, pad(0, 0f));
        update(false, 2, pad(0, 0.8f, GamepadButton.EAST));
        assertEquals(List.of(
                new InputEvent.GamepadButtonReleased(0, GamepadButton.EAST, Release.UNWOUND, 3),
                new InputEvent.GamepadAxisMoved(0, GamepadAxis.LEFT_X, 0f, 3)),
                update(true, 3, pad(0, 0.8f, GamepadButton.EAST)));
        assertEquals(List.of(), update(true, 4, pad(0, 0.9f, GamepadButton.EAST, GamepadButton.NORTH)));
        // Back in focus: the stick is reported where it is, the buttons held through it stay withheld.
        assertEquals(List.of(new InputEvent.GamepadAxisMoved(0, GamepadAxis.LEFT_X, 0.9f, 5)),
                update(false, 5, pad(0, 0.9f, GamepadButton.EAST, GamepadButton.NORTH)));
        assertEquals(List.of(), update(false, 6, pad(0, 0.9f)));
    }

    @Test
    void disconnectingUnwindsWhatWasHeldThenSaysSo() {
        update(false, 1, pad(1, 0f));
        update(false, 2, pad(1, -1f, GamepadButton.DPAD_UP));
        assertEquals(List.of(
                new InputEvent.GamepadButtonReleased(1, GamepadButton.DPAD_UP, Release.UNWOUND, 3),
                new InputEvent.GamepadAxisMoved(1, GamepadAxis.LEFT_X, 0f, 3),
                new InputEvent.GamepadDisconnected(1, 3)),
                update(false, 3));
    }

    @Test
    void connectionsAreReportedWhileGated() {
        assertEquals(List.of(new InputEvent.GamepadConnected(0, 1)), update(true, 1, pad(0, 0.7f)));
        assertEquals(List.of(new InputEvent.GamepadDisconnected(0, 2)), update(true, 2));
    }
}
