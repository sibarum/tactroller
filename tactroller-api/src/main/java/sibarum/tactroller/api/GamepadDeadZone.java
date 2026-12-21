package sibarum.tactroller.api;

/**
 * How far a stick or trigger must move before it reads as moved. A stick at rest does not sit at exactly 0: it rests
 * a few percent off centre, differently on every pad and more as the pad wears, and without a dead zone a character
 * creeps along with nobody touching it.
 *
 * <p>The sticks' zone is <b>radial</b>: a stick reads 0 until its distance from centre passes the zone, and from there
 * the distance is rescaled so the edge of the zone reads 0 and full tilt reads 1, its direction kept. So a stick
 * eased off centre starts from 0 rather than jumping to the zone's edge, and a diagonal is not snapped to an axis, as a
 * per-axis zone would. Its length is clamped to 1, so a pad whose stick gate is square reads no faster on a diagonal.
 * A trigger reads 0 up to its threshold, rescaled to 0 to 1 above it.
 *
 * @param leftStick  the left stick's zone, as a fraction of full tilt, in [0, 1)
 * @param rightStick the right stick's zone, in [0, 1)
 * @param trigger    both triggers' threshold, in [0, 1)
 */
public record GamepadDeadZone(float leftStick, float rightStick, float trigger) {

    /** Microsoft's recommended XInput values: 7849 and 8689 of 32767 for the sticks, 30 of 255 for the triggers. */
    public static final GamepadDeadZone DEFAULT = new GamepadDeadZone(7849f / 32767f, 8689f / 32767f, 30f / 255f);

    /** No dead zone: values exactly as the pad reports them. */
    public static final GamepadDeadZone NONE = new GamepadDeadZone(0f, 0f, 0f);

    public GamepadDeadZone {
        check("leftStick", leftStick);
        check("rightStick", rightStick);
        check("trigger", trigger);
    }

    /** {@code raw} with this dead zone applied; {@code raw} itself when this is {@link #NONE}. */
    public GamepadState apply(GamepadState raw) {
        if (leftStick == 0f && rightStick == 0f && trigger == 0f) {
            return raw;
        }
        float[] l = radial(raw.leftX(), raw.leftY(), leftStick);
        float[] r = radial(raw.rightX(), raw.rightY(), rightStick);
        return new GamepadState(raw.slot(), raw.buttons(), l[0], l[1], r[0], r[1],
                linear(raw.leftTrigger(), trigger), linear(raw.rightTrigger(), trigger));
    }

    private static float[] radial(float x, float y, float zone) {
        double length = Math.hypot(x, y);
        if (length <= zone) {
            return new float[] {0f, 0f};
        }
        double scaled = Math.min(1.0, (length - zone) / (1.0 - zone));
        double k = scaled / length;
        return new float[] {(float) (x * k), (float) (y * k)};
    }

    private static float linear(float v, float threshold) {
        return v <= threshold ? 0f : (v - threshold) / (1f - threshold);
    }

    private static void check(String name, float v) {
        if (!(v >= 0f && v < 1f)) {
            throw new IllegalArgumentException(name + " must be in [0, 1): " + v);
        }
    }
}
