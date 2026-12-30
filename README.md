# Agy Terminal & MCP (Minecraft 26.2 Fabric Mod)

在 Minecraft **26.2 (Fabric 0.20.1 + Fabric API 0.161.2+26.2 + Java 25)** 游戏内直接弹出黑底 ANSI 终端 GUI 交互运行 **Antigravity CLI (`agy`)**，并内置 **Streamable HTTP MCP Server** 让 `agy` 实时读取/操控 Minecraft 世界。

---

## 功能亮点

### 1. 游戏内交互式 `agy` 终端 GUI
- 在游戏聊天框输入 `/agy` 即可弹出深色终端窗口（支持 ANSI 16/256/TrueColor 色彩、粗体/斜体/下划线/反色、中文宽字符、鼠标滚轮翻页、动态窗口缩放、剪贴板粘贴与工具栏按钮）。
- 后台保活：按 **`Shift + Esc`**（或点右上角 **`X`**）关闭终端界面时，`agy` 进程仍在后台运行，且游戏世界不会暂停，再次输入 `/agy` 秒切回原会话。
- 按键转发：终端运行时按 **`Esc`** 会发给 `agy`（可用于退出 `/mcp`、`/model` 等面板），支持 `Ctrl+C`、`Ctrl+D`、`Ctrl+V`（粘贴）、`Tab`、方向键、`Shift+Enter`（换行）等。

### 2. 内置 Minecraft MCP Server（49 个工具）
启动服务器时自动在 `http://127.0.0.1:25580/mcp` 启动 Streamable HTTP MCP 服务（带随机 Bearer Token 鉴权）。`bridge` 模式下，桥接脚本会把自己登记为 `~/.gemini/config/mcp_config.json` 里的 `minecraft` 服务器，由它把请求转发给 Mod 并附上玩家名，所以工具不写 `player` 时默认操作打开终端的那位玩家。该文件无法解析时桥接脚本不会改动它，只在终端里提示。1.0.12 的 32 个工具名全部保留。

**先看高层工具**：一次调用完成整件事，自己走路、换工具、瞄准、重试。

| 类别 | 工具名 | 说明 |
| --- | --- | --- |
| 感知 | `get_situational_state` | 一次返回位置、生命/饥饿/护甲、快捷栏与背包、准星目标、危险（岩浆/悬崖/缺氧等）、附近敌对生物和有用方块、AI 正在做什么 |
| | `capture_pov` | 截取玩家的第一人称画面，以图片形式交给模型（默认最长边 768 像素，不含终端和其他界面） |
| | `get_recent_events` / `watch_events` | 查看或等待最近事件（任务结束、受伤、低血量、敌对生物等）／开关自动推送 |
| 生存 | `walk_to` | 自动绕路、爬梯子、开门、重新规划；有 Baritone 时用 Baritone（默认**不**破坏地形，`allowTerrainEdits=true` 才允许） |
| | `collect_resource` | 按名字采集（`wood`、`raw_iron`、`#minecraft:logs`…），自动选工具并拾取。范围内的同类方块都会挖，包括建筑里的 |
| | `craft_item` / `smelt_item` | 合成（自动走到工作台，缺什么会说明）／熔炼（放料、放燃料、等待、取出） |
| | `manage_container` | 查看、存入、取出箱子/木桶/潜影盒/熔炉等 |
| | `engage_combat` | 持续战斗到击杀：选武器、按冷却攻击、跳劈、走位、举盾、躲苦力怕、低血量撤退。玩家只有给出 `uuid` 才会成为目标 |
| | `eat_food`、`configure_reflexes` | 吃东西；读取或调整客户端反射 |
| Baritone | `baritone_goto` / `baritone_mine` / `baritone_explore` / `baritone_farm` | 远距离移动（可挖可搭）、挖矿、探索、收割。没装 Baritone 时前两个改用内置寻路，其余会说明缺少什么 |
| | `baritone_command` / `baritone_status` / `baritone_cancel` | 执行任意 Baritone 命令、查看状态、停止 |
| 底层动作 | `move_player`、`look_at`、`player_action`、`follow_entity`、`stop_player_control` | 按键、转头、持续动作（`attack`/`use`/`jump`/`sneak`/`sprint` × `once`/`continuous`/`interval`/`stop`）、跟随、停止一切 |
| | `mine_block`、`use_item`、`attack_entity`、`interact_entity`、`mount_entity`、`dismount` | 单次挖掘、右键、攻击、交互、骑乘 |
| | `select_hotbar_slot`、`move_inventory_item`、`swap_hands`、`drop_item` | 物品栏操作 |
| 查询 | `get_server_status`、`get_player_info`、`find_blocks`、`get_block_at`、`get_blocks_in_area`、`get_nearby_entities` | 服务器、玩家、方块、实体 |
| 建造 | `set_block`、`fill_blocks`、`build_structure`、`undo_last_build` | 放置、填充、批量建造、撤销自己上一次修改（含箱子内容） |
| 指令与反馈 | `run_command`、`send_chat_message`、`send_title`、`teleport_player`、`give_item` | 指令、消息、传送、给予 |

