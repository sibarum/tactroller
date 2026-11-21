package sibarum.tactroller.api;

/**
 * One position the pointer passed through between two samples, with when it was there: what pointer history keeps
 * ({@link Tactroller#pointerHistory(boolean)}), so a consumer that wants every point (a drawing app's stroke) is not
 * handed only where the pointer was once a frame.
 *
 * @param x               position, in the space it was reported in (screen pixels from a backend, the configured
 *                        {@link CoordinateSpace} in an {@link InputFrame})
 * @param y               position, in the same space
 * @param timestampNanos  when, in {@link System#nanoTime()} terms, to the platform's resolution (a millisecond on
 *                        Windows)
 */
public record PointerSample(int x, int y, long timestampNanos) {
}
