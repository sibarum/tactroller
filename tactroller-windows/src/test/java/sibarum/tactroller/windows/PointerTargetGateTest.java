package sibarum.tactroller.windows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import sibarum.tactroller.api.InputEdge;
import sibarum.tactroller.api.MouseButton;
import sibarum.tactroller.api.NativeWindow;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Holds down the positional routing gate's second half: <b>occlusion</b>.
 *
 * <p>Positional input (wheel, pointer, button presses) belongs to one window — the one the cursor is over.
 * A gate that asks only "is the cursor inside my client rect?" is right about geometry and wrong about the
 * desktop: every window of an overlapping stack contains the same point, so every one of them passed, and a
 * single wheel notch scrolled all of them at once. Nothing above the backend can correct that — a GUI
 * hit-tests its own tree and cannot see another window's pixels — so {@link WindowsInputBackend#isPointerTarget()}
 * has to consult the stacking order itself, and this test is what says it still does.
 *
 * <p>Two real overlapping windows are created under the current cursor position (briefly, and without
 * taking activation), because the stacking order is the thing under test and only the OS keeps one.
 */
@EnabledOnOs(OS.WINDOWS)
class PointerTargetGateTest {

    private static final int WS_POPUP = 0x80000000;
    private static final int WS_VISIBLE = 0x10000000;
    /** No activation (the developer's focus stays put) and no taskbar button for a test's scratch window. */
    private static final int WS_EX_NOACTIVATE = 0x08000000;
    private static final int WS_EX_TOOLWINDOW = 0x00000080;
    /** Topmost, so whatever the cursor happened to be over cannot sit above the pair under test. */
    private static final int WS_EX_TOPMOST = 0x00000008;
    private static final int SIZE = 200;

    @Test
    @SuppressWarnings("restricted")
    void aCoveredWindowIsNotThePointersTarget() throws Throwable {
        int[] cursor = cursorPos();
        long under = createWindow(cursor[0] - SIZE / 2, cursor[1] - SIZE / 2);
        long over = createWindow(cursor[0] - SIZE / 2, cursor[1] - SIZE / 2);   // created later, so drawn above
        assumeTrue(under != 0L && over != 0L, "could not create test windows (no interactive desktop?)");

        WindowsInputBackend below = new WindowsInputBackend();
        WindowsInputBackend above = new WindowsInputBackend();
        try {
            below.initialize();
            above.initialize();
            below.attach(NativeWindow.ofHwnd(under));
            above.attach(NativeWindow.ofHwnd(over));

            assertTrue(above.isPointerTarget(),
                    "the topmost window under the cursor is the pointer's target");
            assertFalse(below.isPointerTarget(),
                    "a covered window claimed the pointer — one wheel notch scrolls every overlapping window");

            // The control: the same window, same cursor, nothing on top of it any more. Without this, the
            // assertion above would also pass if the gate had closed for some unrelated reason.
            destroyWindow(over);
            over = 0L;
            assertTrue(below.isPointerTarget(),
                    "uncovering the window did not give it the pointer back — the gate is not reading z-order");
        } finally {
            above.close();
            below.close();
            destroyWindow(over);
            destroyWindow(under);
        }
    }

