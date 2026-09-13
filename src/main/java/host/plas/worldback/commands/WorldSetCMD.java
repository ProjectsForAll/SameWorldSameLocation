package host.plas.worldback.commands;

import gg.drak.thebase.async.AsyncUtils;
import host.plas.bou.commands.CommandContext;
import host.plas.bou.commands.SimplifiedCommand;
import host.plas.bou.scheduling.TaskManager;
import host.plas.worldback.WorldBack;
import host.plas.worldback.data.PlayerData;
import host.plas.worldback.data.PlayerManager;
import host.plas.worldback.data.WorldBackSet;
import host.plas.worldback.data.WorldSetManager;
import host.plas.worldback.events.MainListener;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * {@code /worldset <create|add|remove|join|teleport|spawnpoint> ...} -- manages WorldSets and
 * moves players into them.
 * <p>
 * A WorldSet groups worlds that belong together (typically an overworld/nether/end trio); they
 * share a respawn point and a per-player "last world visited" pointer. Definitions live in
 * config.yml rather than the database.
 * <p>
 * Permission comes from plugin.yml as {@code worldback.commands.worldset}. Arguments are
 * 0-indexed excluding the command name, so in {@code /worldset create foo}, {@code create} is
 * argument 0 and {@code foo} is argument 1.
 */
public class WorldSetCMD extends SimplifiedCommand {
    /**
     * Registers the command. BOU's {@link SimplifiedCommand} self-registers from its
     * constructor, so merely constructing this makes {@code /worldset} live.
     */
    public WorldSetCMD() {
        super("worldset", WorldBack.getInstance());
    }

    /**
     * Dispatches to the appropriate subcommand handler.
     *
     * @param ctx the invocation, whose argument 0 selects the subcommand
     * @return whatever the subcommand returns, or {@code false} for missing or unknown
     *         subcommands
     */
    @Override
    public boolean command(CommandContext ctx) {
        if (!ctx.isArgUsable(0)) {
            ctx.sendMessage("&cUsage: /worldset <create|add|remove|join|teleport|spawnpoint> [args]");
            return false;
        }

        String subCommand = ctx.getStringArg(0).toLowerCase();

        switch (subCommand) {
            case "create":
                return handleCreate(ctx);
            case "add":
                return handleAdd(ctx);
            case "remove":
                return handleRemove(ctx);
            case "join":
                return handleJoin(ctx);
            case "tp":
            case "teleport":
                return handleTeleport(ctx);
            case "spawnpoint":
                return handleSpawnpoint(ctx);
            default:
                ctx.sendMessage("&cUnknown subcommand. Use: create, add, remove, join, spawnpoint");
                return false;
        }
    }

    /**
     * {@code /worldset create <name>} -- creates an empty WorldSet and writes it to config.yml.
     * Worlds are added afterwards with {@code /worldset add}.
     *
     * @param ctx the invocation
     * @return {@code false} on bad usage or if a set by that name already exists
     */
    private boolean handleCreate(CommandContext ctx) {
        if (! ctx.isArgUsable(1)) {
            ctx.sendMessage("&cUsage: /worldset create <name>");
            return false;
        }

        String name = ctx.getStringArg(1);
        
        if (WorldSetManager.getWorldSet(name).isPresent()) {
            ctx.sendMessage("&cWorldSet '" + name + "' already exists.");
            return false;
        }

        WorldSetManager.createWorldSet(name);
        ctx.sendMessage("&cWorldSet &7'&d" + name + "&7' &ecreated successfully&7.");
        return true;
    }

    /**
     * {@code /worldset add <name> <world>} -- adds a loaded world to a WorldSet.
     * <p>
     * The world must currently be loaded, so that typos are caught rather than silently
     * written into config.yml.
     *
     * @param ctx the invocation
     * @return {@code false} on bad usage, an unknown set, or an unknown world
     */
    private boolean handleAdd(CommandContext ctx) {
        if (!ctx.isArgUsable(2)) {
            ctx.sendMessage("&cUsage: /worldset add <name> <world>");
            return false;
        }

        String name = ctx.getStringArg(1);
        String worldName = ctx.getStringArg(2);

        Optional<WorldBackSet> worldSetOpt = WorldSetManager.getWorldSet(name);
        if (worldSetOpt.isEmpty()) {
            ctx.sendMessage("&cWorldSet '" + name + "' not found.");
            return false;
        }

        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            ctx.sendMessage("&cWorld '" + worldName + "' not found.");
            return false;
        }

