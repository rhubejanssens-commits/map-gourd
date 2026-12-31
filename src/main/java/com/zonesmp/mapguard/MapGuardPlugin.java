package com.zonesmp.mapguard;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Directional;
import org.bukkit.block.BlockState;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.FallingBlock;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPistonEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class MapGuardPlugin extends JavaPlugin implements Listener, TabExecutor {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.builder()
            .character('&')
            .hexCharacter('#')
            .hexColors()
            .build();

    /** world name -> packed coordinates of blocks that players placed */
    private final Map<String, Set<Long>> placed = new HashMap<>();
    /** world name -> packed coordinates -> block data of the map block that was replaced */
    private final Map<String, Map<Long, String>> originals = new HashMap<>();
    private final Set<UUID> bypass = new HashSet<>();
    /** loose map blocks that a player may build over (they are restored afterwards) */
    private static final Set<Material> REPLACEABLE = EnumSet.of(
            Material.SHORT_GRASS, Material.FERN, Material.DEAD_BUSH, Material.SEAGRASS, Material.SNOW,
            Material.VINE, Material.GLOW_LICHEN, Material.HANGING_ROOTS, Material.LIGHT,
            Material.WATER, Material.LAVA, Material.FIRE, Material.SOUL_FIRE);
    private final Map<Material, Integer> autoRemove = new HashMap<>();
    private Set<String> worlds = new HashSet<>();
    private Set<Material> allowed = new HashSet<>();
    private Set<Material> playerMaterials = new HashSet<>();
    private File dataFile;
    private int maxBuildY = 320;
    private final List<int[]> noBuildZones = new ArrayList<>();
    /** x1,y1,z1,x2,y2,z2 around spawn, set with /mapguard setspawn */
    private int[] spawnZone;
    private String spawnWorld = "";

    private record ClearJob(World world, long key) { }

    private final ArrayDeque<ClearJob> clearQueue = new ArrayDeque<>();
    private BukkitTask clearTask;
    private BukkitTask autoClearTask;
    private long nextClear;
    private long lastWarned = -1;

    // ------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        getDataFolder().mkdirs();
        dataFile = new File(getDataFolder(), "placed-blocks.txt");
        loadFile();
        getServer().getPluginManager().registerEvents(this, this);
        var cmd = getCommand("mapguard");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
        setupAutoClear();
        // every 5 minutes: forget blocks that are gone, and save the list
        getServer().getScheduler().runTaskTimer(this, this::maintenance, 6000L, 6000L);
    }

    @Override
    public void onDisable() {
        if (getConfig().getBoolean("clear-on-shutdown", true)) {
            clearAll();
        }
        saveFile();
    }

    private void loadSettings() {
        worlds = new HashSet<>(getConfig().getStringList("worlds"));
        allowed = new HashSet<>();
        for (String s : getConfig().getStringList("placeable-materials")) {
            Material m = Material.matchMaterial(s);
            if (m != null) {
                allowed.add(m);
            } else {
                getLogger().warning("Unknown material in placeable-materials: " + s);
            }
        }
        maxBuildY = getConfig().getInt("max-build-y", 320);
        noBuildZones.clear();
        for (String z : getConfig().getStringList("no-build-zones")) {
            String[] part = z.replace(" ", "").split(",");
            if (part.length != 6) {
                getLogger().warning("Bad no-build-zones entry (need x1,y1,z1,x2,y2,z2): " + z);
                continue;
            }
            try {
                int[] v = new int[6];
                for (int i = 0; i < 6; i++) {
                    v[i] = Integer.parseInt(part[i]);
                }
                noBuildZones.add(new int[]{Math.min(v[0], v[3]), Math.min(v[1], v[4]), Math.min(v[2], v[5]),
                        Math.max(v[0], v[3]), Math.max(v[1], v[4]), Math.max(v[2], v[5])});
            } catch (NumberFormatException ex) {
                getLogger().warning("Bad number in no-build-zones entry: " + z);
            }
        }
        spawnZone = null;
        spawnWorld = getConfig().getString("spawn-protection.world", "");
        List<Integer> spawn = getConfig().getIntegerList("spawn-protection.zone");
        if (spawn.size() == 6) {
            spawnZone = spawn.stream().mapToInt(Integer::intValue).toArray();
        }
        playerMaterials = new HashSet<>();
        for (String name : getConfig().getStringList("player-materials")) {
            Material m = Material.matchMaterial(name);
            if (m != null) {
                playerMaterials.add(m);
            } else {
                getLogger().warning("Unknown material in player-materials: " + name);
            }
        }
        autoRemove.clear();
        ConfigurationSection sec = getConfig().getConfigurationSection("auto-remove");
        if (sec != null) {
            for (String key : sec.getKeys(false)) {
                Material m = Material.matchMaterial(key);
                int seconds = sec.getInt(key, 0);
                if (m != null && seconds > 0) {
                    autoRemove.put(m, seconds);
                }
            }
        }
    }

    // ------------------------------------------------------------ helpers

    private Component color(String text) {
        return LEGACY.deserialize(text == null ? "" : text);
    }

    private String msg(String key, String... replacements) {
        String s = getConfig().getString("messages." + key, key);
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            s = s.replace(replacements[i], replacements[i + 1]);
        }
        return s;
    }

    private void warn(Player p, String key) {
        p.sendActionBar(color(msg(key)));
    }

    /** Tells the player why it was denied, and logs the details to the console when debug is on. */
    private void deny(Player p, String key, Block b) {
        warn(p, key);
        if (getConfig().getBoolean("debug", false)) {
            getLogger().info("[debug] " + p.getName() + " was denied (" + key + ") at "
                    + b.getWorld().getName() + " " + b.getX() + "," + b.getY() + "," + b.getZ()
                    + " block=" + b.getType() + " tracked=" + isTracked(b) + " noBuild=" + noBuild(b)
                    + " guardedWorld=" + guarded(b.getWorld()));
        }
    }

    private boolean guarded(World w) {
        return worlds.isEmpty() || worlds.contains(w.getName());
    }

    /** True when players may not place blocks or liquids at this position. */
    private boolean noBuild(Block b) {
        if (b.getY() > maxBuildY) {
            return true;
        }
        int x = b.getX();
        int y = b.getY();
        int z = b.getZ();
        int[] s = spawnZone;
        if (s != null && b.getWorld().getName().equals(spawnWorld)
                && x >= s[0] && x <= s[3] && y >= s[1] && y <= s[4] && z >= s[2] && z <= s[5]) {
            return true;
        }
        for (int[] r : noBuildZones) {
            if (x >= r[0] && x <= r[3] && y >= r[1] && y <= r[4] && z >= r[2] && z <= r[5]) {
                return true;
            }
        }
        return false;
    }

    private boolean isBypass(Player p) {
        return bypass.contains(p.getUniqueId());
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (long) ((y + 2048) & 0xFFF);
    }

    private static int keyX(long k) {
        return ((int) ((k >> 38) & 0x3FFFFFF) << 6) >> 6;
    }

    private static int keyZ(long k) {
        return ((int) ((k >> 12) & 0x3FFFFFF) << 6) >> 6;
    }

    private static int keyY(long k) {
        return (int) (k & 0xFFF) - 2048;
    }

    private boolean isTracked(Block b) {
        Set<Long> set = placed.get(b.getWorld().getName());
        return set != null && set.contains(key(b.getX(), b.getY(), b.getZ()));
    }

    /** A block that players may break: tracked as player-placed, or a "player material" such as cobweb. */
    private boolean isPlayerBlock(Block b) {
        return isTracked(b) || playerMaterials.contains(b.getType());
    }

    private void track(Block b) {
        placed.computeIfAbsent(b.getWorld().getName(), k -> new HashSet<>())
                .add(key(b.getX(), b.getY(), b.getZ()));
    }

    private void untrack(Block b) {
        Set<Long> set = placed.get(b.getWorld().getName());
        if (set != null) {
            set.remove(key(b.getX(), b.getY(), b.getZ()));
        }
    }

    private boolean canReplace(Material m) {
        return getConfig().getBoolean("replace-map-blocks", true) && REPLACEABLE.contains(m);
    }

    private void remember(Block b, String data) {
        originals.computeIfAbsent(b.getWorld().getName(), k -> new HashMap<>())
                .put(key(b.getX(), b.getY(), b.getZ()), data);
    }

    private String takeOriginal(Block b) {
        Map<Long, String> m = originals.get(b.getWorld().getName());
        return m == null ? null : m.remove(key(b.getX(), b.getY(), b.getZ()));
    }

    /** Puts back the map block that stood here (or air if there was none). */
    private void restore(Block b) {
        String data = takeOriginal(b);
        if (data == null) {
            b.setType(Material.AIR, false);
            return;
        }
        try {
            b.setBlockData(Bukkit.createBlockData(data), false);
        } catch (IllegalArgumentException ex) {
            b.setType(Material.AIR, false);
        }
    }

    /** One tick later, puts the original block back if the spot is empty. */
    private void applyLater(Block b, String data) {
        if (data == null) {
            return;
        }
        getServer().getScheduler().runTaskLater(this, () -> {
            if (b.getType().isAir()) {
                try {
                    b.setBlockData(Bukkit.createBlockData(data), false);
                } catch (IllegalArgumentException ignored) {
                    // unknown block data, leave it empty
                }
            }
        }, 1L);
    }

    private Player playerOf(Entity e) {
        if (e instanceof Player p) {
            return p;
        }
        if (e instanceof Projectile proj && proj.getShooter() instanceof Player p) {
            return p;
        }
        return null;
    }

    private void scheduleAutoRemove(Block b, Material what) {
        Integer seconds = autoRemove.get(what);
        if (seconds == null) {
            return;
        }
        getServer().getScheduler().runTaskLater(this, () -> {
            if (isTracked(b) && b.getType() == what) {
                restore(b);
                untrack(b);
            }
        }, seconds * 20L);
    }

    private static Material liquidOf(Material bucket) {
        switch (bucket) {
            case WATER_BUCKET:
            case COD_BUCKET:
            case SALMON_BUCKET:
            case PUFFERFISH_BUCKET:
            case TROPICAL_FISH_BUCKET:
            case AXOLOTL_BUCKET:
            case TADPOLE_BUCKET:
                return Material.WATER;
            case LAVA_BUCKET:
                return Material.LAVA;
            case POWDER_SNOW_BUCKET:
                return Material.POWDER_SNOW;
            default:
                return null;
        }
    }

    // ------------------------------------------------------------ placing

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        Player p = e.getPlayer();
        Block b = e.getBlock();
        if (!guarded(b.getWorld()) || isBypass(p)) {
            return;
        }
        if (noBuild(b)) {
            e.setCancelled(true);
            deny(p, "no-build-here", b);
            return;
        }
        if (!allowed.isEmpty() && !allowed.contains(e.getBlockPlaced().getType())) {
            e.setCancelled(true);
            deny(p, "cannot-place", b);
            return;
        }
        // building over loose map blocks (grass, snow, water ...) is allowed, anything else is not
        Material old = e.getBlockReplacedState().getType();
        if (!old.isAir() && !isTracked(b) && !canReplace(old) && !playerMaterials.contains(old)) {
            e.setCancelled(true);
            deny(p, "cannot-place", b);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlaceDone(BlockPlaceEvent e) {
        Block b = e.getBlockPlaced();
        if (!guarded(b.getWorld()) || isBypass(e.getPlayer())) {
            return;
        }
        BlockState old = e.getBlockReplacedState();
        if (!old.getType().isAir() && !isTracked(b) && !playerMaterials.contains(old.getType())) {
            remember(b, old.getBlockData().getAsString());
        }
        track(b);
        scheduleAutoRemove(b, b.getType());
    }

    // ------------------------------------------------------------ breaking

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        Player p = e.getPlayer();
        Block b = e.getBlock();
        if (!guarded(b.getWorld()) || isBypass(p)) {
            return;
        }
        if (!isPlayerBlock(b)) {
            e.setCancelled(true);
            deny(p, "cannot-break", b);
            return;
        }
        if (!getConfig().getBoolean("drop-items", true)) {
            e.setDropItems(false);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreakDone(BlockBreakEvent e) {
        Block b = e.getBlock();
        if (guarded(b.getWorld())) {
            untrack(b);
            applyLater(b, takeOriginal(b));
        }
    }

    // ------------------------------------------------------------ buckets (water, lava)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent e) {
        Player p = e.getPlayer();
        Block b = e.getBlock();
        if (!guarded(b.getWorld()) || isBypass(p)) {
            return;
        }
        if (noBuild(b)) {
            e.setCancelled(true);
            deny(p, "no-build-here", b);
            return;
        }
        if (e.getBucket() == Material.LAVA_BUCKET && !getConfig().getBoolean("allow-lava", true)) {
            e.setCancelled(true);
            deny(p, "cannot-lava", b);
            return;
        }
        Material cur = b.getType();
        if (!isTracked(b) && !cur.isAir() && !playerMaterials.contains(cur)
                && (cur == Material.WATER || cur == Material.LAVA || !canReplace(cur))) {
            e.setCancelled(true);
            deny(p, "cannot-place", b);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBucketEmptyDone(PlayerBucketEmptyEvent e) {
        Block b = e.getBlock();
        if (!guarded(b.getWorld()) || isBypass(e.getPlayer())) {
            return;
        }
        if (!b.getType().isAir() && !isTracked(b) && !playerMaterials.contains(b.getType())) {
            remember(b, b.getBlockData().getAsString());
        }
        track(b);
        Material liquid = liquidOf(e.getBucket());
        if (liquid != null) {
            scheduleAutoRemove(b, liquid);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent e) {
        Player p = e.getPlayer();
        Block b = e.getBlock();
        if (!guarded(b.getWorld()) || isBypass(p)) {
            return;
        }
        if (!isTracked(b)) {
            e.setCancelled(true);
            deny(p, "cannot-pickup", b);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBucketFillDone(PlayerBucketFillEvent e) {
        Block b = e.getBlock();
        Material type = b.getType();
        boolean liquid = type == Material.WATER || type == Material.LAVA || type == Material.POWDER_SNOW;
        if (guarded(b.getWorld()) && liquid) {
            untrack(b);
            applyLater(b, takeOriginal(b));
        }
    }

    // ------------------------------------------------------------ dispensers

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDispense(BlockDispenseEvent e) {
        Block dispenser = e.getBlock();
        if (!guarded(dispenser.getWorld()) || dispenser.getType() != Material.DISPENSER
                || !(dispenser.getBlockData() instanceof Directional d)) {
            return;
        }
        Block target = dispenser.getRelative(d.getFacing());
        Material item = e.getItem().getType();
        if (liquidOf(item) != null) {
            if (noBuild(target)) {
                e.setCancelled(true);
            } else if (target.getType().isAir()) {
                track(target);      // so players can pick it up again
                scheduleAutoRemove(target, liquidOf(item));
            }
        } else if (item == Material.BUCKET && (target.getType() == Material.WATER
                || target.getType() == Material.LAVA) && !isTracked(target)) {
            e.setCancelled(true);   // no scooping up map liquids
        }
    }

    // ------------------------------------------------------------ liquids and world changes

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onFlow(BlockFromToEvent e) {
        Block from = e.getBlock();
        Block to = e.getToBlock();
        if (!guarded(from.getWorld())) {
            return;
        }
        if (!isTracked(from)) {
            if (getConfig().getBoolean("freeze-map-liquids", true) && bypass.isEmpty()) {
                e.setCancelled(true);
            }
            return;
        }
        if (noBuild(to)) {
            e.setCancelled(true);
            return;
        }
        Material target = to.getType();
        if (target.isAir()) {
            track(to);            // water that flows from a player's water belongs to the player
        } else if (target != Material.WATER && target != Material.LAVA) {
            if (isPlayerBlock(to)) {
                track(to);        // washes away a player block: the water there is the player's too
            } else {
                e.setCancelled(true); // never wash away map blocks (torches, plants ...)
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onForm(BlockFormEvent e) {
        Block b = e.getBlock();
        if (guarded(b.getWorld()) && !isTracked(b)) {
            e.setCancelled(true); // snow, ice, cobblestone generators, grass spread on the map
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onGrow(BlockGrowEvent e) {
        Block b = e.getBlock();
        if (guarded(b.getWorld()) && !isTracked(b)) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent e) {
        if (guarded(e.getBlock().getWorld())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onIgnite(BlockIgniteEvent e) {
        if (!guarded(e.getBlock().getWorld())) {
            return;
        }
        switch (e.getCause()) {
            case SPREAD, LAVA, LIGHTNING, EXPLOSION -> e.setCancelled(true);
            default -> { }
        }
        Player p = e.getPlayer();
        if (p != null && !isBypass(p) && noBuild(e.getBlock())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onIgniteDone(BlockIgniteEvent e) {
        if (!guarded(e.getBlock().getWorld())) {
            return;
        }
        track(e.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onLeavesDecay(LeavesDecayEvent e) {
        if (guarded(e.getBlock().getWorld())) {
            e.setCancelled(true);
        }
    }

    // ------------------------------------------------------------ pistons (redstone)

    private String pistonMode() {
        return getConfig().getString("pistons", "smart").toLowerCase(Locale.ROOT);
    }

    /** The direction the moving blocks travel: away from the piston when extending, towards it when retracting. */
    private BlockFace moveDirection(BlockPistonEvent e, boolean extending) {
        BlockFace facing = e.getDirection();
        if (e.getBlock().getBlockData() instanceof Directional d) {
            facing = d.getFacing();
        }
        return extending ? facing : facing.getOppositeFace();
    }

    private void checkPiston(BlockPistonEvent e, List<Block> moved, boolean extending) {
        Block piston = e.getBlock();
        if (!guarded(piston.getWorld())) {
            return;
        }
        String mode = pistonMode();
        if (mode.equals("block")) {
            e.setCancelled(true);
            return;
        }
        // smart: pistons only move blocks that players placed; map blocks are never moved
        for (Block b : moved) {
            if (!isPlayerBlock(b)) {
                e.setCancelled(true);
                return;
            }
        }
        if (extending) {
            BlockFace dir = moveDirection(e, true);
            Set<Long> keys = new HashSet<>();
            for (Block b : moved) {
                keys.add(key(b.getX(), b.getY(), b.getZ()));
            }
            List<Block> targets = new ArrayList<>();
            if (moved.isEmpty()) {
                targets.add(piston.getRelative(dir));
            }
            for (Block b : moved) {
                Block n = b.getRelative(dir);
                if (!keys.contains(key(n.getX(), n.getY(), n.getZ()))) {
                    targets.add(n);
                }
            }
            for (Block t : targets) {
                // the head or the last block would crush/replace something: only allowed on air or player blocks
                if (noBuild(t) || (!t.getType().isAir() && !isPlayerBlock(t))) {
                    e.setCancelled(true);
                    return;
                }
            }
        }
    }

    private void followPiston(BlockPistonEvent e, List<Block> moved, boolean extending) {
        if (!guarded(e.getBlock().getWorld()) || !pistonMode().equals("smart") || moved.isEmpty()) {
            return;
        }
        BlockFace dir = moveDirection(e, extending);
        List<Block> destinations = new ArrayList<>();
        for (Block b : moved) {
            destinations.add(b.getRelative(dir));
        }
        for (Block b : moved) {
            untrack(b);
        }
        for (Block d : destinations) {
            track(d);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        checkPiston(e, e.getBlocks(), true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        checkPiston(e, e.getBlocks(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtendDone(BlockPistonExtendEvent e) {
        followPiston(e, e.getBlocks(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetractDone(BlockPistonRetractEvent e) {
        followPiston(e, e.getBlocks(), false);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        if (guarded(e.getLocation().getWorld())) {
            filterExplosion(e.blockList());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        if (guarded(e.getBlock().getWorld())) {
            filterExplosion(e.blockList());
        }
    }

    private void filterExplosion(List<Block> blocks) {
        if (getConfig().getBoolean("protect-from-explosions", true)) {
            blocks.removeIf(b -> !isPlayerBlock(b));
        }
        for (Block b : blocks) {
            untrack(b);
            applyLater(b, takeOriginal(b));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent e) {
        Block b = e.getBlock();
        if (!guarded(b.getWorld())) {
            return;
        }
        if (e.getEntity() instanceof FallingBlock) {
            if (e.getTo().isAir()) {          // a block starts to fall
                if (isTracked(b)) {
                    untrack(b);
                } else {
                    e.setCancelled(true);     // map sand/gravel stays where it is
                }
            } else {                           // a block landed
                track(b);
            }
            return;
        }
        e.setCancelled(true);                  // endermen, wither, mobs trampling ...
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPhysical(PlayerInteractEvent e) {
        if (e.getAction() != Action.PHYSICAL || e.getClickedBlock() == null) {
            return;
        }
        Material t = e.getClickedBlock().getType();
        if ((t == Material.FARMLAND || t == Material.TURTLE_EGG) && guarded(e.getClickedBlock().getWorld())) {
            e.setCancelled(true);
        }
    }

    // ------------------------------------------------------------ item frames, paintings, armor stands

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHangingBreak(HangingBreakEvent e) {
        if (!getConfig().getBoolean("protect-entities", true) || !guarded(e.getEntity().getWorld())) {
            return;
        }
        if (e instanceof HangingBreakByEntityEvent by) {
            Player p = playerOf(by.getRemover());
            if (p != null && isBypass(p)) {
                return;
            }
        }
        e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamageDecor(EntityDamageByEntityEvent e) {
        Entity victim = e.getEntity();
        if (!(victim instanceof ArmorStand) && !(victim instanceof Hanging)) {
            return;
        }
        if (!getConfig().getBoolean("protect-entities", true) || !guarded(victim.getWorld())) {
            return;
        }
        Player p = playerOf(e.getDamager());
        if (p != null && isBypass(p)) {
            return;
        }
        e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteractFrame(PlayerInteractEntityEvent e) {
        if (e.getRightClicked() instanceof ItemFrame
                && getConfig().getBoolean("protect-entities", true)
                && guarded(e.getRightClicked().getWorld())
                && !isBypass(e.getPlayer())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onArmorStand(PlayerArmorStandManipulateEvent e) {
        if (getConfig().getBoolean("protect-entities", true)
                && guarded(e.getRightClicked().getWorld())
                && !isBypass(e.getPlayer())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        bypass.remove(e.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------ storage

    /** Removes all tracked blocks in loaded chunks. Returns how many were removed. */
    private int clearAll() {
        int removed = 0;
        for (Map.Entry<String, Set<Long>> entry : placed.entrySet()) {
            World w = getServer().getWorld(entry.getKey());
            if (w == null) {
                continue;
            }
            Iterator<Long> it = entry.getValue().iterator();
            while (it.hasNext()) {
                long k = it.next();
                int x = keyX(k);
                int y = keyY(k);
                int z = keyZ(k);
                if (w.isChunkLoaded(x >> 4, z >> 4)) {
                    restore(w.getBlockAt(x, y, z));
                    it.remove();
                    removed++;
                }
            }
        }
        return removed;
    }

    private void broadcast(String key, String... replacements) {
        getServer().broadcast(color(msg(key, replacements)));
    }

    /** Starts the repeating countdown for the automatic clean-up (if enabled in the config). */
    private void setupAutoClear() {
        if (autoClearTask != null) {
            autoClearTask.cancel();
            autoClearTask = null;
        }
        if (!getConfig().getBoolean("auto-clear.enabled", false)) {
            return;
        }
        final long interval = Math.max(1, getConfig().getInt("auto-clear.interval-minutes", 10)) * 60_000L;
        final List<Integer> warns = getConfig().getIntegerList("auto-clear.warn-seconds");
        nextClear = System.currentTimeMillis() + interval;
        lastWarned = -1;
        autoClearTask = getServer().getScheduler().runTaskTimer(this, () -> {
            long left = (nextClear - System.currentTimeMillis() + 999) / 1000;
            if (left <= 0) {
                startClear();
                nextClear = System.currentTimeMillis() + interval;
                lastWarned = -1;
                return;
            }
            if (warns.contains((int) left) && left != lastWarned) {
                lastWarned = left;
                broadcast("auto-clear-warning", "{seconds}", String.valueOf(left));
            }
        }, 20L, 20L);
    }

    /**
     * Removes all player-placed blocks, a few thousand per tick so the server does not lag.
     * Returns how many blocks were queued (0 when nothing to do or a clean-up is already running).
     */
    private int startClear() {
        if (clearTask != null) {
            return 0;
        }
        for (Map.Entry<String, Set<Long>> entry : placed.entrySet()) {
            World w = getServer().getWorld(entry.getKey());
            if (w == null) {
                continue;
            }
            for (long k : entry.getValue()) {
                clearQueue.add(new ClearJob(w, k));
            }
        }
        final int queued = clearQueue.size();
        if (queued == 0) {
            return 0;
        }
        final int perTick = Math.max(1, getConfig().getInt("auto-clear.blocks-per-tick", 2000));
        clearTask = getServer().getScheduler().runTaskTimer(this, () -> {
            int n = 0;
            while (n < perTick && !clearQueue.isEmpty()) {
                ClearJob job = clearQueue.poll();
                n++;
                Set<Long> set = placed.get(job.world().getName());
                if (set == null || !set.contains(job.key())) {
                    continue;
                }
                int x = keyX(job.key());
                int y = keyY(job.key());
                int z = keyZ(job.key());
                if (job.world().isChunkLoaded(x >> 4, z >> 4)) {
                    job.world().getBlockAt(x, y, z).setType(Material.AIR, false);
                    set.remove(job.key());
                }
            }
            if (clearQueue.isEmpty()) {
                clearTask.cancel();
                clearTask = null;
                broadcast("auto-clear-done");
            }
        }, 1L, 1L);
        return queued;
    }

    private void maintenance() {
        // forget entries for blocks that no longer exist (washed away, burned, ...)
        for (Map.Entry<String, Set<Long>> entry : placed.entrySet()) {
            World w = getServer().getWorld(entry.getKey());
            if (w == null) {
                continue;
            }
            Map<Long, String> orig = originals.get(entry.getKey());
            entry.getValue().removeIf(k -> {
                int x = keyX(k);
                int z = keyZ(k);
                boolean stale = w.isChunkLoaded(x >> 4, z >> 4) && w.getBlockAt(x, keyY(k), z).getType().isAir();
                if (stale && orig != null) {
                    orig.remove(k);
                }
                return stale;
            });
        }
        saveFile();
    }

    private void saveFile() {
        try (BufferedWriter out = Files.newBufferedWriter(dataFile.toPath(), StandardCharsets.UTF_8)) {
            for (Map.Entry<String, Set<Long>> entry : placed.entrySet()) {
                for (long k : entry.getValue()) {
                    String data = originals.getOrDefault(entry.getKey(), Map.<Long, String>of()).get(k);
                    out.write(entry.getKey() + ";" + keyX(k) + ";" + keyY(k) + ";" + keyZ(k)
                            + (data == null ? "" : ";" + data));
                    out.newLine();
                }
            }
        } catch (IOException ex) {
            getLogger().warning("Could not save placed-blocks.txt: " + ex.getMessage());
        }
    }

    private void loadFile() {
        if (!dataFile.exists()) {
            return;
        }
        try (BufferedReader in = Files.newBufferedReader(dataFile.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                String[] p = line.split(";");
                if (p.length != 4 && p.length != 5) {
                    continue;
                }
                try {
                    long packed = key(Integer.parseInt(p[1]), Integer.parseInt(p[2]), Integer.parseInt(p[3]));
                    placed.computeIfAbsent(p[0], k -> new HashSet<>()).add(packed);
                    if (p.length == 5) {
                        originals.computeIfAbsent(p[0], k -> new HashMap<>()).put(packed, p[4]);
                    }
                } catch (NumberFormatException ignored) {
                    // skip broken line
                }
            }
        } catch (IOException ex) {
            getLogger().warning("Could not read placed-blocks.txt: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------ commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("mapguard.admin")) {
            sender.sendMessage(color(msg("no-permission")));
            return true;
        }
        if (args.length == 0) {
            sender.sendMessage(color(msg("usage")));
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "bypass" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage(color(msg("only-player")));
                    return true;
                }
                if (bypass.remove(p.getUniqueId())) {
                    p.sendMessage(color(msg("bypass-off")));
                } else {
                    bypass.add(p.getUniqueId());
                    p.sendMessage(color(msg("bypass-on")));
                }
            }
            case "reload" -> {
                reloadConfig();
                loadSettings();
                setupAutoClear();
                sender.sendMessage(color(msg("reloaded")));
            }
            case "clear" -> {
                int n = startClear();
                sender.sendMessage(color(msg("cleared", "{count}", String.valueOf(n))));
            }
            case "info" -> {
                int n = 0;
                for (Set<Long> set : placed.values()) {
                    n += set.size();
                }
                sender.sendMessage(color(msg("info", "{count}", String.valueOf(n))));
            }
            case "setspawn" -> setSpawn(sender, args);
            default -> sender.sendMessage(color(msg("usage")));
        }
        return true;
    }

    /** /mapguard setspawn <radius|off>: nobody can build around the spot you are standing on. */
    private void setSpawn(CommandSender sender, String[] args) {
        if (args.length == 2 && args[1].equalsIgnoreCase("off")) {
            getConfig().set("spawn-protection", null);
            getConfig().set("spawn-protection.zone", List.of());
            saveConfig();
            loadSettings();
            sender.sendMessage(color("&aSpawn protection removed."));
            return;
        }
        if (!(sender instanceof Player p)) {
            sender.sendMessage(color(msg("only-player")));
            return;
        }
        int radius;
        try {
            radius = Integer.parseInt(args.length == 2 ? args[1] : "");
        } catch (NumberFormatException ex) {
            radius = 0;
        }
        if (radius <= 0) {
            sender.sendMessage(color("&7Usage: &f/mapguard setspawn <radius> &7or &f/mapguard setspawn off"));
            return;
        }
        Block b = p.getLocation().getBlock();
        World w = b.getWorld();
        getConfig().set("spawn-protection.world", w.getName());
        // from 10 blocks under your feet up to the sky, so an arena far below stays usable
        getConfig().set("spawn-protection.zone", List.of(
                b.getX() - radius, b.getY() - 10, b.getZ() - radius,
                b.getX() + radius, w.getMaxHeight(), b.getZ() + radius));
        saveConfig();
        loadSettings();
        sender.sendMessage(color("&aSpawn protected, radius " + radius + "."));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (sender.hasPermission("mapguard.admin") && args.length == 1) {
            for (String s : List.of("bypass", "reload", "clear", "info", "setspawn")) {
                if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    out.add(s);
                }
            }
        }
        return out;
    }
}
