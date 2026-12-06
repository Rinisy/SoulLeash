package nc;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Bat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.LeashHitch;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPortalEnterEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.entity.EntityUnleashEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerShearEntityEvent;
import org.bukkit.event.player.PlayerUnleashEntityEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 拴绳实体管理器：用一只隐形的蝙蝠当绳子的挂点，
 * 让玩家身上能看见一根真正的拴绳。
 *
 * <p>挂点实体有两种：玩家（正常跟随）和栅栏上的拴绳结（LeashHitch）。
 * 部分服务端实现里 {@code setLeashHolder} 只接受 {@code Leashable} 实体，
 * 拴绳结不是 Leashable，这时会退化成「隐形锚点蝙蝠」——
 * 同样把绳子端点钉在栅栏上，视觉完全一致。</p>
 *
 * <p>这里还负责两件容易出 bug 的事：
 * <ol>
 *   <li>每个玩家永远只能有一根绳子：所有生成过的蝙蝠都登记在 {@link #batOwners}，
 *       重新挂绳或定期巡检时把多余的蝙蝠清掉，避免出现第二条绳子；</li>
 *   <li>拴绳被拉断、拴绳结被删掉时原版会掉一根拴绳物品，这里统一拦截
 *       （{@link #onItemSpawn}），不让掉出任何掉落物。</li>
 * </ol>
 * </p>
 */
public class Helper implements Listener {

    private static SoulLeash plugin = null;

    /** 掉落的拴绳落点离我们的蝙蝠这么近时，认定是我们的绳子掉的 */
    private static final double LEAD_GUARD_RADIUS = 2.0D;

    /**
     * 最近一次「有人想动我们的绳子」的时间（毫秒）。
     * 掉落物拦截只在窗口期内生效，窗口期外玩家剪自己动物的绳子照常掉拴绳。
     */
    private static final long THREAT_WINDOW_MS = 4000L;
    private static long lastLeashThreatAt = 0L;

    /**
     * 绳子挂在被拴玩家身上的高度（相对脚底，单位格），可由 config.yml 的
     * {@code leash.attach-height} 配置。玩家视线高度 1.62、头部顶面 1.8，
     * 默认 1.0 让绳子端点正好落在脖颈处，看上去就像绳子拴在脖子上，而不是从腰里穿出来。
     */
    public static final double DEFAULT_ATTACH_Y = 1.0D;
    private static double leashAttachY = DEFAULT_ATTACH_Y;

    /** 玩家 UUID -> 拴绳蝙蝠实体 UUID */
    private static final Map<UUID, UUID> playerToLeashEntity = new HashMap<>();
    /** 玩家 UUID -> 蝙蝠当前挂靠的实体 UUID（主玩家或栅栏拴绳结/锚点蝙蝠） */
    private static final Map<UUID, UUID> playerToHolder = new HashMap<>();
    /** 玩家 UUID -> 兜底锚点蝙蝠 UUID（挂点实体不被支持时才会用到） */
    private static final Map<UUID, UUID> playerToAnchorBat = new HashMap<>();
    /** 所有由本插件生成的蝙蝠：蝙蝠 UUID -> 主玩家 UUID，用来清理重复绳子 */
    private static final Map<UUID, UUID> batOwners = new HashMap<>();

    /** 栅栏锚点蝙蝠用的占位主玩家（全 0 UUID）。 */
    private static final UUID ANCHOR_OWNER = new UUID(0L, 0L);
    /** 玩家 UUID -> 跟随任务，保证一个人只有一个 */
    private static final Map<UUID, BukkitRunnable> followTasks = new HashMap<>();

    /** 「拴绳结被拒」只提示一次，免得刷屏 */
    private static boolean anchorFallbackLogged = false;
    /** 「完全挂不上绳」也只提示一次 */
    private static boolean attachFailedLogged = false;

    public Helper(SoulLeash plugin) {
        Helper.plugin = plugin;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    /**
     * 判断 master 能不能拴住 target：
     * target 自己允许被拴，或者 master 拥有绕过权限。
     */
    public static boolean canBeLeashed(Player master, Player target) {
        if (master == null || target == null) {
            return false;
        }
        if (master.getUniqueId().equals(target.getUniqueId())) {
            return false;
        }
        if (target.hasPermission("leashplayers.leashable")) {
            return true;
        }
        return master.hasPermission("leashplayers.bypass.leashable");
    }

    /**
     * 设置绳子挂点高度（相对玩家脚底，单位格）。
     * 允许 0.0 ~ 2.5，超出范围回退到 {@link #DEFAULT_ATTACH_Y}。
     */
    public static void setLeashAttachY(double height) {
        if (Double.isNaN(height) || height < 0.0D || height > 2.5D) {
            leashAttachY = DEFAULT_ATTACH_Y;
            return;
        }
        leashAttachY = height;
    }

    /** 当前绳子挂点高度（相对玩家脚底）。 */
    public static double getLeashAttachY() {
        return leashAttachY;
    }

    /** 给目标玩家挂上绳子，绳子另一端握在另一个玩家手里。 */
    public static boolean attachLeash(Player target, Player holder) {
        return attach(target, holder, null);
    }

    /** 给目标玩家挂上绳子，绳子另一端固定在任意实体上（玩家或栅栏拴绳结）。 */
    public static boolean attachLeashTo(Player target, Entity holder) {
        return attach(target, holder, null);
    }

    /**
     * 栅栏专用：优先把绳子挂到拴绳结上；拴绳结不被接受时，
     * 在 anchor 处生成一只隐形锚点蝙蝠当挂点，绳子端点依然钉在栅栏上。
     */
    public static boolean attachLeashAtAnchor(Player target, Entity hitch, Location anchor) {
        return attach(target, hitch, anchor);
    }

    private static boolean attach(Player target, Entity holder, Location anchor) {
        if (target == null || !target.isOnline()) {
            return false;
        }
        UUID targetUUID = target.getUniqueId();

        // 只复用仍然有效的那根绳子：重挂时不换新蝙蝠，
        // 否则每重挂一次就可能多出一条绳子（第二条绳子的根治）。
        Bat leashEntity = null;
        UUID existingId = playerToLeashEntity.get(targetUUID);
        if (existingId != null) {
            Entity existing = Bukkit.getEntity(existingId);
            if (existing instanceof Bat bat && bat.isValid() && !bat.isDead()) {
                leashEntity = bat;
            }
        }
        if (leashEntity == null) {
            // 真的没有绳子了，才顺手把遗留的散绳一起清掉
            purgeStrayFor(target);
            leashEntity = spawnBat(target.getWorld(), offsetLocation(target, leashAttachY), true, targetUUID);
            if (leashEntity == null) {
                return false;
            }
        }

        Entity actualHolder = holder;
        boolean direct = applyHolder(leashEntity, actualHolder);
        if (!direct && anchor != null && anchor.getWorld() != null) {
            // 挂点实体不被接受：改用隐形锚点蝙蝠（视觉一致，绳子端点仍在栅栏上）
            Bat anchorBat = spawnBat(anchor.getWorld(), anchor.clone().add(0.0D, 0.2D, 0.0D), false, null);
            if (anchorBat != null) {
                if (applyHolder(leashEntity, anchorBat)) {
                    actualHolder = anchorBat;
                    playerToAnchorBat.put(target.getUniqueId(), anchorBat.getUniqueId());
                    if (!anchorFallbackLogged) {
                        anchorFallbackLogged = true;
                        Lang.logInfo(plugin.getLogger(), "console.fence-anchor-fallback");
                    }
                } else {
                    anchorBat.remove();
                    batOwners.remove(anchorBat.getUniqueId());
                }
            }
        }

        if (actualHolder == null || !leashEntity.isLeashed()) {
            if (!attachFailedLogged) {
                attachFailedLogged = true;
                Lang.logWarn(plugin.getLogger(), "console.leash-attach-failed",
                        "holder", holder == null ? "null" : holder.getType().name(),
                        "player", target.getName());
            }
            forget(targetUUID, leashEntity);
            return false;
        }

        playerToLeashEntity.put(targetUUID, leashEntity.getUniqueId());
        playerToHolder.put(targetUUID, actualHolder.getUniqueId());

        cancelFollowTask(targetUUID);
        final Entity expectedHolder = actualHolder;
        final Bat leashBat = leashEntity;
        BukkitRunnable follow = new BukkitRunnable() {
            private int tick = 0;

            @Override
            public void run() {
                if (!target.isOnline() || !leashBat.isValid()) {
                    followTasks.remove(targetUUID);
                    forget(targetUUID, leashBat);
                    cancel();
                    return;
                }

                leashBat.setFireTicks(0);
                leashBat.teleport(offsetLocation(target, leashAttachY));

                ++tick;
                // 兜底：任何路径把绳子剪断（服务端某些实现会在事件之前就把绳解开，
                // 光靠 cancel 拦不住），这里每 tick 检查、下一 tick 就挂回去，
                // 玩家最多看到一帧的断绳，等于剪不断。
                if (expectedHolder != null && expectedHolder.isValid()) {
                    try {
                        // 方块锚点（拴绳结）的绳子 isLeashed() 本来就是 false，跳过；
                        // 其余情况只要绳子没了就是被剪断/拉断，当场挂回去。
                        if (!leashBat.isLeashed() && !isAnchorHolder(expectedHolder)) {
                            markThreat();
                            applyHolder(leashBat, expectedHolder);
                            // 剪断瞬间掉出来的拴绳一起清掉，别让玩家白捡
                            removeStrayLeads(leashBat.getLocation(), LEAD_GUARD_RADIUS);
                        }
                    } catch (IllegalStateException ignored) {
                        // 实体已卸载，下一轮会自己清理
                    }
                }
                if (tick % 20 == 0) {
                    // 拴在拴绳结上时，多数服务端会把绳子记成「方块锚点」，
                    // getLeashHolder() 变成 null —— 这不是断绳，重新挂一次即可。
                    // 真正断绳会走 EntityUnleashEvent，那里已经拦下来了。
                    try {
                        if (leashBat.getLeashHolder() == null && expectedHolder != null
                                && expectedHolder.isValid()) {
                            applyHolder(leashBat, expectedHolder);
                        }
                    } catch (IllegalStateException ignored) {
                        // 实体已卸载，下一轮会自己清理
                    }
                    // 多出来的绳子一律清掉（第二条绳子的根治）
                    removeOtherBats(targetUUID, leashBat.getUniqueId());
                }
            }
        };
        followTasks.put(targetUUID, follow);
        // 每 tick 对齐一次，端点在两次对齐之间完全不动
        follow.runTaskTimer(plugin, 0L, 1L);
        return true;
    }

    /** 取消某个玩家身上的跟随任务，避免重挂时残留多个任务互相打架。 */
    private static void cancelFollowTask(UUID playerUUID) {
        BukkitRunnable old = followTasks.remove(playerUUID);
        if (old != null) {
            old.cancel();
        }
    }

    /** 生成一只隐形蝙蝠；linked 为 true 时是跟在玩家头上的那根绳子。 */
    private static Bat spawnBat(World world, Location loc, boolean linked, UUID owner) {
        try {
            Bat bat = world.spawn(loc, Bat.class, spawned -> {
                spawned.setAI(false);
                spawned.setInvisible(true);
                spawned.setSilent(true);
                // 不能无敌：无敌会让服务端连伤害事件都不发，打上去毫无反应。
                // 改成可受伤 + 事件里取消并把伤害转给被拴的人（见 onBatDamage）。
                spawned.setInvulnerable(false);
                spawned.setCollidable(false);
                spawned.setCanPickupItems(false);
                spawned.setRemoveWhenFarAway(false);
                spawned.setPersistent(true);
                spawned.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, Integer.MAX_VALUE, 255, false, false));
                // 重力一定要关：开着重力的蝙蝠会在两次传送之间往下掉，
                // 玩家看到的绳子端点就会被拽低几十厘米（「有时候 y 轴不对」的根因）。
                spawned.setGravity(false);
                spawned.setAwake(true);
                makeNoCollision(spawned);
            });
            if (bat == null) {
                return null;
            }
            if (owner != null) {
                batOwners.put(bat.getUniqueId(), owner);
            } else {
                batOwners.put(bat.getUniqueId(), ANCHOR_OWNER);
            }
            return bat;
        } catch (RuntimeException ex) {
            Lang.logWarn(plugin.getLogger(), "console.leash-bat-failed", "error", String.valueOf(ex.getMessage()));
            return null;
        }
    }

    /** 挂上绳子并确认真的挂住了。 */
    private static boolean applyHolder(Bat bat, Entity holder) {
        if (bat == null || holder == null) {
            return false;
        }
        try {
            boolean ok = bat.setLeashHolder(holder);
            return ok && bat.isLeashed();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** 玩家头顶偏后一点的位置，蝙蝠就挂在这里。 */
    private static Location offsetLocation(Player target, double offsetY) {
        Location loc = target.getLocation().clone();
        double yawRad = Math.toRadians(loc.getYaw());
        double forwardX = -Math.sin(yawRad);
        double forwardZ = Math.cos(yawRad);
        loc.add(-forwardX * 0.3D, offsetY, -forwardZ * 0.3D);
        return loc;
    }

    /** 该玩家身上是否还挂着一根有效的绳子。 */
    public static boolean hasLeash(UUID playerUUID) {
        UUID leashUUID = playerToLeashEntity.get(playerUUID);
        if (leashUUID == null) {
            return false;
        }
        Entity entity = Bukkit.getEntity(leashUUID);
        if (entity == null || !entity.isValid()) {
            forget(playerUUID, null);
            return false;
        }
        // 注意：挂在拴绳结（方块锚点）上的绳子，isLeashed() 会返回 false，
        // 不能拿它判断「绳子还在不在」，否则每 20 tick 都会反复重挂。
        // 真正的断绳由 EntityUnleashEvent 处理，这里只要实体还有效就算挂着。
        return true;
    }

    /** 当前挂在这个玩家身上的隐形蝙蝠（没有则返回 null）。 */
    public static Bat getLeashBat(UUID playerUUID) {
        UUID leashId = playerToLeashEntity.get(playerUUID);
        if (leashId == null) {
            return null;
        }
        Entity entity = Bukkit.getEntity(leashId);
        return entity instanceof Bat bat ? bat : null;
    }

    private static void forget(UUID playerUUID, Entity leashEntity) {
        cancelFollowTask(playerUUID);
        playerToLeashEntity.remove(playerUUID);
        playerToHolder.remove(playerUUID);
        removeAnchorBat(playerUUID);
        if (leashEntity != null && leashEntity.isValid()) {
            removeBat(leashEntity);
        }
    }

    /** 删掉兜底用的隐形锚点蝙蝠。 */
    private static void removeAnchorBat(UUID playerUUID) {
        UUID anchorId = playerToAnchorBat.remove(playerUUID);
        if (anchorId == null) {
            return;
        }
        Entity anchor = Bukkit.getEntity(anchorId);
        if (anchor != null && anchor.isValid()) {
            anchor.remove();
        }
        batOwners.remove(anchorId);
    }

    private static void removeBat(Entity bat) {
        if (bat != null) {
            batOwners.remove(bat.getUniqueId());
            if (bat.isValid()) {
                bat.remove();
            }
        }
    }

    /**
     * 把某个玩家名下所有拴绳蝙蝠清干净。
     * 除了登记表里的，还会扫描身边「拴在这个玩家身上」的蝙蝠，
     * 插件重载后丢掉登记表的遗留蝙蝠也能一起清掉。
     */
    public static void purgeStrayFor(Player target) {
        if (target == null) {
            return;
        }
        UUID uuid = target.getUniqueId();
        removeLeash(uuid);

        for (UUID batId : new ArrayList<>(batOwners.keySet())) {
            if (!uuid.equals(batOwners.get(batId))) {
                continue;
            }
            Entity bat = Bukkit.getEntity(batId);
            if (bat != null && bat.isValid()) {
                bat.remove();
            }
            batOwners.remove(batId);
        }

        World world = target.getWorld();
        if (world == null) {
            return;
        }
        for (Entity entity : world.getNearbyEntities(target.getLocation(), 8.0D, 8.0D, 8.0D)) {
            if (!(entity instanceof Bat bat)) {
                continue;
            }
            Entity holder;
            try {
                holder = bat.getLeashHolder();
            } catch (RuntimeException ex) {
                holder = null;
            }
            if (holder != null && holder.getUniqueId().equals(uuid)) {
                batOwners.remove(bat.getUniqueId());
                bat.remove();
            }
        }
    }

    /** 清掉这个玩家身上除了 keep 之外的绳子。 */
    private static void removeOtherBats(UUID playerUUID, UUID keep) {
        for (UUID batId : new ArrayList<>(batOwners.keySet())) {
            if (batId.equals(keep) || !playerUUID.equals(batOwners.get(batId))) {
                continue;
            }
            Entity bat = Bukkit.getEntity(batId);
            if (bat != null && bat.isValid() && !batId.equals(playerToAnchorBat.get(playerUUID))) {
                bat.remove();
            }
            batOwners.remove(batId);
        }
    }

    // 将实体加入「无碰撞」记分板队伍
    private static void makeNoCollision(Bat bat) {
        Scoreboard scoreboard = Bukkit.getScoreboardManager().getMainScoreboard();
        Team team = scoreboard.getTeam("no_collision");
        if (team == null) {
            team = scoreboard.registerNewTeam("no_collision");
            team.setOption(Team.Option.COLLISION_RULE, Team.OptionStatus.NEVER);
        }
        team.addEntry(bat.getUniqueId().toString());
    }

    /**
     * 打到蝙蝠 = 打到被拴的人。
     * <p>绳子是一条隐形的蝙蝠挂在被拴者身上，攻击它时原版只会伤到那只蝙蝠（或者干脆打空）。
     * 这里把伤害事件整个取消，再把同样的伤害转给被拴的人，蝙蝠本身一滴血都不掉。</p>
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onEntityDamage(EntityDamageEvent event) {
        if (!isOurBat(event.getEntity())) {
            return;
        }
        event.setCancelled(true);
        redirectDamageToOwner(event.getEntity(), event);
    }

    private static void redirectDamageToOwner(Entity bat, EntityDamageEvent event) {
        UUID ownerId = batOwners.get(bat.getUniqueId());
        // 栅栏锚点蝙蝠没有主玩家，谁打都没有意义，直接吞掉
        if (ownerId == null || ownerId.equals(ANCHOR_OWNER)) {
            return;
        }
        Player victim = Bukkit.getPlayer(ownerId);
        if (victim == null || !victim.isOnline() || victim.isDead()) {
            return;
        }
        double amount = event.getDamage();
        if (amount <= 0.0D) {
            return;
        }
        Entity damager = null;
        if (event instanceof EntityDamageByEntityEvent byEntity) {
            damager = byEntity.getDamager();
            // 箭/三叉戟要算到射它的人头上，否则被拴人只会看到「无来源伤害」
            if (damager instanceof Projectile projectile
                    && projectile.getShooter() instanceof Entity shooter) {
                damager = shooter;
            }
        }
        double before = victim.getHealth();
        try {
            if (damager != null && !damager.getUniqueId().equals(victim.getUniqueId())) {
                victim.damage(amount, damager);
            } else {
                victim.damage(amount);
            }
        } catch (RuntimeException ignored) {
            // 被拴人已经在卸载/死亡流程里，忽略
        }
        // 部分服务端实现（以及假人实体）在带实体来源时不结算伤害，
        // 掉血没成功就退回无来源伤害，保证「打蝙蝠一定掉被拴人的血」。
        if (victim.getHealth() >= before && victim.getNoDamageTicks() == 0 && !victim.isDead()) {
            try {
                victim.damage(amount);
            } catch (RuntimeException ignored) {
                // 同上
            }
        }
    }

    /**
     * 阻止玩家右键绳子上的蝙蝠（含手持剪刀剪绳）。
     * <p>必须用 LOWEST 抢在服务端 / 服务端实现之前把事件掐掉，
     * 否则「剪刀剪断拴绳」已经执行完，再取消也回不去了。</p>
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerInteractEntity(PlayerInteractEntityEvent event) {
        if (blocksShearsCut(event.getPlayer(), event.getRightClicked())) {
            event.setCancelled(true);
            markThreat();
            keepInventorySynced(event.getPlayer());
        }
    }

    // 26.x 的实体交互还有 At 变体，剪刀剪绳可能从这里走，一并掐掉
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerInteractAtEntity(PlayerInteractAtEntityEvent event) {
        if (blocksShearsCut(event.getPlayer(), event.getRightClicked())) {
            event.setCancelled(true);
            markThreat();
            keepInventorySynced(event.getPlayer());
        }
    }

    /**
     * 这一下交互是不是「可能剪断我们绳子」的动作：
     * <ul>
     *   <li>点到我们隐形蝙蝠：任何交互都掐掉（它本来就是看不见的挂点）；</li>
     *   <li>拿着剪刀点到我们正在拴的人：绳子挂在它身上，原版剪刀会把挂在他身上的绳子一并剪掉。</li>
     * </ul>
     * 只有剪刀才会额外掐人形交互，空手/食物/弓箭等正常玩法不受影响。
     */
    private static boolean blocksShearsCut(Player who, Entity clicked) {
        if (isOurBat(clicked)) {
            return true;
        }
        return clicked instanceof Player target && isHoldingShears(who)
                && playerToLeashEntity.containsKey(target.getUniqueId());
    }

    private static boolean isHoldingShears(Player player) {
        if (player == null) {
            return false;
        }
        return player.getInventory().getItemInMainHand().getType() == Material.SHEARS
                || player.getInventory().getItemInOffHand().getType() == Material.SHEARS;
    }

    // 真正「用剪刀剪」的路径：直接拦事件，绳子根本不会被剪
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerShearEntity(PlayerShearEntityEvent event) {
        if (isOurBat(event.getEntity())) {
            event.setCancelled(true);
            markThreat();
            keepInventorySynced(event.getPlayer());
        }
    }

    /**
     * 剪刀剪拴绳的真正判定点。
     *
     * <p>26.3 服务端里 {@code Entity#interact} 拿着剪刀会走
     * {@code shearOffAllLeashConnections -> dropAllLeashConnections}，
     * 后者对每一个挂着绳子的实体调用
     * {@code CraftEventFactory.handlePlayerUnleashEntityEvent(...)}，
     * 事件被取消就直接返回 false —— 既不会解开绳子，也不会掉出拴绳物品。
     * 这里在 LOWEST 就把它按下去，后面无论哪个实现想拆都拆不掉。</p>
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerUnleash(PlayerUnleashEntityEvent event) {
        if (isOurBond(event.getEntity())) {
            event.setCancelled(true);
            markThreat();
            keepInventorySynced(event.getPlayer());
        }
    }

    /** 这个实体是不是我们这根绳子的一部分（隐形蝙蝠，或者它正拴着的那个人）。 */
    private static boolean isOurBond(Entity entity) {
        if (entity == null) {
            return false;
        }
        if (isOurBat(entity)) {
            return true;
        }
        return entity instanceof Player player && playerToLeashEntity.containsKey(player.getUniqueId());
    }

    /** 记一笔「刚刚有人在动我们的绳子」，掉落物拦截只在窗口期内生效。 */
    private static void markThreat() {
        lastLeashThreatAt = System.currentTimeMillis();
    }

    private static boolean isOurBat(Entity entity) {
        return entity != null && batOwners.containsKey(entity.getUniqueId());
    }

    /**
     * 挂点是不是「方块锚点」（拴绳结 / 兜底锚点蝙蝠）。
     * 这类挂点的绳子在服务端存成方块坐标，getLeashHolder()/isLeashed() 会返回 null/false，
     * 不能拿它判断断绳，否则会每 tick 重挂、客户端绳子狂闪。
     */
    private static boolean isAnchorHolder(Entity holder) {
        if (holder instanceof LeashHitch) {
            return true;
        }
        return batOwners.get(holder.getUniqueId()) != null;
    }

    /** 取消交互后刷新一次手持物，避免客户端以为剪刀已经用掉、出现物品跳动。 */
    private static void keepInventorySynced(Player player) {
        if (player == null) {
            return;
        }
        Bukkit.getScheduler().runTask(plugin, player::updateInventory);
    }

    /** 根据玩家 UUID 删除对应的拴绳蝙蝠（连兜底锚点一起删）。 */
    public static void removeLeash(UUID playerUUID) {
        cancelFollowTask(playerUUID);
        UUID leashUUID = playerToLeashEntity.remove(playerUUID);
        playerToHolder.remove(playerUUID);
        removeAnchorBat(playerUUID);
        if (leashUUID == null) {
            return;
        }
        Entity entity = Bukkit.getEntity(leashUUID);
        if (entity != null && entity.isValid()) {
            entity.remove();
        }
        batOwners.remove(leashUUID);
    }

    /** 绳子另一端的实体 UUID（玩家或拴绳结/锚点蝙蝠），没有则为 null。 */
    public static UUID getHolder(UUID playerUUID) {
        return playerToHolder.get(playerUUID);
    }

    // 防止被目标生物锁定（例如铁傀儡、狼）
    @EventHandler
    public void onEntityTarget(EntityTargetEvent event) {
        if (event.getTarget() instanceof Player && batOwners.containsKey(event.getEntity().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    // 阻止蝙蝠进入传送门
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityPortalEnter(EntityPortalEnterEvent event) {
        if (batOwners.containsKey(event.getEntity().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    // 蝙蝠被解开时清理记录，千万别掉出拴绳物品
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityUnleash(EntityUnleashEvent event) {
        Entity entity = event.getEntity();
        UUID owner = batOwners.get(entity.getUniqueId());
        if (owner == null) {
            return;
        }
        // 原版「绳断了」的原因千奇百怪（拉太远、挂点被拆、区块重载……），
        // 一律先拦下来，再尝试把绳子重新挂回原来的挂点，
        // 挂不回去才真正清理——避免一条绳子被拆成好几次重挂，出现第二条绳。
        event.setCancelled(true);
        markThreat();
        boolean isAnchor = playerToAnchorBat.containsValue(entity.getUniqueId())
                || owner.equals(new UUID(0L, 0L));
        if (isAnchor) {
            return;
        }
        if (owner.equals(new UUID(0L, 0L))) {
            return;
        }
        // 拉太远、挂点瞬间失效都会触发断绳：下一 tick 把绳子挂回去，
        // 挂不回去才清理（清理后栅栏任务会在 1 秒内重新拉一根）。
        Bukkit.getScheduler().runTask(plugin, () -> reattach(Bukkit.getPlayer(owner)));
    }

    /** 把绳子重新挂回原来那个挂点，挂不回去就清掉记录。 */
    private static void reattach(Player target) {
        if (target == null || !target.isOnline()) {
            return;
        }
        UUID targetUUID = target.getUniqueId();
        UUID leashId = playerToLeashEntity.get(targetUUID);
        UUID holderId = playerToHolder.get(targetUUID);
        if (leashId == null || holderId == null) {
            return;
        }
        Entity leashEntity = Bukkit.getEntity(leashId);
        Entity holder = Bukkit.getEntity(holderId);
        if (!(leashEntity instanceof Bat bat) || !bat.isValid() || bat.isDead()
                || holder == null || !holder.isValid()) {
            forget(targetUUID, leashEntity);
            return;
        }
        if (!applyHolder(bat, holder)) {
            forget(targetUUID, leashEntity);
        }
    }

    /**
     * 原版把拴绳拉断、或者拴绳结被拆掉时会掉出一根拴绳物品，
     * 这里在绳子附近统一拦掉，避免玩家白捡一堆拴绳。
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent event) {
        Item item = event.getEntity();
        if (item == null || item.getItemStack() == null) {
            return;
        }
        Material type = item.getItemStack().getType();
        if (type != Material.LEAD && type != Material.TRIPWIRE_HOOK) {
            return;
        }
        // 只拦「我们自己的绳子」被剪/被拉断时掉出来的那一根：
        // 一是必须刚刚有人动过我们的绳子（4 秒窗口），
        // 二是必须掉在我们的隐形蝙蝠脚边（2 格）。
        // 玩家给自家动物剪绳、拉断普通拴绳时两条都不满足，拴绳照常掉落。
        if (System.currentTimeMillis() - lastLeashThreatAt > THREAT_WINDOW_MS) {
            return;
        }
        if (isNearOurBat(item.getLocation(), LEAD_GUARD_RADIUS)) {
            event.setCancelled(true);
        }
    }

    /** 掉落点附近是否有我们正在使用的隐形蝙蝠。 */
    private static boolean isNearOurBat(Location loc, double radius) {
        if (loc.getWorld() == null) {
            return false;
        }
        double r2 = radius * radius;
        for (UUID batId : batOwners.keySet()) {
            Entity bat = Bukkit.getEntity(batId);
            if (bat == null || !bat.isValid() || !loc.getWorld().equals(bat.getWorld())) {
                continue;
            }
            if (bat.getLocation().distanceSquared(loc) <= r2) {
                return true;
            }
        }
        return false;
    }

    /** 断绳瞬间已经落地、没被事件拦住的拴绳，直接删掉。 */
    private static void removeStrayLeads(Location center, double radius) {
        World world = center.getWorld();
        if (world == null) {
            return;
        }
        for (Entity nearby : world.getNearbyEntities(center, radius, radius, radius)) {
            if (!(nearby instanceof Item item)) {
                continue;
            }
            Material type = item.getItemStack().getType();
            if (type == Material.LEAD || type == Material.TRIPWIRE_HOOK) {
                item.remove();
            }
        }
    }
}
