package sibarum.tactroller.windows;

import sibarum.tactroller.api.BackendException;
import sibarum.tactroller.api.GamepadState;
import sibarum.tactroller.api.InputBackend;
import sibarum.tactroller.api.InputEdge;
import sibarum.tactroller.api.Key;
import sibarum.tactroller.api.MouseButton;
import sibarum.tactroller.api.NativeWindow;
import sibarum.tactroller.api.PointerDelta;
import sibarum.tactroller.api.PointerLockMode;
import sibarum.tactroller.api.PointerSample;
import sibarum.tactroller.api.PointerTarget;
import sibarum.tactroller.api.PointerState;
import sibarum.tactroller.api.ScrollDelta;
import sibarum.tactroller.api.TouchpadContact;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * Windows {@link InputBackend} on the Panama FFM API.
 *
 * <p><b>This class is the per-window half.</b> Absolute pointer position, key and button state come from
 * polling {@code user32.dll} ({@code GetCursorPos}, {@code GetAsyncKeyState}), and window attachment supplies
 * client-relative coordinates ({@code ScreenToClient}) plus the two routing gates: {@link #isFocused()} for
 * focal channels (keys, typed text) and {@link #isPointerTarget()} for positional ones (wheel, pointer).
 *
 * <p>Scroll wheel, raw relative motion and typed text cannot be polled on Windows — they arrive via RawInput,
 * which is <b>process-scoped</b>: one registration per usage pair wins for the entire process. Neither can a
 * click quicker than a frame, which polled button state never shows, so the key and button presses and releases
 * themselves come that way too. That half lives in {@link WindowsRawInputHub}, which runs a single pump for the
 * process and fans every report into every live backend through {@link #acceptRawMouse} / {@link #acceptChars} /
 * {@link #acceptButton} / {@link #acceptRawKey}; the loop thread then drains this instance's accumulators via
 * {@link #drainScroll()} / {@link #drainPointerDelta()} / {@link #drainChars()} / {@link #drainEdges()}.
 *
 * <p><b>Keep that split.</b> Anything process- or globally-scoped belongs in the hub, never here — a
 * per-instance registration silently steals input from every other window. {@code RawInputScopeGuardTest}
 * enforces this by scanning bytecode.
 *
 * <p>Pointer lock supports both {@link PointerLockMode#RECENTER} (warp-to-center each drain) and
 * {@link PointerLockMode#RAW} (RawInput deltas). Under {@code RAW} the hidden cursor is confined to the window's
 * client rect with {@code ClipCursor} while the window is in the foreground (re-asserted on every poll, so a window
 * that moves or resizes is followed and one brought back to the front is clipped again; released while it is not in
 * front, and on unlock, detach and close), and the absolute position reported for the pointer and for button edges is
 * pinned where the pointer was when the lock was taken ({@link PointerPin}). Note that the lock manipulates
 * <b>globally</b>-scoped state ({@code ClipCursor}, {@code ShowCursor}, {@code SetCursorPos}), so at most one window
 * in a process should hold the lock at a time; the application arbitrates that today.
 */
public final class WindowsInputBackend implements InputBackend {

    // Win32 constants. (The RawInput/message-pump constants live in WindowsRawInputHub with their code.)
    private static final int VK_SHIFT = 0x10;
    private static final int VK_CONTROL = 0x11;
    private static final int VK_MENU = 0x12; // ALT
    private static final int VK_LSHIFT = 0xA0;
    private static final int VK_RSHIFT = 0xA1;
    private static final int VK_LCONTROL = 0xA2;
    private static final int VK_RCONTROL = 0xA3;
    private static final int VK_LMENU = 0xA4;
    private static final int VK_RMENU = 0xA5;
    private static final int SCAN_RIGHT_SHIFT = 0x36;
    private static final int EDGE_QUEUE_LIMIT = 512;
    private static final int WHEEL_DELTA = 120;
    private static final int SM_CXSCREEN = 0;
    private static final int SM_CYSCREEN = 1;
    private static final int DOWN_MASK = 0x8000;
    private static final int VK_LBUTTON = 0x01;
    private static final int VK_RBUTTON = 0x02;
    private static final int VK_MBUTTON = 0x04;
    private static final int WM_NCHITTEST = 0x0084;
    // The eight resize-band hit-test codes run contiguously from HTLEFT to HTBOTTOMRIGHT.
    private static final int HTLEFT = 10;
    private static final int HTBOTTOMRIGHT = 17;
    private static final int DWMWA_CLOAKED = 14;
    private static final int DWM_CLOAKED_APP = 0x1;
    /** What an unattended window is told the pointer is doing: nothing, anywhere, ever. */
    private static final PointerState STILL_POINTER = new PointerState(0, 0, Set.of());

    /** POINT { LONG x; LONG y; } */
    private static final MemoryLayout POINT = MemoryLayout.structLayout(
            JAVA_INT.withName("x"), JAVA_INT.withName("y"));

    private final Map<Key, Integer> vkByKey = buildKeyMap();
    private final Map<Integer, Key> keyByVk = invert(vkByKey);
    /**
     * {@link #vkByKey} flattened into parallel arrays, in {@link Key} order, so {@link #pollKeys()} walks the mapped
     * keys with no boxing, no {@code Key.values()} clone and no map lookup. Built once; never written after.
     */
    private final Key[] polledKeys = vkByKey.keySet().toArray(new Key[0]);
    private final int[] polledVks = vkByKey.values().stream().mapToInt(Integer::intValue).toArray();
    /**
     * Every combination of the three polled buttons, indexed by bit (LEFT 1, RIGHT 2, MIDDLE 4). Unmodifiable, so
     * {@link PointerState}'s {@code Set.copyOf} keeps the instance instead of copying it.
     */
    private static final Set<MouseButton>[] BUTTON_SETS = buttonSets();

    // Accumulators fed by the WndProc (pump thread), drained by the loop/poll thread.
    private final AtomicInteger rawDx = new AtomicInteger();
    private final AtomicInteger rawDy = new AtomicInteger();
    private final AtomicInteger scrollUnitsX = new AtomicInteger();
    private final AtomicInteger scrollUnitsY = new AtomicInteger();
    // Typed characters (UTF-16 units) accumulated on the pump thread, drained by the loop/poll thread.
    private final StringBuilder charBuf = new StringBuilder();
    private final Object charLock = new Object();
    private long charsDropped;   // under charLock: see InputBackend.charsDropped
    /**
     * The buttons whose last press another window was drawn over ({@link #acceptButton}), as {@link #BUTTON_SETS}
     * bits: set by the pump thread when it withholds the press, cleared by the release, and by the poll once the
     * button is up. While a bit is set the poll does not report that button held: see {@link #heldFor}.
     */
    private final AtomicInteger withheldButtons = new AtomicInteger();
    // Key and button edges, in order, queued on the pump thread, drained by the loop/poll thread.
    private final ArrayDeque<InputEdge> edgeQueue = new ArrayDeque<>();
    private final Object edgeLock = new Object();
    // The latest touchpad frame (immutable) and when it arrived, published by the pump thread.
    private volatile List<TouchpadContact> touchpad = List.of();
    private volatile long touchpadNanos;
    private static final long TOUCHPAD_STALE_NANOS = 500_000_000L;

    private Arena arena;
    private MemorySegment pointBuffer;      // reusable POINT for pollPointer (loop/poll thread)
    private volatile XInputPads xinput;     // null without XInput, and once closed

    // user32 / kernel32 handles.
    private MethodHandle getCursorPos;
    private MethodHandle setCursorPos;
    private MethodHandle getAsyncKeyState;
    private MethodHandle showCursor;
    private MethodHandle clipCursor;
    private MethodHandle screenToClient;
    private MethodHandle clientToScreen;
    private MethodHandle getForegroundWindow;
    private MethodHandle getClientRect;
    private MethodHandle windowFromPoint;
    private MethodHandle isChild;
    private MethodHandle getSystemMetrics;
    private MethodHandle getDpiForWindow;
    private MethodHandle getMouseMovePointsEx;
    private MethodHandle getTickCount;
    private MethodHandle sendMessageW;
    private MethodHandle getWindowThreadProcessId;
    private MethodHandle getCurrentThreadId;

    private MethodHandle dwmGetWindowAttribute;

    private volatile long attachedHwnd;
    /**
     * Whether the attached window is one nobody at the desk can reach: one its own application cloaked
     * ({@code DWM_CLOAKED_APP}), which is what a VexelRay background run's windows are. Such a window is driven only
     * by whatever publishes onto its bus without a device, so this backend hands it nothing from the real devices
     * and never touches the real cursor, and reports it focused: the one driving it is always at it, and an
     * application that drew itself inactive would show a background run a different picture than a visible one.
     * Read from the window when it is attached, so it needs no switch of its own and cannot disagree with it.
     * A window another virtual desktop hides is cloaked by the shell instead, and is not this.
     */
    private volatile boolean unattended;
    private volatile PointerLockMode lockMode;
    /** Where the cursor was when the lock was taken, in screen pixels, so unlocking can put it back. */
    private volatile int[] preLockCursor;
    /**
     * Under a {@code RAW} lock, where the pointer is reported to be: the client point it was at when the lock was
     * taken ({@link PointerPin#pack packed}), or {@link #NO_PIN} with no {@code RAW} lock held.
     */
    private volatile long pinnedClient = NO_PIN;
    /** {@link #pinnedClient} on the screen as the window last stood, refreshed by {@link #holdRawLock()}. */
    private volatile long pinnedScreen;
    /** Whether this backend's {@code ClipCursor} is the one in force (loop/poll thread; detach and close too). */
    private volatile boolean clipping;
    private MemorySegment clipRect;          // reusable RECT for holdRawLock (loop/poll thread)
    private static final long NO_PIN = Long.MIN_VALUE;

    // Pointer history (pointerHistory, drainPointerPath): the points GetMouseMovePointsEx keeps, read back to the one
    // reported last. MOUSEMOVEPOINT { int x; int y; DWORD time; ULONG_PTR dwExtraInfo; } is 24 bytes on x64.
    private static final int MOUSEMOVEPOINT_BYTES = 24;
    /** The most the system keeps: 64 points, about a quarter of a second of a 250 Hz mouse. */
    private static final int HISTORY_POINTS = 64;
    private static final int GMMP_USE_DISPLAY_POINTS = 1;
    private volatile boolean history;
    private volatile int historyEpoch;   // bumped by pointerHistory; any thread
    private int historySeen;             // loop/poll thread
    private MemorySegment movePointIn;   // loop/poll thread
    private MemorySegment movePoints;    // loop/poll thread
    private boolean historyStarted;      // loop/poll thread, as are the three below: the point reported last
    private int lastPathX;
    private int lastPathY;
    private int lastPathTime;

    @Override
    public String name() {
        return "windows-user32";
    }

    @Override
    @SuppressWarnings("restricted")
    public void initialize() throws BackendException {
        try {
            arena = Arena.ofShared();
            Linker linker = Linker.nativeLinker();
            SymbolLookup user32 = SymbolLookup.libraryLookup("user32", arena);
            SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", arena);

            getCursorPos = dc(linker, user32, "GetCursorPos", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            setCursorPos = dc(linker, user32, "SetCursorPos", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT));
            getAsyncKeyState = dc(linker, user32, "GetAsyncKeyState", FunctionDescriptor.of(JAVA_SHORT, JAVA_INT));
            showCursor = dc(linker, user32, "ShowCursor", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
            clipCursor = dc(linker, user32, "ClipCursor", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            screenToClient = dc(linker, user32, "ScreenToClient", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
            clientToScreen = dc(linker, user32, "ClientToScreen", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
            getForegroundWindow = dc(linker, user32, "GetForegroundWindow", FunctionDescriptor.of(ADDRESS));
            getClientRect = dc(linker, user32, "GetClientRect", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
            // POINT is passed by value (8 bytes, one register on x64), so the layout goes in the descriptor.
            windowFromPoint = dc(linker, user32, "WindowFromPoint", FunctionDescriptor.of(ADDRESS, POINT));
            isChild = dc(linker, user32, "IsChild", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
            getSystemMetrics = dc(linker, user32, "GetSystemMetrics", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
            getDpiForWindow = dc(linker, user32, "GetDpiForWindow", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            sendMessageW = dc(linker, user32, "SendMessageW",
                    FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_LONG, JAVA_LONG));
            getWindowThreadProcessId = dc(linker, user32, "GetWindowThreadProcessId",
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
            getCurrentThreadId = dc(linker, kernel32, "GetCurrentThreadId", FunctionDescriptor.of(JAVA_INT));
            getTickCount = dc(linker, kernel32, "GetTickCount", FunctionDescriptor.of(JAVA_INT));
            getMouseMovePointsEx = dc(linker, user32, "GetMouseMovePointsEx",
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT));
            SymbolLookup dwmapi = SymbolLookup.libraryLookup("dwmapi", arena);
            dwmGetWindowAttribute = dc(linker, dwmapi, "DwmGetWindowAttribute",
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT));

            pointBuffer = arena.allocate(POINT);
            clipRect = arena.allocate(16);   // RECT { left, top, right, bottom }
            movePointIn = arena.allocate(MOUSEMOVEPOINT_BYTES, 8);
            movePoints = arena.allocate((long) MOUSEMOVEPOINT_BYTES * HISTORY_POINTS, 8);

            // RawInput (wheel, raw motion, typed text) is process-scoped, so the hub owns it and fans each
            // report into this instance via acceptRawMouse/acceptChars. Never register RawInput from here.
            // Gamepads: XInput is polled and process-free, so each backend binds its own. Absent on a system with
            // neither XInput library, which leaves supportsGamepads() false rather than failing the backend.
            xinput = XInputPads.bind(arena);

            WindowsRawInputHub.register(this);
        } catch (BackendException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BackendException("Failed to bind Windows input libraries", e);
        }
    }


    // ---- RawInput sink (called on the hub's pump thread) -------------------

    /**
     * Accept one raw-mouse report fanned from {@link WindowsRawInputHub}: relative motion and wheel notches,
     * already decoded. Pump thread — the accumulators are atomics drained by the loop/poll thread.
     */
    void acceptRawMouse(int dx, int dy, int wheelX, int wheelY) {
        if (dx != 0) {
            rawDx.addAndGet(dx);
        }
        if (dy != 0) {
            rawDy.addAndGet(dy);
        }
        if (wheelX != 0) {
            scrollUnitsX.addAndGet(wheelX);
        }
        if (wheelY != 0) {
            scrollUnitsY.addAndGet(wheelY);
        }
    }

    /**
     * Accept one button press or release fanned from {@link WindowsRawInputHub}, the cursor at {@code (x, y)} in
     * screen pixels. Pump thread.
     *
     * <p><b>A press another window was drawn over is not queued.</b> Raw input hears every click on the desktop, so
     * every window of every VexelRay process under the pointer is handed this press; whose it is has to be asked. The
     * frame asks too ({@link #pointerTarget()}), but it asks when it drains the queue, about the desktop as it is
     * <em>then</em>. A click on the close button of a window lying over another closed the front one before the back
     * one's frame came round, and the back one, asked afterwards, was uncovered: it took the press and the release over
     * its own close button, and one click closed both. Occlusion is the one part of the question another window can
     * change between the click and the frame, so it is answered here, as the report arrives. A release is always
     * queued: it can only end a press this window was shown, and the poll settles a press that was never queued.
     *
     * <p><b>A press withheld here stays withheld until the button comes up.</b> Dropping it from the queue is not
     * enough on its own, because the poll reads the button from the whole desktop ({@code GetAsyncKeyState}): it
     * still says held, and the frame's ledger, finding a button held that it never saw go down, makes the press up
     * itself, at the frame's time and the frame's cursor, and the frame's gate judges it there. Drag a window lying
     * over this one, and once a frame finds the cursor a little ahead of the window it drags (the window follows
     * the cursor late), this window takes the made-up press, and with it every move of the rest of the drag: the
     * content under the other window was dragged along with it. So the poll leaves the button out ({@link #heldFor})
     * until this release, or a poll that finds it up, ends the press.
     */
    void acceptButton(MouseButton button, boolean down, int x, int y, long nanos) {
        if (pinnedClient != NO_PIN) {
            // Under a RAW lock the press is where the pointer is said to be, not where the hidden cursor drifted.
            long pin = pinnedScreen;
            x = PointerPin.x(pin);
            y = PointerPin.y(pin);
        }
        int bit = buttonBit(button);
        if (down && coveredAt(x, y)) {
            withheldButtons.getAndUpdate(w -> w | bit);
            return;
        }
        // A press this window takes, or any release, ends whatever was withheld for this button.
        withheldButtons.getAndUpdate(w -> w & ~bit);
        queueEdge(InputEdge.button(button, down, x, y, nanos));
    }

    /**
     * The buttons the poll reports held, from the desktop's {@code asyncHeld} ({@link #BUTTON_SETS} bits): those held
     * less those whose press another window was over ({@link #acceptButton}). A withheld button the desktop says is
     * up has been released, whether or not its release reached the pump (raw input may have been dropped meanwhile),
     * so it is forgotten here. Loop/poll thread.
     */
    int heldFor(int asyncHeld) {
        int withheld = withheldButtons.get();
        if (withheld == 0) {
            return asyncHeld;
        }
        int up = withheld & ~asyncHeld;
        if (up != 0) {
            withheldButtons.getAndUpdate(w -> w & ~up);
        }
        return asyncHeld & ~withheld;
    }

    /** {@code button} as its {@link #BUTTON_SETS} bit. */
    private static int buttonBit(MouseButton button) {
        return switch (button) {
            case LEFT -> 1;
            case RIGHT -> 2;
            case MIDDLE -> 4;
        };
    }

    /**
     * Whether another window is what the desktop shows at screen point {@code (x, y)}, over this backend's window.
     * False with no window attached, as for an unattended one (which drains nothing anyway), and when the question
     * cannot be asked: a press withheld for a failed query would be a click lost for no reason. Pump thread.
     */
    @SuppressWarnings("restricted")
    private boolean coveredAt(int x, int y) {
        long hwnd = attachedHwnd;
        if (hwnd == 0L || unattended) {
            return false;
        }
        try (Arena a = Arena.ofConfined()) {
            MemorySegment pt = a.allocate(POINT);
            pt.set(JAVA_INT, 0, x);
            pt.set(JAVA_INT, 4, y);
            return !topmostAt(hwnd, pt);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Accept one raw key report fanned from {@link WindowsRawInputHub}, as the virtual key the poll reads it by.
     * Pump thread.
     *
     * <p>A raw report names a modifier by its generic virtual key ({@code VK_SHIFT}, {@code VK_CONTROL}, {@code
     * VK_MENU}), where the poll asks for each side ({@code VK_LSHIFT}, ...); which side is in the scan code for
     * Shift and in the extended flag for Control and Alt. Anything else not in the key map (the {@code 0xFF} that
     * prefixes escaped sequences, keys {@link Key} has no name for) is not an edge the poll could agree with, so it
     * is not queued.
     *
     * <p><b>A press is queued only while this window is in the foreground.</b> The keyboard is INPUTSINK, so while any
     * of the process's windows is in front this hears every keystroke on the desktop (the hub drops the keyboard when
     * none is: {@link WindowsRawInputHub#reconsiderNow}), and the focal gate further up asks about focus when the queue is drained,
     * not when the key went down. An application that parks in the background drains nothing until it is looked at
     * again, so that first frame replayed every chord typed into other programs meanwhile: Ctrl+W in a browser closed
     * a tab here. A release is always queued; it can only end a press this window was shown.
     */
    void acceptRawKey(int vKey, int makeCode, boolean extended, boolean down, long nanos) {
        Key key = keyByVk.get(sided(vKey, makeCode, extended));
        if (key != null && (!down || isFocused())) {
            queueEdge(InputEdge.key(key, down, nanos));
        }
    }

    /** A modifier's generic virtual key as the virtual key for its side; any other key as it is. */
    private static int sided(int vKey, int makeCode, boolean extended) {
        if (vKey == VK_SHIFT) {
            return makeCode == SCAN_RIGHT_SHIFT ? VK_RSHIFT : VK_LSHIFT;
        }
        if (vKey == VK_CONTROL) {
            return extended ? VK_RCONTROL : VK_LCONTROL;
        }
        if (vKey == VK_MENU) {
            return extended ? VK_RMENU : VK_LMENU;
        }
        return vKey;
    }

    /**
     * Pump thread. Bounded, because nothing obliges anyone to drain: a backend used only to read the pointer would
     * otherwise keep every keystroke on the desktop (the keyboard is registered INPUTSINK). The oldest go first, and
     * losing them is safe, because the poll still settles state; only the clicks in between are lost.
     */
    private void queueEdge(InputEdge edge) {
        synchronized (edgeLock) {
            if (edgeQueue.size() == EDGE_QUEUE_LIMIT) {
                edgeQueue.removeFirst();
            }
            edgeQueue.addLast(edge);
        }
    }

    /** Accept typed UTF-16 units fanned from {@link WindowsRawInputHub}. Pump thread. */
    void acceptChars(CharSequence produced) {
        synchronized (charLock) {
            charBuf.append(produced);
            int over = charBuf.length() - CHAR_BUFFER_LIMIT;
            if (over > 0) {
                // The oldest go, as for edges (charsDropped). Never half a surrogate pair at the front.
                if (Character.isLowSurrogate(charBuf.charAt(over))) {
                    over++;
                }
                charBuf.delete(0, over);
                charsDropped += over;
            }
        }
    }

    @Override
    public long charsDropped() {
        synchronized (charLock) {
            return charsDropped;
        }
    }

    /** Accept a completed frame of touchpad contacts (immutable) fanned from {@link WindowsRawInputHub}. Pump thread. */
    void acceptTouchpad(List<TouchpadContact> contacts) {
        touchpadNanos = System.nanoTime();
        touchpad = contacts;
    }

    // ---- Pointer history --------------------------------------------------

    @Override
    public void pointerHistory(boolean on) {
        history = on;
        historyEpoch++;   // so the next drain starts history afresh rather than from a point reported long ago
    }

    /**
     * The points {@code GetMouseMovePointsEx} holds between the one reported last and the cursor now, oldest first,
     * the cursor's own point excluded (the poll reports it). The system keeps 64; a longer gap loses the oldest. Points
     * come in display coordinates, where a monitor left of or above the primary reads as a large positive number.
     * Nothing for a background run's window, nothing under a {@code RAW} lock, and nothing on the first call, which
     * only marks where history starts.
     */
    @Override
    public List<PointerSample> drainPointerPath() {
        int epoch = historyEpoch;
        if (epoch != historySeen) {
            historySeen = epoch;
            historyStarted = false;
        }
        if (!history) {
            return List.of();
        }
        if (unattended || pinnedClient != NO_PIN || getMouseMovePointsEx == null) {
            return List.of();
        }
        try {
            if ((int) getCursorPos.invokeExact(pointBuffer) == 0) {
                return List.of();
            }
            movePointIn.fill((byte) 0);
            movePointIn.set(JAVA_INT, 0, pointBuffer.get(JAVA_INT, 0) & 0xFFFF);
            movePointIn.set(JAVA_INT, 4, pointBuffer.get(JAVA_INT, 4) & 0xFFFF);
            int n = (int) getMouseMovePointsEx.invokeExact(MOUSEMOVEPOINT_BYTES, movePointIn, movePoints,
                    HISTORY_POINTS, GMMP_USE_DISPLAY_POINTS);
            if (n <= 0) {
                return List.of();   // not in the history (a warp, say): nothing to add to the poll
            }
            List<PointerSample> path = List.of();
            if (historyStarted) {
                int end = n;   // the first point already reported, newest first; all of them if it has gone
                for (int i = 0; i < n; i++) {
                    if (pathX(i) == lastPathX && pathY(i) == lastPathY && pathTime(i) == lastPathTime) {
                        end = i;
                        break;
                    }
                }
                if (end > 1) {
                    int tick = (int) getTickCount.invokeExact();
                    long now = System.nanoTime();
                    path = new java.util.ArrayList<>(end - 1);
                    for (int i = end - 1; i >= 1; i--) {
                        long agoMillis = Integer.toUnsignedLong(tick - pathTime(i));
                        path.add(new PointerSample(pathX(i), pathY(i), now - agoMillis * 1_000_000L));
                    }
                }
            }
            historyStarted = true;
            lastPathX = pathX(0);
            lastPathY = pathY(0);
            lastPathTime = pathTime(0);
            return path;
        } catch (Throwable t) {
            return List.of();   // history is a refinement of the poll: without it, the poll still says where
        }
    }

    private int pathX(int i) {
        return displayCoordinate(movePoints.get(JAVA_INT, (long) i * MOUSEMOVEPOINT_BYTES));
    }

    private int pathY(int i) {
        return displayCoordinate(movePoints.get(JAVA_INT, (long) i * MOUSEMOVEPOINT_BYTES + 4));
    }

    private int pathTime(int i) {
        return movePoints.get(JAVA_INT, (long) i * MOUSEMOVEPOINT_BYTES + 8);
    }

    /** A display-point coordinate as a screen one: 16 bits, so a monitor at negative coordinates wraps. */
    private static int displayCoordinate(int v) {
        return v > 32767 ? v - 65536 : v;
    }

    // ---- Polling ----------------------------------------------------------

    @Override
    public PointerState pollPointer() throws BackendException {
        followCloak();
        if (unattended) {
            return STILL_POINTER;
        }
        try {
            int x;
            int y;
            if (pinnedClient != NO_PIN) {
                long pin = holdRawLock();
                x = PointerPin.x(pin);
                y = PointerPin.y(pin);
            } else {
                int ok = (int) getCursorPos.invokeExact(pointBuffer);
                if (ok == 0) {
                    throw new BackendException("GetCursorPos returned FALSE");
                }
                x = pointBuffer.get(JAVA_INT, 0);
                y = pointBuffer.get(JAVA_INT, 4);
            }
            int held = (down(VK_LBUTTON) ? 1 : 0) | (down(VK_RBUTTON) ? 2 : 0) | (down(VK_MBUTTON) ? 4 : 0);
            return new PointerState(x, y, BUTTON_SETS[heldFor(held)]);
        } catch (BackendException e) {
            throw e;
        } catch (Throwable t) {
            throw new BackendException("Native pointer poll failed", t);
        }
    }

    @Override
    public boolean isKeyDown(Key key) throws BackendException {
        Integer vk = vkByKey.get(key);
        if (vk == null) {
            return false; // a key we cannot observe is reported as not-down (keeps pollKeys robust)
        }
        try {
            return down(vk);
        } catch (Throwable t) {
            throw new BackendException("Native key poll failed for " + key, t);
        }
    }

    /**
     * One {@code GetAsyncKeyState} per mapped key, exactly as the interface default's per-key {@link #isKeyDown}
     * would make, without its boxed map lookups or its {@code Key.values()} clone. An unattended window sees nothing
     * held, as through {@link #down}.
     */
    @Override
    public Set<Key> pollKeys() throws BackendException {
        EnumSet<Key> held = EnumSet.noneOf(Key.class);
        Key[] keys = polledKeys;
        int[] vks = polledVks;
        for (int i = 0; i < keys.length; i++) {
            boolean isDown;
            try {
                isDown = down(vks[i]);
            } catch (Throwable t) {
                throw new BackendException("Native key poll failed for " + keys[i], t);
            }
            if (isDown) {
                held.add(keys[i]);
            }
        }
        return held;
    }

    @Override
    public boolean isButtonDown(MouseButton button) throws BackendException {
        try {
            return down(switch (button) {
                case LEFT -> VK_LBUTTON;
                case RIGHT -> VK_RBUTTON;
                case MIDDLE -> VK_MBUTTON;
            });
        } catch (Throwable t) {
            throw new BackendException("Native button poll failed for " + button, t);
        }
    }

    private boolean down(int vk) throws Throwable {
        if (unattended) {
            return false;
        }
        short state = (short) getAsyncKeyState.invokeExact(vk);
        return (state & DOWN_MASK) != 0;
    }

    // ---- Scroll & relative motion ----------------------------------------

    @Override
    public ScrollDelta drainScroll() {
        int y = scrollUnitsY.getAndSet(0);
        int x = scrollUnitsX.getAndSet(0);
        if (unattended || x == 0 && y == 0) {
            return ScrollDelta.ZERO;
        }
        return new ScrollDelta((double) x / WHEEL_DELTA, (double) y / WHEEL_DELTA);
    }

    @Override
    public int[] drainChars() {
        String s;
        synchronized (charLock) {
            if (charBuf.length() == 0) {
                return NO_CHARS;
            }
            s = charBuf.toString();
            charBuf.setLength(0);
        }
        if (unattended) {
            return NO_CHARS;
        }
        return s.codePoints().toArray(); // fold any UTF-16 surrogate pairs into single code points
    }

    @Override
    public List<InputEdge> drainEdges() {
        List<InputEdge> edges;
        synchronized (edgeLock) {
            if (edgeQueue.isEmpty()) {
                return List.of();
            }
            edges = List.copyOf(edgeQueue);
            edgeQueue.clear();
        }
        if (unattended) {
            return List.of();
        }
        return edges;
    }

    @Override
    public boolean supportsTouchpad() {
        return WindowsRawInputHub.touchpadRegistered();
    }

    @Override
    public List<TouchpadContact> pollTouchpad() {
        List<TouchpadContact> contacts = touchpad;
        if (unattended) {
            return List.of();
        }
        // A precision touchpad reports continuously while any finger is down, so contacts that have gone quiet were
        // never lifted as far as we heard -- the device was unplugged, or the machine slept mid-touch. Left alone
        // they would hold a gesture open forever.
        if (!contacts.isEmpty() && System.nanoTime() - touchpadNanos > TOUCHPAD_STALE_NANOS) {
            return List.of();
        }
        return contacts;
    }

    // ---- Gamepads ---------------------------------------------------------

    @Override
    public boolean supportsGamepads() {
        return xinput != null;
    }

    /** No pads for an {@link #unattended} window: a background run is deaf to the real devices, pads included. */
    @Override
    public List<GamepadState> pollGamepads() throws BackendException {
        XInputPads pads = xinput;
        if (pads == null || unattended) {
            return List.of();
        }
        return pads.poll(System.nanoTime());
    }

    @Override
    public boolean supportsRumble() {
        return xinput != null;
    }

    /** Ignored for an {@link #unattended} window: a background run must not shake the pad in the person's hands. */
    @Override
    public void rumble(int slot, float lowFrequency, float highFrequency) throws BackendException {
        XInputPads pads = xinput;
        if (pads == null) {
            throw new UnsupportedOperationException(name() + " has no XInput");
        }
        if (!unattended) {
            pads.rumble(slot, lowFrequency, highFrequency);
        }
    }

    @Override
    public PointerDelta drainPointerDelta() {
        PointerLockMode mode = lockMode;
        if (unattended) {
            rawDx.set(0);
            rawDy.set(0);
            return PointerDelta.ZERO;
        }
        if (mode == PointerLockMode.RAW) {
            try {
                holdRawLock();   // an application that only drains deltas still keeps its window's clip
            } catch (Throwable t) {
                throw wrap("ClipCursor failed", t);
            }
            int dx = rawDx.getAndSet(0);
            int dy = rawDy.getAndSet(0);
            return (dx == 0 && dy == 0) ? PointerDelta.ZERO : new PointerDelta(dx, dy);
        }
        if (mode == PointerLockMode.RECENTER) {
            try {
                int[] center = centerScreenPoint();
                int ok = (int) getCursorPos.invokeExact(pointBuffer);
                if (ok == 0) {
                    return PointerDelta.ZERO;
                }
                int dx = pointBuffer.get(JAVA_INT, 0) - center[0];
                int dy = pointBuffer.get(JAVA_INT, 4) - center[1];
                int ignored = (int) setCursorPos.invokeExact(center[0], center[1]);
                return (dx == 0 && dy == 0) ? PointerDelta.ZERO : new PointerDelta(dx, dy);
            } catch (Throwable t) {
                throw wrap("recenter drain failed", t);
            }
        }
        return PointerDelta.ZERO;
    }

    // ---- Pointer lock -----------------------------------------------------

    @Override
    public boolean supportsPointerLock() {
        return true;
    }

    @Override
    public void setPointerLock(PointerLockMode mode) throws BackendException {
        if (unattended) {
            lockMode = mode;   // held, so the application sees its lock; the real cursor is the desk's, not ours
            return;
        }
        try {
            boolean wasLocked = lockMode != null;
            lockMode = mode;
            rawDx.set(0);
            rawDy.set(0);
            if (!wasLocked) {
                // Remembered before anything moves it, so that unlocking is invisible. A lock held for a whole
                // session does not care where the cursor was; a lock held for the length of one drag cares very
                // much, because letting go somewhere the user did not put the pointer is its own bug.
                preLockCursor = screenCursorPoint();
                int ignored = (int) showCursor.invokeExact(0); // hide (best effort)
            }
            if (mode == PointerLockMode.RAW) {
                if (pinnedClient == NO_PIN) {
                    pinnedClient = pinFor(preLockCursor);
                }
                holdRawLock();
            } else {
                pinnedClient = NO_PIN;
                releaseClip();
            }
            if (mode == PointerLockMode.RECENTER) {
                int[] c = centerScreenPoint();
                int ignored = (int) setCursorPos.invokeExact(c[0], c[1]);
            }
        } catch (Throwable t) {
            throw new BackendException("Failed to lock pointer", t);
        }
    }

    /**
     * The client point a {@code RAW} lock pins the pointer to: where the cursor was when the lock was taken, or the
     * client area's centre when that is not known. {@link #holdRawLock()} keeps it inside the client rect.
     */
    private long pinFor(int[] screen) throws Throwable {
        if (screen != null) {
            int[] c = toClient(screen[0], screen[1]);
            return PointerPin.pack(c[0], c[1]);
        }
        int[] centre = centerScreenPoint();
        int[] c = toClient(centre[0], centre[1]);
        return PointerPin.pack(c[0], c[1]);
    }

    /**
     * Keep a {@code RAW} lock's promises for this poll, and say where the pointer is pinned on the screen (loop/poll
     * thread). While the window is in the foreground the hidden cursor is clipped to its client rect, measured afresh
     * each time, so a window that has moved or resized is followed and a clip the system dropped (another program's
     * {@code ClipCursor}, a desktop switch) is put back; while it is not, the clip is let go, so the person can use
     * the program they switched to, and it is taken again when the window is back in front. The pin is refreshed on
     * the way, so it moves with the window. With no {@code RAW} lock held, nothing is done.
     */
    @SuppressWarnings("restricted")
    private long holdRawLock() throws Throwable {
        long pin = pinnedClient;
        long hwnd = attachedHwnd;
        if (pin == NO_PIN || unattended) {
            return pinnedScreen;
        }
        if (hwnd == 0L) {
            pinnedScreen = pin;                    // no window: client coordinates are the screen's
            return pin;
        }
        MemorySegment w = MemorySegment.ofAddress(hwnd);
        if ((int) getClientRect.invokeExact(w, clipRect) == 0) {
            return pinnedScreen;
        }
        int width = clipRect.get(JAVA_INT, 8);
        int height = clipRect.get(JAVA_INT, 12);
        pointBuffer.set(JAVA_INT, 0, 0);
        pointBuffer.set(JAVA_INT, 4, 0);
        if ((int) clientToScreen.invokeExact(w, pointBuffer) == 0) {
            return pinnedScreen;
        }
        int left = pointBuffer.get(JAVA_INT, 0);
        int top = pointBuffer.get(JAVA_INT, 4);
        long onScreen = PointerPin.onScreen(pin, left, top, width, height);
        pinnedScreen = onScreen;
        if (width <= 0 || height <= 0 || !isFocused()) {
            releaseClip();                         // minimised, or another window is in front: the desk's cursor
            return onScreen;
        }
        clipRect.set(JAVA_INT, 0, left);
        clipRect.set(JAVA_INT, 4, top);
        clipRect.set(JAVA_INT, 8, left + width);
        clipRect.set(JAVA_INT, 12, top + height);
        clipping = (int) clipCursor.invokeExact(clipRect) != 0;
        return onScreen;
    }

    /** Let go of this backend's {@code ClipCursor}, if it holds one: {@code ClipCursor(NULL)} frees the cursor. */
    private void releaseClip() throws Throwable {
        if (clipping) {
            clipping = false;
            int ignored = (int) clipCursor.invokeExact(MemorySegment.NULL);
        }
    }

    @Override
    public void clearPointerLock() {
        if (lockMode == null) {
            return;
        }
        lockMode = null;
        if (unattended) {
            return;
        }
        try {
            pinnedClient = NO_PIN;
            releaseClip();                         // freed first, or putting it back could be clipped short
            int[] back = preLockCursor;
            preLockCursor = null;
            if (back != null) {
                // Put it back before showing it, so the cursor never appears at the centre and then jumps.
                int moved = (int) setCursorPos.invokeExact(back[0], back[1]);
            }
            int ignored = (int) showCursor.invokeExact(1); // show
        } catch (Throwable t) {
            throw wrap("failed to restore cursor", t);
        }
    }

    @Override
    public boolean isPointerLocked() {
        return lockMode != null;
    }

    // ---- Window attachment / focus / coordinates -------------------------

    @Override
    public NativeWindow window(long osHandle) {
        return NativeWindow.ofHwnd(osHandle);
    }

    @Override
    public void attach(NativeWindow window) throws BackendException {
        if (window.kind() != NativeWindow.Kind.HWND) {
            throw new BackendException("Windows backend requires an HWND, got " + window.kind());
        }
        attachedHwnd = window.handle();
        unattended = cloakedByItsApplication(window.handle());
        cloakWatch.attach(window.handle(), unattended, System.nanoTime());
        WindowsRawInputHub.reconsider();   // a window nobody can reach may be the last reason to listen
    }

    @Override
    public void detach() {
        try {
            releaseClip();                         // a clip to a window that is gone would hold the cursor in its place
        } catch (Throwable t) {
            // detaching goes on: the clip is the system's to drop when the window is destroyed
        }
        attachedHwnd = 0L;
        unattended = false;
        cloakWatch.detach();
        WindowsRawInputHub.reconsider();
    }

    /**
     * The cloak read again as it changes, from the poll (vexelray-gui docs/plans/check-in.md step 2): a background run
     * the person checks in to is uncloaked, and from the next tenth of a second the real devices reach it; checked out,
     * they stop. Leaving unattended is the moment the person's cursor is first reported; the pointer was reported still,
     * so the first real position arrives as one move to where the cursor is. Unrun on a desk as of 2026-11-20: an agent
     * may not uncloak a window.
     */
    private void followCloak() {
        if (attachedHwnd == 0L) {
            return;
        }
        boolean now = cloakWatch.unattended(System.nanoTime());
        if (now != unattended) {
            unattended = now;
            WindowsRawInputHub.reconsider();
        }
    }

    private final CloakWatch cloakWatch = new CloakWatch(hwnd -> {
        try {
            return cloakedByItsApplication(hwnd);
        } catch (BackendException e) {
            return unattended;     // a failed ask changes nothing
        }
    });

    /**
     * Whether anyone at the desk could reach this backend's window, so the real devices have something to say to it
     * (hub's pump thread). Not {@link #unattended}; and true before a window is attached, as a backend that reads the
     * devices with no window always could.
     */
    boolean reachable() {
        return !unattended;
    }

    /**
     * Whether a keystroke now would be for this backend's window: reachable, and in the foreground, or with no window
     * to be in front of (hub's pump thread). {@link #isFocused} also says true for an unreachable window, for the
     * picture it draws; the hub asks this instead, since that window hears no real keyboard.
     */
    boolean keyboardFor(long foreground) {
        long hwnd = attachedHwnd;
        return !unattended && (hwnd == 0L || hwnd == foreground);
    }

    /** {@code DWMWA_CLOAKED} has {@code DWM_CLOAKED_APP}: see {@link #unattended}. */
    private boolean cloakedByItsApplication(long hwnd) throws BackendException {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment out = a.allocate(JAVA_INT);
            int hr = (int) dwmGetWindowAttribute.invokeExact(MemorySegment.ofAddress(hwnd), DWMWA_CLOAKED, out, 4);
            return hr == 0 && (out.get(JAVA_INT, 0) & DWM_CLOAKED_APP) != 0;
        } catch (Throwable t) {
            throw wrap("DwmGetWindowAttribute(DWMWA_CLOAKED) failed", t);
        }
    }

    @Override
    public boolean isWindowAttached() {
        return attachedHwnd != 0L;
    }

    @Override
    @SuppressWarnings("restricted")
    public boolean isFocused() {
        long hwnd = attachedHwnd;
        if (hwnd == 0L || unattended) {
            return true;
        }
        try {
            MemorySegment fg = (MemorySegment) getForegroundWindow.invokeExact();
            return fg.address() == hwnd;
        } catch (Throwable t) {
            throw wrap("GetForegroundWindow failed", t);
        }
    }

    /**
     * Whether this window is the pointer's target — the <b>positional</b> routing gate (wheel, pointer). Two
     * questions, and both have to be asked:
     *
     * <ul>
     *   <li><b>Is the cursor in my client area?</b> {@code ScreenToClient} + {@code GetClientRect}. This is
     *       about geometry alone, so every window of an overlapping stack answers yes.</li>
     *   <li><b>Is anything drawn over me there?</b> {@code WindowFromPoint}, which returns the topmost
     *       window at a screen point. Nothing above this backend can answer that: a GUI hit-tests its own
     *       tree and cannot see another window's pixels, so asking only the first question routed one wheel
     *       notch to every overlapping window at once — they all scrolled together.</li>
     *   <li><b>Is it a resize band?</b> A window that draws its own frame makes its whole rect client area and
     *       answers {@code WM_NCHITTEST} with resize codes inside it, so the client-rect test passes over the
     *       grip. The button is polled, so the press that starts a resize would also be a press on whatever the
     *       GUI drew under the grip — and the resize that follows, a drag across it. The window's own hit-test
     *       is asked, and a resize band's <em>press</em> is the window manager's, not the GUI's. Its pointer
     *       position is still the GUI's ({@link #pointerTarget()}): a grip the GUI draws there lights up under it.</li>
     * </ul>
     *
     * <p>{@code WindowFromPoint} reads the desktop's stacking order, which is global — but it is a
     * <em>query</em>, not a registration or a mutation, so it stays here with the other global reads
     * ({@code GetCursorPos}, {@code GetForegroundWindow}) rather than moving to the hub: what it answers is
     * a strictly per-window question, and the hub fans one answer to everybody by construction.
     *
     * <p>It also skips hidden and disabled windows, which is the answer we want in both cases: a window
     * disabled behind a modal dialog is not a scroll target either.
     */
    @Override
    public boolean isPointerTarget() {
        return pointerTarget().presses();
    }

    /**
     * {@link #isPointerTarget()}'s three questions, with the third answered as a third outcome rather than a no: over a
     * resize band, or a resize grip the window draws, the pointer is still over this window, so its position and
     * motion are delivered (a drawn grip lights up under it), and only a press is withheld, because the window manager
     * takes it to start the resize.
     */
    @Override
    @SuppressWarnings("restricted")
    public PointerTarget pointerTarget() {
        long hwnd = attachedHwnd;
        if (hwnd == 0L) {
            return PointerTarget.CONTENT;
        }
        if (unattended) {
            return PointerTarget.ELSEWHERE;
        }
        try (Arena a = Arena.ofConfined()) {
            MemorySegment pt = a.allocate(POINT);
            boolean pinned = pinnedClient != NO_PIN;
            if (pinned) {
                // Under a RAW lock the pointer is where it is pinned, and the questions are asked about that point.
                long pin = pinnedScreen;
                pt.set(JAVA_INT, 0, PointerPin.x(pin));
                pt.set(JAVA_INT, 4, PointerPin.y(pin));
            } else if ((int) getCursorPos.invokeExact(pt) == 0) {
                return PointerTarget.ELSEWHERE;
            }
            if (!topmostAt(hwnd, pt)) {
                return PointerTarget.ELSEWHERE;
            }
            int ignored = (int) screenToClient.invokeExact(MemorySegment.ofAddress(hwnd), pt);
            int x = pt.get(JAVA_INT, 0);
            int y = pt.get(JAVA_INT, 4);
            MemorySegment rect = a.allocate(16);   // RECT: left@0, top@4, right@8, bottom@12
            if ((int) getClientRect.invokeExact(MemorySegment.ofAddress(hwnd), rect) == 0) {
                return PointerTarget.ELSEWHERE;
            }
            boolean inClient = x >= rect.get(JAVA_INT, 0) && x < rect.get(JAVA_INT, 8)
                    && y >= rect.get(JAVA_INT, 4) && y < rect.get(JAVA_INT, 12);
            if (!inClient) {
                return PointerTarget.ELSEWHERE;
            }
            // A locked pointer resizes nothing: its presses are the content's wherever the pin sits.
            return !pinned && inResizeBand(hwnd) ? PointerTarget.WINDOW_MANAGER : PointerTarget.CONTENT;
        } catch (Throwable t) {
            throw wrap("GetClientRect/ScreenToClient failed", t);
        }
    }

    /**
     * Whether the window's own {@code WM_NCHITTEST} puts the cursor on one of its resize bands. Asked only from
     * the window's own thread: there the message is a direct call into its window procedure, while from any
     * other thread it would wait on that thread's message loop, and a poll must not block on someone else's.
     */
    @SuppressWarnings("restricted")
    private boolean inResizeBand(long hwnd) throws Throwable {
        MemorySegment w = MemorySegment.ofAddress(hwnd);
        if ((int) getWindowThreadProcessId.invokeExact(w, MemorySegment.NULL) != (int) getCurrentThreadId.invokeExact()) {
            return false;
        }
        int ok = (int) getCursorPos.invokeExact(pointBuffer);
        if (ok == 0) {
            return false;
        }
        // lParam is the screen point packed as two signed 16-bit words, as Windows sends it.
        long lParam = ((pointBuffer.get(JAVA_INT, 4) & 0xFFFFL) << 16) | (pointBuffer.get(JAVA_INT, 0) & 0xFFFFL);
        long hit = (long) sendMessageW.invokeExact(w, WM_NCHITTEST, 0L, lParam);
        return hit >= HTLEFT && hit <= HTBOTTOMRIGHT;
    }

    /**
     * Whether {@code hwnd} is what the desktop shows at screen point {@code pt} — itself, or one of its
     * children. A child counts because a window may host the very surface it draws on (a swapchain child, an
     * OS control inside the client area); the pointer is still this window's.
     *
     * @param pt a {@code POINT} in screen coordinates, left untouched
     */
    @SuppressWarnings("restricted")
    private boolean topmostAt(long hwnd, MemorySegment pt) throws Throwable {
        MemorySegment top = (MemorySegment) windowFromPoint.invokeExact(pt);
        long topHwnd = top.address();
        if (topHwnd == 0L) {
            return false;
        }
        if (topHwnd == hwnd) {
            return true;
        }
        return (int) isChild.invokeExact(MemorySegment.ofAddress(hwnd), MemorySegment.ofAddress(topHwnd)) != 0;
    }

    @Override
    @SuppressWarnings("restricted")
    public int[] toClient(int screenX, int screenY) {
        long hwnd = attachedHwnd;
        if (hwnd == 0L) {
            return new int[] {screenX, screenY};
        }
        try (Arena a = Arena.ofConfined()) {
            MemorySegment pt = a.allocate(POINT);
            pt.set(JAVA_INT, 0, screenX);
            pt.set(JAVA_INT, 4, screenY);
            int ignored = (int) screenToClient.invokeExact(MemorySegment.ofAddress(hwnd), pt);
            return new int[] {pt.get(JAVA_INT, 0), pt.get(JAVA_INT, 4)};
        } catch (Throwable t) {
            throw wrap("ScreenToClient failed", t);
        }
    }

    @Override
    @SuppressWarnings("restricted")
    public int[] toScreen(int clientX, int clientY) {
        long hwnd = attachedHwnd;
        if (hwnd == 0L) {
            return new int[] {clientX, clientY};
        }
        try (Arena a = Arena.ofConfined()) {
            MemorySegment pt = a.allocate(POINT);
            pt.set(JAVA_INT, 0, clientX);
            pt.set(JAVA_INT, 4, clientY);
            int ignored = (int) clientToScreen.invokeExact(MemorySegment.ofAddress(hwnd), pt);
            return new int[] {pt.get(JAVA_INT, 0), pt.get(JAVA_INT, 4)};
        } catch (Throwable t) {
            throw wrap("ClientToScreen failed", t);
        }
    }

    @Override
    public boolean supportsPointerWarp() {
        return true;
    }

    @Override
    public void warpPointer(int screenX, int screenY) throws BackendException {
        if (unattended) {
            return;
        }
        try {
            if ((int) setCursorPos.invokeExact(screenX, screenY) == 0) {
                throw new BackendException("SetCursorPos(" + screenX + ", " + screenY + ") was refused");
            }
        } catch (BackendException e) {
            throw e;
        } catch (Throwable t) {
            throw wrap("SetCursorPos failed", t);
        }
    }

    @Override
    @SuppressWarnings("restricted")
    public double contentScale() {
        long hwnd = attachedHwnd;
        if (hwnd == 0L) {
            return 1.0;
        }
        try {
            int dpi = (int) getDpiForWindow.invokeExact(MemorySegment.ofAddress(hwnd));
            return dpi > 0 ? dpi / 96.0 : 1.0;
        } catch (Throwable t) {
            return 1.0;
        }
    }

    /** Where the cursor is now, in screen coordinates — what a lock remembers so unlocking can undo itself. */
    @SuppressWarnings("restricted")
    private int[] screenCursorPoint() throws Throwable {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment pt = a.allocate(POINT);
            if ((int) getCursorPos.invokeExact(pt) == 0) {
                return null;                       // no answer is better than a wrong place to put it back
            }
            return new int[]{pt.get(JAVA_INT, 0), pt.get(JAVA_INT, 4)};
        }
    }

    /** Center point (screen coords) used for RECENTER: attached window's client center, else screen center. */
    @SuppressWarnings("restricted")
    private int[] centerScreenPoint() throws Throwable {
        long hwnd = attachedHwnd;
        if (hwnd != 0L) {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment rect = a.allocate(16); // RECT { left, top, right, bottom }
                int ok = (int) getClientRect.invokeExact(MemorySegment.ofAddress(hwnd), rect);
                if (ok != 0) {
                    int cx = rect.get(JAVA_INT, 8) / 2;
                    int cy = rect.get(JAVA_INT, 12) / 2;
                    MemorySegment pt = a.allocate(POINT);
                    pt.set(JAVA_INT, 0, cx);
                    pt.set(JAVA_INT, 4, cy);
                    int ig = (int) clientToScreen.invokeExact(MemorySegment.ofAddress(hwnd), pt);
                    return new int[] {pt.get(JAVA_INT, 0), pt.get(JAVA_INT, 4)};
                }
            }
        }
        int cx = (int) getSystemMetrics.invokeExact(SM_CXSCREEN);
        int cy = (int) getSystemMetrics.invokeExact(SM_CYSCREEN);
        return new int[] {cx / 2, cy / 2};
    }

    // ---- Teardown ---------------------------------------------------------

    @Override
    public void close() {
        try {
            clearPointerLock();
        } catch (RuntimeException ignored) {
            // continue teardown
        }
        // Leave the process hub; it tears its pump down once the last backend is gone. Because the hub's
        // lifetime is independent of any instance, closing whichever window opened first cannot leave the
        // surviving windows deaf to wheel and typed text.
        WindowsRawInputHub.unregister(this);
        XInputPads pads = xinput;
        xinput = null;
        if (pads != null) {
            pads.stopRumble();   // before the arena goes: the motors would otherwise run on after the application
        }
        if (arena != null) {
            arena.close();
            arena = null;
        }
    }

    // ---- Helpers ----------------------------------------------------------

    @SuppressWarnings("restricted")
    private static MethodHandle dc(Linker linker, SymbolLookup lib, String symbol, FunctionDescriptor fd) {
        return linker.downcallHandle(lib.findOrThrow(symbol), fd);
    }

    /** Allocate a null-terminated UTF-16LE (wide) string. */
    private static MemorySegment wide(Arena arena, String s) {
        MemorySegment seg = arena.allocate((s.length() + 1) * 2L);
        for (int i = 0; i < s.length(); i++) {
            seg.set(JAVA_SHORT, i * 2L, (short) s.charAt(i));
        }
        seg.set(JAVA_SHORT, s.length() * 2L, (short) 0);
        return seg;
    }

    private static RuntimeException wrap(String msg, Throwable t) {
        return new RuntimeException(msg, t);
    }

    @SuppressWarnings("unchecked")
    private static Set<MouseButton>[] buttonSets() {
        Set<MouseButton>[] sets = new Set[8];
        MouseButton[] bits = {MouseButton.LEFT, MouseButton.RIGHT, MouseButton.MIDDLE};
        for (int mask = 0; mask < sets.length; mask++) {
            EnumSet<MouseButton> s = EnumSet.noneOf(MouseButton.class);
            for (int b = 0; b < bits.length; b++) {
                if ((mask & (1 << b)) != 0) {
                    s.add(bits[b]);
                }
            }
            sets[mask] = Set.copyOf(s);
        }
        return sets;
    }

    private static Map<Integer, Key> invert(Map<Key, Integer> vkByKey) {
        Map<Integer, Key> m = new HashMap<>();
        vkByKey.forEach((key, vk) -> m.put(vk, key));
        return m;
    }

    private static Map<Key, Integer> buildKeyMap() {
        Map<Key, Integer> m = new EnumMap<>(Key.class);
        for (char c = 'A'; c <= 'Z'; c++) {
            m.put(Key.valueOf(String.valueOf(c)), (int) c);
        }
        for (int d = 0; d <= 9; d++) {
            m.put(Key.valueOf("DIGIT_" + d), (int) ('0' + d));
        }
        m.put(Key.SPACE, 0x20);
        m.put(Key.ENTER, 0x0D);
        m.put(Key.ESCAPE, 0x1B);
        m.put(Key.TAB, 0x09);
        m.put(Key.BACKSPACE, 0x08);
        m.put(Key.DELETE, 0x2E);
        m.put(Key.LEFT, 0x25);
        m.put(Key.UP, 0x26);
        m.put(Key.RIGHT, 0x27);
        m.put(Key.DOWN, 0x28);
        m.put(Key.LEFT_SHIFT, 0xA0);
        m.put(Key.RIGHT_SHIFT, 0xA1);
        m.put(Key.LEFT_CONTROL, 0xA2);
        m.put(Key.RIGHT_CONTROL, 0xA3);
        m.put(Key.LEFT_ALT, 0xA4);
        m.put(Key.RIGHT_ALT, 0xA5);
        m.put(Key.LEFT_SUPER, 0x5B);
        m.put(Key.RIGHT_SUPER, 0x5C);

        // Function keys VK_F1..VK_F12 = 0x70..0x7B.
        for (int f = 1; f <= 12; f++) {
            m.put(Key.valueOf("F" + f), 0x70 + (f - 1));
        }
        m.put(Key.INSERT, 0x2D);
        m.put(Key.HOME, 0x24);
        m.put(Key.END, 0x23);
        m.put(Key.PAGE_UP, 0x21);
        m.put(Key.PAGE_DOWN, 0x22);
        m.put(Key.CAPS_LOCK, 0x14);

        // Numpad VK_NUMPAD0..9 = 0x60..0x69.
        for (int n = 0; n <= 9; n++) {
            m.put(Key.valueOf("NUMPAD_" + n), 0x60 + n);
        }
        m.put(Key.NUMPAD_MULTIPLY, 0x6A);
        m.put(Key.NUMPAD_ADD, 0x6B);
        m.put(Key.NUMPAD_SUBTRACT, 0x6D);
        m.put(Key.NUMPAD_DECIMAL, 0x6E);
        m.put(Key.NUMPAD_DIVIDE, 0x6F);
        // No NUMPAD_ENTER: it is VK_RETURN too, and GetAsyncKeyState cannot tell the two apart. Mapping both made
        // one press of either Enter two key-downs, ENTER and NUMPAD_ENTER; unmapped, the keypad's Enter is ENTER.

        // OEM punctuation (US layout).
        m.put(Key.MINUS, 0xBD);
        m.put(Key.EQUAL, 0xBB);
        m.put(Key.LEFT_BRACKET, 0xDB);
        m.put(Key.RIGHT_BRACKET, 0xDD);
        m.put(Key.BACKSLASH, 0xDC);
        m.put(Key.SEMICOLON, 0xBA);
        m.put(Key.APOSTROPHE, 0xDE);
        m.put(Key.COMMA, 0xBC);
        m.put(Key.PERIOD, 0xBE);
        m.put(Key.SLASH, 0xBF);
        m.put(Key.GRAVE_ACCENT, 0xC0);
        m.put(Key.MENU, 0x5D);            // VK_APPS, the context-menu key
        return m;
    }
}
