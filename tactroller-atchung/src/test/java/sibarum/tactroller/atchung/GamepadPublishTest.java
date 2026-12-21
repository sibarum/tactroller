package sibarum.tactroller.atchung;

import org.junit.jupiter.api.Test;
import sibarum.atchung.Atchung;
import sibarum.tactroller.api.GamepadButton;
import sibarum.tactroller.api.GamepadState;
import sibarum.tactroller.api.InputEvent;
import sibarum.tactroller.api.InputFrame;
import sibarum.tactroller.api.PointerDelta;
import sibarum.tactroller.api.Release;
import sibarum.tactroller.api.ScrollDelta;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Gamepads on the bus: focal like keys, unwound when focus leaves, connections reported whatever the focus. */
class GamepadPublishTest {

    private static InputFrame frame(boolean focused, long ts, GamepadState... pads) {
        return new InputFrame(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), 0, 0,
                PointerDelta.ZERO, ScrollDelta.ZERO, focused, ts, new int[0], true, List.of(), List.of(), true,
                List.of(), List.of(pads), null);
    }

    private static GamepadState pad(GamepadButton... held) {
        return new GamepadState(0, Set.of(held), 0f, 0f, 0f, 0f, 0f, 0f);
    }

    @Test
    void padsAreFocalAndUnwoundWhenFocusLeaves() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(frame(true, 1, pad()));
        pub.publish(frame(true, 2, pad(GamepadButton.SOUTH)));
        pub.publish(frame(false, 3, pad(GamepadButton.SOUTH)));
        pub.publish(frame(false, 4, pad(GamepadButton.SOUTH, GamepadButton.EAST)));

        assertEquals(List.of(
                new InputEvent.GamepadConnected(0, 1),
                new InputEvent.GamepadButtonPressed(0, GamepadButton.SOUTH, 2),
                new InputEvent.GamepadButtonReleased(0, GamepadButton.SOUTH, Release.UNWOUND, 3),
                new InputEvent.FocusChanged(false, 3)),
                got);
    }
}
