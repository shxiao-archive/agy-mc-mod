# Agy Terminal & MCP (Minecraft 26.2 Fabric Mod)

在 Minecraft **26.2 (Fabric 0.20.1 + Fabric API 0.161.2+26.2 + Java 25)** 游戏内直接弹出黑底 ANSI 终端 GUI 交互运行 **Antigravity CLI (`agy`)**，并内置 **Streamable HTTP MCP Server** 让 `agy` 实时读取/操控 Minecraft 世界。

本 Mod 只做别的 Mod 没有的部分：终端、MCP、玩家身份、画面、事件和跨会话记忆。走路、挖掘、战斗、合成、求生交给客户端的 [UnionClef](https://github.com/smallduuude/unionclef-26.3-native)，建造和撤销交给服务端的 [WorldEdit](https://modrinth.com/plugin/worldedit)，假人交给 [Carpet](https://github.com/gnembon/fabric-carpet)。

---

## 功能亮点

### 1. 游戏内交互式 `agy` 终端 GUI
- 在游戏聊天框输入 `/agy` 即可弹出深色终端窗口（支持 ANSI 16/256/TrueColor 色彩、粗体/斜体/下划线/反色、中文宽字符、鼠标滚轮翻页、动态窗口缩放、剪贴板粘贴与工具栏按钮）。
- 后台保活：按 **`Shift + Esc`**（或点右上角 **`X`**）关闭终端界面时，`agy` 进程仍在后台运行，且游戏世界不会暂停，再次输入 `/agy` 秒切回原会话。
- 按键转发：终端运行时按 **`Esc`** 会发给 `agy`（可用于退出 `/mcp`、`/model` 等面板），支持 `Ctrl+C`、`Ctrl+D`、`Ctrl+V`（粘贴）、`Tab`、方向键、`Shift+Enter`（换行）等。

### 2. 内置 Minecraft MCP Server（36 个工具）
启动服务器时自动在 `http://127.0.0.1:25580/mcp` 启动 Streamable HTTP MCP 服务（带随机 Bearer Token 鉴权）。`bridge` 模式下，桥接脚本会把自己登记为 `~/.gemini/config/mcp_config.json` 里的 `minecraft` 服务器，由它把请求转发给 Mod 并附上玩家名，所以工具不写 `player` 时默认操作打开终端的那位玩家。该文件无法解析时桥接脚本不会改动它，只在终端里提示。

| 类别 | 工具名 | 说明 |
| --- | --- | --- |
| 感知 | `get_situational_state` | 一次返回位置、生命/饥饿/护甲、快捷栏与背包、准星目标、危险（岩浆/悬崖/缺氧等）、附近敌对生物和有用方块、AI 正在做什么 |
| | `capture_pov` | 截取玩家的第一人称画面，以图片形式交给模型（默认最长边 768 像素，不含终端和其他界面）。给出 `x`、`y`、`z` 时改为从外面斜上方看那个位置，用来检查建筑，`side`（八个方向或 `above`）和 `distance` 选角度。只移动镜头不移动玩家，不到一秒就还原；只限 OP、创造和旁观模式。`marks` 给看得见的生物和玩家编号，并列出 `uuid` |
| | `get_recent_events` / `watch_events` | 查看或等待最近事件（任务结束、受伤、低血量、敌对生物、玩家按了停止键等）／开关自动推送 |
| 整件事（UnionClef） | `unionclef_command` | 执行任意 UnionClef 命令：`@get iron_pickaxe`、`@goto x y z`、`@food 20`、`@equip iron`、`@deposit`、`@follow 玩家`、`@hero` 等。返回结果、消息和物品增减；超过等待时间就在后台继续 |
| | `unionclef_status` | 当前任务树、正在战斗还是进食、最近消息 |
| | `walk_to` | 绕路、爬梯子、开门；**不会**破坏或放置方块 |
| | `mine_block` / `attack_entity` | 只挖指定的一个方块／打一只生物直到击杀。玩家只有给出 `uuid` 才会成为目标，不会误选驯服的宠物 |
| | `manage_container` | 查看、存入、取出箱子/木桶/潜影盒/熔炉等，够不着时先走过去 |
| 记忆 | `manage_waypoints` | 保存、列出、搜索、删除命名地点（家、矿洞、传送门……） |
| | `find_stored_items` | 哪个箱子里有某样东西。`manage_container` 每次看过或动过的容器都会自动记下 |
| 单步动作 | `move_player`、`look_at`、`use_item`、`interact_entity`、`mount_entity`、`dismount`、`stop_player_control` | 按键、转头、右键（`holdTicks` 可长按来进食、拉弓）、交互、骑乘、停止一切 |
| | `select_hotbar_slot`、`move_inventory_item`、`swap_hands`、`drop_item` | 物品栏操作 |
| 查询 | `get_server_status`、`get_player_info`、`find_blocks`、`get_block_at`、`get_blocks_in_area`、`get_nearby_entities` | 服务器、玩家、方块、实体 |
| 指令与建造 | `run_command` | 任意指令，返回输出。`//` 开头的 WorldEdit 指令以玩家身份执行，它的回复和报错也会返回，包括 `//schem load` 这种稍后才回答的 |
| | `list_schematics` | 列出服务器上的 WorldEdit 建筑蓝图和尺寸，加载和粘贴用 WorldEdit 自己的 `//schem load`、`//paste` |
| | `set_block`、`give_item`、`teleport_player`、`send_chat_message`、`send_title` | 放一个方块、给物品、传送、消息 |

工具最多等 45 秒。更久的任务在后台继续，结束时出现在 `get_recent_events` 里；`stop_player_control` 随时停止一切。

### 3. 客户端 UnionClef（AI 要动起来就必须装）
没有它时终端、查询、画面、指令、传送照常可用；走路、挖掘、战斗、合成的工具会返回安装提示。

- **自卫**：AI 每次调用工具后的 30 秒内，UnionClef 处于待命状态，会自己还手、躲避、进食、逃离岩浆，模型思考时也有效。你按住移动键或鼠标半秒就会交还控制权；`stop_player_control`、死亡、离开服务器也会结束待命。自己玩时不介入。
- **被攻击时**：正在等待的长时间工具会立刻返回，并注明攻击者。UnionClef 任务打完会自己继续。
- **终端可以一直开着**：AI 在终端、聊天框或暂停菜单后面照样能走、挖、打；合成时换成工作台界面，用完终端会回来。
- **已关闭的部分**：UnionClef 无密码的 Python 端口和它自带的 MCP、允许他人聊天指挥的 butler 自动加入、饿了就丢下任务去找食物。每个游戏刻都会检查一次，重新加载它的设置也不会恢复。
- 自己也可以在聊天里用：`@get oak_log 16`、`@stop`、`@help`。`@agy …` 仍然发给 agy。

- **状态条和停止键**：AI 操作你时，屏幕顶部有一条状态条，写着它在做什么（黄）、正在自卫（红）或自动保护还剩几秒（绿）。按 **`F8`** 立即停下所有操作和自动保护，agy 会收到通知，不会自己重新开始。终端或聊天框开着时也有效。按键可以在 选项 → 控制 → 按键绑定 → Agy Terminal 里改。没装 UnionClef 也有。

### 4. 危险提醒
受伤、低血量、死亡、被敌对生物盯上、玩家按下停止键时，下一个工具结果会带上 `urgentAlerts`（血量、饥饿、事件）。不需要打开自动模式，AI 空闲时也不消耗额度。

### 5. 自动模式（默认关闭）
`/agy auto on` 后，受伤、低血量、敌对生物、任务结束，以及你在聊天里写的 `@agy …` 会输入到你自己的 `agy` 终端，让它自行反应。你正在打字时会等待（没按回车的半句话会等 60 秒），两次之间至少隔 10 秒，离开服务器后自动关闭。其他玩家的聊天只进入 `get_recent_events`，**永远不会**自动输入终端。开启后 `agy` 会自己消耗模型额度。

---

### 6. 自带的玩法手册
每位玩家的个人工作区里会自动放一份 `AGENTS.md`（来源：[`scripts/minecraft-playbook.md`](scripts/minecraft-playbook.md)），告诉 `agy` 什么时候用哪个工具、怎样保命、怎样用 WorldEdit 和蓝图建造、建完怎样自查。Mod 升级时它跟着更新；**一旦你改过它，就再也不会被覆盖**。想要新版时删掉它，下次 `/agy` 会重新生成。自己的规则也可以写进同目录的 `GEMINI.md`。共享项目（如 `/agy project mc-server`）里不会放。

### 7. 跨会话记忆
地点和容器内容存在世界文件夹的 `agy-terminal/<玩家 UUID>.json` 里，每位玩家一份，随世界一起备份。它是记忆，不是实时画面：你自己或 UnionClef 动过的箱子要等 AI 再看一次才会更新，结果里的 `minutesAgo` 就是距离上次看过的分钟数。文件损坏时不会被覆盖，工具会报出它的位置。

### 8. 建筑蓝图（`.schem`）
把 `.schem` 文件放进服务器的 `config/worldedit/schematics/`，就可以让 `agy` 建造它：它用 `list_schematics` 看尺寸，再用 WorldEdit 加载、旋转、粘贴，`//undo` 可以撤销。

---

## 游戏内指令
- `/agy`：打开游戏内终端 GUI 并启动/重连 `agy`（每个玩家默认进入独立目录 `players/<玩家名>/`）
- `/agy project`：查看当前项目及可点击切换的预设项目列表
- `/agy project <预设名 | 个人子项目名 | 允许的路径 | default>`：切换运行项目并立即在新目录启动 `agy`
- `/agy restart`：重启当前玩家的 `agy` 会话
- `/agy stop`：停止后台 `agy` 会话
- `/agy auto [on|off]`：自动模式，默认关闭
- `/agy status`：查看当前项目、后端模式、活跃终端数、MCP 运行状态及注册命令

---

## 安装与部署

### 1. 构建 Mod
```bash
./gradlew build
```
生成的 Mod 位于 `build/libs/agy-terminal-<版本>.jar`。

### 2. 安装 Jar
- **服务端**：`agy-terminal-<版本>.jar`，建议再装 WorldEdit 7.4.5（`worldedit-mod-7.4.5.jar`，Fabric 26.2）和 Carpet。
- **客户端**：同一个 `agy-terminal-<版本>.jar`，加上 [`unionclef-1.0.1+26.2.jar`](https://github.com/smallduuude/unionclef-26.3-native/releases/tag/v1.0.1-26.2)（GPL-3.0，独立分发，不包含在本 Mod 里）。
- 从 2.0 升级：删掉旧的 `agy-terminal-2.0.0.jar`，**也删掉单独的 `baritone-api-fabric-*.jar`**，UnionClef 自带 Baritone。

WorldEdit 只听从 OP 玩家，`//undo` 会连同箱子内容一起恢复。单次修改上限在 `config/worldedit/worldedit.properties` 的 `default-max-changed-blocks`（自带默认值 `-1` 表示不限制，建议改成 `50000`），OP 可用 `//limit` 临时调整。

### 3. 配置 `agy` 运行模式（`config/agy-terminal.json`）

首次启动服务器后会自动生成 `config/agy-terminal.json`。

#### 方式 A：`local` 模式（单人存档，或 `mc` 用户自己安装了 `agy`）
配置文件写错（JSON 无法解析）时 Mod 不会覆盖它，`/agy` 与 MCP 会保持关闭，修好后重启服务器即可。`maxUnloadedChunks`（默认 32）限制单次工具调用最多加载或生成多少个未加载区块。

默认配置即为 `local` 模式，只需确保运行 MC 的用户可执行 `agy`（或将 `agyCommand` 设为绝对路径）。

#### 方式 B：`bridge` 模式（推荐用于 `/opt/mc/server` 多用户服务器）
当 MC 服务端以 `mc` 用户运行、而 `agy` 登录在你个人 Linux 用户（如 `your-user`）下时：
1. 编辑 `/opt/mc/server/config/agy-terminal.json`，将 `"agyMode"` 改为 `"bridge"`，记下里面的 `"bridgeToken"`；
2. 在你的个人用户终端下运行桥接脚本：
   ```bash
   python3 scripts/agy-mc-bridge.py \
     --port 25581 \
     --token "<你的 bridgeToken>" \
     --agy ~/.local/bin/agy \
     --workspace ~/agy-mc-workspace
   ```
3. 游戏内输入 `/agy` 即可直连你登录好账号的 `agy`，同时 `agy` 会自动通过 `http://127.0.0.1:25580/mcp` 操作 Minecraft 世界！

用 systemd 运行桥接脚本时请在 `[Service]` 里加上 `Delegate=yes`，这样会话结束时连脱离终端的子进程也会一起清理。

### 4. 测试
```bash
./gradlew build                              # 含单元测试
./gradlew runClientGameTest                  # 用真实客户端 + 真实服务器跑一遍各类工具（会打开游戏窗口）
./gradlew runClientGameTest -PwithUnionClef  # 同上，装上 UnionClef，多测走路、任务、自卫
./gradlew runClientGameTest -PwithWorldEdit  # 同上，装上 WorldEdit，多测它的回复、撤销和蓝图；可以和上面一起用
sudo systemd-run --uid=$USER -p Delegate=yes --pipe --wait python3 $PWD/scripts/test_agy_mc_bridge.py
```
`-PonlyTests=<正则>` 只跑名字匹配的部分。终端那一项要用 `/bin/cat`，在 Windows 上会跳过。

---

## 代码结构
```
src/main/java/com/agy/mc/
  mcp/          MCP 服务器、工具注册表、每次调用外面的危险提醒（CallGuard）、WorldEdit 回复的接收
  mcp/tools/    工具：Vision、UnionClef、Navigation、Interaction、Inventory、Memory、World、Command
  agent/        向客户端发请求（ClientLink）、事件（EventFeed、GameEvents）、自动模式（AutoNotifier）、记忆（WorldMemory）
  protocol/     请求/应答/图片数据包；终端的数据包在 network/
  session/      agy 终端会话、玩法手册（Playbook）
src/client/java/com/agy/mc/client/
  ClientAgent   执行服务端的请求、停止键；AiLease 决定何时待命；StatusBar 是状态条
  unionclef/    可选的 UnionClef 适配，没装时不会加载
  vision/       第一人称和外部视角截图、编号
  mixin/        让 AI 在终端后面也能按键和瞄准，移动截图用的镜头
src/gametest/   游戏内测试
```
服务端和客户端要装同一个版本。旧客户端仍能连接并使用终端，动作类工具会提示需要 3.0，外部视角截图会提示需要 3.1。
