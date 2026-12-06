package nc;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static nc.SoulLeash.*;
import static nc.leash.startLeashTask;

// Listeners 类：实现了 Bukkit 的事件监听器接口，用于处理事件和持续逻辑
public class task implements Listener {

    // 启动持续为被拴者添加效果的定时任务
    static void startLeashEffectTask(SoulLeash plugin) {
        new BukkitRunnable() {
            @Override
            public void run() {
                // 遍历所有主玩家 UUID
                for (UUID masterUUID : leashMap.keySet()) {
                    // 获取在线的主玩家玩家对象
                    Player master = Bukkit.getPlayer(masterUUID);
                    if (master != null && master.isOnline()) {
                        // 获取该主玩家绑定的所有玩家
                        List<UUID> followers = leashMap.get(masterUUID);
                        if (followers != null) {
                            // 遍历每一个被绑定的玩家
                            for (UUID followerUUID : followers) {
                                Player follower = Bukkit.getPlayer(followerUUID);
                                // 只对在线的绑定者生效
                                if (follower != null && follower.isOnline()) {
                                    // 创建生命恢复效果（2秒），无粒子
                                    PotionEffect effect = new PotionEffect(
                                            PotionEffectType.REGENERATION,
                                            50, // 持续 50 tick（2秒）
                                            0,  // 等级 1（0级代表第一档）
                                            true,  // 强制刷新已有效果
                                            false // 不显示粒子效果
                                    );
                                    // 添加该效果
                                    follower.addPotionEffect(effect);
                                }
                            }
                        }
                    }
                }
            }
        }.runTaskTimer(plugin, 0L, 40L); // 立即启动，每 40 tick（2 秒）执行一次
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent e) {
        Player player = e.getPlayer(); // 获取玩家对象
        UUID playerUUID = player.getUniqueId(); // 获取玩家的唯一 ID

        // 延迟 1 秒后执行，确保玩家位置加载完成
        Bukkit.getScheduler().runTaskLater(instance, () -> {
            if (!player.isOnline()) {
                return;
            }

            // 情况一：玩家是主玩家，恢复所有从者的跟随
            List<UUID> mUUIDs = leashMap.get(playerUUID);
            if (mUUIDs != null) {
                for (UUID mUUID : new ArrayList<>(mUUIDs)) {
                    Player m = Bukkit.getPlayer(mUUID);
                    if (m == null || !m.isOnline()) { // 从者不在线，等他上线时自己恢复
                        continue;
                    }
                    if (SoulLeash.getFenceLeashManager().isPlayerOnFence(mUUID)) { // 拴在栅栏上的不动
                        continue;
                    }
                    startLeashTask(player, m);
                    Helper.attachLeash(m, player);
                    // 只有跨世界或者离得太远才强行拉过来，避免每次进服都把人拽走
                    if (!m.getWorld().equals(player.getWorld())
                            || m.getLocation().distance(player.getLocation()) > 32) {
                        m.teleport(player.getLocation());
                    }
                }
            }

            // 情况二：玩家是被拴者，恢复跟随主玩家（栅栏绑定由 Fence 自己恢复）
            if (SoulLeash.getFenceLeashManager().isPlayerOnFence(playerUUID)) {
                return;
            }
            UUID sUUID = findOwner(playerUUID);
            if (sUUID == null) {
                return;
            }
            Player master = Bukkit.getPlayer(sUUID);
            if (master != null && master.isOnline()) {
                startLeashTask(master, player);
                Helper.attachLeash(player, master);
                if (!player.getWorld().equals(master.getWorld())
                        || player.getLocation().distance(master.getLocation()) > 32) {
                    player.teleport(master.getLocation());
                }
            }
        }, 20L); // 延迟 1 秒执行
    }

    /** 找到拴住该玩家的主玩家，找不到返回 null。 */
    private static UUID findOwner(UUID member) {
        for (Map.Entry<UUID, List<UUID>> entry : leashMap.entrySet()) {
            if (entry.getValue().contains(member)) {
                return entry.getKey();
            }
        }
        return null;
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent e) {
        UUID playerUUID = e.getPlayer().getUniqueId();
        // 只清理运行时的任务与绳子实体，主从关系保留在 leash_data.yml 里，下次进服继续生效
        BukkitRunnable task = leashTasks.remove(playerUUID);
        if (task != null) {
            task.cancel();
        }
        Helper.removeLeash(playerUUID);
    }

    // 监听实体受到伤害的事件
    @EventHandler
    public void onEntityDamage(EntityDamageEvent event) {
        // 检查伤害是否发生在玩家身上
        if (event.getEntity() instanceof Player) {
            Player player = (Player) event.getEntity(); // 获取玩家对象
            UUID playerUUID = player.getUniqueId(); // 获取玩家的 UUID

            // 检查是否有任何主玩家绑定了这个玩家
            if (leashMap.values().stream().anyMatch(list -> list.contains(playerUUID))) {
                // 如果伤害来源是摔落（Fall Damage），则取消伤害
                if (event.getCause() == EntityDamageEvent.DamageCause.FALL) {
                    event.setCancelled(true); // 取消摔落伤害
                }
            }
        }
    }
}
