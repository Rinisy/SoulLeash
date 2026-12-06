# SoulLeash

Minecraft 26.3 插件（Paper），支持玩家之间用拴绳互绑。

- 运行环境：Paper 26.3（`paper-api` `26.3.build.+`）
- 编译要求：JDK 25（Minecraft 26.1 起的最低 Java 版本）
- 插件版本：26.3，`api-version: '26.3'`

## 功能

- 用拴绳右键玩家即可拴住对方；用剑解除。
- 玩家用不死图腾可以让被拴住的玩家看向自己（看的是**玩家的头**，不是脚：目标是玩家的眼睛位置，所以远处平视、近处微微抬头）。
- 玩家用下界之星可以把被拴住的玩家传送到身边（10 分钟冷却）。
- 玩家空手右键栅栏即可把名下所有在线被栓玩家拴在上面（潜行 + 右键解绑）。
  被拴住的玩家会被栅栏牵引，超过 12 格直接拉回，栅栏上会生成拴绳结 + 可见绳索，绑定写入 `leash_data.yml` 的 `fence_bounds` 段，重启不丢。
- 右键栅栏上的**拴绳结实体**（不是栅栏方块）同样可以继承拴绳，效果与右键栅栏一致。
- 每个人身上只会有一根绳子：重复拴绳、重进服务器、点拴绳结都会复用同一根，不会再出现第二条。
- 拴绳被拉断、拴绳结被拆、栅栏被炸掉都不会掉出拴绳物品；栅栏消失时绑定会自动解除并把绳子恢复成跟随状态。
- 绑定点按栅栏的**实际碰撞箱**定位，但落点会挑栅栏旁边（四个正方向 + 四个斜角）能落脚的地面，被拴玩家站在地上而不是骑在 1.5 格高的栅栏顶面；已经骑在顶面的老角色每 20 tick 自动被挪下来一次。
- 隐形蝙蝠（绳子端点）的高度不受栅栏绑定影响，始终是「脚底 + `leash.attach-height`」，默认 1.0。
- 剪刀剪不断本插件的绳子：拦截点覆盖实体交互（含 At 变体）、剪刀事件、以及原版真正的判定点 `PlayerUnleashEntityEvent`（剪刀走 `shearOffAllLeashConnections`，最终就是发这个事件，取消后既不解绳也不掉物品）。拿着剪刀点到「被拴的那个人」也会被拦，因为绳子挂在他身上、隐形蝙蝠就在他的碰撞箱里。万一被第三方手段剪断，下一个 tick 就挂回去。
- 只护自己的绳子：玩家给自家动物、别的玩家给任何生物剪绳，拴绳物品照常掉落（掉落物拦截只在「刚有人动过我们的绳子」的 4 秒窗口内、且落在离我们隐形蝙蝠 2 格以内时才生效）。
- 打到隐形蝙蝠不会伤到蝙蝠，伤害会原样转移到被拴的人身上（弓箭、雪球、药水等投射物按射手结算；玩家对蝙蝠造成的伤害也算到被拴人头上）。栅栏锚点用的隐形蝙蝠不转移任何伤害。
- 被拴住的玩家持续获得生命恢复效果，并且免疫摔落伤害。
- 玩家可以用食物喂被拴住的玩家。
- 被拴住的玩家戴上「绑定诅咒骨头」后只能说「┄」，用剪刀解除。
- 距离判定：超过 48 格直接传送，超过 10 格给出提示，被卡住时动作栏提醒。

## 语言配置（26.3 新增）

语言文件独立于 `config.yml`，放在插件数据目录下的 `lang/` 里：

```
plugins/SouiLeash/
├── config.yml
├── leash_data.yml
└── lang/
    ├── zh_CN.yml
    └── en_US.yml
```

`config.yml` 中的选项：

```yaml
language: zh_CN          # 当前语言
fallback-language: en_US # 缺失键或语言文件缺失时的回退语言

leash:
  attach-height: 1.0     # 绳子挂在被拴玩家身上的高度（相对脚底，单位格）
```

