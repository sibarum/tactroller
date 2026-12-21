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
 *
 * <p>{@link #gamepads()} are the connected pads at snapshot time, dead zone applied, ordered by slot, and
 * {@link #previousGamepads()} the same at the previous snapshot (the same list on the first). Gamepads are polled, so
 * their edges are the difference between the two: {@link #wasPressed(int, GamepadButton)} is a button down now and not
 * then, and a press and release that both fell between two snapshots are not seen. A pad that connected since the
 * previous snapshot has everything it holds pressed; one that went away has everything it held released. Like keys,
 * the pads are reported whatever the focus; {@link #focused()} says whether they are this window's.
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
        List<PointerSample> pointerPath,
        List<GamepadState> gamepads,
        List<GamepadState> previousGamepads) {

    public InputFrame {
        gamepads = gamepads == null ? List.of() : List.copyOf(gamepads);
        previousGamepads = previousGamepads == null ? gamepads : List.copyOf(previousGamepads);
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

    /** A frame with no {@link #gamepads()}: what every frame was before gamepads, and still is without one. */
    public InputFrame(Set<Key> heldKeys, Set<Key> pressedKeys, Set<Key> releasedKeys, Set<MouseButton> heldButtons,
            Set<MouseButton> pressedButtons, Set<MouseButton> releasedButtons, Set<Modifier> modifiers, int pointerX,
            int pointerY, PointerDelta motion, ScrollDelta scroll, boolean focused, long timestampNanos,
            int[] typedChars, boolean pointerTarget, List<TouchpadContact> touchpadContacts, List<InputEdge> edges,
            boolean pressTarget, List<PointerSample> pointerPath) {
        this(heldKeys, pressedKeys, releasedKeys, heldButtons, pressedButtons, releasedButtons, modifiers, pointerX,
                pointerY, motion, scroll, focused, timestampNanos, typedChars, pointerTarget, touchpadContacts, edges,
                pressTarget, pointerPath, List.of(), List.of());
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

    /** @return the pad in {@code slot} this frame, or empty if none is connected there. */
    public java.util.Optional<GamepadState> gamepad(int slot) {
        return java.util.Optional.ofNullable(find(gamepads, slot));
    }

    /** @return whether {@code button} of the pad in {@code slot} is held this frame; false with no pad there. */
    public boolean isDown(int slot, GamepadButton button) {
        GamepadState s = find(gamepads, slot);
        return s != null && s.isDown(button);
    }

    /** @return whether {@code button} of the pad in {@code slot} is down this frame and was not at the previous one. */
    public boolean wasPressed(int slot, GamepadButton button) {
        GamepadState before = find(previousGamepads, slot);
        return isDown(slot, button) && (before == null || !before.isDown(button));
    }

    /** @return whether {@code button} of the pad in {@code slot} was down at the previous frame and is not now. */
    public boolean wasReleased(int slot, GamepadButton button) {
        GamepadState before = find(previousGamepads, slot);
        return before != null && before.isDown(button) && !isDown(slot, button);
    }

    /** @return {@code axis} of the pad in {@code slot} this frame, dead zone applied; 0 with no pad there. */
    public float axis(int slot, GamepadAxis axis) {
        GamepadState s = find(gamepads, slot);
        return s == null ? 0f : s.axis(axis);
    }

    /** @return whether a pad is in {@code slot} this frame and was not at the previous one. */
    public boolean wasConnected(int slot) {
        return find(gamepads, slot) != null && find(previousGamepads, slot) == null;
    }

    /** @return whether a pad was in {@code slot} at the previous frame and is not now. */
    public boolean wasDisconnected(int slot) {
        return find(previousGamepads, slot) != null && find(gamepads, slot) == null;
    }

    private static GamepadState find(List<GamepadState> pads, int slot) {
        for (GamepadState s : pads) {
            if (s.slot() == slot) {
                return s;
            }
        }
        return null;
    }
}
