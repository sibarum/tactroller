package sibarum.tactroller.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Each event calls the one sink method for its kind, with its own fields, and a sink that overrides nothing hears
 * nothing: the no-op defaults are the point, so a consumer is never made to handle a kind it did not ask for.
 */
class InputSinkTest {

    /** Writes down every call, as the method's name and its arguments. */
    private static final class Log implements InputSink {
        final List<String> heard = new ArrayList<>();

        @Override
        public void keyPressed(Key key, long t) {
            heard.add("keyPressed " + key + " " + t);
        }

        @Override
        public void keyReleased(Key key, long t) {
            heard.add("keyReleased " + key + " " + t);
        }

        @Override
        public void pointerMoved(int x, int y, int dx, int dy, long t) {
            heard.add("pointerMoved " + x + "," + y + " " + dx + "," + dy + " " + t);
        }

        @Override
        public void buttonPressed(MouseButton button, int x, int y, long t) {
            heard.add("buttonPressed " + button + " " + x + "," + y + " " + t);
        }

        @Override
        public void buttonReleased(MouseButton button, int x, int y, long t) {
            heard.add("buttonReleased " + button + " " + x + "," + y + " " + t);
        }

        @Override
        public void scrolled(double xOffset, double yOffset, int x, int y, long t) {
            heard.add("scrolled " + xOffset + "," + yOffset + " " + x + "," + y + " " + t);
        }

        @Override
        public void charTyped(int codepoint, long t) {
            heard.add("charTyped " + Character.toString(codepoint) + " " + t);
        }

        @Override
        public void focusChanged(boolean focused, long t) {
            heard.add("focusChanged " + focused + " " + t);
        }

        @Override
        public void touchpadChanged(List<TouchpadContact> contacts, long t) {
            heard.add("touchpadChanged " + contacts.size() + " " + t);
        }
    }

    private static List<InputEvent> oneOfEach() {
        return List.of(
                new InputEvent.KeyPressed(Key.MENU, 1),
                new InputEvent.KeyReleased(Key.A, 2),
                new InputEvent.PointerMoved(10, 20, 3, -4, 3),
                new InputEvent.ButtonPressed(MouseButton.LEFT, 5, 6, 4),
                new InputEvent.ButtonReleased(MouseButton.RIGHT, 7, 8, 5),
                new InputEvent.Scrolled(0.5, -1.0, 9, 10, 6),
                new InputEvent.CharTyped('q', 7),
                new InputEvent.FocusChanged(true, 8),
                new InputEvent.TouchpadChanged(List.of(new TouchpadContact(0, 0.5, 0.5, 1, 1)), 9));
    }

    @Test
    void eachEventCallsTheMethodForItsKindWithItsFields() {
        Log log = new Log();
        for (InputEvent e : oneOfEach()) {
            e.emitTo(log);
        }
        assertEquals(List.of(
                "keyPressed MENU 1",
                "keyReleased A 2",
                "pointerMoved 10,20 3,-4 3",
                "buttonPressed LEFT 5,6 4",
                "buttonReleased RIGHT 7,8 5",
                "scrolled 0.5,-1.0 9,10 6",
                "charTyped q 7",
                "focusChanged true 8",
                "touchpadChanged 1 9"), log.heard);
    }

    @Test
    void aSinkThatOverridesNothingIgnoresEverything() {
        InputSink nothing = new InputSink() { };
        for (InputEvent e : oneOfEach()) {
            e.emitTo(nothing);   // no kind is owed a handler
        }
        List<String> heard = new ArrayList<>();
        InputSink keysOnly = new InputSink() {
            @Override
            public void keyPressed(Key key, long t) {
                heard.add(key.name());
            }
        };
        for (InputEvent e : oneOfEach()) {
            e.emitTo(keysOnly);
        }
        assertEquals(List.of("MENU"), heard, "a consumer declares its interest by what it overrides");
    }

    /** A release made without a reason is one that came up: every caller that predates the reason means that. */
    @Test
    void aReleaseWithNoReasonGivenWasLifted() {
        assertEquals(Release.LIFTED, new InputEvent.KeyReleased(Key.A, 2).why());
        assertEquals(new InputEvent.KeyReleased(Key.A, Release.LIFTED, 2), new InputEvent.KeyReleased(Key.A, 2));
    }

    /**
     * A consumer that treats every release alike overrides the two-argument method and hears unwound releases there
     * too, as it always did; one for which a release does something overrides the three-argument one and is told why.
     */
    @Test
    void theReasonReachesWhoAsksForItAndEveryoneElseHearsARelease() {
        List<InputEvent> both = List.of(
                new InputEvent.KeyReleased(Key.A, Release.LIFTED, 1),
                new InputEvent.KeyReleased(Key.B, Release.UNWOUND, 2));

        Log alike = new Log();
        both.forEach(e -> e.emitTo(alike));
        assertEquals(List.of("keyReleased A 1", "keyReleased B 2"), alike.heard,
                "an unwound release still keeps state in step for a consumer that ignores the reason");

        List<String> told = new ArrayList<>();
        InputSink holds = new InputSink() {
            @Override
            public void keyReleased(Key key, Release why, long t) {
                told.add(key + " " + why);
            }
        };
        both.forEach(e -> e.emitTo(holds));
        assertEquals(List.of("A LIFTED", "B UNWOUND"), told);
    }
}
