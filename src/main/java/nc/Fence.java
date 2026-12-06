package nc;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Item;
import org.bukkit.entity.LeashHitch;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static nc.SoulLeash.*;

/**
 * 栅栏拴绳：把主玩家名下的被栓玩家固定在栅栏上。
 *
 * <p>数据统一保存在 leash_data.yml 的 fence_bounds 段：
 * <pre>
 * fence_bounds:
 *   &lt;仆从UUID&gt;:
 *     owner: &lt;主玩家UUID&gt;
 *     world: world
 *     x: 12.5
 *     y: 65.5
 *     z: -3.5
 *     yaw: 0.0
 *     pitch: 0.0
 * </pre>
 * 绑定、解绑、玩家进出服都会即时写入，重启后照样恢复。</p>
 *
 * <p>绑定点 y 轴按方块的碰撞箱顶面算（栅栏是 1.5 格高，不是 1 格），
 * 再用 {@link #safeStand} 避开头顶有方块的位置，被栓玩家不会卡进栅栏里。</p>
 */
public class Fence implements Listener {

    /** 数据文件中的根节点 */
    private static final String ROOT = "fence_bounds";
    /** 拉回栅栏的强制距离（格），超过就直接传送 */
    private static final double SNAP_DISTANCE = 12.0D;
    /** 开始牵引的距离（格） */
    private static final double PULL_DISTANCE = 4.0D;

    /** 被拴在栅栏上的玩家 -> 栅栏位置（栅栏方块顶面） */
    private static final Map<UUID, Location> fenceBoundPlayers = new LinkedHashMap<>();
    /** 被拴在栅栏上的玩家 -> 主玩家 UUID，主玩家离线时也能恢复 */
    private static final Map<UUID, UUID> fenceOwners = new LinkedHashMap<>();
    /** 栅栏方块坐标 -> 拴绳结实体 UUID，避免重复生成 */
    private static final Map<String, UUID> hitchIds = new HashMap<>();
    /** 服务器启动时读到、等玩家进服再落地的绑定 */
    private static final Map<UUID, Location> pendingBinds = new LinkedHashMap<>();
    private static final Map<UUID, UUID> pendingOwners = new HashMap<>();

    private static SoulLeash plugin;

