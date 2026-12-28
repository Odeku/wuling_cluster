# 离线液晶仪表模拟器 (`cluster_simulator`)

用于在无实车环境下离线仿真五菱液晶仪表（当前内置 **F510S 星光 S** 车型配置），严格遵循 [XG10_PROTOCOL.md](../headunit_adapter/docs/XG10_PROTOCOL.md) 双端口通信协议，并提供 **1280×480 实时 Canvas 图形界面** 与车况/按键/故障灯控制台。

## 特性概览

- **零重型依赖**：仅使用 Python 3 标准库（内置轻量 HTTP + RFC6455 WebSocket 服务）与原生 HTML5 Canvas，Win/Mac/Linux 与远程 SSH 端口转发通用。
- **1:1 实车协议角色与严格校验**：
  - 模拟器作为 **TCP Client** 主动连接车机监听的 `10010`（视频与控制）和 `10011`（车身数据与显示状态）；
  - 逐帧校验 **Baseline (`SOF0`) + YUV420 (`4:2:0`)**、`16 B – 384 KB` 体积、`x + w ≤ 1280` 且 `y + h ≤ 480`，提前拦截真车硬解报错；
  - 完整还原冷启开机动画（`anim_done=0` 拒收 `SET_GATE`）、2.5 秒五分页滑动窗口手势 + 1.0 秒冷却、2.0 秒黑/白主题 `POWER BY #ccffee` 欢迎水印、3.0 秒看门狗自动回退原厂、锁车下电断连与上电重连。
- **1280×480 实时仿真屏 & 自定义底图槽位**：
  - 内置黑/白双主题高仿 Canvas 仪表屏，完整渲染全屏、局部画中画开窗、暗底抠图 HUD、推荐安全区与实时像素坐标框；
  - 支持在页面直接导入本机黑/白主题 `1280×480` 底图，或将 `dark.png` / `light.png` 放入被 `.gitignore` 忽略的 `local_skins/` 目录自动加载（不进入 Git 仓库）。

## 快速启动

```bash
cd cluster_simulator
python3 run_sim.py --model f510s --host 127.0.0.1 --ui-port 18080
```

浏览器打开：`http://127.0.0.1:18080`

## 车模门灯联调

连接车机并应用含 `CAR` 的全屏主题后，在「车模门灯」中切换四门、尾门和八路车灯。显示的十六进制值对应 10011 的 `pkt10[0x10..0x11]` 小端车身字。车机端 `/state` 中的 `carBodyWord` 为十进制值。

默认跟随对应的仪表指示灯。为兼容已有演示，「车门未关」用左前门演示。点任意车模开关会保留当前状态并进入独立控制，后续只改变所选部件。独立控制不改动仪表告警位。「全部关闭」将车身字清零，「恢复跟随指示灯」退出独立控制。倒车灯和刹车灯通过独立开关控制。

也可向 `POST /api/action` 发送以下内容。在其余灯位均关闭时，车身字应为 `0x2020`，车机读数为 `8224`。

```json
{"action":"update_vehicle","fields":{"car_body":{"tail":true,"brake":true}}}
```

使用 `{"action":"update_vehicle","fields":{"car_body":null}}` 恢复跟随。接口的部件名和位号可在 `GET /api/state` 的 `body_parts` 中查看。在本目录运行 `python3 -m unittest test_car_body` 检查报文。

## 混动油量验证

选择 PHEV 后，可在「车身实时信号」调节油量原始值。字段 `fuel_bars` 沿用原有接口名，向 `pkt10[0x3A]` 写入 0–100 的原始值，默认 68。该数值不能直接换算为油箱剩余百分比。

原始值小于 8 时油量条为空，8–50 按原始值除以 100 显示，51–90 除以 91，91 及以上显示满条。低于 15 时采用红色提示。调整油量不会改变续航读数。

## 与车机 Android App 离线联调

1. 在 Android Studio 模拟器或 USB 连接的真机/车机上启动车机端 App（照常监听 `0.0.0.0:10010` 与 `0.0.0.0:10011`，无需改代码）；
2. 在本机执行 ADB 端口转发：
   ```bash
   adb forward tcp:10010 tcp:10010 && adb forward tcp:10011 tcp:10011
   ```
3. 保持模拟器目标地址为 `127.0.0.1:10010 / 10011`（或填同局域网设备 IP），即可实时联调视频投屏、持久化恢复、方向盘分页键与 30+ 故障指示灯。

## 离线演示推流与自动化协议验收

启动模拟器后，另开终端运行自带的模拟车机脚本：

```bash
# 1. 推送 30fps 居中画中画动态测试画面（可选 --mode full / pip / hud）
python3 selftest_host.py --mode pip --fps 30

# 2. 运行 13 项全量协议自动化验收
python3 selftest_host.py --verify
```

## 扩展新车型

在 `profiles/` 目录新增车型 Profile（定义分辨率、分页循环序列、`pkt10`/`pkt11` 字段打包与故障灯位表），并在 `create_profile()` 中注册即可通过 `--model <车型>` 启动。
