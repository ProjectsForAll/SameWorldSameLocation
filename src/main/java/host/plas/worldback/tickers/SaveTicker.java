package host.plas.worldback.tickers;

import host.plas.bou.scheduling.BaseRunnable;
import host.plas.worldback.data.PlayerData;
import host.plas.worldback.data.PlayerManager;
import org.bukkit.Bukkit;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Periodic autosave: every 10 seconds it snapshots each online player's current location into
 * their {@link PlayerData} and persists it, so a crash or hard shutdown loses at most one interval
 * of movement rather than the whole session.
 * <p>
 * <b>Threading:</b> {@link BaseRunnable} dispatches {@link #run()} through BOU's
 * {@code AsyncUtils}, i.e. off the main thread. That is what makes the blocking
 * {@code waitUntilFullyLoaded()} call inside {@link #run()} legal here — the same call from a
 * main-thread context would stall the server, since it busy-spins. Any code added to this class
 * must remain safe to run asynchronously; touching the Bukkit API directly from here is not, and
 * should be routed through BOU's {@code TaskManager} (the plugin targets Folia, where neither
 * {@code Bukkit.getScheduler()} nor {@code player.teleport()} is valid).
 *
 * @see PlayerData
 */
public class SaveTicker extends BaseRunnable {
    /**
     * Re-entrancy guard: set for the duration of a tick so that a run outlasting the 10-second
     * interval is skipped rather than overlapped, which would let two threads mutate the same
     * {@link PlayerData} concurrently. Being {@code static}, the guard is global rather than
     * per-instance — the constructor clears it so a plugin reload cannot leave it latched
     * {@code true} by an interrupted previous run and silently disable autosaving.
     */
    public static AtomicBoolean isRunning = new AtomicBoolean(false);

    /**
     * Schedules the ticker: no initial delay, then every 200 ticks (10 seconds).
     * <p>
     * {@link BaseRunnable}'s constructor registers the task with BOU's {@code TaskManager}, so
     * merely constructing a {@code SaveTicker} starts it — there is no separate start call.
     * Clears {@link #isRunning} for the reason documented on that field.
     */
    public SaveTicker() {
        super(0, 20 * 10); // Every 10 seconds

        isRunning.set(false);
    }

    /**
     * Snapshots and saves every online player's location for this tick.
     * <p>
     * Runs asynchronously (see the class docs) and is a no-op while a previous tick is still in
     * flight. For each player it waits for the asynchronous data load to finish <i>before</i>
     * recording the location: {@code PlayerData.augment()} replaces the {@code worldPlaces} map
     * wholesale when the load completes, so a location written beforehand would be silently
     * overwritten and the save would lose it. The wait is a busy-spin, which is only acceptable
     * because of this method's async dispatch.
     * <p>
     * {@link #isRunning} is cleared in a {@code finally} block so a throwing tick cannot latch the
     * guard and permanently stop autosaving.
     */
    @Override
    public void run() {
        if (isRunning.get()) return;

        isRunning.set(true);

        try {
            Bukkit.getOnlinePlayers().forEach(player -> {
                PlayerData data = PlayerManager.getOrCreatePlayer(player);
                // Wait before putting: augment() replaces worldPlaces wholesale once the
                // load completes, so a location stored beforehand would be discarded.
                data.waitUntilFullyLoaded();
                data.putWorldLoc(player.getLocation());
                data.save();
            });
        } finally {
            isRunning.set(false);
        }
    }
}
