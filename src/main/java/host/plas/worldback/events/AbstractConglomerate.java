package host.plas.worldback.events;

import gg.drak.thebase.events.BaseEventHandler;
import host.plas.bou.events.ListenerConglomerate;
import host.plas.worldback.WorldBack;
import org.bukkit.Bukkit;

/**
 * Base class for the plugin's event listeners, bundling the two registrations every listener here
 * needs: the Bukkit event bus and BOU's own {@link BaseEventHandler} bus.
 * <p>
 * <b>Constructing a subclass registers it.</b> The constructor calls {@link #register()}, so there
 * is no separate registration step and the returned reference may be discarded — {@code new
 * MainListener()} on its own is a complete installation. The corollary is the trap: constructing
 * the same listener twice registers its handlers twice and every event is then handled twice.
 * Instantiate each subclass exactly once, at startup.
 * <p>
 * Registration binds to {@code WorldBack.getInstance()}, so this must not be constructed before
 * that instance is set in {@code onBaseEnabled()}.
 *
 * @see ListenerConglomerate
 */
public class AbstractConglomerate implements ListenerConglomerate {
    /**
     * Creates <i>and registers</i> this listener — see the class documentation; the side effect is
     * the point of the constructor, not an incidental detail.
     */
    public AbstractConglomerate() {
        register();
    }

    /**
     * Registers this listener on both event buses and logs that it did.
     * <p>
     * Both are needed because the two are independent: {@code registerEvents} covers standard
     * Bukkit {@code @EventHandler} methods, while {@link BaseEventHandler#bake} wires up BOU's
     * own event types. Registering only one silently leaves the other half of a listener's
     * handlers dormant.
     * <p>
     * Called automatically by the constructor; calling it again on an already-registered instance
     * double-registers its handlers.
     */
    public void register() {
        Bukkit.getPluginManager().registerEvents(this, WorldBack.getInstance());
        BaseEventHandler.bake(this, WorldBack.getInstance());
        WorldBack.getInstance().logInfo("Registered listeners for: &c" + this.getClass().getSimpleName());
    }
}
