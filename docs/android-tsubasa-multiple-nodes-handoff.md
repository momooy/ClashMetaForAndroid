# 安卓客户端支持同一订阅内的多个 Tsubasa 节点

目标是在同一份安卓订阅、同一个 `PROXY` 组内直接选择 `Taxi-JP-Tsubasa`（UDP 15300）或 `Taxi-JP-Tsubasa-QUIC`（UDP 443）。用户只需更新配置，切换节点时继续使用已有的 Android VPN。`VMISS` 和 `Taxi-JP-Reality` 继续作为可选节点，`GOOGLE` 组保持以 `VMISS` 为默认。工作范围限定在定制安卓客户端、它的 yamabiko 移动端依赖和安卓订阅格式。

> **实现时的调整（2026-12-24）：** 隧道改为按需建立。每个节点的本地端口一直监听，有连接时才和入口握手，最后一个连接结束一分钟后断开。所以刚载入配置时有两个监听、没有会话；两个节点同时有流量时，两个会话仍然并存。旧的 `tsubasa:` 单节点写法也这样运行。原因是耗电：已建立的隧道即使空闲，也会每秒开一个 socket 检查出口网络，并定期保活。细节见 [tsubasa.md](tsubasa.md)。

## 当前状态

- 在 `feature/tsubasa-proxy` 上从 `a6f5e21d16c4750d7f34f07f7ccdbe6e5866a40f` 或更新的分支头开始。沿用定制版 Android 包名 `com.github.momooy.clash.tsubasa.alpha` 和原有签名，保持可覆盖安装旧定制版以及与官方 Clash Meta 并存。
- JP 已有两个独立入口。15300 使用原有混淆，443 使用 QUIC 外观，两者保留 FEC 和可靠流模式。两端使用 Tsubasa 310.30、线协议 2。已从独立客户端经两个入口访问 HTTPS 并确认 JP 出口。现有 APK 可通过两份独立订阅分别使用这两个入口。
- `patchTsubasa` 当前只解析一个 `tsubasa` 对象并注入一个本地 SOCKS5 节点。安卓侧 `Apply`、`Restart` 和 `supervise` 只管理一份配置。yamabiko 的 `mobile.StartProtected` 也用包级状态阻止第二次启动，因此仅改 YAML 结构或复制同一个 SOCKS5 监听地址无法实现独立切换。[安卓配置加载](../core/src/main/golang/native/config/load.go) · [安卓 Tsubasa 运行逻辑](../core/src/main/golang/native/tsubasa/tsubasa.go) · [yamabiko 移动端实现](https://github.com/momooy/yamabiko/blob/3c935ccd4a6e/mobile/mobile.go)
- 保留已有应用和网站分流的优先级与保存机制。新增 Tsubasa 节点应通过现有代理列表和覆写界面自动可选。[应用分流交接文档](android-routing-handoff.md)

## 订阅格式

保留旧版顶层 `tsubasa:` 单对象和默认监听 `127.0.0.1:7899`。新增顶层 `tsubasa-nodes:` 列表，复用原 `Spec` 的字段。两种顶层形式在同一个配置中互斥。列表中的每个节点要给出独立名称和独立回环端口。解析后为每个节点注入一个允许 UDP 的本地 SOCKS5 代理。下面只展示新字段和组，测试地址是文档占位符，发布配置从现有私有订阅取值。

```yaml
tsubasa-nodes:
  - name: Taxi-JP-Tsubasa
    server: 192.0.2.10:15300
    password: REPLACE_FROM_PRIVATE_15300_PROFILE
    listen: 127.0.0.1:7899
    config: |
      [fec]
      enabled = true
      [obfs]
      enabled = true
      prefix = "tls"
  - name: Taxi-JP-Tsubasa-QUIC
    server: 192.0.2.10:443
    password: REPLACE_FROM_PRIVATE_443_PROFILE
    listen: 127.0.0.1:7900
    config: |
      tun-addr = "10.43.0.2/24"
      transport = "udp"
      look = "quic"
      look-name = "example.com"
      [fec]
      enabled = true

proxy-groups:
  - name: PROXY
    type: select
    proxies: [Taxi-JP-Tsubasa, VMISS, Taxi-JP-Reality, Taxi-JP-Tsubasa-QUIC]
  - name: GOOGLE
    type: select
    proxies: [VMISS, Taxi-JP-Tsubasa, Taxi-JP-Reality, Taxi-JP-Tsubasa-QUIC]
```

443 的实际 `look-name` 取已验证的私有测试订阅。两个节点各用现有入口的凭据和参数，沿用其独立网段。发布配置保留现有 `proxies`、`proxy-providers`、`rule-providers`、DNS 和分流规则，继续通过 HTTPS URL 更新。

## 实现要求

1. **先校验整份配置。** 在注入和应用覆写前解析所有 Tsubasa 条目，校验名称、配置和回环监听地址。多节点模式要拒绝重复的节点名、监听端口、与已有 `proxies` 的名称冲突及非回环监听。保留旧单节点配置的加载行为。校验失败时让现有活动配置继续运行，错误指出节点和字段，避免把 TOML 原文或密码写进日志。
2. **解开两层单例。** 安卓侧以节点名管理独立实例，每个实例拥有自己的监听器、取消信号、就绪状态、重试计时和日志标签。检查 `momooy/yamabiko` 的 `mobile` 包，提供独立实例接口并保留已有包级 API 的兼容入口。可复用底层接收 `context` 和 `ProxyOptions.Control` 的 `RunProxyWith`，先审计 SOCKS 会话、日志输出及其他全局状态是否能并行复用。若需要提交依赖改动，先固定到 yamabiko 的可追溯提交，再更新安卓端 `go.mod`。[yamabiko 底层启动入口](https://github.com/momooy/yamabiko/blob/3c935ccd4a6e/internal/yamabiko/proxy.go)
3. **按差异更新实例。** 配置刷新时复用未变的实例，单个节点变更、移除或重拨只影响该节点。单节点握手失败、端口占用或重试时，其余节点仍可用。应用新配置和后台重试的状态要串行更新，防止旧回调覆盖新实例或删除后的节点再次启动。停用 VPN、切换配置或进程退出时关闭相应监听器和连接。解析和订阅校验无需建立外部隧道。
4. **沿用当前 VPN 和路由。** 每个 yamabiko 实例的外层连接都必须经过现有 `VpnService.protect` 接入，验证保护失败时连接失败，避免绕回 Android VPN。选择节点复用现有 Mihomo 策略组切换机制，失败状态走现有日志和健康检查。尊重已有用户手动选择和本地规则，失效节点不应自动变成 `DIRECT` 或切到别的出口。
5. **发布边界。** 先验证 APK 再发布多节点安卓订阅，保留旧版 APK 使用的单节点订阅并提供回退入口。现有 JP UDP 15300 和 443 服务继续并行。生产凭据和带令牌的订阅 URL 只从私有配置读取。Windows、`.66`、VMISS 服务端和既有代理出口不属于本次改动范围。

## 验收

- 启动旧单节点订阅，验证旧版格式和默认本地 7899 端口仍工作。构造双节点订阅，运行时确认两个独立回环监听，两个节点都有流量时确认两个独立会话，并能在 `PROXY` 组和现有应用分流选择器中分别选中。
- 使用同一部安卓手机、同一网络，在同一份订阅里先选 UDP 15300 再选 UDP 443。两次都完成测速和真实 HTTPS 请求。由于两者共享公网出口 IP，同时查手机日志中实际节点及连接端口，或检查对应入口的服务计数，确认请求命中各自的入口。随后切回 15300，验证无需重新导入订阅或重启 VPN。
- 模拟 443 握手失败或本地端口被占用，确认 15300、VMISS 和 Reality 仍可用。验证相反方向的隔离。测试两条配置列表项的增删、无变更刷新、快速切换订阅、VPN 停启、Wi-Fi 与移动数据切换后的重新建立连接及端口清理。
- 覆盖无效 YAML、重复名称、重复端口、非回环监听、同时声明两种顶层格式和配置刷新失败。确认没有明文凭据、订阅令牌或完整配置进入日志、测试数据和提交。
- 交付安卓代码改动、必要的 yamabiko 依赖提交、沿用原签名的可覆盖安装 APK，以及双节点订阅的真机测试结果。报告里写明哪些步骤已实际验证。
