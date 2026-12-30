# Agy Terminal & MCP (Minecraft 26.2 Fabric Mod)

在 Minecraft **26.2 (Fabric 0.20.1 + Fabric API 0.161.2+26.2 + Java 25)** 游戏内直接弹出黑底 ANSI 终端 GUI 交互运行 **Antigravity CLI (`agy`)**，并内置 **Streamable HTTP MCP Server** 让 `agy` 实时读取/操控 Minecraft 世界。

---

## 功能亮点

### 1. 游戏内交互式 `agy` 终端 GUI
- 在游戏聊天框输入 `/agy` 即可弹出深色终端窗口（支持 ANSI 16/256/TrueColor 色彩、粗体/斜体/下划线/反色、中文宽字符、鼠标滚轮翻页、动态窗口缩放、剪贴板粘贴与工具栏按钮）。
- 后台保活：按 **`Shift + Esc`**（或点右上角 **`X`**）关闭终端界面时，`agy` 进程仍在后台运行，且游戏世界不会暂停，再次输入 `/agy` 秒切回原会话。
- 按键转发：终端运行时按 **`Esc`** 会发给 `agy`（可用于退出 `/mcp`、`/model` 等面板），支持 `Ctrl+C`、`Ctrl+D`、`Ctrl+V`（粘贴）、`Tab`、方向键、`Shift+Enter`（换行）等。

### 2. 内置 Minecraft MCP Server（32 个工具）
启动服务器时自动在 `http://127.0.0.1:25580/mcp` 启动 Streamable HTTP MCP 服务（带随机 Bearer Token 鉴权）。`bridge` 模式下，桥接脚本会把自己登记为 `~/.gemini/config/mcp_config.json` 里的 `minecraft` 服务器，由它把请求转发给 Mod 并附上玩家名，所以工具不写 `player` 时默认操作打开终端的那位玩家。该文件无法解析时桥接脚本不会改动它，只在终端里提示。`agy` 启动后立即可用：

| 类别 | 工具名 | 说明 |
| --- | --- | --- |
| 人物移动与追踪 | `walk_to` | 平滑控制玩家走向目标坐标（支持疾跑/潜行/自动跳跃跨格/游泳，会开木门和栅栏门；单次最长 45 秒） |
| | `move_player` | 直接模拟按下 W/A/S/D/跳跃/潜行/疾跑持续指定 tick |
| | `follow_entity` | Mineflayer 风格自动追踪玩家或生物移动 |
| | `stop_player_control` | 立即停止所有 AI 移动与持续动作并释放按键 |
| | `look_at` | 控制玩家转头看向指定坐标或视角 `(yaw, pitch)` |
| Carpet ActionPack & 生存互动 | `player_action` | 持续/周期动作引擎（`attack`/`use`/`jump`/`sneak`/`sprint` × `once`/`continuous`/`interval`/`stop`） |
| | `eat_food` | 自动找背包最佳食物装备并持续右键吃完 |
| | `swap_hands` | 切换主副手物品（等同按 `F`） |
| | `select_hotbar_slot` | 切换快捷栏槽位（0-8）或按物品 ID 自动从背包装备到手上 |
| | `move_inventory_item` | 在快捷栏/背包/副手/头胸腿脚装备栏间移动或穿戴物品 |
| | `mine_block` | 挥手并挖掘指定坐标（或准星指向）的方块 |
| | `use_item` | 右键使用手中物品或交互目标方块（开门/开箱/拉杆/吃东西/放方块） |
| | `attack_entity` | 转向、挥手并攻击指定或附近生物 |
| | `interact_entity` | 转向并右键交互实体（村民交易/喂食/剪羊毛/挤奶等） |
| | `mount_entity` / `dismount` | 骑乘附近载具/坐骑（船/矿车/马等）或下坐骑 |
| | `drop_item` | 丢弃手中单个或整组物品 |
| 世界与雷达查询 | `find_blocks` | 方块雷达：按精确 ID 或关键词扫描周围方块并按距离排序 |
| | `get_server_status` | TPS/MSPT、在线玩家、时间、天气、难度、维度 |
| | `get_player_info` | 坐标、朝向、生命/饥饿、模式、背包、准星指向方块 |
| | `get_block_at` | 读取指定坐标的精确方块状态 |
| | `get_blocks_in_area` | 扫描 3D 区域方块统计与非空气坐标 |
| | `get_nearby_entities` | 查询指定位置或玩家周围的生物/实体 |
| 方块建造与编辑 | `set_block` | 放置单个方块（支持完整 blockstate，自动记录撤销栈） |
| | `fill_blocks` | 区域填充（`replace`/`keep`/`hollow`/`outline`/`replace_filter`） |
| | `build_structure` | 批量建造结构（单次最多 `maxBuildBlocks` 个方块，单步可撤销） |
| | `undo_last_build` | 撤销该玩家自己上一次 `set_block`/`fill_blocks`/`build_structure`（含箱子内容） |
| 指令与反馈 | `run_command` | 执行任意 MC 原版/Mod 指令并捕获输出（指令失败时返回错误） |
| | `send_chat_message` | 发送彩色聊天消息给指定玩家或全体 |
| | `send_title` | 发送屏幕 Title、Subtitle、ActionBar 提示 |
| | `teleport_player` | 传送玩家（支持跨维度与视角） |
| | `give_item` | 给予玩家物品 |

---

## 游戏内指令
- `/agy`：打开游戏内终端 GUI 并启动/重连 `agy`（每个玩家默认进入独立目录 `players/<玩家名>/`）
- `/agy project`：查看当前项目及可点击切换的预设项目列表
- `/agy project <预设名 | 个人子项目名 | 允许的路径 | default>`：切换运行项目并立即在新目录启动 `agy`
- `/agy restart`：重启当前玩家的 `agy` 会话
- `/agy stop`：停止后台 `agy` 会话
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
./gradlew test
sudo systemd-run --uid=$USER -p Delegate=yes --pipe --wait python3 $PWD/scripts/test_agy_mc_bridge.py
```