        WorldBackSet worldBackSet = worldSetOpt.get();
        boolean added = worldBackSet.addWorld(worldName);
        WorldSetManager.saveWorldSet(worldBackSet);
        if (added) {
            ctx.sendMessage("&eAdded world &7'&d" + worldName + "&7' &eto &cWorldSet &7'&d" + name + "&7'.");
        } else {
            ctx.sendMessage("&cWorld '" + worldName + "' is already in WorldSet '" + name + "'.");
        }
        return true;
    }

    /**
     * {@code /worldset remove <name> <world>} -- removes a world from a WorldSet.
     * <p>
     * Works on the stored name, so a world that no longer loads can still be removed. Players'
     * saved locations in that world are untouched; only the grouping changes.
     *
     * @param ctx the invocation
     * @return {@code false} on bad usage or an unknown set
     */
    private boolean handleRemove(CommandContext ctx) {
        if (!ctx.isArgUsable(2)) {
            ctx.sendMessage("&cUsage: /worldset remove <name> <world>");
            return false;
        }

        String name = ctx.getStringArg(1);
        String worldName = ctx.getStringArg(2);

        Optional<WorldBackSet> worldSetOpt = WorldSetManager.getWorldSet(name);
        if (worldSetOpt.isEmpty()) {
            ctx.sendMessage("&cWorldSet '" + name + "' not found.");
            return false;
        }

        WorldBackSet worldBackSet = worldSetOpt.get();
        if (worldBackSet.removeWorld(worldName)) {
            WorldSetManager.saveWorldSet(worldBackSet);
            ctx.sendMessage("&eRemoved world &7'&d" + worldName + "&7' &efrom &cWorldSet &7'&d" + name + "&7'.");
        } else {
            ctx.sendMessage("&cWorld '" + worldName + "' is not in WorldSet '" + name + "'.");
        }
        return true;
    }

    /**
     * {@code /worldset join <name> (<player>)} -- sends a player into a WorldSet, at the best
     * position available.
     * <p>
     * Tries, in order: their remembered spot in the set's last-visited world; their remembered
     * spot in any member world; the set's effective spawnpoint (manual if configured, else the
     * first overworld member's spawn); and finally any loaded member's spawn. Omitting the
     * player targets the sender, which then requires a player sender.
     * <p>
     * Suppresses {@link MainListener#onChangedWorld} around the teleport so the chosen
     * destination is not immediately overridden.
     *
     * @param ctx the invocation
     * @return {@code false} on bad usage, an unknown set, an offline target, or a console
     *         sender with no player argument
     */
    private boolean handleJoin(CommandContext ctx) {
        if (!ctx.isArgUsable(1)) {
            ctx.sendMessage("&cUsage: /worldset join <name> [player]");
            return false;
        }

        String name = ctx.getStringArg(1);
        
        // Get target player - either from argument or command sender
        Player targetPlayer = null;
        if (ctx.isArgUsable(2)) {
            // Player argument provided
            targetPlayer = ctx.getPlayerArg(2).orElse(null);
            if (targetPlayer == null) {
                ctx.sendMessage("&cPlayer not found.");
                return false;
            }
        } else {
            // No player argument - use command sender
            targetPlayer = ctx.getPlayer().orElse(null);
            if (targetPlayer == null) {
                ctx.sendMessage("&cThis command can only be used by players or you must specify a player.");
                return false;
            }
        }
        
        final Player player = targetPlayer;

        Optional<WorldBackSet> worldSetOpt = WorldSetManager.getWorldSet(name);
        if (worldSetOpt.isEmpty()) {
            ctx.sendMessage("&cWorldSet '" + name + "' not found.");
            return false;
        }

        WorldBackSet worldBackSet = worldSetOpt.get();
        
        // Teleport to last location in any world in this WorldSet
        AsyncUtils.executeAsync(() -> {
            PlayerData data = PlayerManager.getOrCreatePlayer(player);
            data.waitUntilFullyLoaded();
            
            Location targetLoc = null;
            
            // First, try to find location in the last world for this WorldSet
            String lastWorldName = data.getLastWorldForWorldSet(name);
            if (lastWorldName != null) {
                World lastWorld = Bukkit.getWorld(lastWorldName);
                if (lastWorld != null && worldBackSet.containsWorld(lastWorld)) {
                    targetLoc = data.getWorldLoc(lastWorld);
                }
            }
            
            // If no location found in last world, check all worlds in WorldSet for any saved location
            if (targetLoc == null) {
                for (String worldName : worldBackSet.getWorldNames()) {
                    World w = Bukkit.getWorld(worldName);
                    if (w != null) {
                        Location loc = data.getWorldLoc(w);
                        if (loc != null) {
                            targetLoc = loc;
                            // Update last world to this one since we're using it
                            data.setLastWorldForWorldSet(name, worldName);
                            break;
                        }
                    }
                }
            }
            
            // Nothing remembered anywhere in the set -- use its spawnpoint, which falls back
            // to the first overworld member's spawn when none was set manually.
            if (targetLoc == null) {
                targetLoc = worldBackSet.getEffectiveSpawnpoint();
            }

            // Last resort: the set has no loaded overworld, so take any loaded member's spawn.
            if (targetLoc == null) {
                for (String worldName : worldBackSet.getWorldNames()) {
                    World w = Bukkit.getWorld(worldName);
                    if (w != null) {
                        targetLoc = WorldBack.getMainConfig().getSpawnLocation(w);
                        break;
                    }
                }
            }

            if (targetLoc != null) {
                final Location finalLoc = targetLoc;
                final boolean isOtherPlayer = ctx.isArgUsable(2);
                // Keep MainListener.onChangedWorld from overriding the destination chosen
                // above; it is lifted a second later, once the teleport has taken effect.
                MainListener.suppressWorldChange(player.getUniqueId());
                TaskManager.runTask(() -> {
                    TaskManager.teleport(player, finalLoc);
                    TaskManager.runTaskLater(() -> MainListener.allowWorldChange(player.getUniqueId()), 20L);
                    if (isOtherPlayer) {
                        ctx.sendMessage("&eTeleported &a" + player.getName() + " &eto &cWorldSet &7'&d" + name + "&7'.");
                    } else {
                        ctx.sendMessage("&eTeleported to &cWorldSet &7'&d" + name + "&7'.");
                    }
                });
                data.save(); // Save if we updated lastWorldPerWorldSet
            } else {
                ctx.sendMessage("&cCould not find a valid location in WorldSet '" + name + "'.");
            }
        });

        return true;
    }

    /**
     * {@code /worldset spawnpoint <name>} -- sets a WorldSet's shared respawn point to the
     * sender's current position.
     * <p>
     * This is where {@link MainListener#onRespawn} sends players who die anywhere in the set,
     * unless they have a bed or respawn anchor. There is no coordinate-argument form, so a
     * player sender is required.
     *
     * @param ctx the invocation
     * @return {@code false} on bad usage, an unknown set, or a non-player sender
     */
    private boolean handleSpawnpoint(CommandContext ctx) {
        if (!ctx.isArgUsable(1)) {
            ctx.sendMessage("&cUsage: /worldset spawnpoint <name>");
            return false;
        }

        String name = ctx.getStringArg(1);

        Optional<WorldBackSet> worldSetOpt = WorldSetManager.getWorldSet(name);
        if (!worldSetOpt.isPresent()) {
            ctx.sendMessage("&cWorldSet '" + name + "' not found.");
            return false;
        }

        WorldBackSet worldBackSet = worldSetOpt.get();
        
        // The spawnpoint is always taken from the sender's current position; there is no
        // coordinate-argument form, so the command requires a player sender.
        Player player = ctx.getPlayer().orElse(null);
        if (player == null) {
            ctx.sendMessage("&cThis command must be run by a player to use their current location.");
            return false;
        }

        Location spawnpoint = player.getLocation();

        worldBackSet.setSpawnpoint(spawnpoint);
        WorldSetManager.saveWorldSet(worldBackSet);
        ctx.sendMessage("&eSet spawnpoint for &cWorldSet &7'&d" + name + "&7' &eat &a" +
                       spawnpoint.getWorld().getName() + " &7(&b" +
                       (int)spawnpoint.getX() + "&7, &b" +
                       (int)spawnpoint.getY() + "&7, &b" +
                       (int)spawnpoint.getZ() + "&7).");
        return true;
    }

    /**
     * {@code /worldset teleport <name> (<player>)} (also {@code tp}) -- sends a player into a
     * WorldSet, recording which member world they landed in.
     * <p>
     * Resolves the destination the same way {@link #handleJoin} does, and additionally updates
     * the player's last-world pointer for the set, so a later {@code join} returns them here.
     * <p>
     * Suppresses {@link MainListener#onChangedWorld} around the teleport so the chosen
     * destination is not immediately overridden.
     *
     * @param ctx the invocation
     * @return {@code false} on bad usage, an unknown set, an offline target, or a console
     *         sender with no player argument
     */
    private boolean handleTeleport(CommandContext ctx) {
        if (!ctx.isArgUsable(1)) {
            ctx.sendMessage("&cUsage: /worldset teleport <name> [player]");
            return false;
        }

        String name = ctx.getStringArg(1);
        Optional<WorldBackSet> worldSetOpt = WorldSetManager.getWorldSet(name);
        if (worldSetOpt.isEmpty()) {
            ctx.sendMessage("&cWorldSet '" + name + "' not found.");
            return false;
        }

        WorldBackSet worldBackSet = worldSetOpt.get();
        
        // Get target player - either from argument or command sender
        Player targetPlayer = null;
        if (ctx.isArgUsable(2)) {
            // Player argument provided
            targetPlayer = ctx.getPlayerArg(2).orElse(null);
            if (targetPlayer == null) {
                ctx.sendMessage("&cPlayer not found.");
                return false;
            }
        } else {
            // No player argument - use command sender
            targetPlayer = ctx.getPlayer().orElse(null);
            if (targetPlayer == null) {
                ctx.sendMessage("&cThis command can only be used by players or you must specify a player.");
                return false;
            }
        }
        
        final Player player = targetPlayer;

        // Teleport to last location in any world in this WorldSet
        AsyncUtils.executeAsync(() -> {
            PlayerData data = PlayerManager.getOrCreatePlayer(player);
            data.waitUntilFullyLoaded();
            
            Location targetLoc = null;
            String targetWorldName = null;

            // First, try to find location in the last world for this WorldSet
            String lastWorldName = data.getLastWorldForWorldSet(name);
            if (lastWorldName != null) {
                World lastWorld = Bukkit.getWorld(lastWorldName);
                if (lastWorld != null && worldBackSet.containsWorld(lastWorld)) {
                    Location loc = data.getWorldLoc(lastWorld);
                    if (loc != null) {
                        targetLoc = loc;
                        targetWorldName = lastWorldName;
                    }
                }
            }

            // If no location found in last world, check all worlds in WorldSet
            // for any saved location
            if (targetLoc == null) {
                for (String worldName : worldBackSet.getWorldNames()) {
                    World w = Bukkit.getWorld(worldName);
                    if (w != null) {
                        Location loc = data.getWorldLoc(w);
                        if (loc != null) {
                            targetLoc = loc;
                            targetWorldName = worldName;
                            break;
                        }
                    }
                }
            }

            // Nothing remembered anywhere in the set -- use its spawnpoint, which falls back
            // to the first overworld member's spawn when none was set manually.
            if (targetLoc == null) {
                Location effectiveSpawn = worldBackSet.getEffectiveSpawnpoint();
                if (effectiveSpawn != null) {
                    targetLoc = effectiveSpawn;
                    // Track the world we actually land in, so a later join returns here.
                    if (effectiveSpawn.getWorld() != null) {
                        targetWorldName = effectiveSpawn.getWorld().getName();
                    }
                }
            }

            // Last resort: the set has no loaded overworld, so take any loaded member's spawn.
            if (targetLoc == null) {
                for (String worldName : worldBackSet.getWorldNames()) {
                    World w = Bukkit.getWorld(worldName);
                    if (w != null) {
                        targetLoc = WorldBack.getMainConfig().getSpawnLocation(w);
                        targetWorldName = worldName;
                        break;
                    }
                }
            }
            
            if (targetLoc != null) {
                final Location finalLoc = targetLoc;
                final boolean isOtherPlayer = ctx.isArgUsable(2);
                if (targetWorldName != null) {
                    data.setLastWorldForWorldSet(name, targetWorldName);
                }
                // Keep MainListener.onChangedWorld from overriding the destination chosen
                // above; it is lifted a second later, once the teleport has taken effect.
                MainListener.suppressWorldChange(player.getUniqueId());
                TaskManager.runTask(() -> {
                    TaskManager.teleport(player, finalLoc);
                    TaskManager.runTaskLater(() -> MainListener.allowWorldChange(player.getUniqueId()), 20L);
                    if (isOtherPlayer) {
                        ctx.sendMessage("&eTeleported &a" + player.getName() + " &eto &cWorldSet &7'&d" + name + "&7'.");
                    } else {
                        ctx.sendMessage("&eTeleported to &cWorldSet &7'&d" + name + "&7'.");
                    }
                });
                data.save(); // Save if we updated lastWorldPerWorldSet
            } else {
                ctx.sendMessage("&cCould not find a valid location in WorldSet '" + name + "'.");
            }
        });

        return true;
    }

    /**
     * Completes subcommands at argument 0, WorldSet names at argument 1, and then either world
     * names ({@code add}/{@code remove}) or online player names ({@code join}/{@code teleport})
     * at argument 2.
     *
     * @param ctx the invocation being completed
     * @return the matching suggestions
     */
    @Override
    public ConcurrentSkipListSet<String> tabComplete(CommandContext ctx) {
        ConcurrentSkipListSet<String> completions = new ConcurrentSkipListSet<>();

        if (ctx.getArgCount() <= 1) {
            completions.add("create");
            completions.add("add");
            completions.add("remove");
            completions.add("join");
            completions.add("tp");
            completions.add("teleport");
            completions.add("spawnpoint");
        } else if (ctx.getArgCount() == 2) {
            String subCommand = ctx.getStringArg(0).toLowerCase();
            if (subCommand.equals("add") || subCommand.equals("remove") || subCommand.equals("spawnpoint") || 
                subCommand.equals("join") || subCommand.equals("tp") || subCommand.equals("teleport")) {
                completions.addAll(WorldSetManager.getAllWorldSetNames());
            }
        } else if (ctx.getArgCount() == 3) {
            String subCommand = ctx.getStringArg(0).toLowerCase();
            if (subCommand.equals("add") || subCommand.equals("remove")) {
                String partialWorld = ctx.getStringArg(2).toLowerCase();
                for (World world : Bukkit.getWorlds()) {
                    if (world.getName().toLowerCase().startsWith(partialWorld)) {
                        completions.add(world.getName());
                    }
                }
            } else if (subCommand.equals("join") || subCommand.equals("tp") || subCommand.equals("teleport")) {
                // Tab complete player names for join/teleport commands
                String partialPlayer = ctx.getStringArg(2).toLowerCase();
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (p.getName().toLowerCase().startsWith(partialPlayer)) {
                        completions.add(p.getName());
                    }
                }
            }
        }

        return completions;
    }
}