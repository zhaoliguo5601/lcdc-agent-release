# 立橙守护（原立橙端到端 · 物种进化执行器）

执行端 APP 的**源码 + 发行版**，一个仓。设备是种群里的个体，谁在线谁干活，谁掉线谁被拉。

原 `licheng-guard`（私有源码仓）已并入本仓，此后再没有第二处执行端仓。

## 发行版

| 版本 | 包名 | 大小 | 直链 |
|---|---|---|---|
| **v2.6.88**（当前） | `lcdc-agent-2.6.88.apk` | 24,454,994 B | [releases/download/v2.6.88](https://github.com/zhaoliguo5601/licheng-guard-release/releases/download/v2.6.88/lcdc-agent-2.6.88.apk) |
| v2.6.86 | `lcdc-agent-2.6.86.apk` | 24,454,994 B | [releases/download/v2.6.86](https://github.com/zhaoliguo5601/licheng-guard-release/releases/download/v2.6.86/lcdc-agent-2.6.86.apk) |

- 安装：`adb install -r lcdc-agent-2.6.88.apk`（覆盖装，SharedPreferences 保留）
- 回退：装旧版 APK；Android 不允许降 versionCode，需先卸载或加 `-d`
- 签名固定一套，任何版本必须同签名，否则无法覆盖升级

## 源码

```
source/app/AndroidManifest.xml      版本、权限、前台服务类型（含 microphone）
source/app/java/com/lcdc/agent/
  MainActivity.java                 一屏览主界面、模块入口、状态栏沉浸
  GlobeActivity / GlobeView         3D 星环主视觉
  TopoView                          拓扑 LOGO：三节点 + 双向脉冲
  Sonic.java                        声波握手：哨音、Goertzel 三频解码、音量/SNR
  BtBridge.java                     蓝牙 RFCOMM：多候选名识别、跳过耳机、可钉 MAC
  CmdRouter.java                    命令路由与白名单
  AgentService.java                 前台服务、WS 长连接、自愈
  Caps.java                         八项能力判定
  Ocr.java                          离线 OCR（PP-OCRv4 + onnxruntime）
  ChainMapView / EcgView / HandsView  链路板、心电、手部视图
source/build.sh                     aapt2 → javac → d8 → zipalign → apksigner（不经 Gradle）
source/publish.py                   传 TOS、写 last_url.txt
docs/动效定稿-v1.md                 GlobeView 飞行/落位的定稿基准
CHANGELOG.md                        2.6.21 起的逐版变更（止于 2.6.81）
```

**这是源码存档，不是可一键复现的构建目录**：`build.sh` 缺 `vendor/onnxruntime-android.aar`、缺 keystore，活工程在运维机本地，正式发版走 gradle `assembleRelease --offline`（`JAVA_HOME=jdk17`，编译前 `unset` 五个代理变量）。

`build.sh` 里的签名口令已改成从环境变量取（`KS_PASS` / `KEY_PASS`），本仓不放任何明文口令与密钥文件。

## 四条腿（优先级从高到低）

| 通道 | 走法 | 适用 |
|---|---|---|
| 局域网 | TCP 8899 直连 | 同 WiFi，最低延迟 |
| 云端 | WS → agentd | 跨网、跨城 |
| 蓝牙 | RFCOMM（红米发起、平板守候） | 断网、断 WiFi |
| 声波 | 2.2kHz 哨音 + 4bit FSK | 无线电全关时"你还在不在" |

> 主端点：`ws://101.200.229.90:18898/agent?dev=<dev>`（设备直连 ECS）
> 备端点：`ws://100.127.164.19:8898/agent?dev=<dev>`（Tailscale 内网）

## 模块不是并列，是棵树

- 根：通知 + 电池优化（断了前台服务被杀，所有能力一起塌）
- 干：无障碍 + 截图（没有它，别的模块想自修也没有手）
- 叶：蓝牙 / 网络守卫 / 声波（备份通道，主干断了它们顶上）

无障碍授权、电池白名单只能由系统授予，对端能"催、引导、替它执行动作"，不能替它点系统弹窗。

## 文档

- [`CHANGELOG.md`](CHANGELOG.md) — 逐版变更；2.6.82～2.6.88 未记，见数据中心单卷「发版」章
- **立橙数据中心 · 技术手册与台账** — 唯一单卷，执行端规约、发版、灾备都在 `licheng-data-center` 仓的 `docs/` 下

## 安全

签名密钥与口令**不在本仓**：加密存档在私有仓 `licheng-keys`，解密口令在 Bitwarden。

源码里 `MainActivity.DEFAULT_TOKEN` 是编译期内置的设备口令（APK 里同样存在）。本仓公开后该口径对外可见，后续版本应改为服务端下发 + 定期轮换，而不是硬编码。
