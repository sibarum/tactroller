package sibarum.tactroller.api;

import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.ServiceLoader;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import sibarum.probe.Lane;
import sibarum.probe.Probe;
import sibarum.probe.Zone;

/**
 * The middleware entry point. Resolves the single platform {@link InputBackend} on the classpath,
 * initialises it, and exposes an OS-agnostic API for one-shot polling and continuous event
 * listening, plus pointer-lock (mouselook), scroll, window attachment, focus gating and
 * client-relative coordinates.
 *
 * <h2>Polling (immediate-mode)</h2>
 * <pre>{@code
 * try (Tactroller t = Tactroller.open()) {
 *     t.lockPointer(PointerLockMode.RAW);
 *     while (running) {                       // once per frame
 *         PointerDelta look = t.pollPointerDelta();
 *         ScrollDelta zoom  = t.pollScroll();
 *         boolean fwd = t.isKeyDown(Key.W);
 *     }
 * }
 * }</pre>
 *
 * <h2>Events (retained-mode)</h2>
 * <pre>{@code
 * try (Tactroller t = Tactroller.open()) {
 *     t.attach(NativeWindow.ofHwnd(hwnd));
 *     t.setCoordinateSpace(CoordinateSpace.CLIENT);
 *     InputSink sink = new InputSink() { ... };  // override the kinds you handle
 *     t.addListener(e -> e.emitTo(sink));
 *     t.start();
 * }
 * }</pre>
 *
 * <p>The event loop lives entirely in this API module: it samples the backend (absolute pointer,
 * keys) and drains its accumulators (scroll, relative motion, queued key and button edges), then
 * settles the queued edges against the sampled state ({@link EdgeLedger}) and emits
 * {@link InputEvent}s. That derivation is the same code on every OS, so the event stream is
 * identical regardless of the native backend underneath.
 *
 * <p><b>Draining:</b> {@link #pollPointerDelta()}/{@link #pollScroll()}/{@link #snapshot()} and the
 * running event loop all consume the backend's relative-motion and scroll accumulators. Use one or
 * the other for a given signal; mixing them splits the stream between consumers.
 *
 * <h2>Thread-affinity contract</h2>
 * <ul>
 *   <li>The backend owns any native event source (on Windows, a message-only RawInput window on its
 *       own pump thread); it does <b>not</b> require the embedding application's window or its event
 *       pump to be running, and it registers RawInput against its own window, not the app's HWND.</li>
 *   <li>Relative-motion and scroll accumulators are updated on that pump thread and drained via
 *       atomic swaps, so it is safe to drain them from a different thread than the one filling them.</li>
 *   <li><b>Recommended for an engine with its own render loop (e.g. a first-person view):</b> do not
 *       call {@link #start()}. Instead call {@link #snapshot()} (or the {@code poll*} methods) once
 *       per frame on the render thread. This keeps produce-and-consume on one thread and gives edges
 *       for free.</li>
 *   <li>{@link #start()} spins a separate daemon that samples at a fixed rate — use it for
 *       retained-mode/event-driven consumers, not alongside per-frame polling of the same signals.</li>
 * </ul>
 */
public final class Tactroller implements AutoCloseable {

    /** Default event-loop sampling rate, in samples per second. */
    public static final int DEFAULT_POLL_HZ = 125;

    private final InputBackend backend;
    private final CopyOnWriteArrayList<InputListener> listeners = new CopyOnWriteArrayList<>();

    private volatile Consumer<Throwable> errorHandler =
            t -> System.getLogger(Tactroller.class.getName())
                    .log(System.Logger.Level.WARNING, "Tactroller event loop error", t);

    // Non-null while a loop thread exists; cleared only once that thread is confirmed dead, so a
    // timed-out stop() never lets start() spawn a second concurrent loop or close() free native
    // resources underneath a still-running loop.
    private volatile Thread loopThread;
    private volatile boolean stopRequested;
    private volatile boolean closed;
    private volatile CoordinateSpace coordinateSpace = CoordinateSpace.SCREEN;
    private volatile boolean focusGated = true;
    private volatile boolean pointerHistory;

