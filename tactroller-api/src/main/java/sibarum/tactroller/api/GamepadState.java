package sibarum.tactroller.api;

import java.util.Set;

/**
 * One connected gamepad as it is now: the buttons held and where its sticks and triggers are.
 *
 * <p>A backend reports these raw, as the device does; {@link Tactroller} applies its {@link GamepadDeadZone} before
 * handing them on, so a stick at rest reads 0 there. Values outside their range are clamped: a stick axis to [-1, 1],
 * a trigger to [0, 1].
 *
 * @param slot    which pad this is: stable for as long as it stays connected, and the number a game shows as "player
 *                {@code slot + 1}". On Windows it is the XInput user index, 0 to 3.
 * @param buttons the buttons held
 */
public record GamepadState(
        int slot,
        Set<GamepadButton> buttons,
        float leftX,
        float leftY,
        float rightX,
        float rightY,
        float leftTrigger,
        float rightTrigger) {

    public GamepadState {
        if (slot < 0) {
            throw new IllegalArgumentException("slot must not be negative: " + slot);
        }
        buttons = Set.copyOf(buttons);
        leftX = stick(leftX);
        leftY = stick(leftY);
        rightX = stick(rightX);
        rightY = stick(rightY);
        leftTrigger = trigger(leftTrigger);
        rightTrigger = trigger(rightTrigger);
    }

    /** A pad in {@code slot} with nothing held and everything at rest. */
    public static GamepadState neutral(int slot) {
        return new GamepadState(slot, Set.of(), 0f, 0f, 0f, 0f, 0f, 0f);
    }

    /** @return whether {@code button} is held. */
    public boolean isDown(GamepadButton button) {
        return buttons.contains(button);
    }

    /** @return the value of {@code axis}: -1 to 1 for a stick axis, 0 to 1 for a trigger. */
    public float axis(GamepadAxis axis) {
        return switch (axis) {
            case LEFT_X -> leftX;
            case LEFT_Y -> leftY;
            case RIGHT_X -> rightX;
            case RIGHT_Y -> rightY;
            case LEFT_TRIGGER -> leftTrigger;
            case RIGHT_TRIGGER -> rightTrigger;
        };
    }

    private static float stick(float v) {
        if (Float.isNaN(v)) {
            return 0f;
        }
        return Math.max(-1f, Math.min(1f, v));
    }

    private static float trigger(float v) {
        if (Float.isNaN(v)) {
            return 0f;
        }
        return Math.max(0f, Math.min(1f, v));
    }
}
