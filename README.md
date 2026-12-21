# Tactroller

Cross-platform input-device middleware API for the JVM, built on the **Panama** Foreign Function &
Memory API (JEP 454) with **platform-specific native bindings**, and designed to compile cleanly
under **GraalVM native-image**.

Part of the [VexelRay](https://sibarum.github.io/) stack. Building an application on it? Start at the [developer guide](https://sibarum.github.io/vexelray-framework/developers/).

Tactroller exposes one OS-agnostic API for polling pointer position, mouse buttons and key state.
Each supported OS is a separate Maven module that binds that platform's native input libraries
directly — no third-party runtime dependencies.

## Layout

| Module               | Role                                                                        |
|----------------------|-----------------------------------------------------------------------------|
| `tactroller`         | Parent POM. Selects the platform module for the host OS via profiles.       |
| `tactroller-api`     | OS-agnostic API + `InputBackend` SPI (`ServiceLoader`). No native code.      |
| `tactroller-windows` | Panama bindings to `user32.dll` (`GetCursorPos`, `GetAsyncKeyState`) and `xinput1_4.dll` (gamepads). |
| `tactroller-macos`   | Panama bindings to CoreGraphics (`CGEventSourceKeyState`, `CGEventGetLocation`). |
| `tactroller-linux`   | Panama bindings to `libX11` (`XQueryPointer`, `XQueryKeymap`).              |
| `tactroller-clipboard` | Standalone system-clipboard text get/set. Independent of the input subsystem; Windows implemented. |

## OS auto-detection

The parent POM always builds `tactroller-api`. The three platform modules are attached through
`<os>`-activated Maven profiles, so a plain build compiles **only the module for the host OS**:

```bash
mvn install
```

On Windows the reactor builds `tactroller-api` + `tactroller-windows`; on macOS `+ tactroller-macos`;
on Linux `+ tactroller-linux`. The matching module ships a `META-INF/services` entry, so at runtime
`ServiceLoader` finds exactly one `InputBackend`.

Because the bindings target OS **system** libraries (always present), there are no binaries to
bundle. If a future backend needs a third-party native library, drop it under
`src/main/resources/natives/<os>-<arch>/` and load it via `SymbolLookup.libraryLookup(Path, arena)`.

## Usage

Two interchangeable styles over the same backend:

**Polling** — read current state on demand (immediate-mode GUIs, per-frame sampling):

```java
import sibarum.tactroller.api.*;

try (Tactroller t = Tactroller.open()) {
    boolean jump = t.isKeyDown(Key.SPACE);
    boolean fire = t.isButtonDown(MouseButton.LEFT);   // allocation-free
}
```

**Per-frame snapshot** — the first-class render-thread path: one immutable `InputFrame` per frame
with held state *and* edges, no background thread, no manual diffing:

```java
try (Tactroller t = Tactroller.open()) {
    while (running) {                       // once per frame, on the render thread
        InputFrame f = t.snapshot();
        if (f.wasPressed(Key.SPACE)) jump();          // edge, not held state
        if (f.isKeyDown(Key.W))      moveForward();
        if (f.wasPressed(MouseButton.LEFT)) fire();
        camera.turn(f.motion().dx(), f.motion().dy()); // relative delta since last frame
        zoom(f.scroll().y());
        if (f.hasModifier(Modifier.CONTROL)) ...
    }
}
```

**Events** — listen for key/mouse transitions (retained-mode GUIs, reactive input):

```java
try (Tactroller t = Tactroller.open()) {
    InputSink print = new InputSink() {         // override the kinds you care about; the rest are no-ops
        @Override public void keyPressed(Key key, long nanos)    { System.out.println("down " + key); }
        @Override public void keyReleased(Key key, long nanos)   { System.out.println("up " + key); }
        @Override public void pointerMoved(int x, int y, int dx, int dy, long nanos) {
            System.out.println("move " + x + "," + y);
        }
        @Override public void buttonPressed(MouseButton b, int x, int y, long nanos)  { System.out.println("click " + b); }
        @Override public void buttonReleased(MouseButton b, int x, int y, long nanos) { System.out.println("release " + b); }
    };
    t.addListener(e -> e.emitTo(print));
    t.start();          // daemon event loop, default 125 Hz; t.start(hz) to tune
    Thread.sleep(10_000);
}                       // close() stops the loop and releases native resources
```

`InputEvent` is not sealed and is not switched over: each event calls the one `InputSink` method for its
kind. The sink's methods are no-ops by default, so a kind of event added later breaks no consumer that does
not ask for it.

### Gamepads

Up to four Xbox-layout pads on Windows, through XInput (`xinput1_4.dll`, on every Windows from 8 on). Pads come
through the same three styles as the keyboard:

```java
InputFrame f = t.snapshot();
if (f.wasPressed(0, GamepadButton.SOUTH)) jump();        // A on an Xbox pad
player.move(f.axis(0, GamepadAxis.LEFT_X), f.axis(0, GamepadAxis.LEFT_Y));
float throttle = f.axis(0, GamepadAxis.RIGHT_TRIGGER);   // 0..1

t.rumble(0, 0.8, 0.2);   // low- and high-frequency motors, 0..1, until set again; rumble(0, 0, 0) stops
```

- **Buttons are named by position** (`SOUTH`, `EAST`, `WEST`, `NORTH`), not by what is printed on them, because that is
  what the pad makers disagree on. The triggers are axes, not buttons.
- **Sticks run from -1 to 1 with up positive**, triggers from 0 to 1. A **radial dead zone** is applied everywhere
  (polls, snapshots, events): Microsoft's recommended values by default, `setGamepadDeadZone(...)` to tune it,
  `GamepadDeadZone.NONE` for raw values.
- **Pads are focal, like keys.** Events (`gamepadConnected`, `gamepadButtonPressed`/`Released`, `gamepadAxisMoved` on
  `InputSink`) reach only the focused window. When focus leaves, held buttons are released as `Release.UNWOUND` and the
  sticks go back to 0; a button still held when focus comes back stays withheld until it is pressed again. Pulling a
  pad out unwinds it the same way before `gamepadDisconnected`. The event loop and the Atchung bridge share these
  rules (`GamepadTracker`), so both deliver the same stream. Snapshots report pads whatever the focus, as they do keys.
- **Pads are polled**, so a press and release that both fall between two samples are not seen (as with any XInput
  game). An empty slot is probed at most once a second, so a pad plugged in shows up within a second.
- A **background run** (a window its own application cloaked) sees no pads and cannot rumble them. Closing the
  `Tactroller` stops every motor it started.

PlayStation, Switch and other HID pads that are not XInput are not read yet (they work through Steam Input or
DS4Windows, which present them as XInput). macOS and Linux report no pads.

### Drag gestures

`DragGesture` adds three events — `DragStarted`, `DragOver`, `DragEnded` — derived from the event stream.
It is **purely additive**: presses, releases and whatever you derive from them are untouched, so existing
click handling keeps working and never needs to learn that drags exist.

```java
DragGesture drags = new DragGesture();          // LEFT button, 2px, 100ms

t.addListener(e -> {
    for (DragEvent d : drags.feed(e)) {
        switch (d) {
            case DragEvent.DragStarted s -> payload = pick(s.startX(), s.startY());
            case DragEvent.DragOver o    -> ghost.moveTo(o.offsetX(), o.offsetY());
            case DragEvent.DragEnded x   -> {
                if (x.cancelled()) ghost.hide();                       // Escape
                else dropTargetAt(x.x(), x.y()).accept(payload);       // the drop
            }
        }
    }
});
```

**The two thresholds do different jobs**, and collapsing them into one "distance *and* time" test gets a
common gesture wrong — press, flick 50px in 40ms, release is a drag, but a strict conjunction calls it a
click reported 50px from the press. So:

- **Distance (2px) decides *whether* it was a drag.** Evaluated at release too, whatever the elapsed time,
  so a fast flick is a drag. A release that met the distance but not the hold emits `DragStarted`
  immediately followed by `DragEnded`, so a consumer still gets the one event where it builds the payload.
- **Time (100ms) decides *when* the drag becomes visible.** It debounces `DragStarted` so hand tremor
  during a click does not visibly begin one. Its cost is latency — at the default 125 Hz loop, 100ms is
  about twelve frames — so `holdMillis = 0` gives distance-only recognition, which is what the platform
  toolkits do.

Because there is a hold threshold there is a clock, and `DragGesture` has none of its own — no thread, no
wall-clock read. It advances on event timestamps plus `drags.tick(System.nanoTime())`, which you call once
per frame. `tick` exists because the stream can go silent: cross the distance, then hold the pointer
perfectly still, and no further event arrives to promote the drag. It is optional — without it the gesture
still resolves correctly at release, just all at once.

Every drag event carries the position twice: `x`/`y` for hit-testing a drop target, and `offsetX`/`offsetY`
— motion accumulated since the press — for moving the dragged thing. They agree while unlocked; under
`PointerLockMode.RAW` only the offset moves.

It lives in `tactroller-api` and needs no native code, because a drag is a *gesture* derived from events the
API already produces — it therefore behaves identically on every platform for the same reason the event loop
does. It relies on pointer capture (motion and release follow the press, wherever the pointer goes), which
the delivery gate provides. It deliberately stops short of resolving a *drop target*: that means hit-testing
a scene graph this library cannot see, so the recognizer hands over the drop point and the consumer resolves
it.

Focus loss does not cancel a drag — motion and release are positional and keep arriving, so the gesture
still completes. Escape is the cancel path, and `DragEnded.cancelled()` is what separates it from a drop.

For drag-and-drop with *other applications* (files in from Explorer, payloads out to it), see
[docs/dnd-design.md](docs/dnd-design.md) — a different channel with no polled form, planned as a standalone
`tactroller-dnd` module rather than an `InputBackend` channel.

### Touchpad: raw contacts and gestures

A precision touchpad's fingers are available as raw contacts — `InputFrame.touchpadContacts()`,
`t.pollTouchpad()`, or `InputEvent.TouchpadChanged` from the event loop — and `TouchpadGesture` turns them into
pans, pinches (with rotation) and taps for any number of fingers from two up:

```java
TouchpadGesture gestures = new TouchpadGesture();       // 2mm threshold, 250ms taps

InputFrame f = t.snapshot();                            // per frame; or feed(InputEvent) from a listener/bus
for (GestureEvent g : gestures.feed(f)) {
    switch (g) {
        case GestureEvent.GestureUpdated u when u.kind() == GestureEvent.Kind.PINCH ->
                view.zoomAbout(u.x(), u.y(), u.scale());   // scale/rotation/dx/dy are since the last update
        case GestureEvent.GestureUpdated u when u.fingers() == 2 -> view.panBy(u.dx() * PX_PER_MM, u.dy() * PX_PER_MM);
        case GestureEvent.GestureEnded e when e.fingers() == 3 && Math.abs(e.velocityX()) > 150 -> flipPage(e.velocityX());
        case GestureEvent.Tapped tap when tap.fingers() == 3 -> showOverview();
        default -> { }
    }
}
```

- **Millimetres, not pixels.** Contacts carry `x`/`y` in mm on the surface (and `u`/`v` normalized 0–1), so
  thresholds and pinch distances mean the same thing on every pad. How far a view moves per mm is the
  consumer's sensitivity. A device that does not report its physical size is assumed 100mm wide.
- **One finger is the pointer.** Gestures need two or more; the OS already makes one finger motion and clicks.
- **The kind is decided once** — `PAN` or `PINCH` after 2mm of travel — so a pan never zooms and a zoom never
  drifts into a pan. A pinch is chosen when spread or twist changed by at least half as much as the centre moved.
- **A finger-count change ends a gesture**, and after a lift nothing new starts until at most one finger is left —
  otherwise the trailing fingers of a three-finger swipe would begin a two-finger one. `GestureEnded` carries the
  release velocity, for kinetic scrolling and swipes.
- **Taps** are a quick, still touch without a click; `fingers` is the most down at once.
- **Gestures carry the pointer position**, the point a pinch should zoom about.

It is **observation, not capture**: the OS keeps turning the touchpad into pointer motion, wheel scrolling (Windows
also synthesizes Ctrl+wheel for a pinch) and its own system gestures (three/four-finger swipes, if enabled in
Settings). A consumer that handles touchpad gestures should ignore the synthesized scroll while one is active.
Like the drag recognizer, `TouchpadGesture` lives in `tactroller-api`, so a pinch is the same pinch on every OS.

**Windows:** the RawInput hub registers the Digitizer/Touch Pad usage and decodes the HID reports through
`hid.dll`, learning each device's layout from its preparsed data. Most laptop pads use *hybrid reporting* (one
scan spread over several reports, only the first carrying the contact count); reports are assembled into whole
frames before anything is published. Contacts that stop reporting for 500ms (device unplugged, sleep mid-touch)
are dropped so a gesture cannot stay open forever. macOS and Linux report no contacts until their plumbing lands.

