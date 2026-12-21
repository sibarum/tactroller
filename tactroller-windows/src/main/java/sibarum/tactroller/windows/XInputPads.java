package sibarum.tactroller.windows;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

import sibarum.tactroller.api.BackendException;
import sibarum.tactroller.api.GamepadButton;
import sibarum.tactroller.api.GamepadState;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * Gamepads through XInput: Xbox pads and the many that present themselves as one, in up to four slots.
 *
 * <p>{@code xinput1_4.dll} ships with every Windows from 8 on; {@code xinput9_1_0.dll} is the fallback older systems
 * have. Both are plain C, polled with {@code XInputGetState}, so there is no thread or callback here.
 *
 * <p><b>An empty slot is probed at most once a second.</b> {@code XInputGetState} on a slot with no pad is not cheap:
 * it goes looking for a device each time, and on some machines that costs a millisecond or more, four times a frame.
 * So a slot that was empty is asked again only after {@link #PROBE_NANOS}, and a pad plugged in is noticed within a
 * second. A connected pad is read every poll.
 *
 * <p><b>An unchanged pad costs no allocation.</b> {@code dwPacketNumber} changes whenever the pad's state does, so
 * while it stands still the previous {@link GamepadState} is handed back, and the list with it.
 *
 * <p>{@link #poll} belongs to the loop/poll thread; {@link #rumble} may be called from any thread.
 */
final class XInputPads {

    static final int SLOTS = 4;
    static final long PROBE_NANOS = 1_000_000_000L;
    private static final int ERROR_SUCCESS = 0;

    // XINPUT_GAMEPAD.wButtons
    private static final int DPAD_UP = 0x0001;
    private static final int DPAD_DOWN = 0x0002;
    private static final int DPAD_LEFT = 0x0004;
    private static final int DPAD_RIGHT = 0x0008;
    private static final int START = 0x0010;
    private static final int BACK = 0x0020;
    private static final int LEFT_THUMB = 0x0040;
    private static final int RIGHT_THUMB = 0x0080;
    private static final int LEFT_SHOULDER = 0x0100;
    private static final int RIGHT_SHOULDER = 0x0200;
    private static final int A = 0x1000;
    private static final int B = 0x2000;
    private static final int X = 0x4000;
    private static final int Y = 0x8000;

    /**
     * XINPUT_STATE { DWORD dwPacketNumber; XINPUT_GAMEPAD { WORD wButtons; BYTE bLeftTrigger; BYTE bRightTrigger;
     * SHORT sThumbLX, sThumbLY, sThumbRX, sThumbRY; } }: 16 bytes.
     */
    private static final long STATE_BYTES = 16;
    /** XINPUT_VIBRATION { WORD wLeftMotorSpeed; WORD wRightMotorSpeed; }: the left motor is the low frequency one. */
    private static final long VIBRATION_BYTES = 4;

    private final MethodHandle getState;
    private final MethodHandle setState;
    private final MemorySegment state;       // loop/poll thread
    private final MemorySegment vibration;   // under this

    private final GamepadState[] pads = new GamepadState[SLOTS];
    private final int[] packets = new int[SLOTS];
    private final long[] probeAfter = new long[SLOTS];
    private final boolean[] rumbling = new boolean[SLOTS];   // under this
    private List<GamepadState> list = List.of();

    private XInputPads(MethodHandle getState, MethodHandle setState, Arena arena) {
        this.getState = getState;
        this.setState = setState;
        this.state = arena.allocate(STATE_BYTES, 4);
        this.vibration = arena.allocate(VIBRATION_BYTES, 2);
    }

    /** XInput bound in {@code arena}, or {@code null} if neither of its libraries is on this system. */
    @SuppressWarnings("restricted")
    static XInputPads bind(Arena arena) {
        SymbolLookup lib = null;
        for (String name : new String[] {"xinput1_4", "xinput9_1_0"}) {
            try {
                lib = SymbolLookup.libraryLookup(name, arena);
                break;
            } catch (IllegalArgumentException absent) {
                // try the next
            }
        }
        if (lib == null) {
            return null;
        }
        Linker linker = Linker.nativeLinker();
        FunctionDescriptor fd = FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS);
        return new XInputPads(
                linker.downcallHandle(lib.findOrThrow("XInputGetState"), fd),
                linker.downcallHandle(lib.findOrThrow("XInputSetState"), fd),
                arena);
    }

    /** Every connected pad, ordered by slot. */
    List<GamepadState> poll(long nowNanos) throws BackendException {
        boolean changed = false;
        for (int slot = 0; slot < SLOTS; slot++) {
            if (pads[slot] == null && nowNanos - probeAfter[slot] < 0) {
                continue;
            }
            int result;
            try {
                result = (int) getState.invokeExact(slot, state);
            } catch (Throwable t) {
                throw new BackendException("XInputGetState failed", t);
            }
            if (result != ERROR_SUCCESS) {
                if (pads[slot] != null) {
                    pads[slot] = null;
                    changed = true;
                }
                probeAfter[slot] = nowNanos + PROBE_NANOS;
                continue;
            }
            int packet = state.get(JAVA_INT, 0);
            if (pads[slot] != null && packet == packets[slot]) {
                continue;
            }
            packets[slot] = packet;
            pads[slot] = decode(slot,
                    Short.toUnsignedInt(state.get(JAVA_SHORT, 4)),
                    Byte.toUnsignedInt(state.get(JAVA_BYTE, 6)),
                    Byte.toUnsignedInt(state.get(JAVA_BYTE, 7)),
                    state.get(JAVA_SHORT, 8), state.get(JAVA_SHORT, 10),
                    state.get(JAVA_SHORT, 12), state.get(JAVA_SHORT, 14));
            changed = true;
        }
        if (changed) {
            List<GamepadState> now = new ArrayList<>(SLOTS);
            for (GamepadState p : pads) {
                if (p != null) {
                    now.add(p);
                }
            }
            list = List.copyOf(now);
        }
        return list;
    }

    /** Set the motors of the pad in {@code slot}; a slot out of range or with no pad is ignored. */
    synchronized void rumble(int slot, float low, float high) throws BackendException {
        if (slot < 0 || slot >= SLOTS) {
            return;
        }
        vibration.set(JAVA_SHORT, 0, (short) Math.round(low * 65535f));
        vibration.set(JAVA_SHORT, 2, (short) Math.round(high * 65535f));
        int result;
        try {
            result = (int) setState.invokeExact(slot, vibration);
        } catch (Throwable t) {
            throw new BackendException("XInputSetState failed", t);
        }
        if (result == ERROR_SUCCESS) {
            rumbling[slot] = low != 0f || high != 0f;
        }
    }

    /** Stop every motor this started. */
    synchronized void stopRumble() {
        for (int slot = 0; slot < SLOTS; slot++) {
            if (rumbling[slot]) {
                try {
                    rumble(slot, 0f, 0f);
                } catch (BackendException ignored) {
                    // the pad went away, and its motors with it
                }
                rumbling[slot] = false;
            }
        }
    }

    /** One XINPUT_GAMEPAD as a {@link GamepadState}: sticks to [-1, 1] with up positive, as XInput has it. */
    static GamepadState decode(int slot, int buttons, int leftTrigger, int rightTrigger,
            short thumbLX, short thumbLY, short thumbRX, short thumbRY) {
        EnumSet<GamepadButton> held = EnumSet.noneOf(GamepadButton.class);
        bit(held, buttons, A, GamepadButton.SOUTH);
        bit(held, buttons, B, GamepadButton.EAST);
        bit(held, buttons, X, GamepadButton.WEST);
        bit(held, buttons, Y, GamepadButton.NORTH);
        bit(held, buttons, LEFT_SHOULDER, GamepadButton.LEFT_BUMPER);
        bit(held, buttons, RIGHT_SHOULDER, GamepadButton.RIGHT_BUMPER);
        bit(held, buttons, BACK, GamepadButton.BACK);
        bit(held, buttons, START, GamepadButton.START);
        bit(held, buttons, LEFT_THUMB, GamepadButton.LEFT_STICK);
        bit(held, buttons, RIGHT_THUMB, GamepadButton.RIGHT_STICK);
        bit(held, buttons, DPAD_UP, GamepadButton.DPAD_UP);
        bit(held, buttons, DPAD_DOWN, GamepadButton.DPAD_DOWN);
        bit(held, buttons, DPAD_LEFT, GamepadButton.DPAD_LEFT);
        bit(held, buttons, DPAD_RIGHT, GamepadButton.DPAD_RIGHT);
        return new GamepadState(slot, held, thumb(thumbLX), thumb(thumbLY), thumb(thumbRX), thumb(thumbRY),
                leftTrigger / 255f, rightTrigger / 255f);
    }

    private static void bit(EnumSet<GamepadButton> held, int buttons, int mask, GamepadButton b) {
        if ((buttons & mask) != 0) {
            held.add(b);
        }
    }

    /** A thumb axis, -32768 to 32767, to [-1, 1] with both ends reaching full tilt. */
    private static float thumb(short v) {
        return v < 0 ? v / 32768f : v / 32767f;
    }
}
