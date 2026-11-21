package sibarum.tactroller.clipboard.windows;

import sibarum.tactroller.clipboard.ClipboardBackend;
import sibarum.tactroller.clipboard.ClipboardException;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.Optional;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * Windows clipboard backend via Panama, binding {@code user32.dll} and {@code kernel32.dll}.
 *
 * <p>Text is exchanged as {@code CF_UNICODETEXT} (UTF-16LE) through a moveable global memory block:
 * reads {@code GlobalLock} the handle from {@code GetClipboardData}; writes {@code GlobalAlloc} a
 * block, fill it, and hand ownership to the system via {@code SetClipboardData}. HTML rides beside it as the
 * registered {@code "HTML Format"} (CF_HTML, {@link CfHtml}), written in the same open.
 */
public final class WindowsClipboardBackend implements ClipboardBackend {

    private static final int CF_UNICODETEXT = 13;
    private static final int GMEM_MOVEABLE = 0x0002;
    private static final int OPEN_RETRIES = 6;

    private Arena arena;
    private MethodHandle openClipboard;
    private MethodHandle closeClipboard;
    private MethodHandle emptyClipboard;
    private MethodHandle getClipboardData;
    private MethodHandle setClipboardData;
    private MethodHandle isClipboardFormatAvailable;
    private MethodHandle globalAlloc;
    private MethodHandle globalLock;
    private MethodHandle globalUnlock;
    private MethodHandle globalSize;
    /** The registered id of {@code "HTML Format"}, or 0 when it could not be registered. */
    private int htmlFormat;

    @Override
    public String name() {
        return "windows-user32";
    }