### Mouselook, scroll, window & focus

```java
try (Tactroller t = Tactroller.open()) {
    t.attach(NativeWindow.ofHwnd(hwnd));          // focus gating + client coords
    t.setCoordinateSpace(CoordinateSpace.CLIENT); // event/poll coords relative to client area

    // Mouselook — two modes, pick per your needs:
    t.lockPointer(PointerLockMode.RAW);           // raw device deltas (no accel, no edge clip)
    // t.lockPointer(PointerLockMode.RECENTER);   // hide + warp-to-center each drain

    while (running) {                              // per frame
        PointerDelta look = t.pollPointerDelta();  // relative motion since last frame
        ScrollDelta wheel = t.pollScroll();        // notches since last frame
    }
    t.unlockPointer();
}
```

| Concern | API | Windows implementation |
|---------|-----|------------------------|
| Relative mouse / pointer-lock | `lockPointer(RAW\|RECENTER)`, `pollPointerDelta()` | RawInput deltas, or hide + `SetCursorPos` recenter |
| Scroll wheel | `pollScroll()`, `InputEvent.Scrolled` | RawInput `WM_INPUT` wheel notches |
| Window-relative coords | `attach()`, `setCoordinateSpace(CLIENT)` | `ScreenToClient` |
| HiDPI / framebuffer coords | `contentScale()`, `setCoordinateSpace(FRAMEBUFFER)` | `GetDpiForWindow` |
| Focus gating | `setFocusGated(true)`, `InputEvent.FocusChanged` | `GetForegroundWindow` |
| Per-frame edges | `snapshot()` → `InputFrame.edges()` | RawInput key and button reports, queued; settled against polled state in the API layer |
| Modifiers | `modifiers()`, `InputFrame.hasModifier` | derived from held keys |