    // Baseline for the unlocked pollPointerDelta() path (independent of the event loop).
    private boolean pollDeltaPrimed;
    private int pollDeltaX;
    private int pollDeltaY;

    // Baseline for snapshot() edges and motion (render-thread polling path).
    private final EdgeLedger snapEdges = new EdgeLedger();
    private boolean snapPrimed;
    private int snapPrevX;
    private int snapPrevY;
    private List<GamepadState> snapPads = List.of();

    private volatile GamepadDeadZone gamepadDeadZone = GamepadDeadZone.DEFAULT;
    // The last raw pads and what the dead zone made of them, so a pad that has not changed costs no allocation: the
    // backend hands back the same instances while nothing changes. Under zoneLock, since a poll may race the loop.
    private final Object zoneLock = new Object();
    private List<GamepadState> zoneRaw = List.of();
    private List<GamepadState> zoneOut = List.of();
    private GamepadDeadZone zoneUsed = GamepadDeadZone.DEFAULT;

    private Tactroller(InputBackend backend) {
        this.backend = backend;
    }

    /** Over a backend already initialised: for this package's tests, which bring their own. */
    static Tactroller over(InputBackend backend) {
        return new Tactroller(backend);
    }

    /**
     * Discover, instantiate and initialise the platform backend.
     *
     * @throws BackendException if no backend is present, more than one is present, or
     *                          initialisation fails
     */
    public static Tactroller open() throws BackendException {
        InputBackend resolved = null;
        for (InputBackend candidate : ServiceLoader.load(InputBackend.class)) {
            if (resolved != null) {
                throw new BackendException(
                        "Multiple InputBackend providers on the classpath: '" + resolved.name()
                                + "' and '" + candidate.name() + "'. Exactly one platform module is expected.");
            }
            resolved = candidate;
        }
        if (resolved == null) {
            throw new BackendException(
                    "No InputBackend provider found on the classpath. Add the platform module for this OS "
                            + "(tactroller-windows / -macos / -linux); a plain `mvn package` selects it automatically.");
        }
        resolved.initialize();
        return new Tactroller(resolved);
    }

    /** @return the identifier of the resolved backend, e.g. {@code "windows-user32"}. */
    public String backendName() {
        return backend.name();
    }

    // ---- One-shot polling -------------------------------------------------

    /** @return the current pointer position (in the configured {@link CoordinateSpace}) and buttons. */
    public PointerState pointer() throws BackendException {
        return inSpace(backend.pollPointer());
    }

    /** @return the current pointer position in screen space, ignoring the configured space. */
    public PointerState screenPointer() throws BackendException {
        return backend.pollPointer();
    }

    /** @return whether {@code key} is currently held down. */
    public boolean isKeyDown(Key key) throws BackendException {
        return backend.isKeyDown(key);
    }

    /** @return whether {@code button} is currently held down (allocation-free on supporting backends). */
    public boolean isButtonDown(MouseButton button) throws BackendException {
        return backend.isButtonDown(button);
    }

    /** @return the currently active keyboard modifiers. */
    public Set<Modifier> modifiers() throws BackendException {
        return Modifier.from(backend.pollKeys());
    }

    /** {@link InputBackend#charsDropped()}: typed units the backend dropped because nobody drained them in time. */
    public long charsDropped() {
        return backend.charsDropped();
    }

    /** @return the attached window's content scale (1.0 at 100% DPI, 1.5 at 150%); 1.0 if detached. */
    public double contentScale() {
        return backend.contentScale();
    }

    /**
     * Drain relative pointer motion since the last call. While the pointer is locked this is the
     * backend's captured device/recenter delta; while unlocked it is the change in absolute
     * position between successive calls (0 on the first call).
     */
    public PointerDelta pollPointerDelta() throws BackendException {
        if (backend.isPointerLocked()) {
            return backend.drainPointerDelta();
        }
        PointerState p = backend.pollPointer();
        if (!pollDeltaPrimed) {
            pollDeltaPrimed = true;
            pollDeltaX = p.x();
            pollDeltaY = p.y();
            return PointerDelta.ZERO;
        }
        PointerDelta d = new PointerDelta(p.x() - pollDeltaX, p.y() - pollDeltaY);
        pollDeltaX = p.x();
        pollDeltaY = p.y();
        return d;
    }