    /**
     * The press is judged by the desktop as it was when the button went down, not as it is when the frame drains it.
     * Two windows stacked so that their close buttons coincide: a click on the front one closed it, and the back one,
     * whose frame came round after, found itself uncovered, took the press and the release, and closed too.
     */
    @Test
    @SuppressWarnings("restricted")
    void aPressOnTheWindowInFrontStaysItsOwnAfterThatWindowCloses() throws Throwable {
        int[] cursor = cursorPos();
        long under = createWindow(cursor[0] - SIZE / 2, cursor[1] - SIZE / 2);
        long over = createWindow(cursor[0] - SIZE / 2, cursor[1] - SIZE / 2);
        assumeTrue(under != 0L && over != 0L, "could not create test windows (no interactive desktop?)");

        WindowsInputBackend below = new WindowsInputBackend();
        WindowsInputBackend above = new WindowsInputBackend();
        try {
            below.initialize();
            above.initialize();
            below.attach(NativeWindow.ofHwnd(under));
            above.attach(NativeWindow.ofHwnd(over));
            below.drainEdges();
            above.drainEdges();

            // One click, fanned to both as the hub fans it, while the front window is up.
            long t = System.nanoTime();
            for (WindowsInputBackend b : new WindowsInputBackend[] {above, below}) {
                b.acceptButton(MouseButton.LEFT, true, cursor[0], cursor[1], t);
                b.acceptButton(MouseButton.LEFT, false, cursor[0], cursor[1], t + 1);
            }
            // The front window acts on its click and closes before the back one's frame.
            destroyWindow(over);
            over = 0L;

            assertTrue(pressed(above.drainEdges()), "the window clicked lost its own press");
            assertFalse(pressed(below.drainEdges()),
                    "the covered window took a press made on the window over it — one click closes both");
            assertTrue(below.isPointerTarget(), "the control: uncovered now, the back window is the target again");
        } finally {
            above.close();
            below.close();
            destroyWindow(over);
            destroyWindow(under);
        }
    }

    /**
     * A press withheld because another window was over this one is not let back in by the poll. The poll reads the
     * button from the whole desktop, so it says held for the whole of the other window's drag; reported as held, the
     * frame's ledger made up the press the backend had withheld, and judged it where the cursor was by then. Dragging
     * a window that lay over another, the cursor runs ahead of the window it drags, out over the one beneath, and
     * that one took the made-up press and every move after it: what it showed was dragged along under the window.
     */
    @Test
    @SuppressWarnings("restricted")
    void aPressAnotherWindowWasOverIsNotHeldHereUntilItComesUp() throws Throwable {
        int[] cursor = cursorPos();
        long under = createWindow(cursor[0] - SIZE / 2, cursor[1] - SIZE / 2);
        long over = createWindow(cursor[0] - SIZE / 2, cursor[1] - SIZE / 2);
        assumeTrue(under != 0L && over != 0L, "could not create test windows (no interactive desktop?)");

        WindowsInputBackend below = new WindowsInputBackend();
        try {
            below.initialize();
            below.attach(NativeWindow.ofHwnd(under));
            below.drainEdges();
            int left = 1;   // LEFT's bit, as the poll reads the desktop

            // The press lands on the window in front, and the desktop says LEFT is held from here on.
            below.acceptButton(MouseButton.LEFT, true, cursor[0], cursor[1], System.nanoTime());
            assertFalse(pressed(below.drainEdges()), "the covered window queued a press made on the one over it");
            assertEquals(0, below.heldFor(left),
                    "the poll reports a button held whose press another window took, and the ledger makes the press up");

            // The cursor runs out from under the window it drags, over this one: still not this window's press.
            destroyWindow(over);
            over = 0L;
            assertTrue(below.isPointerTarget(), "the control: uncovered now, the window is the pointer's target");
            assertEquals(0, below.heldFor(left),
                    "uncovered mid-drag, the window took the other window's press as its own");

            // The release ends it: the next press, which is this window's, is held as ever.
            below.acceptButton(MouseButton.LEFT, false, cursor[0], cursor[1], System.nanoTime());
            assertEquals(left, below.heldFor(left), "a release did not end the withheld press");
            below.acceptButton(MouseButton.LEFT, true, cursor[0], cursor[1], System.nanoTime());
            assertTrue(pressed(below.drainEdges()), "the window lost a press on itself");
            assertEquals(left, below.heldFor(left), "the window's own press is not reported held");
        } finally {
            below.close();
            destroyWindow(over);
            destroyWindow(under);
        }
    }