**Thread affinity:** the Windows backend runs its own RawInput message-only window on its own pump
thread — it does *not* depend on the host window or its event pump, and the delta/scroll
accumulators are drained via atomic swaps, so filling (pump thread) and draining (render thread) are
safe across threads. For an engine with its own render loop, **poll `snapshot()` per frame and don't
call `start()`**; `start()` is for retained-mode/event-driven consumers.

Scroll and RAW pointer-lock are served by a **message-only window registered for RawInput** on a
dedicated pump thread; its `WndProc` (an FFM upcall) only *accumulates* into atomic counters, which
the shared event loop drains — so events still come from one place (see below). macOS and Linux
expose the identical API and inherit safe defaults (no scroll, lock unsupported) until their native
plumbing lands. Text/character + IME events are not yet implemented.

**What the hub listens to is only what some window can use.** RawInput is registered `INPUTSINK` (a message-only
window is never in front), so Windows delivers every mouse move and keystroke on the desktop to the process, and each
one costs a wake and a read whether it was meant for it or not. So the hub narrows the registration as windows attach,
detach and come to the front: **nothing** while every attached window is one its application cloaked (a VexelRay
background run, which hears no real device anyway); the **keyboard** only while one of its windows is in the foreground
(a press is only ever queued then); and the **mouse** whenever a reachable window exists, in front or not, because the
click that activates a window and the wheel over a window the pointer only hovers both arrive before it is in front.
A backend with no window hears both, as before. `RawInputRegistrationTest` reads the registration back from Windows.