    /** Drain scroll-wheel motion since the last call. */
    public ScrollDelta pollScroll() {
        return backend.drainScroll();
    }

    /** @return whether the backend reads raw touchpad contacts (which does not mean a touchpad is connected). */
    public boolean supportsTouchpad() {
        return backend.supportsTouchpad();
    }

    /**
     * @return the fingers on the touchpad now; empty when the surface is clear or there is no touchpad. State, not
     *         a drain, so it can be read alongside {@link #snapshot()} or the event loop without stealing anything.
     */
    public List<TouchpadContact> pollTouchpad() {
        return backend.pollTouchpad();
    }

    // ---- Gamepads ---------------------------------------------------------

    /** @return whether the backend reads gamepads (which does not mean one is connected). */
    public boolean supportsGamepads() {
        return backend.supportsGamepads();
    }

    /**
     * @return every connected gamepad now, ordered by slot, with the {@linkplain #setGamepadDeadZone dead zone}
     *         applied. State, not a drain, so it can be read alongside {@link #snapshot()} or the event loop without
     *         stealing anything. Reported whatever the focus, like {@link #isKeyDown(Key)}.
     */
    public List<GamepadState> pollGamepads() throws BackendException {
        return zonedGamepads();
    }

    /** @return the pad in {@code slot} now, dead zone applied, or empty if none is connected there. */
    public java.util.Optional<GamepadState> gamepad(int slot) throws BackendException {
        for (GamepadState s : zonedGamepads()) {
            if (s.slot() == slot) {
                return java.util.Optional.of(s);
            }
        }
        return java.util.Optional.empty();
    }

    /**
     * Set the dead zone applied to every gamepad's sticks and triggers, in polls, snapshots and events alike.
     * {@link GamepadDeadZone#DEFAULT} until changed; {@link GamepadDeadZone#NONE} for raw values. Any thread.
     */
    public void setGamepadDeadZone(GamepadDeadZone deadZone) {
        this.gamepadDeadZone = Objects.requireNonNull(deadZone, "deadZone");
    }

    public GamepadDeadZone gamepadDeadZone() {
        return gamepadDeadZone;
    }

    /** @return whether the backend can drive gamepad vibration. */
    public boolean supportsRumble() {
        return backend.supportsRumble();
    }

    /**
     * Run the vibration motors of the pad in {@code slot}, each from 0 (off) to 1 (full), until set again: the low
     * frequency motor is the heavy one, the high frequency one the light one. {@code rumble(slot, 0, 0)} stops it. A
     * slot with no pad is ignored. Any thread.
     *
     * <p>The motors keep running until told otherwise, focus leaving included: an application that rumbles for an
     * explosion stops it itself. Closing this {@code Tactroller} stops every motor it started.
     *
     * @throws IllegalArgumentException      if a strength is outside [0, 1]
     * @throws UnsupportedOperationException if {@link #supportsRumble()} is false
     */
    public void rumble(int slot, double lowFrequency, double highFrequency) throws BackendException {
        if (!(lowFrequency >= 0 && lowFrequency <= 1) || !(highFrequency >= 0 && highFrequency <= 1)) {
            throw new IllegalArgumentException(
                    "rumble strengths must be in [0, 1]: " + lowFrequency + ", " + highFrequency);
        }
        backend.rumble(slot, (float) lowFrequency, (float) highFrequency);
    }

    /** The backend's pads with the dead zone applied, reusing what it made of any pad that has not changed. */
    private List<GamepadState> zonedGamepads() throws BackendException {
        List<GamepadState> raw = backend.pollGamepads();
        GamepadDeadZone dz = gamepadDeadZone;
        synchronized (zoneLock) {
            if (raw == zoneRaw && dz == zoneUsed) {
                return zoneOut;
            }
            List<GamepadState> out;
            if (raw.isEmpty()) {
                out = List.of();
            } else {
                GamepadState[] zoned = new GamepadState[raw.size()];
                boolean sameShape = dz == zoneUsed && raw.size() == zoneRaw.size();
                for (int i = 0; i < zoned.length; i++) {
                    GamepadState s = raw.get(i);
                    zoned[i] = sameShape && zoneRaw.get(i) == s ? zoneOut.get(i) : dz.apply(s);
                }
                out = List.of(zoned);
            }
            zoneRaw = raw;
            zoneOut = out;
            zoneUsed = dz;
            return out;
        }
    }

