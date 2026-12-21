package sibarum.tactroller.api;

import java.util.List;

/**
 * What an {@link InputEvent} is handed to: one method per kind of event, each with the event's fields. An event
 * calls the one method for its kind ({@link InputEvent#emitTo}), so a consumer handles events by overriding the
 * methods for the kinds it cares about, and nobody switches over the event types.
 *
 * <p><b>Every method is a no-op by default, deliberately.</b> This is a producer-owned stream, and most consumers
 * legitimately ignore most of it: a drag recogniser hears presses, moves and releases and nothing else. A consumer
 * declares its interest by what it overrides, and a kind of event added here later reaches none of the consumers that
 * never asked for it, so it breaks none of them. A sink that stands for a closed alphabet its consumer must handle
 * completely (a renderer's draw kinds) is the opposite case, and has no defaults, so that the compiler catches a
 * kind left out; copying that shape here would make every consumer spell out every event it ignores.
 *
 * <p>The timestamps are {@link InputEvent#timestampNanos()}: {@link System#nanoTime()} at capture.
 */
public interface InputSink {

    /** A key went down: {@link InputEvent.KeyPressed}. */
    default void keyPressed(Key key, long timestampNanos) {
    }

    /** A key came up, or was unwound, alike: {@link InputEvent.KeyReleased}, for a consumer the reason means nothing to. */
    default void keyReleased(Key key, long timestampNanos) {
    }

    /**
     * A key came up ({@link Release#LIFTED}) or this window stopped hearing it ({@link Release#UNWOUND}):
     * {@link InputEvent.KeyReleased}. Override this one where a release does something, so an unwound release can
     * cancel instead. By default it hands on to {@link #keyReleased(Key, long)}, so a consumer that treats every
     * release alike overrides only that.
     */
    default void keyReleased(Key key, Release why, long timestampNanos) {
        keyReleased(key, timestampNanos);
    }

    /** The pointer moved to {@code (x, y)}, by {@code (dx, dy)}: {@link InputEvent.PointerMoved}. */
    default void pointerMoved(int x, int y, int dx, int dy, long timestampNanos) {
    }

    /** A mouse button went down with the pointer at {@code (x, y)}: {@link InputEvent.ButtonPressed}. */
    default void buttonPressed(MouseButton button, int x, int y, long timestampNanos) {
    }

    /** A mouse button came up with the pointer at {@code (x, y)}: {@link InputEvent.ButtonReleased}. */
    default void buttonReleased(MouseButton button, int x, int y, long timestampNanos) {
    }

    /** The wheel moved, in notches, with the pointer at {@code (x, y)}: {@link InputEvent.Scrolled}. */
    default void scrolled(double xOffset, double yOffset, int x, int y, long timestampNanos) {
    }

    /** The keyboard produced a character: {@link InputEvent.CharTyped}. */
    default void charTyped(int codepoint, long timestampNanos) {
    }

    /** The attached window gained or lost input focus: {@link InputEvent.FocusChanged}. */
    default void focusChanged(boolean focused, long timestampNanos) {
    }

    /** The fingers on the touchpad changed; {@code contacts} is all of them: {@link InputEvent.TouchpadChanged}. */
    default void touchpadChanged(List<TouchpadContact> contacts, long timestampNanos) {
    }

    /** A gamepad was connected in {@code slot}: {@link InputEvent.GamepadConnected}. */
    default void gamepadConnected(int slot, long timestampNanos) {
    }

    /** The gamepad in {@code slot} was disconnected: {@link InputEvent.GamepadDisconnected}. */
    default void gamepadDisconnected(int slot, long timestampNanos) {
    }

    /** A gamepad button went down: {@link InputEvent.GamepadButtonPressed}. */
    default void gamepadButtonPressed(int slot, GamepadButton button, long timestampNanos) {
    }

    /**
     * A gamepad button came up ({@link Release#LIFTED}), or was released because focus left or the pad went away
     * ({@link Release#UNWOUND}): {@link InputEvent.GamepadButtonReleased}.
     */
    default void gamepadButtonReleased(int slot, GamepadButton button, Release why, long timestampNanos) {
    }

    /** A stick axis or trigger moved to {@code value}: {@link InputEvent.GamepadAxisMoved}. */
    default void gamepadAxisMoved(int slot, GamepadAxis axis, float value, long timestampNanos) {
    }
}