### Channel scope: the one rule to read before adding an input channel

`InputBackend` is a **per-window** abstraction: one instance per window, attached with `attach(NativeWindow)`.
Several OS input channels are not per-window, and **that mismatch is this codebase's most expensive bug
shape** — it has already produced one silent, hard-to-diagnose failure (a second window's backend stealing
RawInput from the first, so the first window's wheel and typing died with no error anywhere).

So every channel carries a declared **scope**, and the scope decides where its code lives and how its events
are routed:

| Channel | OS scope (Windows) | Where the code lives | Routing |
|---|---|---|---|
| Pointer position, buttons, key state | global (`GetCursorPos`, `GetAsyncKeyState` — polled) | per-window backend | positional / focal per event kind |
| Wheel, raw relative motion, typed text, key and button edges | **per-process** (RawInput: last registration wins) | `WindowsRawInputHub`, fanned to every backend | positional (wheel/motion/buttons), focal (text/keys) |
| Touchpad contacts | **per-process** (RawInput HID) | `WindowsRawInputHub` + `WindowsTouchpadDecoder`, fanned | positional, held by the touch until the surface clears |
| Focus (`GetForegroundWindow`) | per-window | per-window backend | always published |
| Pointer target (`WindowFromPoint` + client rect) | global read, per-window answer | per-window backend | n/a — it *is* the positional gate |
| Pointer lock, cursor clip/visibility | **global** (`ClipCursor`, `ShowCursor`, `SetCursorPos`) | per-window backend today; only one window may hold it | n/a |

Three rules follow:

1. **Process- or globally-scoped channels are owned once and fanned out.** They belong in the process hub
   (`WindowsRawInputHub`), never in the per-window backend. `RawInputScopeGuardTest` scans bytecode and fails
   the build if a process-scoped Win32 symbol is bound anywhere else, naming the symbol and the fix.
2. **Delivery is gated by event kind, in `InputPublisher` — the one seam.** Because the OS hands every window's
   share of a process-wide channel to every backend, publishing unfiltered puts one physical keystroke on two
   windows' buses. *Focal* events (keys, typed text) carry no position and are gated on `isFocused()`;
   *positional* events (wheel, pointer, buttons) are gated on `isPointerTarget()`. Windowless backends report
   `true` for both, so single-window and headless setups are unaffected.
3. **A gate answers the whole question, including occlusion.** Exactly one window is the pointer's target, and
   only the OS's stacking order says which — a consumer hit-tests its own tree and cannot see that another
   window is drawn over it. `isPointerTarget()` therefore asks both "is the cursor in my client rect?" *and*
   "is anything above me there?" (`WindowFromPoint`). Asking only the first is how one wheel notch came to
   scroll every overlapping window at once; `PointerTargetGateTest` stacks two real windows and holds that down.

When adding a channel, classify it **before** implementing: if the OS scope is wider than one window, it goes
in the hub and needs a routing decision. Adding a new process-scoped Win32 call also means adding its symbol to
the guard test's list.

### How events stay identical across OSes

The event loop lives in `tactroller-api`, not in the platform backends. It samples the backend
(`pollPointer` + `pollKeys`) at a fixed rate and derives press, release and move events from it.
That derivation is the *same code* on Windows, macOS and Linux, so there is no native event system
to drift between platforms. Backends may accelerate the snapshot (X11 reads the whole keyboard in one
`XQueryKeymap`) without changing the observable event semantics.

**No click is lost between two polls.** Polled state cannot show a press and release that both fell
between two samples, so a click quicker than a frame, and the second click of a double click, would
vanish. A backend that sees key and button reports as they happen queues them (`drainEdges()`; Windows
from RawInput, Linux from XI2 raw events while a window is attached), and `EdgeLedger` settles the queue against the poll: every queued edge that changes the
reported state is kept, in order, with its own time and pointer position; one that does not (a press of
what is already down, a release the poll already reported) is dropped; and whatever still differs from
the poll gets an edge at the end. The poll stays the authority on state, so a queue that lags the OS or
misses a report leaves nothing stuck, and a backend with no queue gets the plain diff of two polls.
`InputFrame.edges()` carries the result; the edge sets are its summary.

Add the API plus the host platform module as dependencies (or let the reactor build select them):

```xml
<dependency>
  <groupId>sibarum.tactroller</groupId>
  <artifactId>tactroller-api</artifactId>
  <version>1.0-SNAPSHOT</version>
</dependency>
<dependency>
  <groupId>sibarum.tactroller</groupId>
  <artifactId>tactroller-windows</artifactId> <!-- or -macos / -linux -->
  <version>1.0-SNAPSHOT</version>
</dependency>
```

## Clipboard

`tactroller-clipboard` is a **standalone** module — it depends on nothing (not even `tactroller-api`),
so a GUI can use it without the input subsystem. The host backend is picked at runtime from
`os.name`; Windows is implemented (`user32`/`kernel32`, `CF_UNICODETEXT`), macOS/Linux are stubs that
fail clearly until their bindings land.

```java
import sibarum.tactroller.clipboard.Clipboard;

try (Clipboard cb = Clipboard.open()) {
    cb.setText("copied");
    Optional<String> pasted = cb.getText();   // reads the real OS clipboard
    boolean has = cb.hasText();
}
```

Unlike the input backends (compile-time OS selection via Maven profiles), clipboard uses one
always-built module with a runtime OS factory — it binds only ever-present system libraries, so the
per-OS profile split would be overkill for four functions.

## Requirements

- JDK 25+ (Panama FFM is finalized; enforced by `maven-enforcer-plugin`).
- Run with `--enable-native-access=ALL-UNNAMED` (or the equivalent module directive) to silence the
  restricted-method warning.
- macOS additionally requires the process to hold Input-Monitoring (Accessibility) permission.

## Native-image

The GraalVM `native-maven-plugin` is preconfigured in the parent `pluginManagement`. Downcall
handles are created from constant `FunctionDescriptor`s, which native-image can register as FFM
downcall stubs; the `ServiceLoader` provider is picked up from `META-INF/services`. Add per-module
reachability metadata under `src/main/resources/META-INF/native-image/` when building images.