    /**
     * Capture an immutable {@link InputFrame} for this frame: held keys/buttons/modifiers, the
     * pressed/released edges since the previous snapshot, relative motion, scroll, focus and pointer
     * position (in the configured {@link CoordinateSpace}).
     *
     * <p>This is the render-thread polling path: call it once per frame from a single thread. It
     * drains the relative-motion and scroll accumulators, so — as with {@link #pollPointerDelta()}
     * / {@link #pollScroll()} — do not also run the event loop for the same signals. The first
     * snapshot reports no edges (it establishes the baseline).
     */
    public synchronized InputFrame snapshot() throws BackendException {
        // The whole per-frame OS poll, in one span. Every backend call below is a native downcall, and on a
        // bad day one of them is the frame: a raw-input hub that has fallen behind, a keyboard state query
        // that blocks. Timed here rather than per call because the frame loop pays for the sum, and because
        // eight nested spans on a path that runs sixty times a second is a report nobody reads.
        try (Zone z = Probe.zone(Lane.INPUT, "snapshot")) {
            return takeSnapshot();
        }
    }

    /** The body of {@link #snapshot()}, split out so the probe span wraps all of it. */
    private InputFrame takeSnapshot() throws BackendException {
        boolean focused = backend.isFocused();
        PointerTarget target = backend.pointerTarget();
        ScrollDelta scroll = backend.drainScroll();
        int[] chars = backend.drainChars();
        // Drained before the poll, so every queued edge happened before the state read below: the poll can be
        // ahead of the queue (EdgeLedger settles that), never behind it, which would read as a click that never was.
        List<InputEdge> queued = backend.drainEdges();
        // The path too, so every point in it came before the position read below.
        CoordinateSpace space = coordinateSpace;
        List<PointerSample> path = pointerPath(space);
        if (!snapPrimed) {
            path = List.of();   // the first sample has nothing before it; the drain only marked where history starts
        }
        PointerState p = backend.pollPointer();
        Set<Key> keys = backend.pollKeys();
        List<TouchpadContact> touchpad = backend.pollTouchpad();
        List<GamepadState> pads = zonedGamepads();
        Set<MouseButton> buttons = p.buttons();
        int[] xy = project(p.x(), p.y(), space);
        long now = System.nanoTime();

        PointerDelta motion;
        if (backend.isPointerLocked()) {
            motion = backend.drainPointerDelta();
        } else if (snapPrimed) {
            motion = new PointerDelta(xy[0] - snapPrevX, xy[1] - snapPrevY);
        } else {
            motion = PointerDelta.ZERO;
        }

        List<InputEdge> edges = snapEdges.settle(queued, keys, buttons, xy[0], xy[1], now,
                (sx, sy) -> project(sx, sy, space));
        EdgeSets sets = edges.isEmpty() ? EdgeSets.NONE : new EdgeSets(edges);

        InputFrame frame = new InputFrame(
                keys, sets.pressedKeys, sets.releasedKeys,
                buttons, sets.pressedButtons, sets.releasedButtons,
                Modifier.from(keys),
                xy[0], xy[1], motion, scroll, focused, now, chars, target.over(), touchpad, edges, target.presses(),
                path, pads, snapPrimed ? snapPads : pads);
        snapPads = pads;

        // How much actually happened this frame. A frame loop that is busy with nothing to do and a frame
        // loop drowning in edges look identical from the outside and are opposite problems; this is the line
        // that tells them apart, and its peak is the input storm.
        if (Probe.ON) {
            Probe.count(Lane.INPUT, "edges", edges.size() + chars.length);
        }

        snapPrevX = xy[0];
        snapPrevY = xy[1];
        snapPrimed = true;
        return frame;
    }

