package nc;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.stream.Collectors;

public final class SoulLeash extends JavaPlugin {
    public static SoulLeash instance;
    public static final Map<UUID, List<UUID>> leashMap = new HashMap<>();
    public static final Map<UUID, BukkitRunnable> leashTasks = new HashMap<>();
    private File leashDataFile;
    public static FileConfiguration leashDataConfig;
    private static Fence fence;


    @Override
    public void onEnable() {
        if (instance != null) {
            throw new IllegalStateException("Plugin already initialized!"); // 如果已初始化则抛出异常
        }
        instance = this;  // 插件实例化
        saveDefaultConfig(); // 保存默认配置
        Lang.init(this); // 加载 config.yml 与语言文件
        Helper.setLeashAttachY(getConfig().getDouble("leash.attach-height", Helper.DEFAULT_ATTACH_Y)); // 绳子挂点高度

        // 初始化所有必要的数据
        initializeLeashData();  // 初始化配置文件
        initializeManagers();   // 注册栅栏事件

        // 加载数据
        loadLeashData();        // 主从绑定
        if (fence != null) {
            fence.loadFenceData();  // 栅栏绑定（玩家进服时再落地）
        }

        // 注册事件
        registerEvents();

        // 命令注册
        Executors executor = new Executors(this);
        Objects.requireNonNull(getCommand("leashplayers")).setExecutor(executor);
        Objects.requireNonNull(getCommand("leashplayers")).setTabCompleter(executor);


        // 启动任务
        task.startLeashEffectTask(this);
        Helper leashHelper = new Helper(this);


        getServer().getPluginManager().registerEvents(new FoodShare(this), this);
        getServer().getPluginManager().registerEvents(new BoneControl(), this);
        getServer().getPluginManager().registerEvents(new SummonAll(), this);





        Lang.logInfo(getLogger(), "console.enabled", "language", Lang.getLanguage());
    }


    @Override
    public void onDisable() {
        Fence.saveAll();  // 栅栏绑定整体重写，顺便清掉过期条目
        saveLeashData();
        Lang.logInfo(getLogger(), "console.disabled");

    }

    // 初始化 leash 数据文件
    void initializeLeashData() {
        leashDataFile = new File(getDataFolder(), "leash_data.yml");
        if (!leashDataFile.exists()) {
            try {
                leashDataFile.createNewFile();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        leashDataConfig = YamlConfiguration.loadConfiguration(leashDataFile);
    }

    // 初始化管理器
    private void initializeManagers() {
        if (fence == null) {
            fence = new Fence(this);  // 传递插件实例，构造函数里注册事件
        }
    }

    // 注册事件
    private void registerEvents() {
        getServer().getPluginManager().registerEvents(new Lookat(), this);
        getServer().getPluginManager().registerEvents(new leash(), this);
        getServer().getPluginManager().registerEvents(new dimension(), this);
        getServer().getPluginManager().registerEvents(new kill(), this);
        getServer().getPluginManager().registerEvents(new task(), this);
    }

    // 加载绑定数据
    public void loadLeashData() {
        if (leashDataConfig == null) {
            Lang.logWarn(getLogger(), "console.data-not-initialized", "file", "leash_data.yml");
            return;
        }
        leashMap.clear();
        for (String key : leashDataConfig.getKeys(false)) {
            UUID sUUID;
            try {
                sUUID = UUID.fromString(key);
            } catch (IllegalArgumentException e) {
                // fence_bounds 之类的配置段不是主从绑定，静默跳过
                if (!leashDataConfig.isConfigurationSection(key)) {
                    Lang.logWarn(getLogger(), "console.invalid-uuid", "key", key);
                }
                continue;
            }
            try {
                List<UUID> boundUUIDs = leashDataConfig.getStringList(key).stream()
                        .map(UUID::fromString)
                        .collect(Collectors.toList());
                leashMap.put(sUUID, boundUUIDs);
            } catch (IllegalArgumentException e) {
                Lang.logWarn(getLogger(), "console.invalid-uuid", "key", key);
            }
        }
    }

    public void saveLeashData() {
        if (leashDataConfig == null) {
            Lang.logWarn(getLogger(), "console.data-not-initialized", "file", "leash_data.yml");
            return;
        }
        leashMap.forEach((uuid, mUUIDs) -> {
            leashDataConfig.set(uuid.toString(), mUUIDs.stream().map(UUID::toString).collect(Collectors.toList()));
        });
        try {
            leashDataConfig.save(leashDataFile);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    /**
     * 重新加载 config.yml 与语言文件，由 /leashplayers reload 调用。
     */
    public void reloadPluginConfig() {
        reloadConfig();
        Lang.reload();
        Helper.setLeashAttachY(getConfig().getDouble("leash.attach-height", Helper.DEFAULT_ATTACH_Y));
    }

    // 获取插件实例
    public static SoulLeash getInstance() {
        return instance;
    }

    // 获取 Fence 实例
    public static Fence getFenceLeashManager() {
        return fence;
    }

}
