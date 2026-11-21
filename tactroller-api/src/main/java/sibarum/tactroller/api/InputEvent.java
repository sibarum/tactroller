package sibarum.tactroller.api;

import java.util.List;
import java.util.Objects;

/**
 * A single input event, delivered identically on every host OS.
 *
 * <p>Events are produced by the shared event loop in this API module, not by the platform
 * backends: the loop samples a backend's state and diffs consecutive snapshots to derive
 * presses, releases and movement. Because that derivation lives in one place, the event stream
 * has the same semantics regardless of which native backend is underneath.
 *
 * <p>Handle an event by handing it to an {@link InputSink} that overrides the kinds it cares about;
 * the event calls the one method for its own kind, and every other method is a no-op:
 * <pre>{@code
 * event.emitTo(new InputSink() {
 *     @Override public void keyPressed(Key key, long t) { ... }
 *     @Override public void pointerMoved(int x, int y, int dx, int dy, long t) { ... }
 * });
 * }</pre>
 *
 * <p>Not sealed, and not to be switched over: a switch over the kinds is a closed list kept outside
 * the type, which every new kind of event breaks. The sink's no-op defaults are what let a kind be
 * added without breaking a consumer that never asked for it.
 */
public interface InputEvent {

    /**
     * Monotonic capture time from {@link System#nanoTime()}. Meaningful only for computing
     * deltas between events, not as a wall-clock instant.
     */
    long timestampNanos();

    /** Hand this event to {@code sink}: call the one method of it for this event's kind, with its fields. */
    void emitTo(InputSink sink);

    /** A key transitioned from up to down. */
    record KeyPressed(Key key, long timestampNanos) implements InputEvent {
        @Override
        public void emitTo(InputSink sink) {
            sink.keyPressed(key, timestampNanos);
        }
    }

    /**
     * A key transitioned from down to up, or this window stopped hearing it: {@code why} says which.
     *
     * @param why {@link Release#LIFTED} for a key that came up, {@link Release#UNWOUND} for one released because focus
     *            left while it was held
     */
    record KeyReleased(Key key, Release why, long timestampNanos) implements InputEvent {
        public KeyReleased {
            Objects.requireNonNull(why, "why");
        }

        /** A key that came up: {@link Release#LIFTED}. */
        public KeyReleased(Key key, long timestampNanos) {
            this(key, Release.LIFTED, timestampNanos);
        }

        @Override
        public void emitTo(InputSink sink) {
            sink.keyReleased(key, why, timestampNanos);
        }
    }

    /**
     * The pointer changed position.
     *
     * @param x  new absolute position, in the {@link CoordinateSpace} the {@link Tactroller} is set to
     *           (virtual-screen pixels unless it was changed)
     * @param y  new absolute position, in the same space as {@code x}
     * @param dx change from the previous sample
     * @param dy change from the previous sample
     */
    record PointerMoved(int x, int y, int dx, int dy, long timestampNanos) implements InputEvent {
        @Override
        public void emitTo(InputSink sink) {
            sink.pointerMoved(x, y, dx, dy, timestampNanos);
        }
    }

    /** A mouse button transitioned from up to down, with the pointer position at that moment. */
    record ButtonPressed(MouseButton button, int x, int y, long timestampNanos) implements InputEvent {
        @Override
        public void emitTo(InputSink sink) {
            sink.buttonPressed(button, x, y, timestampNanos);
        }
    }

    /** A mouse button transitioned from down to up, with the pointer position at that moment. */
    record ButtonReleased(MouseButton button, int x, int y, long timestampNanos) implements InputEvent {
        @Override
        public void emitTo(InputSink sink) {
            sink.buttonReleased(button, x, y, timestampNanos);
        }
    }

    /**
     * The scroll wheel moved.
     *
     * @param xOffset horizontal scroll in notches (right positive)
     * @param yOffset vertical scroll in notches (up/away positive, GLFW convention)
     * @param x       pointer position when the scroll occurred
     * @param y       pointer position when the scroll occurred
     */
    record Scrolled(double xOffset, double yOffset, int x, int y, long timestampNanos) implements InputEvent {
        @Override
        public void emitTo(InputSink sink) {
            sink.scrolled(xOffset, yOffset, x, y, timestampNanos);
        }
    }

    /**
     * A character was produced by the keyboard — the <em>text</em> channel, distinct from
     * {@link KeyPressed} (the command channel). Carries a Unicode {@code codepoint} already resolved
     * through the OS keyboard layout, dead keys and (later) IME composition, so consumers insert text
     * without re-deriving characters from key codes. Modifier-only shortcut chords (e.g. Ctrl+C) do
     * <em>not</em> produce a {@code CharTyped}; control characters and text edits keep their separate
     * lanes (the classic "Ctrl+C also inserts a character" bug is thereby impossible).
     *
     * @param codepoint the produced Unicode code point
     */
    record CharTyped(int codepoint, long timestampNanos) implements InputEvent {
        @Override
        public void emitTo(InputSink sink) {
            sink.charTyped(codepoint, timestampNanos);
        }
    }

    /**
     * The attached window gained or lost input focus. Only emitted when a window is attached via
     * {@link Tactroller#attach(NativeWindow)}.
     *
     * @param focused {@code true} if the window is now focused
     */
    record FocusChanged(boolean focused, long timestampNanos) implements InputEvent {
        @Override
        public void emitTo(InputSink sink) {
            sink.focusChanged(focused, timestampNanos);
        }
    }

    /**
     * The fingers on the touchpad changed: one landed, lifted or moved. Carries every contact now on the surface,
     * so the last one received is the whole state; an empty list means the surface is clear. Only emitted by a
     * backend that {@linkplain Tactroller#supportsTouchpad() reads touchpad contacts}.
     *
     * <p>This is the raw channel. For pinches, multi-finger pans and taps, feed these to a {@link TouchpadGesture}.
     *
     * @param contacts the contacts on the surface, never {@code null}
     */
    record TouchpadChanged(List<TouchpadContact> contacts, long timestampNanos) implements InputEvent {
        public TouchpadChanged {
            contacts = List.copyOf(contacts);
        }

        @Override
        public void emitTo(InputSink sink) {
            sink.touchpadChanged(contacts, timestampNanos);
        }
    }
}
