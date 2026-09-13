package host.plas.worldback.tickers;

import host.plas.bou.scheduling.BaseRunnable;
import host.plas.worldback.data.PlayerData;
import host.plas.worldback.data.PlayerManager;
import org.bukkit.Bukkit;

import java.util.concurrent.atomic.AtomicBoolean;

public class SaveTicker extends BaseRunnable {
    public static AtomicBoolean isRunning = new AtomicBoolean(false);

    public SaveTicker() {
        super(0, 20 * 10); // Every 10 seconds

        isRunning.set(false);
    }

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
