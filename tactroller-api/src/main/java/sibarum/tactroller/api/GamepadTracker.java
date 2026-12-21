package sibarum.tactroller.api;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Turns successive gamepad samples into gamepad events, under a focus gate, without ever leaving a listener believing
 * a button is held or a stick is tilted when it is not. The one place this is decided, so the event loop and the
 * Atchung bridge deliver the same stream.
 *
 * <p>Gamepads are polled, so an edge is the difference between two samples: a press and release that both fall between
 * two samples are lost, as they are for every polled pad API. The rules, per pad:
 *
 * <ul>
 *   <li><b>Connection</b> is reported whatever the gate: {@link InputEvent.GamepadConnected} the first time a pad is
 *       seen (on the first update, for every pad already there), {@link InputEvent.GamepadDisconnected} when it goes.
 *       Before the disconnect, everything of the pad a listener believes is held or tilted is released
 *       ({@link Release#UNWOUND}) or returned to 0.</li>
 *   <li><b>A press</b> is delivered only for a button that went down while the gate was open: down now, up in the
 *       previous sample. A button held since before the first update, or since before focus came back, stays withheld
 *       until it comes up and goes down again, so a press aimed at another window never fires here. A pad that
 *       connects later has no previous sample, so what it holds as it connects is pressed.</li>
 *   <li><b>A release</b> is delivered only for a button whose press was: {@link Release#LIFTED} when it comes up,
 *       {@link Release#UNWOUND} when the gate closes while it is held.</li>
 *   <li><b>Axes</b> are state: delivered whenever the value a listener holds differs from the pad's, the pad's being
 *       0 while the gate is closed. So focus leaving returns every axis to rest, and focus coming back reports each
 *       where it is.</li>
 * </ul>
 *
 * <p>Not thread-safe: one thread feeds it.
 */
public final class GamepadTracker {

    private static final GamepadButton[] BUTTONS = GamepadButton.values();
    private static final GamepadAxis[] AXES = GamepadAxis.values();

    private final Map<Integer, Pad> pads = new TreeMap<>();
    private boolean primed;

    /** What the listeners have been told about one pad, and its previous sample. */
    private static final class Pad {
        GamepadState previous;   // null for a pad connected after the first update: everything it holds is new
        final EnumSet<GamepadButton> told = EnumSet.noneOf(GamepadButton.class);
        final float[] axes = new float[AXES.length];
    }

    /**
     * Take one sample and hand {@code out} the events it makes, in order: per pad by slot, connection, then buttons,
     * then axes; pads that went away last.
     *
     * @param now   every connected pad, dead zone already applied
     * @param gated whether the focus gate is closed: no presses, releases unwound, axes at 0
     * @param ts    the events' timestamp
     */
    public void update(List<GamepadState> now, boolean gated, long ts, Consumer<? super InputEvent> out) {
        List<Integer> seen = new ArrayList<>(now.size());
        for (GamepadState s : now) {
            int slot = s.slot();
            seen.add(slot);
            Pad p = pads.get(slot);
            if (p == null) {
                p = new Pad();
                p.previous = primed ? null : s;
                pads.put(slot, p);
                out.accept(new InputEvent.GamepadConnected(slot, ts));
            }
            for (GamepadButton b : BUTTONS) {
                boolean down = s.isDown(b);
                boolean told = p.told.contains(b);
                if (gated) {
                    if (told) {
                        p.told.remove(b);
                        out.accept(new InputEvent.GamepadButtonReleased(slot, b, Release.UNWOUND, ts));
                    }
                } else if (down && !told && (p.previous == null || !p.previous.isDown(b))) {
                    p.told.add(b);
                    out.accept(new InputEvent.GamepadButtonPressed(slot, b, ts));
                } else if (!down && told) {
                    p.told.remove(b);
                    out.accept(new InputEvent.GamepadButtonReleased(slot, b, Release.LIFTED, ts));
                }
            }
            for (GamepadAxis a : AXES) {
                float value = gated ? 0f : s.axis(a);
                if (Float.compare(value, p.axes[a.ordinal()]) != 0) {
                    p.axes[a.ordinal()] = value;
                    out.accept(new InputEvent.GamepadAxisMoved(slot, a, value, ts));
                }
            }
            p.previous = s;
        }
        for (Iterator<Map.Entry<Integer, Pad>> it = pads.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, Pad> e = it.next();
            int slot = e.getKey();
            if (seen.contains(slot)) {
                continue;
            }
            Pad p = e.getValue();
            for (GamepadButton b : p.told) {
                out.accept(new InputEvent.GamepadButtonReleased(slot, b, Release.UNWOUND, ts));
            }
            for (GamepadAxis a : AXES) {
                if (p.axes[a.ordinal()] != 0f) {
                    out.accept(new InputEvent.GamepadAxisMoved(slot, a, 0f, ts));
                }
            }
            out.accept(new InputEvent.GamepadDisconnected(slot, ts));
            it.remove();
        }
        primed = true;
    }
}