工具最多等 45 秒。更久的 Baritone 任务在后台继续，结束时出现在 `get_recent_events` 里；`stop_player_control` 随时停止一切。

### 3. 客户端反射（每秒 20 次，不经过模型）
自动进食、自动换最佳工具、逃离岩浆/着火/溺水、被近身时还手并远离即将爆炸的苦力怕。默认 `auto`：**只在 AI 控制玩家时生效**，自己玩时不会插手。用 `/agy reflex` 切换；离开服务器后恢复默认。创造模式下不生效。

### 4. 自动模式（默认关闭）
`/agy auto on` 后，受伤、低血量、敌对生物、任务结束，以及你在聊天里写的 `@agy …` 会输入到你自己的 `agy` 终端，让它自行反应。你正在打字时会等待（没按回车的半句话会等 60 秒），两次之间至少隔 10 秒，离开服务器后自动关闭。其他玩家的聊天只进入 `get_recent_events`，**永远不会**自动输入终端。开启后 `agy` 会自己消耗模型额度。

### 5. 可选：Baritone
把 [Baritone](https://github.com/cabaletta/baritone/releases) 的 `baritone-api-fabric-1.19.0.jar`（必须是 `api-fabric` 版本，LGPL-3.0）放进**客户端**的 `mods/` 即可，服务端不需要。没有它时一切照常，用内置寻路。

Baritone 默认会把 `stop`、`help`、`goto …` 这类聊天内容当成命令而不发送。只想用 `#` 前缀的话，进游戏后输入一次 `#set chatControl false`（会保存）。

---

## 游戏内指令
- `/agy`：打开游戏内终端 GUI 并启动/重连 `agy`（每个玩家默认进入独立目录 `players/<玩家名>/`）
- `/agy project`：查看当前项目及可点击切换的预设项目列表
- `/agy project <预设名 | 个人子项目名 | 允许的路径 | default>`：切换运行项目并立即在新目录启动 `agy`
- `/agy restart`：重启当前玩家的 `agy` 会话
- `/agy stop`：停止后台 `agy` 会话
- `/agy auto [on|off]`：自动模式，默认关闭
- `/agy reflex [auto|always|off]`：客户端反射，默认 `auto`
- `/agy status`：查看当前项目、后端模式、活跃终端数、MCP 运行状态及注册命令

---

## 安装与部署

### 1. 构建 Mod
```bash
./gradlew build
```
生成的 Mod 位于 `build/libs/agy-terminal-<版本>.jar`。

### 2. 安装 Jar
- **服务端**：将 `agy-terminal-<版本>.jar` 复制到 `/opt/mc/server/mods/`
- **客户端**：将同一个 `agy-terminal-<版本>.jar` 复制到你本地 Minecraft 26.2 Fabric 客户端的 `mods/` 目录（游戏内终端 GUI 渲染需要客户端同时安装）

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
./gradlew runClientGameTest -PwithBaritone   # 同上，装上 Baritone
sudo systemd-run --uid=$USER -p Delegate=yes --pipe --wait python3 $PWD/scripts/test_agy_mc_bridge.py
```
`-PonlyTests=<正则>` 只跑名字匹配的部分。

---

## 代码结构
```
src/main/java/com/agy/mc/
  mcp/          MCP 服务器、工具注册表、A* 寻路
  mcp/tools/    工具：Vision、Navigation、Survival、Crafting、Inventory、Combat、Baritone、World、Command
  agent/        向客户端发请求（ClientLink）、事件（EventFeed、GameEvents）、自动模式（AutoNotifier）
  protocol/     2.0 新增的请求/应答/图片数据包；1.0.12 的数据包仍在 network/
  game/         服务端和客户端共用：选工具/武器/食物、资源名
  session/      agy 终端会话
src/client/java/com/agy/mc/client/
  control/      按键、转头、寻路行走、挖掘、持续动作
  reflex/       反射与战斗
  baritone/     可选的 Baritone 适配；没装时不会加载
  vision/       第一人称截图
src/gametest/   游戏内测试
```
服务端和客户端要装同一个版本。1.0.12 的客户端仍能连接并使用终端和原有动作，新功能会提示需要 2.0.0。