    /** A frame's edge sets, read off its edges: whatever was pressed, or released, at least once. */
    private static final class EdgeSets implements InputEdge.Sink {
        /** The common frame's, with nothing in it. Never handed an edge, so never written. */
        static final EdgeSets NONE = new EdgeSets(List.of());

        final EnumSet<Key> pressedKeys = EnumSet.noneOf(Key.class);
        final EnumSet<Key> releasedKeys = EnumSet.noneOf(Key.class);
        final EnumSet<MouseButton> pressedButtons = EnumSet.noneOf(MouseButton.class);
        final EnumSet<MouseButton> releasedButtons = EnumSet.noneOf(MouseButton.class);

        EdgeSets(List<InputEdge> edges) {
            for (InputEdge e : edges) {
                e.to(this);
            }
        }

        @Override
        public void keyPressed(Key key, long timestampNanos) {
            pressedKeys.add(key);
        }

        @Override
        public void keyReleased(Key key, long timestampNanos) {
            releasedKeys.add(key);
        }

        @Override
        public void buttonPressed(MouseButton button, int x, int y, long timestampNanos) {
            pressedButtons.add(button);
        }

        @Override
        public void buttonReleased(MouseButton button, int x, int y, long timestampNanos) {
            releasedButtons.add(button);
        }
    }

    // ---- Window attachment, focus, coordinate space ----------------------

    /** Attach a host window for focus gating and client-relative coordinates. */
    public void attach(NativeWindow window) throws BackendException {
        backend.attach(Objects.requireNonNull(window, "window"));
    }

    /**
     * Attach a host window by its raw OS handle ({@code HWND}, X11 {@code Window}, ...); the backend decides what
     * kind of handle that is on its platform.
     */
    public void attach(long osHandle) throws BackendException {
        backend.attach(backend.window(osHandle));
    }

    /** Detach the current window; coordinate space falls back to screen. */
    public void detach() {
        backend.detach();
    }

    /** @return whether a window is attached. */
    public boolean isAttached() {
        return backend.isWindowAttached();
    }

    /** @return whether the attached window is focused (always true when no window is attached). */
    public boolean isFocused() {
        return backend.isFocused();
    }

    /**
     * Set the coordinate space for pointer positions in polls and events. {@link CoordinateSpace#CLIENT}
     * requires an attached window at the time coordinates are read.
     */
    public void setCoordinateSpace(CoordinateSpace space) {
        this.coordinateSpace = Objects.requireNonNull(space, "space");
    }

    public CoordinateSpace coordinateSpace() {
        return coordinateSpace;
    }

    /**
     * Keep the positions the pointer passes through between two samples, and report them: as
     * {@link InputFrame#pointerPath()} from {@link #snapshot()}, and as one {@link InputEvent.PointerMoved} each, ahead
     * of the sample's own, from the event loop. Off by default, because a sample a frame is what nearly everything
     * wants and history is a system call a sample; on for a consumer that wants every point (a drawing app's stroke).
     * The first sample after switching it on starts the history and reports none. Any thread.
     */
    public void pointerHistory(boolean on) {
        if (pointerHistory != on) {
            pointerHistory = on;
            backend.pointerHistory(on);
        }
    }

    /** Whether {@link #pointerHistory(boolean)} is on. */
    public boolean pointerHistory() {
        return pointerHistory;
    }

    /** The path since the last sample, projected into {@code space}; empty without history or while locked. */
    private List<PointerSample> pointerPath(CoordinateSpace space) throws BackendException {
        if (!pointerHistory || backend.isPointerLocked()) {
            return List.of();
        }
        List<PointerSample> screen = backend.drainPointerPath();
        if (screen.isEmpty()) {
            return List.of();
        }
        List<PointerSample> out = new java.util.ArrayList<>(screen.size());
        for (PointerSample s : screen) {
            int[] p = project(s.x(), s.y(), space);
            out.add(new PointerSample(p[0], p[1], s.timestampNanos()));
        }
        return out;
    }

