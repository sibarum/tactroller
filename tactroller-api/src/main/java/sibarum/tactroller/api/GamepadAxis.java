package sibarum.tactroller.api;

/**
 * A gamepad's analog inputs. Stick axes run from -1 to 1, with right and <b>up</b> positive (as the wheel's
 * {@link ScrollDelta} is: away from the person is positive), and rest at 0. Triggers run from 0 (released) to 1 (fully
 * pulled).
 */
public enum GamepadAxis {
    LEFT_X,
    LEFT_Y,
    RIGHT_X,
    RIGHT_Y,
    LEFT_TRIGGER,
    RIGHT_TRIGGER;

    /** Whether this is a trigger (0 to 1) rather than a stick axis (-1 to 1). */
    public boolean isTrigger() {
        return this == LEFT_TRIGGER || this == RIGHT_TRIGGER;
    }
}
