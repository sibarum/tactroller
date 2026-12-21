package sibarum.tactroller.api;

/**
 * Why a key was released: the person let go of it, or this window stopped hearing it.
 *
 * <p>A release used to be inert, able only to end things nothing depended on (a held modifier, an auto-repeat), and so
 * a release made up when focus left was as good as a real one. A release that ends a hold is not inert: for a
 * push-to-talk key, a dead-man switch or a detonator, the release <em>is</em> the command, and one made up by focus
 * leaving must not fire it. The reason is carried on the release itself, so a consumer reading one event can tell.
 *
 * <p>A consumer that treats every release alike ignores it, through {@link InputSink#keyReleased(Key, long)}.
 */
public enum Release {

    /**
     * The key came up. Every release from an edge, and every release derived from a poll that says the key is up: the
     * key is up, whether or not its own message arrived.
     */
    LIFTED,

    /**
     * The window stopped hearing the key while it was still believed held, so the release was made up to keep state in
     * step: focus left, and the focal gate will drop the real release when it comes. The key may well still be down. A
     * consumer for which a release does something should treat this as a cancel, not as the person letting go.
     *
     * <p>A gamepad button is unwound the same way when focus leaves, and also when its pad is disconnected while it is
     * held: nobody let go of it, the window just stopped hearing it.
     */
    UNWOUND
}
