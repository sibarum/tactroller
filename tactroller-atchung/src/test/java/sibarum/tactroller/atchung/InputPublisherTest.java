package sibarum.tactroller.atchung;

import org.junit.jupiter.api.Test;
import sibarum.atchung.Atchung;
import sibarum.probe.Cause;
import sibarum.tactroller.api.InputEdge;
import sibarum.tactroller.api.InputEvent;
import sibarum.tactroller.api.InputFrame;
import sibarum.tactroller.api.Key;
import sibarum.tactroller.api.Modifier;
import sibarum.tactroller.api.MouseButton;
import sibarum.tactroller.api.PointerDelta;
import sibarum.tactroller.api.PointerSample;
import sibarum.tactroller.api.Release;
import sibarum.tactroller.api.ScrollDelta;
import sibarum.tactroller.api.TouchpadContact;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InputPublisherTest {

    private static InputFrame frame(
            Set<Key> held, Set<Key> pressed, Set<Key> released,
            Set<MouseButton> heldBtn, Set<MouseButton> pressedBtn, Set<MouseButton> releasedBtn,
            int x, int y, ScrollDelta scroll, boolean focused) {
        return frame(held, pressed, released, heldBtn, pressedBtn, releasedBtn, Modifier.from(held), x, y,
                PointerDelta.ZERO, scroll, focused, new int[0], true, List.of());
    }

    /**
     * The canonical frame for a test that states only the edge sets: the ordered edges are read off them (key
     * presses, key releases, button presses, button releases, all at the frame's time and position), and a press
     * is this window's wherever the pointer is.
     */
    private static InputFrame frame(
            Set<Key> held, Set<Key> pressed, Set<Key> released,
            Set<MouseButton> heldBtn, Set<MouseButton> pressedBtn, Set<MouseButton> releasedBtn,
            Set<Modifier> modifiers, int x, int y, PointerDelta motion, ScrollDelta scroll, boolean focused,
            int[] typed, boolean pointerTarget, List<TouchpadContact> contacts) {
        List<InputEdge> edges = new ArrayList<>();
        for (Key k : pressed) {
            edges.add(InputEdge.key(k, true, 1L));
        }
        for (Key k : released) {
            edges.add(InputEdge.key(k, false, 1L));
        }
        for (MouseButton b : pressedBtn) {
            edges.add(InputEdge.button(b, true, x, y, 1L));
        }
        for (MouseButton b : releasedBtn) {
            edges.add(InputEdge.button(b, false, x, y, 1L));
        }
        return new InputFrame(held, pressed, released, heldBtn, pressedBtn, releasedBtn, modifiers, x, y, motion,
                scroll, focused, 1L, typed, pointerTarget, contacts, edges, pointerTarget);
    }

    /** A frame with both routing gates set explicitly — the multi-window shape. */
    private static InputFrame routed(Set<Key> pressed, Set<MouseButton> pressedBtn, ScrollDelta scroll,
                                     int[] typed, boolean focused, boolean pointerTarget) {
        return frame(Set.of(), pressed, Set.of(), Set.of(), pressedBtn, Set.of(),
                Set.of(), 5, 6, PointerDelta.ZERO, scroll, focused, typed, pointerTarget, List.of());
    }

    /**
     * The focal gate. Keys and typed text carry no position, so an unfocused window must not receive them —
     * without this, one keystroke lands on every window's bus in a multi-window process (the OS delivers
     * these process-wide), so typing in one window also types in another.
     */
    @Test
    void keysAndTextGoOnlyToTheFocusedWindow() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        // Unfocused, but the pointer is over this window: keys/text suppressed, wheel still delivered.
        pub.publish(routed(Set.of(Key.A), Set.of(), new ScrollDelta(0, 1.0), new int[]{'a'}, false, true));

        assertTrue(got.stream().noneMatch(e -> e instanceof InputEvent.KeyPressed),
                "an unfocused window must not receive key edges");
        assertTrue(got.stream().noneMatch(e -> e instanceof InputEvent.CharTyped),
                "an unfocused window must not receive typed text");
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.Scrolled),
                "the wheel is positional, not focal — it still belongs to the window under the cursor");

        got.clear();
        pub.publish(routed(Set.of(Key.A), Set.of(), ScrollDelta.ZERO, new int[]{'a'}, true, true));
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.KeyPressed k && k.key() == Key.A));
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.CharTyped c && c.codepoint() == 'a'));
    }

    /**
     * The positional gate. Wheel and pointer events belong to the window under the cursor, so a window the
     * pointer has left must not receive them even while it holds focus — otherwise a wheel notch scrolls
     * two windows at once.
     */
    @Test
    void wheelAndButtonsGoOnlyToTheWindowUnderThePointer() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        // Focused, but the pointer is over a different window: wheel/buttons suppressed, keys still delivered.
        pub.publish(routed(Set.of(Key.B), Set.of(MouseButton.LEFT), new ScrollDelta(0, 3.0),
                new int[0], true, false));

        assertTrue(got.stream().noneMatch(e -> e instanceof InputEvent.Scrolled),
                "the wheel must not reach a window the pointer is not over");
        assertTrue(got.stream().noneMatch(e -> e instanceof InputEvent.ButtonPressed),
                "button edges must not reach a window the pointer is not over");
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.KeyPressed),
                "keys are focal, not positional — they still belong to the focused window");
    }

    /** A pointer frame: what is held, the edges, and whether the pointer is over this window. */
    private static InputFrame buttons(Set<MouseButton> heldBtn, Set<MouseButton> pressedBtn,
                                      Set<MouseButton> releasedBtn, boolean pointerTarget) {
        return frame(Set.of(), Set.of(), Set.of(), heldBtn, pressedBtn, releasedBtn,
                Set.of(), 5, 6, PointerDelta.ZERO, new ScrollDelta(0, 0), true, new int[0], pointerTarget, List.of());
    }

    /**
     * The positional gate must not swallow a release. Press inside, drag out past the window's edge, let go:
     * the backend polls buttons wherever the pointer is, so the release edge is in the frame — but gating it
     * away leaves the consumer believing the button is still down, which in a GUI is a drag that never ends.
     *
     * <p>This is the button half of what {@link #losingFocusReleasesTheKeysItStillBelievesAreHeld} does for
     * keys, and it was missed for the same reason it is easy to miss: the gate is right for presses.
     */
    @Test
    void aReleaseReachesTheWindowThatSawThePressEvenOutsideIt() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(buttons(Set.of(MouseButton.LEFT), Set.of(MouseButton.LEFT), Set.of(), true));
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.ButtonPressed),
                "the press happened inside the window, so it is this window's");

        got.clear();
        // The pointer has left, and the button comes up out there.
        pub.publish(buttons(Set.of(), Set.of(), Set.of(MouseButton.LEFT), false));
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.ButtonReleased),
                "the release must arrive, or whatever the press started never ends");
    }

    /**
     * And it must not invent one. Only a button whose press this publisher delivered may be released by it —
     * otherwise pressing in one window and releasing over another would end a gesture in both.
     */
    @Test
    void aReleaseIsNotInventedForAPressThisWindowNeverSaw() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        // Pressed while the pointer was over some other window: gated away, so this window saw nothing.
        pub.publish(buttons(Set.of(MouseButton.LEFT), Set.of(MouseButton.LEFT), Set.of(), false));
        assertTrue(got.stream().noneMatch(e -> e instanceof InputEvent.ButtonPressed));

        pub.publish(buttons(Set.of(), Set.of(), Set.of(MouseButton.LEFT), false));
        assertTrue(got.stream().noneMatch(e -> e instanceof InputEvent.ButtonReleased),
                "a release with no matching press is a message about somebody else's gesture");
    }

    /** A pointer frame carrying motion, with the gate and the held buttons set explicitly. */
    private static InputFrame moved(Set<MouseButton> heldBtn, Set<MouseButton> pressedBtn,
                                    PointerDelta motion, boolean pointerTarget) {
        return frame(Set.of(), Set.of(), Set.of(), heldBtn, pressedBtn, Set.of(),
                Set.of(), 5, 6, motion, new ScrollDelta(0, 0), true, new int[0], pointerTarget, List.of());
    }

    /**
     * Motion follows the press, not the pointer. A window holding a button owns the gesture until the release,
     * so the moves keep arriving once the pointer has left it — which is what pointer capture means, and what
     * every drag contract above this promises. Gating them at the window edge freezes a drag the moment it
     * overshoots, and the frozen distance then arrives all at once as the release's delta.
     */
    @Test
    void motionFollowsAHeldButtonOutOfTheWindow() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(moved(Set.of(MouseButton.LEFT), Set.of(MouseButton.LEFT), PointerDelta.ZERO, true));
        got.clear();

        // Dragged out past the edge, button still down.
        pub.publish(moved(Set.of(MouseButton.LEFT), Set.of(), new PointerDelta(12, -4), false));
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.PointerMoved),
                "a drag that leaves the window must keep being a drag");
    }


    /**
     * Pointer history: each point passed through is a move of its own, in its place among the edges by time, and the
     * deltas add up to the frame's motion. A press in the middle of a stroke lands between the points before it and
     * the points after it.
     */
    @Test
    void aPathGoesOutPointByPointAroundTheEdgesInTimeOrder() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        // From (10,10) last frame to (40,10) now, through (20,10) at t=5 and (30,10) at t=15; pressed at t=10.
        List<PointerSample> path = List.of(new PointerSample(20, 10, 5L), new PointerSample(30, 10, 15L));
        InputFrame f = new InputFrame(Set.of(), Set.of(), Set.of(), Set.of(MouseButton.LEFT), Set.of(MouseButton.LEFT),
                Set.of(), Set.of(), 40, 10, new PointerDelta(30, 0), ScrollDelta.ZERO, true, 20L, new int[0], true,
                List.of(), List.of(InputEdge.button(MouseButton.LEFT, true, 25, 10, 10L)), true, path);
        pub.publish(f);

        assertEquals(List.of(
                new InputEvent.PointerMoved(20, 10, 10, 0, 5L),
                new InputEvent.ButtonPressed(MouseButton.LEFT, 25, 10, 10L),
                new InputEvent.PointerMoved(30, 10, 10, 0, 15L),
                new InputEvent.PointerMoved(40, 10, 10, 0, 20L)), got);
    }
    /** A frame over a resize grip the window draws: over the window, but a press there is the window manager's. */
    private static InputFrame overGrip(Set<MouseButton> heldBtn, Set<MouseButton> pressedBtn,
                                       Set<MouseButton> releasedBtn, PointerDelta motion, ScrollDelta scroll) {
        List<InputEdge> edges = new ArrayList<>();
        for (MouseButton b : pressedBtn) {
            edges.add(InputEdge.button(b, true, 5, 6, 1L));
        }
        for (MouseButton b : releasedBtn) {
            edges.add(InputEdge.button(b, false, 5, 6, 1L));
        }
        return new InputFrame(Set.of(), Set.of(), Set.of(), heldBtn, pressedBtn, releasedBtn,
                Set.of(), 5, 6, motion, scroll, true, 1L, new int[0], true, List.of(), edges, false);
    }

    /**
     * Over a resize grip the window draws, the grip has to see the pointer (or it cannot light up under it), and must
     * not see the press (or the press that starts the window manager's resize is also a click on the grip, and the
     * resize a drag across it). So motion and the wheel are delivered, and the press is not.
     */
    @Test
    void overAGripThePointerMovesForTheWindowButThePressIsTheWindowManagers() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(overGrip(Set.of(), Set.of(), Set.of(), new PointerDelta(3, 0), new ScrollDelta(0, 1)));
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.PointerMoved), "hover reaches the grip");
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.Scrolled), "and so does the wheel");

        got.clear();
        pub.publish(overGrip(Set.of(MouseButton.LEFT), Set.of(MouseButton.LEFT), Set.of(), PointerDelta.ZERO,
                new ScrollDelta(0, 0)));
        assertTrue(got.stream().noneMatch(e -> e instanceof InputEvent.ButtonPressed),
                "the press starts the resize and nothing else");

        // The resize ends wherever the pointer was let go, over content or not: no release for a press never delivered.
        got.clear();
        pub.publish(buttons(Set.of(), Set.of(), Set.of(MouseButton.LEFT), true));
        assertTrue(got.stream().noneMatch(e -> e instanceof InputEvent.ButtonReleased),
                "a release is not invented for the press the window manager took");
    }

    /** With no button held it is just a pointer over somebody else's window, and stays gated. */
    @Test
    void motionOutsideWithNoButtonHeldIsStillGated() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(moved(Set.of(), Set.of(), new PointerDelta(12, -4), false));
        assertTrue(got.stream().noneMatch(e -> e instanceof InputEvent.PointerMoved),
                "motion over another window is not this window's business");
    }

    /** A release is delivered once: the belief is updated with it, so a later frame has nothing left to end. */
    @Test
    void aReleaseDoesNotRepeat() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(buttons(Set.of(MouseButton.LEFT), Set.of(MouseButton.LEFT), Set.of(), true));
        pub.publish(buttons(Set.of(), Set.of(), Set.of(MouseButton.LEFT), false));
        got.clear();
        pub.publish(buttons(Set.of(), Set.of(), Set.of(MouseButton.LEFT), false));
        assertTrue(got.stream().noneMatch(e -> e instanceof InputEvent.ButtonReleased));
    }

    /** Focus changes are the gate's own signal, so they must never be gated away. */
    @Test
    void focusChangesArePublishedRegardlessOfGates() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(routed(Set.of(), Set.of(), ScrollDelta.ZERO, new int[0], false, false));

        InputEvent.FocusChanged fc = (InputEvent.FocusChanged) got.stream()
                .filter(e -> e instanceof InputEvent.FocusChanged).findFirst()
                .orElseThrow(() -> new AssertionError("focus change was gated away"));
        assertEquals(false, fc.focused());
    }

    /** A frame with explicit held keys, for the focus-transition cases. */
    private static InputFrame held(Set<Key> heldKeys, boolean focused) {
        return frame(heldKeys, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                Modifier.from(heldKeys), 0, 0, PointerDelta.ZERO, ScrollDelta.ZERO, focused, new int[0], true, List.of());
    }

    /**
     * Losing focus must unwind whatever this window believed was held. Otherwise the focal gate suppresses
     * the release edges and the modifier stays latched forever -- after which every global shortcut whose
     * modifier set is compared exactly (Ctrl+W, Ctrl+=) silently stops matching, while a focused widget's
     * own chords, which merely ask whether CONTROL is present, keep working.
     */
    @Test
    void losingFocusReleasesTheKeysItStillBelievesAreHeld() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        // Ctrl+Shift held while focused (as when a chord opens a dialog), then focus leaves.
        pub.publish(held(Set.of(Key.LEFT_CONTROL, Key.LEFT_SHIFT), true));
        got.clear();
        pub.publish(held(Set.of(Key.LEFT_CONTROL, Key.LEFT_SHIFT), false));

        Set<Key> released = got.stream()
                .filter(e -> e instanceof InputEvent.KeyReleased)
                .map(e -> ((InputEvent.KeyReleased) e).key())
                .collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of(Key.LEFT_CONTROL, Key.LEFT_SHIFT), released,
                "both held modifiers must be released when focus leaves, or they latch");
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.FocusChanged fc && !fc.focused()));
    }

    /**
     * The unwind's releases are made up, and say so. The key may still be down in another window, so a release that
     * ends a hold (push to talk, a dead-man switch) must be able to cancel instead of firing, and it can tell only from
     * the release: the focus edge comes after it.
     */
    @Test
    void anUnwoundReleaseSaysItWasUnwound() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(held(Set.of(Key.SPACE), true));
        got.clear();
        pub.publish(held(Set.of(Key.SPACE), false));

        List<InputEvent.KeyReleased> released = got.stream()
                .filter(e -> e instanceof InputEvent.KeyReleased)
                .map(e -> (InputEvent.KeyReleased) e)
                .toList();
        assertEquals(1, released.size(), got.toString());
        assertEquals(Release.UNWOUND, released.get(0).why());
    }

    /** And a key that really came up says that, whether its edge was queued or read off the poll. */
    @Test
    void aReleaseFromAnEdgeWasLifted() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(edges(InputEdge.key(Key.SPACE, true, 1), InputEdge.key(Key.SPACE, false, 2)));

        InputEvent.KeyReleased r = (InputEvent.KeyReleased) got.stream()
                .filter(e -> e instanceof InputEvent.KeyReleased).findFirst().orElseThrow();
        assertEquals(Release.LIFTED, r.why());
    }

    /** Regaining focus re-asserts physically-held modifiers, so a chord begun elsewhere still works. */
    @Test
    void regainingFocusReassertsHeldModifiersButNotCommands() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(held(Set.of(), false));   // start unfocused
        got.clear();
        // Focus arrives while Ctrl and the W key are both physically down.
        pub.publish(held(Set.of(Key.LEFT_CONTROL, Key.W), true));

        Set<Key> pressed = got.stream()
                .filter(e -> e instanceof InputEvent.KeyPressed)
                .map(e -> ((InputEvent.KeyPressed) e).key())
                .collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of(Key.LEFT_CONTROL), pressed,
                "modifiers are state and must be re-asserted; W is a command and must not be replayed");
    }

    /** No transition, no synthetic traffic: the steady state stays exactly as before. */
    @Test
    void steadyFocusPublishesNoSyntheticKeyEvents() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(held(Set.of(Key.LEFT_CONTROL), true));
        got.clear();
        pub.publish(held(Set.of(Key.LEFT_CONTROL), true));

        assertTrue(got.isEmpty(), "a steady focused frame with no edges must publish nothing, got " + got);
    }

    @Test
    void publishesKeyAndButtonEdgesAsEvents() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(frame(
                Set.of(Key.W), Set.of(Key.W), Set.of(),
                Set.of(MouseButton.LEFT), Set.of(MouseButton.LEFT), Set.of(),
                10, 20, ScrollDelta.ZERO, true));

        assertEquals(2, got.size());
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.KeyPressed k && k.key() == Key.W));
        InputEvent.ButtonPressed bp = (InputEvent.ButtonPressed) got.stream()
                .filter(e -> e instanceof InputEvent.ButtonPressed).findFirst().orElseThrow();
        assertEquals(MouseButton.LEFT, bp.button());
        assertEquals(10, bp.x());
        assertEquals(20, bp.y());
    }

    /** A frame carrying ordered edges, nothing held at the end of it, over this window. */
    private static InputFrame edges(InputEdge... edges) {
        return new InputFrame(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                Set.of(), 5, 6, PointerDelta.ZERO, ScrollDelta.ZERO, true, 1L, new int[0], true, List.of(), List.of(edges),
                true);
    }

    /**
     * A frame's edges are published one by one, in order, each at its own place and time. Two clicks inside one
     * frame are two clicks: as sets they were one press and one release, and before that, when edges were read off
     * polled state, nothing at all.
     */
    @Test
    void edgesArePublishedInOrderAtTheirOwnPlaceAndTime() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(edges(
                InputEdge.button(MouseButton.LEFT, true, 1, 2, 10L),
                InputEdge.button(MouseButton.LEFT, false, 1, 2, 20L),
                InputEdge.button(MouseButton.LEFT, true, 3, 4, 30L),
                InputEdge.button(MouseButton.LEFT, false, 3, 4, 40L)));

        assertEquals(List.of(
                new InputEvent.ButtonPressed(MouseButton.LEFT, 1, 2, 10L),
                new InputEvent.ButtonReleased(MouseButton.LEFT, 1, 2, 20L),
                new InputEvent.ButtonPressed(MouseButton.LEFT, 3, 4, 30L),
                new InputEvent.ButtonReleased(MouseButton.LEFT, 3, 4, 40L)), got);
    }

    /**
     * Release, then press again, inside one frame: the button ends the frame down, and the consumer must believe so.
     * Published as a set (press before release) it would believe the opposite, and the next drag would never start.
     */
    @Test
    void aReleaseAndPressInsideOneFrameEndDown() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(edges(InputEdge.button(MouseButton.LEFT, true, 1, 2, 10L)));
        got.clear();
        pub.publish(edges(InputEdge.button(MouseButton.LEFT, false, 1, 2, 20L),
                InputEdge.button(MouseButton.LEFT, true, 1, 2, 30L)));
        assertTrue(got.getLast() instanceof InputEvent.ButtonPressed);

        got.clear();
        pub.publish(moved(Set.of(MouseButton.LEFT), Set.of(), new PointerDelta(3, 0), false));
        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.PointerMoved),
                "the button is down, so the motion is a drag and follows it out of the window");
    }

    @Test
    void publishesScrollAndFocusChange() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(frame(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                0, 0, new ScrollDelta(0, 2.0), false)); // focus was true by default → change to false

        assertTrue(got.stream().anyMatch(e -> e instanceof InputEvent.Scrolled s && s.yOffset() == 2.0));
        InputEvent.FocusChanged fc = (InputEvent.FocusChanged) got.stream()
                .filter(e -> e instanceof InputEvent.FocusChanged).findFirst().orElseThrow();
        assertEquals(false, fc.focused());
    }

    @Test
    void pointerPositionFlowsToStateAndCoalesces() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);

        assertEquals(0L, pub.pointer().version());

        pub.publish(frame(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                100, 200, ScrollDelta.ZERO, true));
        assertEquals(100, pub.pointer().value().x());
        assertEquals(200, pub.pointer().value().y());
        assertEquals(1L, pub.pointer().version());

        pub.publish(frame(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                100, 200, ScrollDelta.ZERO, true));
        assertEquals(1L, pub.pointer().version(), "unchanged position does not bump version");

        pub.publish(frame(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                101, 200, ScrollDelta.ZERO, true));
        assertEquals(2L, pub.pointer().version());
    }

    @Test
    void heldWithoutEdgeProducesNoEvents() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);

        pub.publish(frame(Set.of(Key.W), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                5, 5, ScrollDelta.ZERO, true));

        assertTrue(got.isEmpty(), "held-without-edge produces no discrete events");
    }

    /** A frame carrying touchpad contacts, with the positional gate set explicitly. */
    private static InputFrame touch(boolean pointerTarget, TouchpadContact... contacts) {
        return frame(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                Set.of(), 5, 6, PointerDelta.ZERO, ScrollDelta.ZERO, true, new int[0], pointerTarget,
                List.of(contacts));
    }

    /**
     * Touchpad contacts are positional and held by the touch. A window not under the pointer does not get them; a
     * window that was told fingers are down is told when they lift, wherever the pointer target has gone meanwhile;
     * and an unchanged surface publishes nothing.
     */
    @Test
    void touchpadContactsGoToThePointerTargetAndAreHeldUntilTheSurfaceClears() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        bus.subscribe(pub.events(), got::add);
        TouchpadContact a = new TouchpadContact(1, 40, 30, 0.4, 0.5);
        TouchpadContact b = new TouchpadContact(2, 60, 30, 0.6, 0.5);

        pub.publish(touch(false, a, b));
        assertTrue(got.isEmpty(), "fingers down over another window are that window's");

        pub.publish(touch(true, a, b));
        pub.publish(touch(true, a, b));
        assertEquals(1, got.size(), "delivered once, then unchanged");

        got.clear();
        pub.publish(touch(false, a));
        pub.publish(touch(false));
        assertEquals(2, got.size(), "held by the touch: the lift arrives even off-target");
        InputEvent.TouchpadChanged last = (InputEvent.TouchpadChanged) got.get(1);
        assertTrue(last.contacts().isEmpty());

        got.clear();
        pub.publish(touch(false, a));
        assertTrue(got.isEmpty(), "and once clear, the hold is over");
    }

    /**
     * Input is where causes begin: each event in a new cause of its own, never the cause of the frame that pumped
     * it, and a focus change one cause for everything it publishes.
     */
    @Test
    void eachEventBeginsACauseOfItsOwn() {
        Atchung bus = Atchung.create();
        InputPublisher pub = new InputPublisher(bus);
        List<InputEvent> got = new ArrayList<>();
        List<Long> causes = new ArrayList<>();
        bus.subscribe(pub.events(), e -> {
            got.add(e);
            causes.add(Cause.current());
        });

        long pumping = Cause.source("test.frame", Cause.Kind.TIMER).next();
        Cause.within(pumping, () -> {
            pub.publish(routed(Set.of(Key.A), Set.of(MouseButton.LEFT), new ScrollDelta(0, 1.0), new int[]{'a'},
                    true, true));
            assertEquals(pumping, Cause.current(), "the pumping thread is back in its own cause");
        });

        assertEquals(4, got.size(), got.toString());
        assertEquals(4, Set.copyOf(causes).size(), "a key, a button, a wheel notch and a character: four causes");
        for (long cause : causes) {
            assertEquals(Cause.Kind.INPUT, Cause.kindOf(cause));
            assertNotEquals(pumping, cause);
        }

        got.clear();
        causes.clear();
        pub.publish(frame(Set.of(Key.LEFT_SHIFT), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                0, 0, ScrollDelta.ZERO, true));
        pub.publish(frame(Set.of(Key.LEFT_SHIFT), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                0, 0, ScrollDelta.ZERO, false));
        assertTrue(got.get(0) instanceof InputEvent.KeyReleased, got.toString());
        assertTrue(got.get(1) instanceof InputEvent.FocusChanged, got.toString());
        assertEquals(causes.get(0), causes.get(1), "the release focus unwinds is the focus change's own doing");
        assertEquals(Cause.NONE, Cause.current());
    }
}
