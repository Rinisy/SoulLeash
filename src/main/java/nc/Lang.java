package nc;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * 语言文件管理器。
 *
 * <p>语言文件位于 {@code plugins/<插件名>/lang/<语言代码>.yml}，
 * 首次启动时会自动从插件 jar 中释放内置语言文件；升级插件后，
 * 语言文件中缺少的新键会自动从 jar 内置版本补齐，不会覆盖玩家已修改的内容。</p>
 *
 * <p>文本支持 {@code &} 颜色代码与 {@code &#RRGGBB} 十六进制颜色，
 * 占位符写作 {@code %name%}。</p>
 *
 * <p>用法：{@code Lang.send(player, "leash.bound", "player", other.getName())}</p>
 */
public final class Lang {

    /** 默认语言。 */
    public static final String DEFAULT_LANGUAGE = "zh_CN";
    /** 默认回退语言。 */
    public static final String FALLBACK_LANGUAGE = "en_US";
    /** 内置语言。 */
    public static final Set<String> BUNDLED_LANGUAGES = Set.of("zh_CN", "en_US");

    private static final String FOLDER = "lang";
    private static final Map<String, String> MESSAGES = new LinkedHashMap<>();
    private static final Map<String, String> FALLBACK_MESSAGES = new LinkedHashMap<>();
    private static final Set<String> WARNED_KEYS = new LinkedHashSet<>();
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private static JavaPlugin plugin;
    private static String language = DEFAULT_LANGUAGE;
    private static String fallbackLanguage = FALLBACK_LANGUAGE;

    /** 消息总开关 */
    private static boolean messagesEnabled = true;
    /** 聊天栏消息开关 */
    private static boolean chatEnabled = true;
    /** 动作栏提示开关 */
    private static boolean actionBarEnabled = true;
    /** 控制台日志开关 */
    private static boolean consoleEnabled = true;
    /** 被单独关闭的语言键（支持 {@code leash.*} 这种前缀写法） */
    private static final List<String> MUTED_KEYS = new ArrayList<>();

    private Lang() {
    }

    /**
     * 初始化语言系统，必须在插件 onEnable 阶段尽早调用。
     */
    public static void init(JavaPlugin owner) {
        plugin = owner;
        reload();
    }

    /**
     * 重新读取 config.yml 中的语言设置以及对应的语言文件。
     */
    public static void reload() {
        if (plugin == null) {
            return;
        }
        plugin.saveDefaultConfig();
        plugin.reloadConfig();
        FileConfiguration config = plugin.getConfig();

        language = normalize(config.getString("language", DEFAULT_LANGUAGE));
        fallbackLanguage = normalize(config.getString("fallback-language", FALLBACK_LANGUAGE));
        if (fallbackLanguage.equals(language)) {
            // 回退语言与当前语言相同，无需重复加载
            fallbackLanguage = "";
        }

        loadMessageSwitches(config);

        MESSAGES.clear();
        FALLBACK_MESSAGES.clear();
        WARNED_KEYS.clear();

        if (!load(language, MESSAGES)) {
            logWarn(plugin.getLogger(), "console.language-missing",
                    "language", language, "fallback", FALLBACK_LANGUAGE);
            language = FALLBACK_LANGUAGE;
            load(language, MESSAGES);
        }
        if (!fallbackLanguage.isEmpty()) {
            load(fallbackLanguage, FALLBACK_MESSAGES);
        }
    }

    /**
     * 取一条语言文本的原始内容（已替换占位符，未做颜色解析），适用于非提示类配置项。
     */
    public static String raw(String key) {
        return lookup(key);
    }

    /**
     * 取一条语言文本并替换占位符，不做颜色解析。
     *
     * @param key          语言键
     * @param placeholders 成对的占位符名称与值，例如 {@code "player", name}
     */
    public static String raw(String key, Object... placeholders) {
        String text = lookup(key);
        text = text.replace("%prefix%", lookup("prefix"));
        for (int i = 0; i + 1 < placeholders.length; i += 2) {
            text = text.replace("%" + placeholders[i] + "%", String.valueOf(placeholders[i + 1]));
        }
        return text;
    }

    /**
     * 取一条语言文本并解析为 Adventure 组件（支持 &amp; 颜色代码）。
     */
    public static Component component(String key, Object... placeholders) {
        return LEGACY.deserialize(raw(key, placeholders).replace('\u00A7', '&'));
    }

    /**
     * 向命令发送者或玩家发送一条语言文本。
     *
     * <p>发送前会按 config.yml 的 {@code messages} 开关过滤：
     * 玩家读 {@code messages.chat}，控制台读 {@code messages.console}，
     * 另外 {@code messages.disabled} 里列出的键（支持 {@code leash.*} 前缀）一律不发。</p>
     */
    public static void send(CommandSender receiver, String key, Object... placeholders) {
        if (receiver == null || !messagesEnabled || muted(key)) {
            return;
        }
        boolean toPlayer = receiver instanceof Player;
        if (toPlayer && !chatEnabled) {
            return;
        }
        if (!toPlayer && !consoleEnabled) {
            return;
        }
        receiver.sendMessage(component(key, placeholders));
    }

    /**
     * 在动作栏显示一条语言文本。
     */
    public static void actionBar(Player player, String key, Object... placeholders) {
        if (player == null || !player.isOnline() || !actionBarEnabled || muted(key)) {
            return;
        }
        player.sendActionBar(component(key, placeholders));
    }

    /**
     * 供控制台日志使用的纯文本（已去除颜色）。
     */
    public static String console(String key, Object... placeholders) {
        return PLAIN.serialize(component(key, placeholders));
    }

    /** 控制台 info 日志；受 {@code messages.console} 与 {@code messages.disabled} 控制。 */
    public static void logInfo(Logger logger, String key, Object... placeholders) {
        if (logger == null || !consoleEnabled || muted(key)) {
            return;
        }
        logger.info(console(key, placeholders));
    }

    /** 控制台 warning 日志；受 {@code messages.console} 与 {@code messages.disabled} 控制。 */
    public static void logWarn(Logger logger, String key, Object... placeholders) {
        if (logger == null || !consoleEnabled || muted(key)) {
            return;
        }
        logger.warning(console(key, placeholders));
    }

    /** 这条消息当前是否被关闭（供调用方提前跳过重逻辑）。 */
    public static boolean isMuted(String key) {
        return !messagesEnabled || muted(key);
    }

    /** 读取 config.yml 的 messages 段。 */
    private static void loadMessageSwitches(FileConfiguration config) {
        messagesEnabled = true;
        chatEnabled = true;
        actionBarEnabled = true;
        consoleEnabled = true;
        MUTED_KEYS.clear();
        if (config == null) {
            return;
        }
        ConfigurationSection section = config.getConfigurationSection("messages");
        if (section == null) {
            return;
        }
        messagesEnabled = section.getBoolean("enabled", true);
        chatEnabled = section.getBoolean("chat", true);
        actionBarEnabled = section.getBoolean("action-bar", true);
        consoleEnabled = section.getBoolean("console", true);
        for (String rule : section.getStringList("disabled")) {
            if (rule != null && !rule.isBlank()) {
                MUTED_KEYS.add(rule.trim());
            }
        }
    }

    /** 判断某个语言键是否命中 {@code messages.disabled} 里的规则。 */
    private static boolean muted(String key) {
        if (!messagesEnabled) {
            return true;
        }
        if (key == null || MUTED_KEYS.isEmpty()) {
            return false;
        }
        for (String rule : MUTED_KEYS) {
            if (rule.endsWith(".*")) {
                if (key.startsWith(rule.substring(0, rule.length() - 1))) {
                    return true;
                }
            } else if (rule.endsWith("*")) {
                if (key.startsWith(rule.substring(0, rule.length() - 1))) {
                    return true;
                }
            } else if (rule.equals(key)) {
                return true;
            }
        }
        return false;
    }

    /** 当前生效的语言代码。 */
    public static String getLanguage() {
        return language;
    }

    /** 当前生效的回退语言代码，可能为空字符串。 */
    public static String getFallbackLanguage() {
        return fallbackLanguage;
    }

    /** 是否包含某个语言键。 */
    public static boolean has(String key) {
        return MESSAGES.containsKey(key) || FALLBACK_MESSAGES.containsKey(key);
    }

    private static String lookup(String key) {
        String text = MESSAGES.get(key);
        if (text == null) {
            text = FALLBACK_MESSAGES.get(key);
        }
        if (text == null) {
            if (WARNED_KEYS.add(key) && plugin != null) {
                plugin.getLogger().warning("Missing language key: " + key
                        + " (" + language + "/" + fallbackLanguage + ")");
            }
            return key;
        }
        return text;
    }

    private static boolean load(String code, Map<String, String> target) {
        if (code == null || code.isBlank() || plugin == null) {
            return false;
        }
        String resourcePath = FOLDER + "/" + code + ".yml";
        File folder = new File(plugin.getDataFolder(), FOLDER);
        if (!folder.exists() && !folder.mkdirs()) {
            plugin.getLogger().warning("Could not create language folder: " + folder.getAbsolutePath());
        }
        File file = new File(folder, code + ".yml");
        boolean bundled = plugin.getResource(resourcePath) != null;

        if (!file.exists() && bundled) {
            plugin.saveResource(resourcePath, false);
        }
        if (!file.exists()) {
            return false;
        }

        YamlConfiguration config = YamlConfiguration.loadConfiguration(file);
        if (bundled) {
            InputStream stream = plugin.getResource(resourcePath);
            if (stream != null) {
                YamlConfiguration defaults = YamlConfiguration.loadConfiguration(
                        new InputStreamReader(stream, StandardCharsets.UTF_8));
                config.setDefaults(defaults);
                config.options().copyDefaults(true);
                try {
                    config.save(file);
                } catch (Exception ignored) {
                    // 补全失败不影响读取
                }
            }
        }

        for (String key : config.getKeys(true)) {
            Object value = config.get(key);
            if (value instanceof String text) {
                target.put(key, text);
            } else if (value != null && !(value instanceof ConfigurationSection)) {
                target.put(key, String.valueOf(value));
            }
        }
        return true;
    }

    private static String normalize(String code) {
        if (code == null || code.isBlank()) {
            return DEFAULT_LANGUAGE;
        }
        String normalized = code.trim().replace('-', '_');
        return switch (normalized.toLowerCase()) {
            case "zh", "zh_cn", "zh_hans", "zh_hans_cn", "cn", "chinese", "中文", "简体中文" -> "zh_CN";
            case "en", "en_us", "english", "英文" -> "en_US";
            default -> normalized;
        };
    }
}
