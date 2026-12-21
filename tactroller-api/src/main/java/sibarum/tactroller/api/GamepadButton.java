package sibarum.tactroller.api;

/**
 * A gamepad's digital buttons, in the standard twin-stick layout every mainstream pad shares.
 *
 * <p>The four face buttons are named by <em>where</em> they are, not by what is printed on them, because the print is
 * the one thing the pads disagree on: the bottom button is A on an Xbox pad, Cross on a PlayStation pad and B on a
 * Switch pad. A game that binds "confirm" to {@link #SOUTH} gets the button under the right thumb on all of them, and
 * one that wants to show a glyph looks up what this pad calls it.
 *
 * <p>The analog triggers are not buttons here: they are {@link GamepadAxis#LEFT_TRIGGER} and
 * {@link GamepadAxis#RIGHT_TRIGGER}, from 0 to 1.
 */
public enum GamepadButton {
    /** The bottom face button: A on an Xbox pad. */
    SOUTH,
    /** The right face button: B on an Xbox pad. */
    EAST,
    /** The left face button: X on an Xbox pad. */
    WEST,
    /** The top face button: Y on an Xbox pad. */
    NORTH,
    /** The left shoulder button (LB). */
    LEFT_BUMPER,
    /** The right shoulder button (RB). */
    RIGHT_BUMPER,
    /** The left of the two centre buttons: Back, or View. */
    BACK,
    /** The right of the two centre buttons: Start, or Menu. */
    START,
    /** The left stick pressed in (L3). */
    LEFT_STICK,
    /** The right stick pressed in (R3). */
    RIGHT_STICK,
    DPAD_UP,
    DPAD_DOWN,
    DPAD_LEFT,
    DPAD_RIGHT
}
