package sibarum.tactroller.api;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Service-provider interface implemented once per target OS. A backend is the thin, stateful
 * bridge between the platform's native input APIs (bound via Panama in the platform modules)
 * and Tactroller's OS-agnostic types.
 *
 * <p>Implementations are discovered at runtime through {@link java.util.ServiceLoader}; each
 * platform module ships a {@code META-INF/services/sibarum.tactroller.api.InputBackend} entry.
 * Exactly one backend is expected to be present on the classpath, selected at build time by the
 * OS-activated Maven profile that pulled in the matching platform module.
 *
 * <p>Backends are polling-based: {@link #pollPointer()} and {@link #isKeyDown(Key)} read the
 * current hardware state on demand rather than delivering an event stream. This keeps the SPI
 * trivial to bind natively and friendly to GraalVM native-image, where callback registration
 * across the FFM boundary is more involved.
 *
 * <p>Instances are not required to be thread-safe; callers should confine a backend to a single
 * polling thread unless the implementation documents otherwise.
 */
public interface InputBackend extends AutoCloseable {

    /**
     * A short, stable identifier for this backend, e.g. {@code "windows-user32"}. Useful for
     * logging and diagnostics; not parsed by the framework.
     */
    String name();

    /**
     * Acquire any native resources (open library handles, event nodes, sources). Called once by
     * {@link Tactroller} before the first poll. Implementations must tolerate being initialised
     * exactly once.
     *
     * @throws BackendException if the platform's input subsystem could not be reached
     */
    void initialize() throws BackendException;

    /**
     * @return a fresh snapshot of the pointer's position and pressed buttons.
     * @throws BackendException if the native query failed
     */
    PointerState pollPointer() throws BackendException;

    /**
     * @param key the logical key to test
     * @return {@code true} if the key is currently held down.
     * @throws BackendException if the native query failed
     */
    boolean isKeyDown(Key key) throws BackendException;

    /**
     * Test a single mouse button without allocating. The default reads {@link #pollPointer()} (which
     * allocates a {@link PointerState}); backends should override with a direct native query to keep
     * per-frame polling allocation-free.
     */
    default boolean isButtonDown(MouseButton button) throws BackendException {
        return pollPointer().isPressed(button);
    }

    /**
     * Snapshot every key currently held down in a single query. The default polls each key via
     * {@link #isKeyDown(Key)}; backends whose native API can report the whole keyboard at once
     * (e.g. X11's {@code XQueryKeymap}) should override this for efficiency and to keep every key
     * in the snapshot consistent to the same instant.
     *
     * <p>Used by the shared event loop to derive {@code KeyPressed}/{@code KeyReleased} events, together with
     * {@link #drainEdges()}, so the semantics of this method are identical across platforms by construction.
     *
     * @return the set of pressed keys; never {@code null}
     * @throws BackendException if the native query failed
     */
    default Set<Key> pollKeys() throws BackendException {
        EnumSet<Key> down = EnumSet.noneOf(Key.class);
        for (Key key : Key.values()) {
            if (isKeyDown(key)) {
                down.add(key);
            }
        }
        return down;
    }

    // ---- Window attachment, focus and coordinate conversion --------------
    //
    // Default implementations make these features opt-in: a backend that has not implemented window
    // integration behaves as a windowless, always-focused, screen-space device. The Windows backend
    // overrides them; macOS/Linux inherit the defaults until implemented.

    /**
     * Bind to a host-created window for focus gating and client-relative coordinates.
     *
     * @throws BackendException if the window kind is not supported by this backend
     * @throws UnsupportedOperationException if this backend has no window integration
     */
    default void attach(NativeWindow window) throws BackendException {
        throw new UnsupportedOperationException(name() + " does not support window attachment yet");
    }

    /**
     * The {@link NativeWindow} a raw OS window handle is on this backend's platform: an {@code HWND} on Windows, an
     * X11 {@code Window} on Linux. What lets a host that holds only a handle attach it without knowing which OS it
     * is on, which is the backend's knowledge, not the host's.
     *
     * @throws UnsupportedOperationException if this backend has no window integration
     */
    default NativeWindow window(long osHandle) {
        throw new UnsupportedOperationException(name() + " does not support window attachment yet");
    }

    /** Release a previously attached window. No-op if none attached. */
    default void detach() {
        // no-op by default
    }

    /** @return whether a window is currently attached. */
    default boolean isWindowAttached() {
        return false;
    }

    /**
     * @return whether the attached window currently holds input focus. Windowless backends report
     *         {@code true} (nothing to gate against).
     *
     * <p><b>Routing scope:</b> this is the gate for <em>focal</em> channels — keys and typed characters,
     * which carry no position and so belong to whichever window has focus. See the channel-scope table in
     * the module README.
     */
    default boolean isFocused() {
        return true;
    }

    /**
     * @return whether this window is the pointer's <b>target</b>: the cursor lies within its client area
     *         <em>and</em> no window covers it there. Windowless backends report {@code true} (nothing to
     *         gate against).
     *
     * <p><b>Routing scope:</b> this is the gate for <em>positional</em> channels — wheel and pointer
     * events, which belong to the window under the cursor rather than the focused one. Several OS input
     * channels are process-wide, so a multi-window process receives every window's share of them on every
     * backend; without this gate a wheel notch scrolls two windows at once.
     *
     * <p><b>Occlusion is the backend's question, not a consumer's.</b> At most one window is the pointer's
     * target at any moment, and what decides it is the OS's stacking order — which nothing above this layer
     * can see: a GUI hit-tests its <em>own</em> tree, and no amount of hit-testing there reveals that
     * another window is drawn over it. A gate that only asks "is the cursor inside my rectangle?" therefore
     * opens on every window of an overlapping stack, and one wheel notch scrolls all of them. A backend
     * with a window attached must answer the whole question.
     */
    default boolean isPointerTarget() {
        return true;
    }

    /**
     * The whole positional answer, of which {@link #isPointerTarget()} is the press half: whether the pointer is over
     * another window, over this window's content, or over a part of this window the window manager owns (a resize band
     * or a drawn resize grip), where the window still sees the pointer move but a press is not its.
     *
     * <p>{@link Tactroller#snapshot()} asks this once a frame. The default reads {@link #isPointerTarget()}, so a backend
     * that cannot tell the window manager's parts apart reports content wherever it reports the pointer; a backend that
     * can overrides this, and answers {@code isPointerTarget()} as {@code pointerTarget().presses()}.
     */
    default PointerTarget pointerTarget() {
        return PointerTarget.of(isPointerTarget());
    }

    /**
     * Convert a screen-space point to the attached window's client area (OS logical pixels).
     *
     * @return the converted point as {@code [clientX, clientY]}; identity if no window is attached
     */
    default int[] toClient(int screenX, int screenY) {
        return new int[] {screenX, screenY};
    }

    /**
     * Convert a point in the attached window's client area (OS logical pixels) to screen space — the inverse of
     * {@link #toClient}.
     *
     * @return the converted point as {@code [screenX, screenY]}; identity if no window is attached
     */
    default int[] toScreen(int clientX, int clientY) {
        return new int[] {clientX, clientY};
    }

    // ---- Moving the pointer ------------------------------------------------

    /** @return whether this backend can put the cursor somewhere. */
    default boolean supportsPointerWarp() {
        return false;
    }

    /**
     * Put the cursor at a screen point, as if the user had moved it there.
     *
     * <p>For an application that is carrying the pointer along with something it is animating — a card flying back
     * to where it was picked up, with the hand still on it — and that moves it a step per frame, so the eye follows
     * one continuous motion. One call is one jump; it is the caller's job not to make one the user can see.
     *
     * @throws UnsupportedOperationException if {@link #supportsPointerWarp()} is false
     */
    default void warpPointer(int screenX, int screenY) throws BackendException {
        throw new UnsupportedOperationException(name() + " cannot move the pointer");
    }

    /**
     * @return the attached window's content scale (DPI / 96 on Windows): 1.0 at 100%, 1.5 at 150%.
     *         Used to convert {@code CLIENT} logical pixels to {@code FRAMEBUFFER} physical pixels.
     *         Returns 1.0 when no window is attached or the backend cannot query DPI.
     */
    default double contentScale() {
        return 1.0;
    }

    // ---- Pointer lock (relative motion / mouselook) ----------------------

    /** @return whether this backend can capture the pointer for relative motion. */
    default boolean supportsPointerLock() {
        return false;
    }

    /**
     * Capture the pointer in the given mode and hide the cursor. Idempotent; changing mode while
     * locked is allowed.
     *
     * @throws UnsupportedOperationException if {@link #supportsPointerLock()} is false
     */
    default void setPointerLock(PointerLockMode mode) throws BackendException {
        throw new UnsupportedOperationException(name() + " does not support pointer lock");
    }

    /**
     * Release the pointer and restore the cursor, to where it was when the lock was taken. No-op if not locked.
     *
     * <p>Restoring the position is part of the contract and not a nicety: a lock that lasts one gesture must be
     * invisible either side of it.
     */
    default void clearPointerLock() {
        // no-op by default
    }

    /** @return whether the pointer is currently locked. */
    default boolean isPointerLocked() {
        return false;
    }

    /**
     * Drain accumulated relative pointer motion since the last call, resetting the accumulator.
     * Meaningful while locked; returns {@link PointerDelta#ZERO} otherwise.
     */
    default PointerDelta drainPointerDelta() {
        return PointerDelta.ZERO;
    }

    // ---- Scroll ----------------------------------------------------------

    /**
     * Drain accumulated scroll-wheel motion since the last call, resetting the accumulator. A
     * backend that is not an event source (no wheel plumbing) always returns
     * {@link ScrollDelta#ZERO}.
     */
    default ScrollDelta drainScroll() {
        return ScrollDelta.ZERO;
    }

    // ---- Typed characters -------------------------------------------------

    /** Shared empty result so the common "nothing typed" path allocates nothing. */
    int[] NO_CHARS = new int[0];

    /**
     * Drain the Unicode code points typed since the last call, resetting the accumulator. These are
     * layout-/dead-key-resolved characters (from the platform's text path, e.g. Win32 {@code WM_CHAR}
     * or {@code ToUnicodeEx}), <b>not</b> key codes — see {@link InputEvent.CharTyped}. Order-preserving.
     *
     * <p>Like {@link #drainScroll()} this is an accumulator filled on the backend's native pump thread
     * and drained (via an atomic/locked swap) by the loop/poll thread, so it is safe to drain from a
     * different thread than the one filling it. A backend without a text path returns {@link #NO_CHARS}.
     */
    default int[] drainChars() {
        return NO_CHARS;
    }

    /**
     * Keep the positions the pointer passes through between two polls, for {@link #drainPointerPath()}. Off by
     * default: most consumers want where the pointer is once a frame, and history costs a system call a poll. Any
     * thread. A backend that cannot keep history ignores it.
     */
    default void pointerHistory(boolean on) {
    }

    /**
     * The positions the pointer passed through since the last call, in screen pixels, oldest first, ending before
     * the position the next {@link #pollPointer()} reports. Empty with history off, on the first call after it is
     * switched on (which only sets where history starts), and from a backend that keeps none. Loop/poll thread; call
     * it just before {@link #pollPointer()}.
     */
    default List<PointerSample> drainPointerPath() {
        return List.of();
    }

    /** The most typed UTF-16 units a backend keeps between drains: some minutes of fast typing. */
    int CHAR_BUFFER_LIMIT = 4096;

    /**
     * How many typed UTF-16 units this backend has dropped since it was made, because more than
     * {@link #CHAR_BUFFER_LIMIT} were waiting between two drains. Nothing obliges anyone to drain, and the text path
     * hears the whole desktop, so a backend nobody reads text from would otherwise hold every keystroke typed anywhere
     * for as long as it lives. The oldest go first. A count above zero on a backend that <em>is</em> drained means its
     * loop stopped through some minutes of typing, and is worth reporting loudly. Defaults to 0.
     */
    default long charsDropped() {
        return 0L;
    }

    // ---- Key and button edges ----------------------------------------------

    /**
     * Drain the key and button presses and releases seen since the last call, in the order they happened, resetting
     * the queue. Button positions are screen pixels, taken when the edge happened.
     *
     * <p>Polling sees state, and a press and release that both fall between two polls leave none, so without this a
     * click quicker than a frame is lost. The queue is not the authority on state, though: {@link #pollPointer()}
     * and {@link #pollKeys()} still are, and the caller settles the two, dropping a queued edge the poll already
     * accounted for and adding one the queue has not delivered yet. So a backend may queue an edge late, or miss
     * one, without leaving anything stuck.
     *
     * <p>Like {@link #drainChars()} this is filled on the backend's native pump thread and drained by the loop/poll
     * thread. A backend that is not an event source for keys and buttons returns an empty list, and its edges are
     * the difference between two polls.
     */
    default List<InputEdge> drainEdges() {
        return List.of();
    }

    // ---- Touchpad contacts ------------------------------------------------

    /**
     * @return whether this backend reads raw touchpad contacts. {@code true} means the plumbing exists, not that a
     *         touchpad is connected: without one {@link #pollTouchpad()} simply stays empty.
     */
    default boolean supportsTouchpad() {
        return false;
    }

    /**
     * The fingers on the touchpad now — state, not an accumulator, so reading it consumes nothing and two readers
     * see the same thing. Empty when the surface is clear, no touchpad is connected, or the backend has no touchpad
     * plumbing.
     *
     * <p>A touchpad is not a per-window device: the backend reports every contact whatever window the pointer is
     * over, and routing (the contacts belong to the pointer's target, held by the gesture until the surface clears)
     * happens at publish time, like the wheel's. Backends must make this safe to call from the loop/poll thread
     * while the native side updates it, typically by publishing an immutable list through a volatile field.
     *
     * <p>The OS keeps turning touchpad input into pointer motion, scrolling and system gestures as before; reading
     * contacts observes them without taking them over.
     */
    default List<TouchpadContact> pollTouchpad() {
        return List.of();
    }

    // ---- Gamepads ---------------------------------------------------------

    /**
     * @return whether this backend reads gamepads. {@code true} means the plumbing exists, not that a pad is
     *         connected: without one {@link #pollGamepads()} simply stays empty.
     */
    default boolean supportsGamepads() {
        return false;
    }

    /**
     * Every connected gamepad as it is now, ordered by slot: state, not an accumulator, so two readers see the same
     * thing. Raw, as the device reports it, with no dead zone: {@link Tactroller} applies that, so it is the same on
     * every backend. Empty when no pad is connected or the backend has no gamepad plumbing.
     *
     * <p>Like keys, a gamepad is not a per-window device: the backend reports it whatever window has focus, and the
     * focal gate is applied above it. Loop/poll thread. Backends should return the same instances while nothing has
     * changed, so an idle pad costs no allocation.
     */
    default List<GamepadState> pollGamepads() throws BackendException {
        return List.of();
    }

    /** @return whether this backend can drive gamepad vibration motors. */
    default boolean supportsRumble() {
        return false;
    }

    /**
     * Set the vibration motors of the pad in {@code slot}, each from 0 (off) to 1 (full), until set again. The low
     * frequency motor is the heavy one, usually in the left grip; the high frequency one the light one, in the right.
     * A slot with no pad connected is ignored. Any thread.
     *
     * <p>A backend must stop every motor it started when it is {@linkplain #close() closed}: a pad left vibrating
     * after its application has gone is the one thing a person cannot fix from the application.
     *
     * @throws UnsupportedOperationException if {@link #supportsRumble()} is false
     */
    default void rumble(int slot, float lowFrequency, float highFrequency) throws BackendException {
        throw new UnsupportedOperationException(name() + " cannot drive gamepad vibration");
    }

    /** Release native resources. Idempotent. */
    @Override
    void close();
}