    @Override
    @SuppressWarnings("restricted")
    public void initialize() throws ClipboardException {
        try {
            arena = Arena.ofShared();
            Linker linker = Linker.nativeLinker();
            SymbolLookup user32 = SymbolLookup.libraryLookup("user32", arena);
            SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", arena);

            openClipboard = dc(linker, user32, "OpenClipboard", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            closeClipboard = dc(linker, user32, "CloseClipboard", FunctionDescriptor.of(JAVA_INT));
            emptyClipboard = dc(linker, user32, "EmptyClipboard", FunctionDescriptor.of(JAVA_INT));
            getClipboardData = dc(linker, user32, "GetClipboardData", FunctionDescriptor.of(ADDRESS, JAVA_INT));
            setClipboardData = dc(linker, user32, "SetClipboardData", FunctionDescriptor.of(ADDRESS, JAVA_INT, ADDRESS));
            isClipboardFormatAvailable = dc(linker, user32, "IsClipboardFormatAvailable", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
            globalAlloc = dc(linker, kernel32, "GlobalAlloc", FunctionDescriptor.of(ADDRESS, JAVA_INT, JAVA_LONG));
            globalLock = dc(linker, kernel32, "GlobalLock", FunctionDescriptor.of(ADDRESS, ADDRESS));
            globalUnlock = dc(linker, kernel32, "GlobalUnlock", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            globalSize = dc(linker, kernel32, "GlobalSize", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
            MethodHandle register = dc(linker, user32, "RegisterClipboardFormatW",
                    FunctionDescriptor.of(JAVA_INT, ADDRESS));
            try (Arena temp = Arena.ofConfined()) {
                String name = "HTML Format";
                MemorySegment wide = temp.allocate((name.length() + 1L) * 2L);
                for (int i = 0; i < name.length(); i++) {
                    wide.set(JAVA_SHORT, i * 2L, (short) name.charAt(i));
                }
                htmlFormat = (int) register.invokeExact(wide);
            } catch (Throwable t) {
                htmlFormat = 0;   // text still works; HTML is then neither written nor read
            }
        } catch (RuntimeException e) {
            throw new ClipboardException("Failed to bind Windows clipboard libraries", e);
        }
    }

    @Override
    public boolean hasText() throws ClipboardException {
        try {
            return (int) isClipboardFormatAvailable.invokeExact(CF_UNICODETEXT) != 0;
        } catch (Throwable t) {
            throw new ClipboardException("IsClipboardFormatAvailable failed", t);
        }
    }

    @Override
    @SuppressWarnings("restricted")
    public Optional<String> getText() throws ClipboardException {
        if (!hasText()) {
            return Optional.empty();
        }
        open();
        try {
            MemorySegment handle = (MemorySegment) getClipboardData.invokeExact(CF_UNICODETEXT);
            if (handle.equals(MemorySegment.NULL)) {
                return Optional.empty();
            }
            MemorySegment ptr = (MemorySegment) globalLock.invokeExact(handle);
            if (ptr.equals(MemorySegment.NULL)) {
                return Optional.empty();
            }
            try {
                long bytes = (long) globalSize.invokeExact(handle);
                MemorySegment data = MemorySegment.ofAddress(ptr.address()).reinterpret(bytes);
                long maxChars = bytes / 2;
                StringBuilder sb = new StringBuilder();
                for (long i = 0; i < maxChars; i++) {
                    short c = data.get(JAVA_SHORT, i * 2);
                    if (c == 0) {
                        break;
                    }
                    sb.append((char) c);
                }
                return Optional.of(sb.toString());
            } finally {
                int ignored = (int) globalUnlock.invokeExact(handle);
            }
        } catch (Throwable t) {
            throw new ClipboardException("Failed to read clipboard text", t);
        } finally {
            closeQuietly();
        }
    }

    @Override
    public void setText(String text) throws ClipboardException {
        setFormats(text, null);
    }

    /**
     * {@code CF_UNICODETEXT} always and {@code "HTML Format"} when {@code html} is given, in one open: a reader never
     * sees the text of one copy beside the HTML of another.
     */
    @Override
    @SuppressWarnings("restricted")
    public void setFormats(String text, String html) throws ClipboardException {
        open();
        try {
            int emptied = (int) emptyClipboard.invokeExact();
            if (emptied == 0) {
                throw new ClipboardException("EmptyClipboard failed");
            }
            long bytes = (text.length() + 1L) * 2L;
            MemorySegment dst = block(bytes);
            for (int i = 0; i < text.length(); i++) {
                dst.set(JAVA_SHORT, i * 2L, (short) text.charAt(i));
            }
            dst.set(JAVA_SHORT, text.length() * 2L, (short) 0);
            put(CF_UNICODETEXT);
            if (html != null && htmlFormat != 0) {
                byte[] payload = CfHtml.encode(html);
                MemorySegment h = block(payload.length + 1L);
                MemorySegment.copy(MemorySegment.ofArray(payload), 0, h, 0, payload.length);
                h.set(JAVA_BYTE, payload.length, (byte) 0);
                put(htmlFormat);
            }
        } catch (ClipboardException e) {
            throw e;
        } catch (Throwable t) {
            throw new ClipboardException("Failed to write clipboard text", t);
        } finally {
            closeQuietly();
        }
    }

    /** The block being filled: allocated and locked by {@link #block}, unlocked and handed over by {@link #put}. */
    private MemorySegment filling;

    /** A moveable global block of {@code bytes}, locked, to fill and then {@link #put}. */
    @SuppressWarnings("restricted")
    private MemorySegment block(long bytes) throws Throwable {
        MemorySegment hMem = (MemorySegment) globalAlloc.invokeExact(GMEM_MOVEABLE, bytes);
        if (hMem.equals(MemorySegment.NULL)) {
            throw new ClipboardException("GlobalAlloc failed");
        }
        MemorySegment ptr = (MemorySegment) globalLock.invokeExact(hMem);
        if (ptr.equals(MemorySegment.NULL)) {
            throw new ClipboardException("GlobalLock failed");
        }
        filling = hMem;
        return MemorySegment.ofAddress(ptr.address()).reinterpret(bytes);
    }

    /** Unlock the block {@link #block} made and give it to the clipboard as {@code format}. */
    private void put(int format) throws Throwable {
        MemorySegment hMem = filling;
        filling = null;
        int ignored = (int) globalUnlock.invokeExact(hMem);
        // On success the system owns hMem; do not free it.
        MemorySegment result = (MemorySegment) setClipboardData.invokeExact(format, hMem);
        if (result.equals(MemorySegment.NULL)) {
            throw new ClipboardException("SetClipboardData failed");
        }
    }

    /** The copied fragment of the clipboard's {@code "HTML Format"}, when it has one. */
    @Override
    @SuppressWarnings("restricted")
    public Optional<String> getHtml() throws ClipboardException {
        try {
            if (htmlFormat == 0 || (int) isClipboardFormatAvailable.invokeExact(htmlFormat) == 0) {
                return Optional.empty();
            }
        } catch (Throwable t) {
            throw new ClipboardException("IsClipboardFormatAvailable failed", t);
        }
        open();
        try {
            MemorySegment handle = (MemorySegment) getClipboardData.invokeExact(htmlFormat);
            if (handle.equals(MemorySegment.NULL)) {
                return Optional.empty();
            }
            MemorySegment ptr = (MemorySegment) globalLock.invokeExact(handle);
            if (ptr.equals(MemorySegment.NULL)) {
                return Optional.empty();
            }
            try {
                long bytes = (long) globalSize.invokeExact(handle);
                byte[] payload = MemorySegment.ofAddress(ptr.address()).reinterpret(bytes).toArray(JAVA_BYTE);
                return Optional.of(CfHtml.fragment(payload));
            } finally {
                int ignored = (int) globalUnlock.invokeExact(handle);
            }
        } catch (Throwable t) {
            throw new ClipboardException("Failed to read the clipboard's HTML", t);
        } finally {
            closeQuietly();
        }
    }

    /** Open the clipboard, retrying briefly since another process may hold it transiently. */
    private void open() throws ClipboardException {
        Throwable last = null;
        for (int i = 0; i < OPEN_RETRIES; i++) {
            try {
                if ((int) openClipboard.invokeExact(MemorySegment.NULL) != 0) {
                    return;
                }
            } catch (Throwable t) {
                last = t;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new ClipboardException("OpenClipboard failed (clipboard busy)", last);
    }

    private void closeQuietly() {
        try {
            int ignored = (int) closeClipboard.invokeExact();
        } catch (Throwable ignored) {
            // best effort
        }
    }

    @Override
    public void close() {
        if (arena != null) {
            arena.close();
            arena = null;
        }
    }

    @SuppressWarnings("restricted")
    private static MethodHandle dc(Linker linker, SymbolLookup lib, String symbol, FunctionDescriptor fd) {
        return linker.downcallHandle(lib.findOrThrow(symbol), fd);
    }
}