- 首次启动会自动释放内置语言文件，内置 `zh_CN`、`en_US` 两种。
- 升级插件后，语言文件里缺少的新键会自动从 jar 内置版本补齐，**不会覆盖**已经改过的内容。
- 语言文件里所有文本都支持 `&` 颜色代码（`&a`、`&d`、`&l`…）与 `&#RRGGBB` 十六进制颜色。
- 文本中的 `%player%`、`%seconds%`、`%language%`、`%fallback%`、`%file%`、`%key%` 是占位符，请保留。
- 找不到某个键时会自动回退到 `fallback-language`，并在控制台提示一次，不会刷屏。
- 改完语言执行 `/leashplayers reload` 即可热重载，无需重启服务器。

新增语言只需在 `lang/` 下放一份 `<代码>.yml`（例如 `ja_JP.yml`），再把 `language` 改成对应代码即可。

### 拴绳挂点高度（`leash.attach-height`）

绳子在客户端是从隐形蝙蝠身上画出来的，端点高度 = 玩家脚底 + 该值。默认 `1.0`（与原版一致，绳子端点落在脖颈附近）。

- `1.0` 脖颈（默认）、`1.4` 头部、`0.7` 腰部、`0.4` 胯部，允许 `0.0 ~ 2.5`，超出范围回退 `1.0`。
- 该值只影响绳子端点，不会改进/改出玩家或被栓玩家的站位高度。
- 隐形蝙蝠关了重力、每 tick 对齐一次，所以绳子端点不会因为玩家跑动、跳跃、掉帧而往下沉。
- 改完执行 `/leashplayers reload` 即可生效。

## 消息提示开关（`messages`）

所有提示都能关，写在 `config.yml`：

```yaml
messages:
  enabled: true      # 总开关，false = 本插件不再发任何提示
  chat: true         # 聊天栏消息（拴绳/绑栅栏/喂食/召唤的回执）
  action-bar: true   # 动作栏提示（被卡住时的即时提醒）
  console: true      # 控制台日志（加载、读数据、挂绳失败）
  disabled: []       # 精确关掉某些键，支持 * 通配
    # - leash.stuck   只关“被卡住”的提醒
    # - fence.*       关掉全部栅栏相关提示
    # - console.*     关掉全部控制台提示
```

- 三个通道开关先过滤，再看 `disabled` 名单；`disabled` 里的键一律不发。
- 玩家收消息看 `chat`，控制台执行命令看 `console`。
- 语言键名就是 `lang/*.yml` 里的键，见文件内注释。
- 改完执行 `/leashplayers reload`，开关立即生效，无需重启。

## 权限

默认都不授予，建议用 LuckPerms 分配：

- `leashplayers.admin` — 使用 `/leashplayers reload`（默认 OP）
- `leashplayers.use` — 允许对玩家使用拴绳（默认 OP）
- `leashplayers.leashable` — **可被拴**：拥有它才会被别人用拴绳拴住（默认 true，即所有人都可被拴）
- `leashplayers.be-leashed` — 上面那条权限的别名（默认 false，LuckPerms 授予时自动带上子权限）
- `leashplayers.bypass.leashable` — **可拴住任何人**：对方没有「可被拴」权限也能拴（默认 OP）

栅栏绑定同样遵守这套权限：没有「可被拴」的人拴不上栅栏，除非玩家有绕过权限。

## 构建

```bash
mvn clean package
```

产物：`target/SoulLeash-26.3.jar`。需要 JDK 25 与可访问 `https://repo.papermc.io/repository/maven-public/` 的网络。

---

# SoulLeash (English)

A Paper plugin for Minecraft 26.3 that lets players leash each other.

- Requires Paper 26.3 (`paper-api` `26.3.build.+`) and JDK 25 to build.
- Plugin version 26.3, `api-version: '26.3'`.

## Features

