# Agy Terminal & MCP

Minecraft **26.2 (Fabric)** 模组：在游戏内输入 `/agy` 打开终端运行 **Antigravity CLI (`agy`)**，并通过内置 **MCP Server** 让 `agy` 看图、记路、生存与建造。

本模组只做胶水与独有能力（终端、MCP、画面、记忆、状态条），重活交给成熟生态：移动/战斗/合成用 [UnionClef](https://github.com/smallduuude/unionclef-26.3-native)，建造/蓝图/撤销用 [WorldEdit](https://modrinth.com/plugin/worldedit)，假人用 [Carpet](https://github.com/gnembon/fabric-carpet)。

---

## 安装

环境：Minecraft `26.2` · Fabric Loader `0.20.1+` · Fabric API `0.161.2+26.2` · Java `25`

- **服务端**：`agy-terminal-3.2.0.jar`，推荐搭配 `WorldEdit 7.4.5` 与 `Carpet`
- **客户端**：`agy-terminal-3.2.0.jar` + [`unionclef-1.0.1+26.2.jar`](https://github.com/smallduuude/unionclef-26.3-native/releases/tag/v1.0.1-26.2)（独立下载；**不要**装在服务端，也不要另装独立 Baritone）

### 运行模式（`config/agy-terminal.json`）

- **`local`（默认）**：适合单机或服务端运行用户已登录 `agy`，启动即用；默认开启后台自动更新 `agy` CLI（`autoUpdateAgy: true`、`autoUpdateIntervalHours: 6`，有活跃终端时延迟至空闲后执行）。
- **`bridge`（推荐多用户服）**：将 `agyMode` 改为 `"bridge"`，用你的 Linux 用户跑桥接脚本即可连入 `/agy` 与本地 MCP（`127.0.0.1:25580`）。桥接进程默认在启动时和每 6 小时（空闲时）自动执行 `agy update`，可用 `--no-auto-update` 或 `--update-interval-hours <h>` 调整：
  ```bash
  python3 scripts/agy-mc-bridge.py --port 25581 --token "<bridgeToken>" --agy ~/.local/bin/agy --workspace ~/agy-mc-workspace
  ```

---

## 核心功能

- **游戏内终端**：`/agy` 打开深色 ANSI 终端，`Shift+Esc` 后台保活不暂停游戏。
- **自动自卫与急停**：AI 每次调用后由 UnionClef 护航 30 秒（自卫/进食/避险）；顶部状态条实时显示任务；随时按 **`F8`** 立即急停（终端或聊天开着也生效）。
- **视觉、记忆与蓝图**：支持第一人称及外部俯视截图（带生物编号）、跨会话路标与箱子物品索引、WorldEdit `.schem` 蓝图查询与撤销。
- **自动模式与内置手册**：`/agy auto on` 可主动响应遇袭或 `@agy ...` 聊天（默认关闭）；个人工作区自动生成操作手册 `AGENTS.md`（手动修改后不再覆盖）。

### 常用指令

- `/agy` — 打开/重连终端（`project` 切换目录 · `auto [on|off]` 自动模式 · `update` 立即更新 `agy` CLI · `restart` / `stop` / `status`）

<details>
<summary>内置 36 个 MCP 工具一览</summary>

| 类别 | 工具 |
| --- | --- |
| **感知与视觉** | `get_situational_state`, `capture_pov`（支持外部视角与生物编号）, `get_recent_events`, `watch_events` |
| **UnionClef 任务** | `unionclef_command`, `unionclef_status`, `walk_to`（不破坏方块）, `mine_block`, `attack_entity`, `manage_container` |
| **跨会话记忆** | `manage_waypoints`, `find_stored_items` |
| **单步与物品** | `move_player`, `look_at`, `use_item`, `interact_entity`, `mount_entity`, `dismount`, `stop_player_control`, `select_hotbar_slot`, `move_inventory_item`, `swap_hands`, `drop_item` |
| **查询与建造** | `get_server_status`, `get_player_info`, `find_blocks`, `get_block_at`, `get_blocks_in_area`, `get_nearby_entities`, `run_command`（含 WorldEdit 回显）, `list_schematics`, `set_block`, `give_item`, `teleport_player`, `send_chat_message`, `send_title` |

</details>

---

## 构建与测试

```bash
./gradlew build                                                # 构建 JAR（含单元测试）
./gradlew runClientGameTest -PwithUnionClef -PwithWorldEdit    # 真实客户端/服务端游戏内测试
```
