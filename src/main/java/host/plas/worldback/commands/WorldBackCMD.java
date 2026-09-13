package host.plas.worldback.commands;

import gg.drak.thebase.async.AsyncUtils;
import host.plas.bou.commands.CommandContext;
import host.plas.bou.commands.SimplifiedCommand;
import host.plas.bou.scheduling.TaskManager;
import host.plas.worldback.WorldBack;
import host.plas.worldback.events.MainListener;
import host.plas.worldback.data.PlayerData;
import host.plas.worldback.data.PlayerManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.concurrent.ConcurrentSkipListSet;

/**
 * {@code /worldback <world> <player>} -- sends a player to their remembered spot in a world,
 * or to that world's spawn if nothing is remembered for them there.
 * <p>
 * Unlike a passive world change, this is an explicit request, so the spawn fallback applies.
 * The player's current position is recorded first, so they can be sent back later.
 * <p>
 * Permission comes from plugin.yml as {@code worldback.commands.worldback}. Arguments are
 * 0-indexed excluding the command name, so {@code <world>} is argument 0.
 */
public class WorldBackCMD extends SimplifiedCommand {
    /**
     * Registers the command. BOU's {@link SimplifiedCommand} self-registers from its
     * constructor, so merely constructing this makes {@code /worldback} live.
     */
    public WorldBackCMD() {
        super("worldback", WorldBack.getInstance());
    }

    /**
     * Handles {@code /worldback <world> <player>}.
     *
     * @param ctx the invocation, from which the world and target player are read
     * @return {@code true} once the teleport has been scheduled; {@code false} on bad usage,
     *         an unknown world, or an offline player
     */
    @Override
    public boolean command(CommandContext ctx) {
        if (! ctx.isArgUsable(1)) {
            ctx.sendMessage("&cUsage: /worldback <world> <player>");
            return false;
        }

        String worldName = ctx.getStringArg(0);

        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            ctx.sendMessage("&cWorld not found.");
            return false;
        }

        Player player = ctx.getPlayerArg(1).orElse(null);
        if (player == null) {
            ctx.sendMessage("&cPlayer not found.");
            return false;
        }

        // Snapshot where the player is leaving from, on the main thread, so that
        // sending them elsewhere still records a return point for their current world.
        Location origin = player.getLocation();

        AsyncUtils.executeAsync(() -> {
            // AsyncUtils swallows anything thrown in here into a future nobody inspects, so
            // without this catch a failure is completely silent -- no message, no movement,
            // no log line. Report it instead of leaving the sender guessing.
            try {
                PlayerData data = PlayerManager.getOrCreatePlayer(player);
                data.waitUntilFullyLoaded();

                // Resolve the destination BEFORE recording the origin: when the player is
                // already in the target world, putWorldLoc would overwrite the remembered
                // spot with where they are standing, and they would "teleport" nowhere.
                Location destination = data.getWorldLoc(world);

                data.putWorldLoc(origin);

                if (destination == null) {
                    // Nothing remembered for this world -- an explicit request still goes
                    // somewhere, so fall back to the world's spawn.
                    destination = WorldBack.getMainConfig().getSpawnLocation(world);
                }

                final Location finalDestination = destination;

                // This teleport crosses worlds and would otherwise be intercepted by
                // MainListener.onChangedWorld, which would move the player a second time.
                // The teleport is scheduled rather than immediate, so the suppression is
                // lifted on a later tick -- clearing it inline would race the world change.
                MainListener.suppressWorldChange(player.getUniqueId());
                TaskManager.runTask(() -> {
                    TaskManager.teleport(player, finalDestination);
                    TaskManager.runTaskLater(() -> MainListener.allowWorldChange(player.getUniqueId()), 20L);

                    ctx.sendMessage("&eSent &a" + player.getName() + " &eback to &d" + world.getName() + "&7.");
                });

                data.save();
            } catch (Throwable e) {
                WorldBack.getInstance().logWarning("Failed to run /worldback for " + player.getName(), e);
                ctx.sendMessage("&cSomething went wrong sending " + player.getName() + " to that world. Check the console.");
            }
        });

        return true;
    }

    /**
     * Completes loaded world names at argument 0 and online player names at argument 1,
     * filtered by what has been typed so far.
     *
     * @param ctx the invocation being completed
     * @return the matching suggestions
     */
    @Override
    public ConcurrentSkipListSet<String> tabComplete(CommandContext ctx) {
        ConcurrentSkipListSet<String> completions = new ConcurrentSkipListSet<>();

        if (ctx.getArgCount() <= 1) {
            String partialWorld = ctx.getStringArg(0).toLowerCase();
            for (World world : Bukkit.getWorlds()) {
                if (world.getName().toLowerCase().startsWith(partialWorld)) {
                    completions.add(world.getName());
                }
            }
        } else if (ctx.getArgCount() == 2) {
            String partialPlayer = ctx.getStringArg(1).toLowerCase();
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player.getName().toLowerCase().startsWith(partialPlayer)) {
                    completions.add(player.getName());
                }
            }
        }

        return completions;
    }
}
