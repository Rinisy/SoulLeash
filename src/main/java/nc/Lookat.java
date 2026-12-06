package nc;

import io.papermc.paper.entity.LookAnchor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.event.Listener;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class Lookat implements Listener{
    public final Map<UUID, BukkitRunnable> leashTasks = new HashMap<>();
    // 玩家右键使用特定物品（这里是不死图腾）时触发的事件
    @EventHandler
    public void onCherryButtonRightClick(PlayerInteractEvent event) {
        // 只处理主手的点击事件（防止副手触发两次）
        if (event.getHand() != EquipmentSlot.HAND) return;

        // 获取当前交互的玩家（作为“主玩家”）
        Player master = event.getPlayer();

        // 若玩家手中没有物品或不是不死图腾则退出
        if (event.getItem() == null || event.getItem().getType() != Material.TOTEM_OF_UNDYING) return;

        // 调用绑定仆从注视主玩家的逻辑（通用方法）
        performSoulLeashLook(master);
    }

    // 让所有被绑定的玩家看向主玩家
    public static void performSoulLeashLook(Player master) {
        // 获取主玩家的 UUID
        UUID masterUUID = master.getUniqueId();

        // 如果该玩家没有绑定任何人，则直接返回
        if (!SoulLeash.leashMap.containsKey(masterUUID)) return;

        // 获取该玩家绑定的所有“跟随者”UUID 列表
        List<UUID> followers = SoulLeash.leashMap.get(masterUUID);
        if (followers == null || followers.isEmpty()) return;

        // 目标是主玩家的「头」，不是脚：
        // lookAt(Location, LookAnchor) 的锚点是「自己」用眼睛还是脚来算方向，
        // 目标点如果直接传 master.getLocation()（= 脚底），近处会变成低头看脚。
        Location masterEyes = master.getEyeLocation();

        // 遍历所有跟随者
        for (UUID followerUUID : followers) {
            // 根据 UUID 获取在线玩家对象
            Player follower = Bukkit.getPlayer(followerUUID);
            if (follower == null || !follower.isOnline()) {
                continue;
            }
            // 跨世界时 getEyeLocation 的方向没有意义，跳过
            if (!follower.getWorld().equals(masterEyes.getWorld())) {
                continue;
            }
            // 自己用眼睛、看向主玩家的眼睛 → 平视对方的脸
            follower.lookAt(masterEyes, LookAnchor.EYES);
        }
    }
}