    /**
     * When {@code true} (the default) and a window is attached, events are suppressed while the
     * window lacks focus, so background input does not reach the application.
     */
    public void setFocusGated(boolean gated) {
        this.focusGated = gated;
    }

    // ---- Pointer lock -----------------------------------------------------

    /** @return whether the backend supports pointer lock. */
    public boolean supportsPointerLock() {
        return backend.supportsPointerLock();
    }

    /** Capture the pointer for relative-motion input in the given mode and hide the cursor. */
    public void lockPointer(PointerLockMode mode) throws BackendException {
        backend.setPointerLock(Objects.requireNonNull(mode, "mode"));
    }

    /** Release the pointer and restore the cursor. */
    public void unlockPointer() {
        backend.clearPointerLock();
    }

    /** @return whether the pointer is currently locked. */
    public boolean isPointerLocked() {
        return backend.isPointerLocked();
    }

    // ---- Moving the pointer -----------------------------------------------

    /** @return whether the backend can put the cursor somewhere. */
    public boolean supportsPointerWarp() {
        return backend.supportsPointerWarp();
    }

    /**
     * Put the cursor at {@code (x, y)} in the configured {@link CoordinateSpace} — the space positions are reported
     * in, so a point read from an event can be handed straight back. The next poll reports the move as motion like
     * any other: the pointer did move, and hover has to follow it.
     */
    public void warpPointer(int x, int y) throws BackendException {
        int[] s = unproject(x, y, coordinateSpace);
        backend.warpPointer(s[0], s[1]);
    }

    /** The inverse of {@link #project}: a point in {@code space} back to the screen. */
    private int[] unproject(int x, int y, CoordinateSpace space) {
        if (!backend.isWindowAttached()) {
            return new int[] {x, y};
        }
        return switch (space) {
            case SCREEN -> new int[] {x, y};
            case CLIENT -> backend.toScreen(x, y);
            case FRAMEBUFFER -> {
                double s = backend.contentScale();
                yield backend.toScreen((int) Math.round(x / s), (int) Math.round(y / s));
            }
        };
    }

    // ---- Event listening --------------------------------------------------

    public void addListener(InputListener listener) {
        listeners.add(listener);
    }

    public void removeListener(InputListener listener) {
        listeners.remove(listener);
    }

    /** Replace the handler for loop/listener errors (default logs a warning). Must not be null. */
    public void setErrorHandler(Consumer<Throwable> handler) {
        this.errorHandler = Objects.requireNonNull(handler, "handler");
    }

    /** Start the event loop at {@link #DEFAULT_POLL_HZ}. No-op if already running. */
    public void start() {
        start(DEFAULT_POLL_HZ);
    }

    /** Start the event loop at the given sampling rate on a daemon thread. No-op if already running. */
    public synchronized void start(int pollHz) {
        if (pollHz <= 0) {
            throw new IllegalArgumentException("pollHz must be positive: " + pollHz);
        }
        if (closed) {
            throw new IllegalStateException("Tactroller is closed");
        }
        // loopThread is cleared only once the previous loop is confirmed dead, so a non-null value
        // here means a loop is still live — refuse to spawn a second one that would split the
        // atomic accumulators between two draining threads.
        if (loopThread != null) {
            return;
        }
        stopRequested = false;
        long periodNanos = 1_000_000_000L / pollHz;
        Thread t = new Thread(() -> runLoop(periodNanos), "tactroller-event-loop");
        t.setDaemon(true);
        loopThread = t;
        t.start();
    }

    /**
     * Stop the event loop and wait for it to finish. No-op if not running. If the loop does not
     * terminate within the timeout (e.g. a listener is blocked), {@code loopThread} is left set and
     * the condition is reported via the error handler, so callers cannot then start a second loop or
     * tear down the backend underneath the live one.
     */
    public synchronized void stop() {
        Thread t = loopThread;
        if (t == null) {
            return;
        }
        stopRequested = true;
        t.interrupt();
        if (joinUninterruptibly(t, 2_000L)) {
            loopThread = null;
        } else {
            safelyReport(new BackendException(
                    "Tactroller event loop did not terminate within 2s; a listener may be blocked. "
                            + "Native teardown is deferred until the loop exits."));
        }
    }