    public Fence(SoulLeash plugin) {
        Fence.plugin = plugin;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    // ------------------------------------------------------------------
    // 数据读写
    // ------------------------------------------------------------------

    /** 从 leash_data.yml 读取栅栏绑定，玩家进服时再真正落地。 */
    public void loadFenceData() {
        fenceBoundPlayers.clear();
        fenceOwners.clear();
        hitchIds.clear();
        pendingBinds.clear();
        pendingOwners.clear();
        if (leashDataConfig == null) {
            return;
        }
        ConfigurationSection root = leashDataConfig.getConfigurationSection(ROOT);
        if (root == null) {
            return;
        }
        int loaded = 0;
        for (String key : root.getKeys(false)) {
            UUID member;
            try {
                member = UUID.fromString(key);
            } catch (IllegalArgumentException ex) {
                Lang.logWarn(plugin.getLogger(), "console.invalid-uuid", "key", ROOT + "." + key);
                continue;
            }
            String ownerRaw = root.getString(key + ".owner");
            String worldName = root.getString(key + ".world");
            if (ownerRaw == null || worldName == null) {
                continue;
            }
            UUID owner;
            try {
                owner = UUID.fromString(ownerRaw);
            } catch (IllegalArgumentException ex) {
                Lang.logWarn(plugin.getLogger(), "console.invalid-uuid", "key", ROOT + "." + key + ".owner");
                continue;
            }
            Location loc = new Location(null,
                    root.getDouble(key + ".x"),
                    root.getDouble(key + ".y"),
                    root.getDouble(key + ".z"),
                    (float) root.getDouble(key + ".yaw"),
                    (float) root.getDouble(key + ".pitch"));
            pendingBinds.put(member, loc);
            pendingOwners.put(member, owner);
            loaded++;
        }
        if (loaded > 0) {
            Lang.logInfo(plugin.getLogger(), "console.fence-loaded", "count", loaded);
        }
    }

    private static void persist(UUID member, UUID owner, Location loc) {
        if (leashDataConfig == null || loc == null) {
            return;
        }
        String base = ROOT + "." + member;
        leashDataConfig.set(base + ".owner", owner.toString());
        leashDataConfig.set(base + ".world", loc.getWorld() == null ? "world" : loc.getWorld().getName());
        leashDataConfig.set(base + ".x", loc.getX());
        leashDataConfig.set(base + ".y", loc.getY());
        leashDataConfig.set(base + ".z", loc.getZ());
        leashDataConfig.set(base + ".yaw", (double) loc.getYaw());
        leashDataConfig.set(base + ".pitch", (double) loc.getPitch());
    }

    private static void forget(UUID member) {
        if (leashDataConfig == null) {
            return;
        }
        leashDataConfig.set(ROOT + "." + member, null);
        ConfigurationSection root = leashDataConfig.getConfigurationSection(ROOT);
        if (root != null && root.getKeys(false).isEmpty()) {
            leashDataConfig.set(ROOT, null); // 一条都不剩就把整段删掉，别留空壳
        }
    }

    /** 关服时把内存里的绑定整体重写一遍，顺便清掉过期条目。 */
    public static void saveAll() {
        if (leashDataConfig == null) {
            return;
        }
        leashDataConfig.set(ROOT, null);
        fenceBoundPlayers.forEach((member, loc) -> {
            UUID owner = fenceOwners.get(member);
            if (owner != null && loc != null) {
                persist(member, owner, loc);
            }
        });
        plugin.saveLeashData();
    }

    // ------------------------------------------------------------------
    // 坐标计算
    // ------------------------------------------------------------------

    static boolean isFenceType(Material material) {
        return material != null && material.name().endsWith("_FENCE");
    }

    /** 方块顶面（栅栏碰撞箱是 1.5 格高，不能简单按 y+1 算）。 */
    static Location topOf(Block block) {
        if (block == null) {
            return null;
        }
        double x = block.getX() + 0.5D;
        double z = block.getZ() + 0.5D;
        // 栅栏的真实碰撞箱是 1.5 格高，Block#getBoundingBox 给的是整格方块，
        // 而 getCollisionShape() 的坐标是相对方块原点的（0 ~ 1.5），
        // 所以取相对高度的最大值再加方块 y。
        double localTop = 1.0D;
        try {
            for (BoundingBox box : block.getCollisionShape().getBoundingBoxes()) {
                if (box != null && box.getMaxY() > localTop) {
                    localTop = box.getMaxY();
                }
            }
        } catch (RuntimeException ignored) {
            // 拿不到碰撞箱就退回 y + 1
        }
        double top = block.getY() + localTop;
        return new Location(block.getWorld(), x, top, z, 0.0F, 0.0F);
    }

    /**
     * 找一个能站得住的位置：优先原坐标，其次往上、再往下找两格空气，
     * 免得被栓玩家被塞进方块里（y 轴错位的根因）。
     */
    static Location safeStand(Location base) {
        if (base == null || base.getWorld() == null) {
            return base;
        }
        for (int dy = 0; dy <= 3; dy++) {
            Location candidate = base.clone().add(0.0D, dy, 0.0D);
            if (isClear(candidate)) {
                return candidate;
            }
        }
        for (int dy = 1; dy <= 4; dy++) {
            Location candidate = base.clone().add(0.0D, -dy, 0.0D);
            if (isClear(candidate)) {
                return candidate;
            }
        }
        return base;
    }

    private static boolean isClear(Location loc) {
        Block feet = loc.getBlock();
        Block head = loc.clone().add(0.0D, 1.0D, 0.0D).getBlock();
        return isPassable(feet) && isPassable(head);
    }

    private static boolean isPassable(Block block) {
        if (block == null) {
            return false;
        }
        try {
            return block.isPassable();
        } catch (RuntimeException ex) {
            return block.getType().isAir();
        }
    }

    /**
     * 真正的落点：站到栅栏「旁边」的地面上，而不是骑在栅栏顶面。
     *
     * <p>栅栏的碰撞箱是 1.5 格高，顶面（y + 1.5）看着是能站，但人站上去是悬空的，
     * 这就是「拴绳绑定位置 y 轴有时候不对」的来源。这里在栅栏四周找一块
     * 脚下实心、本格与头顶通透的地面，优先选离被栓玩家当前位置最近的一侧。</p>
     */
    static Location standSpotFor(Location anchor, Location from) {
        if (anchor == null || anchor.getWorld() == null) {
            return anchor;
        }
        Location fenceBlockLoc = findFenceBlockLoc(anchor);
        if (fenceBlockLoc != null) {
            Location beside = groundBeside(fenceBlockLoc.getBlock(), from);
            if (beside != null) {
                return beside;
            }
        }
        return safeStand(anchor);
    }

    /** 被栓玩家是不是正骑在栅栏顶面上（悬空 1.5 格那种 y 轴错位）。 */
    private static boolean isPerchedOnFence(Player member, Location anchor) {
        Location loc = member.getLocation();
        if (loc.getWorld() == null || !loc.getWorld().equals(anchor.getWorld())) {
            return false;
        }
        if (loc.getY() < anchor.getY() - 0.6D) {
            return false;                       // 已经在地面上了
        }
        if (loc.distanceSquared(anchor) > 9.0D) {
            return false;                       // 离得远就走正常的拉拽/传送逻辑
        }
        Location spot = standSpotFor(anchor, loc);
        return spot != null && spot.distanceSquared(loc) > 0.25D;
    }

    /** 在栅栏四周（先四正方向，再四个斜角）找一块能落脚的地面。 */
    private static Location groundBeside(Block fence, Location from) {
        if (fence == null) {
            return null;
        }
        int[][] offsets = {
                {1, 0}, {-1, 0}, {0, 1}, {0, -1},
                {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
        };
        Location best = null;
        double bestDistance = Double.MAX_VALUE;
        for (int[] offset : offsets) {
            Block candidate = fence.getRelative(offset[0], 0, offset[1]);
            if (!isPassable(candidate)
                    || !isPassable(candidate.getRelative(0, 1, 0))     // 头顶要通透
                    || isPassable(candidate.getRelative(0, -1, 0))) {   // 脚下要实心
                continue;
            }
            Location spot = candidate.getLocation().add(0.5D, 0.0D, 0.5D);
            spot.setYaw(from == null ? 0.0F : from.getYaw());
            spot.setPitch(0.0F);
            double distance = from == null || !anchorWorldEquals(from, candidate)
                    ? 0.0D
                    : spot.distanceSquared(from);
            if (best == null || distance < bestDistance) {
                best = spot;
                bestDistance = distance;
            }
        }
        return best;
    }

    private static boolean anchorWorldEquals(Location from, Block candidate) {
        return from.getWorld() != null && from.getWorld().equals(candidate.getWorld());
    }

    /**
     * 从绑定点反推出栅栏方块坐标。
     * 绑定点的 y 是方块顶面（栅栏 1.5 格），直接 getLocation().add(0,-1,0)
     * 在栅栏上会偏到方块中心以下，所以这里优先用所在方块，再试下方一格。
     */
    static Location resolveBlockLoc(Location anchor) {
        Location found = findFenceBlockLoc(anchor);
        if (found != null) {
            return found;
        }
        return anchor == null || anchor.getBlock() == null ? null : anchor.getBlock().getLocation();
    }

    /**
     * 只找真正的栅栏方块，找不到返回 null。
     * 与 resolveBlockLoc 的区别：这里不会退化成「锚点自己那一格」，
     * 所以可以用它判断栅栏是不是已经被炸掉/被挖掉了。
     */
    static Location findFenceBlockLoc(Location anchor) {
        if (anchor == null || anchor.getWorld() == null) {
            return null;
        }
        Block block = anchor.getBlock();
        if (isFenceType(block.getType())) {
            return block.getLocation();
        }
        Block below = anchor.clone().add(0.0D, -1.0D, 0.0D).getBlock();
        if (isFenceType(below.getType())) {
            return below.getLocation();
        }
        return null;
    }

    private static String blockKey(Location loc) {
        if (loc == null) {
            return "?";
        }
        Block b = loc.getBlock();
        World w = b.getWorld();
        return (w == null ? "?" : w.getName()) + ":" + b.getX() + ":" + b.getY() + ":" + b.getZ();
    }

    private static boolean sameBlock(Location a, Location b) {
        if (a == null || b == null) {
            return false;
        }
        return blockKey(resolveBlockLoc(a)).equals(blockKey(resolveBlockLoc(b)));
    }

    /** 这个坐标附近有没有栅栏绑定点（拦截掉落的拴绳用）。 */
    public static boolean isNearAnchor(Location loc, double radius) {
        if (loc == null || loc.getWorld() == null) {
            return false;
        }
        double r2 = radius * radius;
        for (Location anchor : fenceBoundPlayers.values()) {
            if (anchor == null || anchor.getWorld() != loc.getWorld()) {
                continue;
            }
            if (anchor.distanceSquared(loc) <= r2) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 绑定与解绑
    // ------------------------------------------------------------------

    /** 主玩家空手右键栅栏：把名下所有在线被栓玩家拴到该处；潜行右键则全部解开。 */
    @EventHandler
    public void onPlayerRightClickFence(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Block block = e.getClickedBlock();
        if (block == null || !isFenceType(block.getType())) return;

        Player master = e.getPlayer();
        if (master.getInventory().getItemInMainHand().getType() != Material.AIR) return;

        bindAllAt(master, safeStand(topOf(block)));
    }

    /**
     * 右键拴绳结实体：和右键栅栏等价，直接把这个结所在的位置当作拴绳点。
     * 之前这里只 cancel 事件，所以点结没有任何反应。
     */
    @EventHandler
    public void onLeashKnotInteract(PlayerInteractEntityEvent event) {
        if (!(event.getRightClicked() instanceof LeashHitch hitch)) return;
        boolean ours = hitchIds.containsValue(hitch.getUniqueId());
        if (ours) {
            // 别让客户端把我们的结拆掉
            event.setCancelled(true);
        }
        if (event.getHand() != EquipmentSlot.HAND) return;
        Player master = event.getPlayer();
        Material inHand = master.getInventory().getItemInMainHand().getType();
        if (inHand != Material.AIR && inHand != Material.LEAD) return;

        Location anchor = anchorForHitch(hitch);
        if (anchor == null) return;
        bindAllAt(master, anchor);
    }

    /** 拴绳结 -> 可以站得住、同时能反推出方块的位置。 */
    private static Location anchorForHitch(LeashHitch hitch) {
        Location hitchLoc = hitch.getLocation();
        Block block = hitchLoc.getBlock();
        Location anchor;
        if (isFenceType(block.getType())) {
            anchor = topOf(block);
        } else {
            Block below = hitchLoc.clone().add(0.0D, -1.0D, 0.0D).getBlock();
            anchor = isFenceType(below.getType()) ? topOf(below) : hitchLoc.clone();
        }
        return safeStand(anchor);
    }

    /** 把主玩家名下所有被栓玩家拴到 anchor 处；潜行则是全部解开。 */
    private void bindAllAt(Player master, Location anchor) {
        if (!master.hasPermission("leashplayers.use")) return;

        if (master.isSneaking()) {
            releaseAllOf(master);
            return;
        }

        UUID sUUID = master.getUniqueId();
        List<UUID> mUUIDs = leashMap.get(sUUID);
        if (mUUIDs == null || mUUIDs.isEmpty()) {
            Lang.send(master, "fence.no-target");
            return;
        }

        int bound = 0;
        for (UUID mUUID : new ArrayList<>(mUUIDs)) {
            Player m = Bukkit.getPlayer(mUUID);
            if (m == null || !m.isOnline()) {
                continue;
            }
            Location existing = fenceBoundPlayers.get(mUUID);
            if (existing != null && sameBlock(existing, anchor)) {
                continue; // 已经拴在这个位置上了
            }
            if (!Helper.canBeLeashed(master, m)) {
                Lang.send(master, "leash.not-leashable", "player", m.getName());
                continue;
            }
            bind(master, m, anchor);
            bound++;
        }
        if (bound > 0) {
            Lang.send(master, "fence.bound");
        }
    }

    /** 真正把一个玩家拴到栅栏上：生成拴绳结、挂上蝙蝠、启动拉拽任务、写入数据。 */
    private void bind(Player master, Player member, Location fenceLocation) {
        UUID sUUID = master.getUniqueId();
        UUID mUUID = member.getUniqueId();

        BukkitRunnable old = leashTasks.remove(mUUID);
        if (old != null) {
            old.cancel();
        }
        // 先清干净身上原有的绳子（跟随绳、遗留蝙蝠都在内），否则会出现第二条拴绳
        Helper.purgeStrayFor(member);

        Location loc = fenceLocation.clone();
        Location previous = fenceBoundPlayers.put(mUUID, loc);
        fenceOwners.put(mUUID, sUUID);
        pendingBinds.remove(mUUID);
        pendingOwners.remove(mUUID);
        persist(mUUID, sUUID, loc);
        plugin.saveLeashData();

        // 换到新栅栏时把旧栅栏上的结清掉（不然会留下一根空绳子结）
        if (previous != null && !sameBlock(previous, loc)) {
            removeLeashHitchAtFence(previous);
        }

        LeashHitch hitch = getOrCreateHitch(loc);
        // 拴绳结拿不到时也继续：Helper 会在栅栏位置生成隐形锚点蝙蝠，绳子照样钉在这里
        Helper.attachLeashAtAnchor(member, hitch, loc);

        startFenceLeashTask(sUUID, mUUID, loc);
    }

    /** 解开某个玩家的栅栏绑定；restoreFollow 为 true 时恢复跟随主玩家。 */
    public void release(UUID mUUID, boolean restoreFollow) {
        BukkitRunnable task = leashTasks.remove(mUUID);
        if (task != null) {
            task.cancel();
        }

        Location fenceLoc = fenceBoundPlayers.remove(mUUID);
        UUID owner = fenceOwners.remove(mUUID);
        pendingBinds.remove(mUUID);
        pendingOwners.remove(mUUID);

        Helper.removeLeash(mUUID);
        if (fenceLoc != null) {
            removeLeashHitchAtFence(fenceLoc);
        }
        forget(mUUID);
        plugin.saveLeashData();

        Player member = Bukkit.getPlayer(mUUID);
        if (member == null || !member.isOnline()) {
            return;
        }
        dropStrayLead(member);
        if (restoreFollow && owner != null) {
            Player master = Bukkit.getPlayer(owner);
            if (master != null && master.isOnline() && leashMap.containsKey(owner)
                    && leashMap.get(owner).contains(mUUID)) {
                Helper.attachLeash(member, master);
                leash.startLeashTask(master, member);
            }
        }
    }

    /** 解开某个主玩家拴住的所有被栓玩家。 */
    public void releaseAllOf(Player master) {
        UUID sUUID = master.getUniqueId();
        List<UUID> members = new ArrayList<>();
        fenceOwners.forEach((member, owner) -> {
            if (owner.equals(sUUID)) {
                members.add(member);
            }
        });
        if (members.isEmpty()) {
            Lang.send(master, "fence.no-target");
            return;
        }
        for (UUID member : members) {
            release(member, true);
        }
        Lang.send(master, "fence.released");
    }

    /** 由拴绳解除逻辑调用：不管主玩家公是谁，先把这个玩家的栅栏绑定清掉。 */
    public static void releaseByMember(UUID mUUID) {
        if (plugin != null) {
            plugin.getFenceLeashManager().release(mUUID, false);
        }
    }

    /** 空的蝙蝠被删除后顺手清掉掉在地上的拴绳，避免刷物品。 */
    private static void dropStrayLead(Player member) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (member == null || !member.isOnline()) {
                return;
            }
            member.getWorld().getNearbyEntities(member.getLocation(), 3, 3, 3).stream()
                    .filter(e -> e instanceof Item item && item.getItemStack().getType() == Material.LEAD)
                    .forEach(Entity::remove);
        }, 4L);
    }

    // ------------------------------------------------------------------
    // 拴绳结与蝙蝠
    // ------------------------------------------------------------------

    /** 取（或生成）绑定点下方方块上的拴绳结实体。 */
    private LeashHitch getOrCreateHitch(Location fenceLocation) {
        if (fenceLocation == null) {
            return null;
        }
        Location blockLoc = resolveBlockLoc(fenceLocation);
        if (blockLoc == null) {
            return null;
        }
        World world = blockLoc.getWorld();
        if (world == null) {
            return null;
        }
        String key = blockKey(blockLoc);

        UUID cached = hitchIds.get(key);
        if (cached != null) {
            Entity entity = Bukkit.getEntity(cached);
            if (entity instanceof LeashHitch hitch && entity.isValid()) {
                return hitch;
            }
            hitchIds.remove(key);
        }

        // 优先复用栅栏上已有的拴绳结，不要破坏玩家自己打的结
        Location center = blockLoc.clone().add(0.5, 0.5, 0.5);
        for (Entity entity : world.getNearbyEntities(center, 0.75, 1.5, 0.75)) {
            if (entity instanceof LeashHitch hitch) {
                hitchIds.put(key, hitch.getUniqueId());
                return hitch;
            }
        }

        Entity spawned = world.spawnEntity(center, EntityType.LEASH_KNOT);
        if (spawned instanceof LeashHitch hitch) {
            hitchIds.put(key, hitch.getUniqueId());
            return hitch;
        }
        if (spawned != null) {
            spawned.remove();
        }
        return null;
    }

    /** 删掉栅栏上的拴绳结，但如果还有别人拴在这根栅栏上就保留。 */
    public void removeLeashHitchAtFence(Location fenceLocation) {
        if (fenceLocation == null) {
            return;
        }
        String key = blockKey(resolveBlockLoc(fenceLocation));
        for (Location other : fenceBoundPlayers.values()) {
            if (other != null && blockKey(resolveBlockLoc(other)).equals(key)) {
                return; // 还有别的被栓玩家拴在这里
            }
        }
        UUID id = hitchIds.remove(key);
        if (id == null) {
            return;
        }
        Entity entity = Bukkit.getEntity(id);
        if (entity != null && entity.isValid()) {
            entity.remove();
        }
    }

    /** 每 tick 把被栓玩家往栅栏方向拉，同时看住绳子还在不在。 */
    public void startFenceLeashTask(UUID sUUID, UUID mUUID, Location fenceLocation) {
        BukkitRunnable old = leashTasks.remove(mUUID);
        if (old != null) {
            old.cancel();
        }
        fenceBoundPlayers.put(mUUID, fenceLocation);

        Location anchor = fenceLocation.clone();
        BukkitRunnable task = new BukkitRunnable() {
            private int tick = 0;

            @Override
            public void run() {
                Player m = Bukkit.getPlayer(mUUID);
                if (m == null || !m.isOnline()) {
                    return;
                }
                if (!fenceBoundPlayers.containsKey(mUUID) || !anchor.equals(fenceBoundPlayers.get(mUUID))) {
                    cancel();
                    return;
                }
                if (tick % 20 == 0) {
                    // 栅栏被炸掉/被别的方式移除时，绑定没有意义了，直接解除
                    if (findFenceBlockLoc(anchor) == null) {
                        release(mUUID, true);
                        Lang.send(m, "fence.gone");
                        return;
                    }
                    // 绳子断了（拴绳结被打掉、或者被别的东西解开）就重新挂一次
                    if (!Helper.hasLeash(mUUID)) {
                        Helper.attachLeashAtAnchor(m, getOrCreateHitch(anchor), anchor);
                    }
                    // 人正骑在栅栏顶面上（悬空 1.5 格）就挪到旁边的地面，
                    // 老数据里存的绑定点就是这么把被栓玩家放上去的
                    if (isPerchedOnFence(m, anchor)) {
                        teleportToAnchor(m, anchor);
                        return;
                    }
                }
                tick++;

                if (anchor.getWorld() == null) {
                    return;
                }
                if (!m.getWorld().equals(anchor.getWorld())) {
                    teleportToAnchor(m, anchor);
                    return;
                }

                double distance = m.getLocation().distance(anchor);
                if (distance > SNAP_DISTANCE) {
                    teleportToAnchor(m, anchor);
                    return;
                }
                if (distance <= PULL_DISTANCE) {
                    return;
                }

                Vector target = anchor.toVector().subtract(m.getLocation().toVector());
                if (target.lengthSquared() < 1.0E-4) {
                    return;
                }
                Vector pull = target.normalize().multiply(Math.min(0.45D, 0.08D * distance));
                Vector current = m.getVelocity();
                double y = current.getY();
                if (!((Entity) m).isOnGround() && distance > 6.0D) {
                    y = Math.max(y, 0.18D); // 上坡/台阶抬一下，避免一直被地面挡住
                }
                m.setVelocity(new Vector(pull.getX(), y, pull.getZ()));
            }
        };
        task.runTaskTimer(plugin, 0L, 1L);
        leashTasks.put(mUUID, task);
    }

    /**
     * 传送回绑定点：落到栅栏旁边的地面上（不是栅栏顶面），再做一次安全校正，
     * 避免卡进方块或悬空。
     */
    private static void teleportToAnchor(Player member, Location anchor) {
        Location target = standSpotFor(anchor, member.getLocation());
        member.setFallDistance(0.0F);
        member.teleport(target);
        member.setFallDistance(0.0F);
    }

    // ------------------------------------------------------------------
    // 进服 / 退服恢复
    // ------------------------------------------------------------------

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        Location loc = pendingBinds.remove(uuid);
        UUID owner = pendingOwners.remove(uuid);
        if (loc == null) {
            loc = fenceBoundPlayers.get(uuid);
            owner = fenceOwners.get(uuid);
        }
        if (loc == null) {
            return;
        }
        if (owner == null) {
            // 孤儿数据：主玩家记录缺失，直接清掉，免得玩家被永久钉住
            fenceBoundPlayers.remove(uuid);
            fenceOwners.remove(uuid);
            forget(uuid);
            plugin.saveLeashData();
            return;
        }

        String worldName = leashDataConfig == null ? null : leashDataConfig.getString(ROOT + "." + uuid + ".world");
        World world = worldName == null ? null : Bukkit.getWorld(worldName);
        if (world == null) {
            Lang.logWarn(plugin.getLogger(), "console.fence-world-missing", "world", String.valueOf(worldName));
            pendingBinds.put(uuid, loc);
            pendingOwners.put(uuid, owner);
            return;
        }

        // 旧数据里存的是方块 y+1（栅栏会陷进碰撞箱），这里按方块重新算一次顶面，
        // 让历史数据自动修好，并顺手写回文件。
        Location base = loc.clone();
        base.setWorld(world);
        Location blockLoc = resolveBlockLoc(base);
        Block fenceBlock = blockLoc == null ? null : blockLoc.getBlock();
        Location anchor = (fenceBlock != null && isFenceType(fenceBlock.getType()))
                ? safeStand(topOf(fenceBlock))
                : safeStand(base);
        anchor.setYaw(loc.getYaw());
        anchor.setPitch(loc.getPitch());
        fenceBoundPlayers.put(uuid, anchor);
        fenceOwners.put(uuid, owner);
        persist(uuid, owner, anchor);
        plugin.saveLeashData();

        final UUID bindOwner = owner;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Player p = Bukkit.getPlayer(uuid);
            if (p == null || !p.isOnline()) {
                return;
            }
            Helper.attachLeashAtAnchor(p, getOrCreateHitch(anchor), anchor);
            startFenceLeashTask(bindOwner, uuid, anchor);
            Player master = Bukkit.getPlayer(bindOwner);
            if (master != null && master.isOnline()) {
                Lang.send(master, "fence.restored", "player", p.getName());
            }
        }, 20L);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        BukkitRunnable task = leashTasks.remove(uuid);
        if (task != null) {
            task.cancel();
        }
        Helper.removeLeash(uuid);
        // 绑定关系留在数据里，下次进服继续拴着
    }

    // ------------------------------------------------------------------
    // 栅栏保护
    // ------------------------------------------------------------------

    @EventHandler
    public void onFenceBreak(BlockBreakEvent event) {
        String key = blockKey(event.getBlock().getLocation());
        for (Location fenceLoc : fenceBoundPlayers.values()) {
            if (fenceLoc != null && blockKey(resolveBlockLoc(fenceLoc)).equals(key)) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler
    public void onLeashHitchDamage(EntityDamageByEntityEvent event) {
        if (event.getEntity() instanceof LeashHitch hitch
                && hitchIds.containsValue(hitch.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onLeashHitchDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof LeashHitch hitch
                && hitchIds.containsValue(hitch.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    public boolean isPlayerOnFence(Player player) {
        return player != null && fenceBoundPlayers.containsKey(player.getUniqueId());
    }

    public boolean isPlayerOnFence(UUID playerUUID) {
        return fenceBoundPlayers.containsKey(playerUUID);
    }

    /** 静态快捷判断：这个玩家是否被拴在某个栅栏上。 */
    public static boolean isBoundToFence(UUID playerUUID) {
        return playerUUID != null && fenceBoundPlayers.containsKey(playerUUID);
    }

    public Location getFenceLocation(UUID member) {
        return fenceBoundPlayers.get(member);
    }

    public UUID getFenceOwner(UUID member) {
        return fenceOwners.get(member);
    }

    public int getBoundCount() {
        return fenceBoundPlayers.size();
    }

    public List<String> getAllLeashedFences() {
        List<String> result = new ArrayList<>();
        fenceBoundPlayers.forEach((member, loc) -> {
            if (loc != null) {
                result.add(member + " @ " + blockKey(resolveBlockLoc(loc)));
            }
        });
        return result;
    }
}