    /** A withheld press whose release never reached the pump ends when the desktop says the button is up. */
    @Test
    @SuppressWarnings("restricted")
    void aWithheldPressEndsWhenTheButtonIsUpEvenWithoutItsRelease() throws Throwable {
        int[] cursor = cursorPos();
        long under = createWindow(cursor[0] - SIZE / 2, cursor[1] - SIZE / 2);
        long over = createWindow(cursor[0] - SIZE / 2, cursor[1] - SIZE / 2);
        assumeTrue(under != 0L && over != 0L, "could not create test windows (no interactive desktop?)");

        WindowsInputBackend below = new WindowsInputBackend();
        try {
            below.initialize();
            below.attach(NativeWindow.ofHwnd(under));
            int left = 1;
            below.acceptButton(MouseButton.LEFT, true, cursor[0], cursor[1], System.nanoTime());
            assertEquals(0, below.heldFor(left), "the withheld press is reported held");
            assertEquals(0, below.heldFor(0), "the button is up");
            // A press the pump never heard (raw input off meanwhile): the poll is all there is, and it is believed.
            assertEquals(left, below.heldFor(left), "a withheld press outlived its button coming up");
        } finally {
            below.close();
            destroyWindow(over);
            destroyWindow(under);
        }
    }

    private static boolean pressed(java.util.List<InputEdge> edges) {
        for (InputEdge e : edges) {
            if (e instanceof InputEdge.ButtonEdge b && b.down()) {
                return true;
            }
        }
        return false;
    }

    /** A windowless backend has nothing to be covered by, so it stays the target. */
    @Test
    void aWindowlessBackendIsAlwaysThePointersTarget() throws Exception {
        WindowsInputBackend backend = new WindowsInputBackend();
        try {
            backend.initialize();
            assertTrue(backend.isPointerTarget(), "an unattached backend must not gate positional events");
        } finally {
            backend.close();
        }
    }

    // ---- Win32 scratch windows -------------------------------------------

    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup USER32 = SymbolLookup.libraryLookup("user32", Arena.global());

    @SuppressWarnings("restricted")
    private static int[] cursorPos() throws Throwable {
        MethodHandle getCursorPos = LINKER.downcallHandle(USER32.findOrThrow("GetCursorPos"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        try (Arena a = Arena.ofConfined()) {
            MemorySegment pt = a.allocate(8);
            assumeTrue((int) getCursorPos.invokeExact(pt) != 0, "GetCursorPos failed");
            return new int[] {pt.get(JAVA_INT, 0), pt.get(JAVA_INT, 4)};
        }
    }

    /**
     * A visible top-level window at {@code (x, y)}. The class is {@code BUTTON} rather than the more obvious
     * {@code STATIC} on purpose: a static control reports itself transparent to hit-testing, which is exactly
     * the thing this test must not accidentally rely on.
     */
    @SuppressWarnings("restricted")
    private static long createWindow(int x, int y) throws Throwable {
        MethodHandle create = LINKER.downcallHandle(USER32.findOrThrow("CreateWindowExW"),
                FunctionDescriptor.of(ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT,
                        JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        try (Arena a = Arena.ofConfined()) {
            MemorySegment cls = wide(a, "BUTTON");
            MemorySegment name = wide(a, "tactroller-pointer-target-test");
            MemorySegment hwnd = (MemorySegment) create.invokeExact(
                    WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW | WS_EX_TOPMOST, cls, name, WS_POPUP | WS_VISIBLE,
                    x, y, SIZE, SIZE,
                    MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL);
            return hwnd.address();
        }
    }

    @SuppressWarnings("restricted")
    private static void destroyWindow(long hwnd) throws Throwable {
        if (hwnd == 0L) {
            return;
        }
        MethodHandle destroy = LINKER.downcallHandle(USER32.findOrThrow("DestroyWindow"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        int ignored = (int) destroy.invokeExact(MemorySegment.ofAddress(hwnd));
    }

    private static MemorySegment wide(Arena arena, String s) {
        MemorySegment seg = arena.allocate((s.length() + 1) * 2L);
        for (int i = 0; i < s.length(); i++) {
            seg.set(JAVA_SHORT, i * 2L, (short) s.charAt(i));
        }
        seg.set(JAVA_SHORT, s.length() * 2L, (short) 0);
        return seg;
    }
}