    /** Join {@code t} up to {@code millis}, deferring interrupts until after; @return true if it died. */
    private static boolean joinUninterruptibly(Thread t, long millis) {
        long deadlineNanos = System.nanoTime() + millis * 1_000_000L;
        boolean interrupted = false;
        try {
            while (t.isAlive()) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    return false;
                }
                try {
                    t.join(Math.max(1L, remainingNanos / 1_000_000L));
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean isRunning() {
        Thread t = loopThread;
        return t != null && t.isAlive();
    }

    private void runLoop(long periodNanos) {
        EdgeLedger ledger = new EdgeLedger();
        DeliveredKeys delivered = new DeliveredKeys();
        InputEdge.Sink emit = new EdgeEvents(delivered);
        int prevX = 0;
        int prevY = 0;
        boolean primed = false;
        boolean prevFocused = true;
        List<TouchpadContact> prevTouchpad = List.of();
        GamepadTracker padTracker = new GamepadTracker();

        while (!stopRequested && !Thread.currentThread().isInterrupted()) {
            long tickStart = System.nanoTime();
            try {
                boolean focused = backend.isFocused();
                boolean gated = focusGated && backend.isWindowAttached() && !focused;

                // Always drain accumulators so they never build up while gated/idle.
                PointerDelta relMotion = backend.drainPointerDelta();
                ScrollDelta scroll = backend.drainScroll();
                int[] chars = backend.drainChars();
                List<InputEdge> queued = backend.drainEdges();   // before the poll, as in takeSnapshot
                List<PointerSample> path = pointerPath(coordinateSpace);   // likewise
                PointerState pointer = backend.pollPointer();
                Set<Key> keys = backend.pollKeys();
                List<TouchpadContact> touchpad = backend.pollTouchpad();
                List<GamepadState> pads = zonedGamepads();
                long now = System.nanoTime();

                // Snapshot the coordinate space once and project once, so both the emitted position
                // and the baseline stored for the next tick live in the same space even if
                // setCoordinateSpace() runs concurrently mid-tick.
                CoordinateSpace space = coordinateSpace;
                int[] xy = project(pointer.x(), pointer.y(), space);
                // Settled even while gated, so the ledger keeps up and focus coming back is not a burst of old edges.
                List<InputEdge> edges = ledger.settle(queued, keys, pointer.buttons(), xy[0], xy[1], now,
                        (sx, sy) -> project(sx, sy, space));

                // The gate closing would strand every key a listener believes is down, its release dropped with the
                // rest; unwind them first, as UNWOUND, ahead of the focus edge as the bus publisher does.
                for (InputEvent.KeyReleased r : delivered.gate(gated, now)) {
                    dispatch(r);
                }
                if (focused != prevFocused && backend.isWindowAttached()) {
                    dispatch(new InputEvent.FocusChanged(focused, now));
                    prevFocused = focused;
                }

                if (!gated && primed) {
                    // The points passed through first, each a move from the one before, so the deltas still add
                    // up to the sample's.
                    for (PointerSample s : path) {
                        if (s.x() != prevX || s.y() != prevY) {
                            dispatch(new InputEvent.PointerMoved(s.x(), s.y(), s.x() - prevX, s.y() - prevY,
                                    s.timestampNanos()));
                            prevX = s.x();
                            prevY = s.y();
                        }
                    }
                    emitMotion(prevX, prevY, xy, pointer, relMotion, now);
                    emitScroll(scroll, xy, now);
                    for (InputEdge e : edges) {
                        e.to(emit);
                    }
                    emitChars(chars, now);
                }
                // Contacts are state: emit on any change, and an emptied surface even while gated, so a listener
                // that saw fingers land always sees them lift.
                if (!touchpad.equals(prevTouchpad) && (!gated || touchpad.isEmpty())) {
                    dispatch(new InputEvent.TouchpadChanged(touchpad, now));
                    prevTouchpad = touchpad;
                }
                // Pads are focal, like keys: the tracker withholds presses, unwinds held buttons and rests the axes
                // while gated, and reports connections whatever the gate.
                padTracker.update(pads, gated, now, this::dispatch);

                prevX = xy[0];
                prevY = xy[1];
                primed = true;
            } catch (BackendException e) {
                safelyReport(e);
            }

            long sleepNanos = periodNanos - (System.nanoTime() - tickStart);
            if (sleepNanos > 0) {
                try {
                    Thread.sleep(sleepNanos / 1_000_000L, (int) (sleepNanos % 1_000_000L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** Project a screen point into the given coordinate space (falls back to screen if detached). */
    private int[] project(int screenX, int screenY, CoordinateSpace space) {
        if (!backend.isWindowAttached()) {
            return new int[] {screenX, screenY};
        }
        return switch (space) {
            case SCREEN -> new int[] {screenX, screenY};
            case CLIENT -> backend.toClient(screenX, screenY);
            case FRAMEBUFFER -> {
                int[] c = backend.toClient(screenX, screenY);
                double s = backend.contentScale();
                yield new int[] {(int) Math.round(c[0] * s), (int) Math.round(c[1] * s)};
            }
        };
    }

    private PointerState inSpace(PointerState screen) {
        int[] p = project(screen.x(), screen.y(), coordinateSpace);
        if (p[0] == screen.x() && p[1] == screen.y()) {
            return screen;
        }
        return new PointerState(p[0], p[1], screen.buttons());
    }

    private void emitMotion(int prevX, int prevY, int[] xy, PointerState now, PointerDelta rel, long ts) {
        if (backend.isPointerLocked()) {
            if (!rel.isZero()) {
                dispatch(new InputEvent.PointerMoved(xy[0], xy[1], rel.dx(), rel.dy(), ts));
            }
        } else if (xy[0] != prevX || xy[1] != prevY) {
            dispatch(new InputEvent.PointerMoved(xy[0], xy[1], xy[0] - prevX, xy[1] - prevY, ts));
        }
    }

    private void emitScroll(ScrollDelta scroll, int[] xy, long ts) {
        if (!scroll.isZero()) {
            dispatch(new InputEvent.Scrolled(scroll.x(), scroll.y(), xy[0], xy[1], ts));
        }
    }

    /** The event loop's edges, each dispatched as the event it is, at its own time and place. */
    private final class EdgeEvents implements InputEdge.Sink {
        private final DeliveredKeys delivered;

        EdgeEvents(DeliveredKeys delivered) {
            this.delivered = delivered;
        }

        @Override
        public void keyPressed(Key key, long timestampNanos) {
            delivered.pressed(key);
            dispatch(new InputEvent.KeyPressed(key, timestampNanos));
        }

        @Override
        public void keyReleased(Key key, long timestampNanos) {
            if (delivered.released(key)) {   // never a release for a press the listeners were not told of
                dispatch(new InputEvent.KeyReleased(key, timestampNanos));
            }
        }

        @Override
        public void buttonPressed(MouseButton button, int x, int y, long timestampNanos) {
            dispatch(new InputEvent.ButtonPressed(button, x, y, timestampNanos));
        }

        @Override
        public void buttonReleased(MouseButton button, int x, int y, long timestampNanos) {
            dispatch(new InputEvent.ButtonReleased(button, x, y, timestampNanos));
        }
    }

    private void emitChars(int[] chars, long ts) {
        for (int cp : chars) {
            dispatch(new InputEvent.CharTyped(cp, ts));
        }
    }

    private void dispatch(InputEvent event) {
        for (InputListener listener : listeners) {
            try {
                listener.onEvent(event);
            } catch (RuntimeException e) {
                safelyReport(e);
            }
        }
    }

    private void safelyReport(Throwable t) {
        try {
            errorHandler.accept(t);
        } catch (RuntimeException ignored) {
            // An error handler that itself throws must not kill the loop.
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        stop();
        if (loopThread != null) {
            // The loop did not terminate (stop() already reported why). Do not free the backend's
            // native resources while the loop thread may still be calling into them.
            return;
        }
        closed = true;
        backend.clearPointerLock();
        backend.detach();
        backend.close();
    }
}
