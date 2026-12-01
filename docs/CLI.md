# 命令行控制（adb）

应用内跑一个只监听 `127.0.0.1:27183` 的文本命令服务。从电脑上用时先做端口转发：

```bash
adb forward tcp:27183 tcp:27183
python tools/dsdrctl.py status
```

服务跟着应用进程走（前台服务会留住进程），切到后台也能继续用。

## 开关

菜单 → 命令行 → 「adb 命令行控制」，默认开。关掉即停止监听。

只绑回环地址，不做应用层鉴权：**能不能连由 USB 调试授权决定**，同一 Wi-Fi 下的其它设备
连不上。不需要时在菜单里关掉即可。

## 协议

一行一条命令，响应用固定块结构：

```
OK <行数>
...数据行...
#END
```

失败时是 `ERR <原因>` 加一行 `#END`。给出行数是为了让脚本只读这么多行，
不依赖哨兵字符串（POCSAG 文本里出现 `#END` 的概率不为零）。
数据行用制表符分隔，频率一律 Hz 整数，不做千分位与单位后缀。

`tools/dsdrctl.py` 已按这个协议实现，也可以自己用 `nc` 连。

## 命令

| 命令 | 说明 |
|---|---|
| `help` | 命令列表 |
| `status` | `connected/source/hwCenterHz/viewCenterHz/spanHz/sampleRateHz/vfos/selected/adsb/txEnabled/groups` |
| `tune <频率>` | 移动选中通道（`145.5M` / `145500000`） |
| `span <跨度>` | 可视跨度（`2M` / `500k`），按本机采样率夹紧 |
| `zoom <0..1>` | 直接给缩放档位 |
| `sample <hz>` | 采样率，须在该源支持的档位内 |
| `vfo list` | `id freqHz mode bandwidth muted selected` |
| `vfo add [频率]` | 新建通道，可选指定频率 |
| `vfo del <id>` | 删除通道 |
| `vfo freq <id> <频率>` | 改某条通道的频率 |
| `vfo mode <id> <模式>` | `NFM/WFM/AM/USB/LSB/CW/RAW…` |
| `vfo mute <id> <on\|off>` | 静音 |
| `group list` | `id name vfos active viewCenter` |
| `group save <名字>` | 把当前通道存成分组 |
| `group apply <id\|名字>` | 应用分组（连可视范围一起还原） |
| `adsb on\|off\|status` | 1090 MHz 解调开关与统计 |
| `adsb list [条数]` | `icao callsign altFt gsKt lat lon seenMs` |
| `pocsag on\|off\|status` | 寻呼解码（绑当前选中通道） |
| `pocsag list [条数]` | `timeMs address baud num/txt text` |
| `pocsag clear` | 清空消息列表 |
| `tx status\|off` | 发射总开关状态 / 关闭 |
| `quit` | 断开 |

## 频率写法

`145500000`、`145.5M`、`145.5MHz`、`145k` 都行。不带单位时小于 1e6 按 **MHz** 解释
（设备最低 1 MHz，`145` 不可能是 145 Hz）。

## 几个刻意的限制

- **发射总开关不能从命令行打开**：`tx on` 一律拒绝，必须去应用内读完安全须知点同意。
  `tx off` 允许——关机这种"往安全方向"的操作不该有门槛。
- 命令走的是和界面同一个 `SdrController`，所以通道锁定、ADS-B 模式（通道不可编辑）、
  未连接等约束照样生效，`vfo freq` 会先 `selectVfo` 解锁再改。
- 解码数据是快照，不是推送流：`adsb list` / `pocsag list` 每次读当前列表。
  要持续观察就自己轮询（`while true; do ...; sleep 2; done`）。

## 例

```bash
# 调到一个频率，看有没有信号
python tools/dsdrctl.py "tune 145.5M"
python tools/dsdrctl.py status

# 开 1090，等一会儿看天上的飞机
python tools/dsdrctl.py "adsb on"
sleep 20
python tools/dsdrctl.py "adsb list 10"

# 看最近解出的寻呼
python tools/dsdrctl.py "pocsag list 20"

# 换分组
python tools/dsdrctl.py "group list"
python tools/dsdrctl.py "group apply FM组"
```
