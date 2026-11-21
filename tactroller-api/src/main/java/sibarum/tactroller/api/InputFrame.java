package sibarum.tactroller.api;

import java.util.List;
import java.util.Set;

/**
 * An immutable per-frame input snapshot with edge information, produced by {@link Tactroller#snapshot()}.
 *
 * <p>This is the first-class API for the <b>render-thread polling</b> model: call {@code snapshot()}
 * once per frame on your render thread and read held state <i>and</i> edges
 * ({@link #wasPressed(Key)} / {@link #wasReleased(Key)}) without running the background event loop
 * or diffing state by hand. Because a single thread both produces and consumes the frame, it also
 * sidesteps the accumulator-hand-off between the pump thread and the event-loop thread.
 *
 * <p>Coordinates ({@link #pointerX()}/{@link #pointerY()}) are in the {@link CoordinateSpace}
 * configured on the {@code Tactroller} at snapshot time. {@link #motion()} is the relative pointer
 * delta since the previous snapshot (the captured device/recenter delta while pointer-locked).
 * {@link #scroll()} is the wheel movement since the previous snapshot.
 *
 * <p>{@link #typedChars()} are the Unicode code points produced by the keyboard this frame (layout-
 * and dead-key-resolved text; see {@link InputEvent.CharTyped}), distinct from the {@code KeyPressed}
 * command channel. The array is defensively cloned on construction and read-back; note it is compared
 * by identity in the record's generated {@code equals} (frames are not value-compared in practice).
 *
 * <p>{@link #touchpadContacts()} are the fingers on the touchpad at snapshot time (empty when the surface is clear
 * or the backend reads no touchpad). Feed frames to a {@link TouchpadGesture} for pinches, pans and taps.
 *
 * <p>{@link #pointerPath()} are the positions the pointer passed through since the previous snapshot, oldest first and
 * not counting {@link #pointerX()}/{@link #pointerY()} itself, when pointer history is on
 * ({@link Tactroller#pointerHistory(boolean)}); empty otherwise, and always empty while the pointer is locked.
 *
 * <p>{@link #edges()} are every key and button press and release since the previous snapshot, in the order they
 * happened, each with its own time and (for a button) pointer position. This is the lossless view: a click that began
 * and ended inside the frame is a press and a release here, and two such clicks are four edges. The edge <em>sets</em>
 * ({@link #pressedKeys()}, {@link #releasedButtons()}, ...) summarise them: everything with at least one press, or one
 * release, among the edges. So a quick click has its button in both {@code pressedButtons} and {@code releasedButtons}
 * and not in {@code heldButtons}; only the list says which came first, and how many times.
 *
 * <p>{@link #pointerTarget()} says the pointer is over this window, unoccluded, so its position, motion and wheel are
 * this window's. {@link #pressTarget()} says a press there is this window's too, which it is not over a part the window
 * manager owns, such as a resize grip the window draws ({@link PointerTarget#WINDOW_MANAGER}). The second implies the
 * first.
 */
public record InputFrame(
        Set<Key> heldKeys,
        Set<Key> pressedKeys,
        Set<Key> releasedKeys,
        Set<MouseButton> heldButtons,
        Set<MouseButton> pressedButtons,
        Set<MouseButton> releasedButtons,
        Set<Modifier> modifiers,
        int pointerX,
        int pointerY,
        PointerDelta motion,
        ScrollDelta scroll,
        boolean focused,
        long timestampNanos,
        int[] typedChars,
        boolean pointerTarget,
        List<TouchpadContact> touchpadContacts,
        List<InputEdge> edges,
        boolean pressTarget,
        List<PointerSample> pointerPath) {

    public InputFrame {
        // A press can only be this window's where the pointer is.
        pressTarget = pressTarget && pointerTarget;
        edges = List.copyOf(edges);
        touchpadContacts = List.copyOf(touchpadContacts);
        heldKeys = Set.copyOf(heldKeys);
        pressedKeys = Set.copyOf(pressedKeys);
        releasedKeys = Set.copyOf(releasedKeys);
        heldButtons = Set.copyOf(heldButtons);
        pressedButtons = Set.copyOf(pressedButtons);
        releasedButtons = Set.copyOf(releasedButtons);
        modifiers = Set.copyOf(modifiers);
        typedChars = typedChars == null || typedChars.length == 0 ? InputBackend.NO_CHARS : typedChars.clone();
        pointerPath = pointerPath == null ? List.of() : List.copyOf(pointerPath);
    }

    /** A frame with no {@link #pointerPath()}: what every frame was before pointer history, and still is without it. */
    public InputFrame(Set<Key> heldKeys, Set<Key> pressedKeys, Set<Key> releasedKeys, Set<MouseButton> heldButtons,
            Set<MouseButton> pressedButtons, Set<MouseButton> releasedButtons, Set<Modifier> modifiers, int pointerX,
            int pointerY, PointerDelta motion, ScrollDelta scroll, boolean focused, long timestampNanos,
            int[] typedChars, boolean pointerTarget, List<TouchpadContact> touchpadContacts, List<InputEdge> edges,
            boolean pressTarget) {
        this(heldKeys, pressedKeys, releasedKeys, heldButtons, pressedButtons, releasedButtons, modifiers, pointerX,
                pointerY, motion, scroll, focused, timestampNanos, typedChars, pointerTarget, touchpadContacts, edges,
                pressTarget, List.of());
    }

    /** {@link #pointerTarget()} and {@link #pressTarget()} as the one answer the backend gave. */
    public PointerTarget target() {
        return pressTarget ? PointerTarget.CONTENT : pointerTarget ? PointerTarget.WINDOW_MANAGER : PointerTarget.ELSEWHERE;
    }

    /** @return a copy of the code points typed this frame (empty if none), in order. */
    public int[] typedChars() {
        return typedChars.length == 0 ? typedChars : typedChars.clone();
    }

    /** @return whether {@code key} is held this frame. */
    public boolean isKeyDown(Key key) {
        return heldKeys.contains(key);
    }

    /** @return whether {@code key} was pressed at least once between the previous frame and this one. */
    public boolean wasPressed(Key key) {
        return pressedKeys.contains(key);
    }

    /** @return whether {@code key} was released at least once between the previous frame and this one. */
    public boolean wasReleased(Key key) {
        return releasedKeys.contains(key);
    }

    /** @return whether {@code button} is held this frame. */
    public boolean isButtonDown(MouseButton button) {
        return heldButtons.contains(button);
    }

    /** @return whether {@code button} was pressed at least once this frame. */
    public boolean wasPressed(MouseButton button) {
        return pressedButtons.contains(button);
    }

    /** @return whether {@code button} was released at least once this frame. */
    public boolean wasReleased(MouseButton button) {
        return releasedButtons.contains(button);
    }

    /** @return whether {@code modifier} is active this frame. */
    public boolean hasModifier(Modifier modifier) {
        return modifiers.contains(modifier);
    }
}