- Right-click a player with a lead to leash them; the owner releases with a sword.
- Totem of Undying makes the leashed player look at the owner's **head** (the eye position is used as the target, so nearby targets lift the gaze instead of staring at the feet).
- Nether Star teleports the leashed player to the owner (10 min cooldown).
- The owner can tie the leashed player to a fence.
- Leashed players get regeneration and fall-damage immunity.
- The owner can feed the leashed player or milk a cow for them.
- Wearing a Binding-Curse bone turns chat into "Meow"; shears remove it.
- Shears cannot cut the plugin's leash: entity interaction (including the At variant), the shear event **and** vanilla's real decision point `PlayerUnleashEntityEvent` are all cancelled (shears go through `shearOffAllLeashConnections`, which ultimately fires that event — cancelling it neither unleashes nor drops anything). Shears on the **leashed player** are blocked too, because the leash is attached to them and the invisible bat sits inside their hitbox. If something else cuts the rope anyway, it is re-attached on the next tick.
- Only our own rope is protected: shearing your own or anybody else's animals drops the lead item as usual (drop suppression applies only within a 4 second window after someone touched our rope, and only within 2 blocks of our invisible bat).
- Hitting the invisible bat never hurts the bat: the damage is redirected to the leashed player (projectiles are resolved to their shooter; damage dealt to the bat is credited to the person on the leash). Anchor bats used for fence ties absorb the hit without transferring anything.
- Distance rules: teleport past 48 blocks, warn past 10 blocks, action-bar hint when stuck.

## Language files (new in 26.3)

Messages live in `plugins/SouiLeash/lang/<code>.yml` and are selected by `language` in `config.yml`;
`fallback-language` covers missing keys and missing files. Bundled: `zh_CN`, `en_US`.

- Language files are extracted on first start and **merged** (not overwritten) on upgrade.
- Supports `&` color codes and `&#RRGGBB` hex colors.
- Placeholders: `%player%`, `%seconds%`, `%language%`, `%fallback%`, `%file%`, `%key%`.
- Reload with `/leashplayers reload`.
- `leash.attach-height` in `config.yml` sets where the rope attaches (blocks above the player's feet;
  default `1.0` = neck, allowed `0.0`–`2.5`). The invisible rope anchor has gravity disabled and is
  re-aligned every tick, so the rope endpoint never sinks while the player runs or jumps. This value only
  moves the rope endpoint — it never changes where the player or the pet stands.

## Fence binding

Right-click a fence with an empty hand as the owner to tie every online pet of yours to it;
sneak + right-click releases them. Bound pets are pulled back (hard snap beyond 12 blocks),
a leash knot plus a visible rope is created at the fence, and the binding is stored in
`leash_data.yml` under `fence_bounds` so it survives restarts.

Right-clicking the **leash knot entity** (instead of the fence block) inherits the leash the same way.
Every player only ever has one rope: re-leashing, rejoining and knot clicks reuse it, so no second
rope appears. Snapped ropes, removed knots and destroyed fences never drop lead items, and when the
fence disappears the binding is released automatically and the rope returns to follow mode.
The binding is anchored to the fence's real collision box, but the landing spot is picked on the
ground **next to** the fence (four sides + four diagonals, feet and head clear, solid block below), so a
bound player stands on the ground instead of floating on the 1.5-block-tall fence top; pets already
perched on the top are moved down within 20 ticks. The invisible bat (rope endpoint) always stays at
`fence feet + leash.attach-height` regardless of the fence.

## Message switches (`messages`)

Every message can be turned off from `config.yml`:

```yaml
messages:
  enabled: true      # master switch, false = the plugin sends nothing at all
  chat: true         # chat replies (leash, fence bind, feed, summon)
  action-bar: true   # action-bar hints (stuck reminder)
  console: true      # console logs (startup, data loading, leash failures)
  disabled: []       # per-key mute list, "*" wildcard supported
    # - leash.stuck   mute the stuck hint only
    # - fence.*       mute every fence message
    # - console.*     mute every console log
```

- Channel flags are checked first, then the `disabled` list; anything listed there is dropped.
- Players are filtered by `chat`, the console sender by `console`.
- Keys are the same ones used in `lang/*.yml` (see the comments there).
- `/leashplayers reload` applies the switches immediately.

## Permissions

- `leashplayers.admin` — `/leashplayers reload` (OP)
- `leashplayers.use` — use a lead on players (OP)
- `leashplayers.leashable` — **can be leashed** (default true)
- `leashplayers.be-leashed` — alias of the above (default false, grants the child permission)
- `leashplayers.bypass.leashable` — **leash anyone**, ignoring their `leashplayers.leashable` (OP)

Fence binding follows the same rules: a target without `leashplayers.leashable` cannot be tied
unless the owner has the bypass permission.
