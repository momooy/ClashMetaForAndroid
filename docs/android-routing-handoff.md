# Android 应用与网站分流开发交接

## 目标

在当前 `feature/tsubasa-proxy` 分支上升级现有定制 Clash Meta for Android，让使用者可以从界面选择安装在手机上的应用分别使用哪个代理节点，同时可以为网站设置单独出口。继续沿用当前 Android VPN Service、订阅管理、规则引擎以及内嵌 Tsubasa 的实现。

现有 APK 曾以 `2.11.38.Alpha`、提交 `a71d9fd` 交付，独立包名 `com.github.momooy.clash.tsubasa.alpha`。开始前先检查分支最新提交，以实际代码为准。升级定制版时沿用该包名及定制版既有签名；官方 Clash Meta 的包名、签名及数据保持独立。使用者在同一手机上保留官方版和定制版，系统一次只有一个活动 VPN。

## 当前订阅与默认策略

实际订阅由用户自己的服务器维护，客户端通过已保存的私有 URL 自动更新。本仓库公开，任何提交、构建日志、测试样例都不得包含真实订阅 URL、服务器地址、UUID、密码、签名密钥或其他凭据。

统一订阅提供三个节点：

- `VMISS`：VLESS Reality，主要用于指定服务。
- `Taxi-JP-Tsubasa`：顶层 `tsubasa:` 段的 `name` 指定名称；载入时由定制内核添加本地 SOCKS5 代理。
- `Taxi-JP-Reality`：JP VLESS Reality 备用入口。

两个选组是 `PROXY`（默认 Taxi-JP-Tsubasa，可选另两个节点）和 `GOOGLE`（默认 VMISS，可选另两个节点）。订阅中的 Google、YouTube、Play 和 Google 服务相关规则匹配 GOOGLE，其他未明确分类的国外流量匹配 PROXY，现有国内、局域网及公司设备直连规则继续生效。Google DNS 域名策略也使用 GOOGLE 组。Muse（Meta AI 应用）由用户在新应用分流页面亲自选择 VMISS；请勿猜测其包名或域名。

## 界面功能

在主界面提供明显的「应用分流」入口，并提供「网站分流」入口（可以放在同一设置页的两个标签）。沿用项目现有 Material/UI 组件及中文本地化。

### 应用分流

- 列出本机可联网应用，显示图标、名称、包名、当前出口。复用已有访问控制应用枚举逻辑，支持通过应用名或包名搜索、显示/隐藏系统应用。
- 点选一个应用，弹出当前活动配置实际可用的节点/策略组列表，另外有「按订阅规则」「直连」「拒绝」三个明确选项。示例中选择 Muse → VMISS，YouTube → Taxi-JP-Tsubasa，浏览器 → PROXY。
- 能按所选出口筛选应用，并快捷批量设置多个应用。设置后无需手写 YAML；当前 VPN 可安全重新加载配置。
- 已有 Android VPN 访问控制决定哪些应用被捕获，新的功能决定已捕获应用走哪个出口。被排除的应用显式显示为未受 VPN 管理；允许使用者调整原访问控制，但不能暗中绕过它。禁止让定制 Clash 自身进入回环。

### 网站分流

- 支持新增、编辑、删除、启用或停用域名、域名后缀规则，并通过同一出口选择器指定节点、策略组、直连或拒绝。默认域名后缀匹配，区分精确匹配。可选支持 IPv4/IPv6 CIDR，但必须校验输入。
- 能展示订阅内已有的 Google 等策略组及当前选择。手动站点规则可覆盖订阅默认策略，例如指定某网站使用 VMISS，同时保持其他网站使用 JP。不要将域名猜测为包名。
- 使用域名规则时考虑 DNS/Fake-IP，保留原 DNS、sniffer、rule-provider 行为。对明确的代理目标，验证有必要时 DNS 也使用相应组；确保引导解析不存在代理自引用。

## 数据与规则设计

以活动配置 UUID 为范围，使用本地持久化存储保存独立的应用包名→目标与网站→目标映射。配置更新或应用重启后仍保留。订阅原始文件保持原样；生成有效配置时合并用户覆写，不能在每次刷新时把规则永久写回订阅 YAML。

使用真实 Android 包名生成 Mihomo `PROCESS-NAME,<package>,<target>`，并验证进程发现功能（必要时启用 `find-process-mode: strict/always`）。网站使用 `DOMAIN`、`DOMAIN-SUFFIX` 或受支持的 CIDR。确保 TCP、UDP 都可匹配，不能只依靠域名或浏览器。规则应结构化校验，禁止用户输入注入逗号、换行或非法 YAML。

建议明确优先级，并在界面说明：

1. 必须保留的局域网、回环、代理引导和既有特殊直连规则（如公司设备，保持现有安全行为）。
2. 用户明确设置的网站规则。
3. 用户明确设置的应用规则。
4. 原始订阅的其他规则，按原顺序，保留原 MATCH 在最后。

网站规则优先于应用规则。例如浏览器关联 JP，但该浏览器访问单独设为 VMISS 的网站时使用 VMISS。未设应用或网站规则时完全继承订阅，不生成新 MATCH。设置「按订阅规则」应移除对应的本地映射。对不可识别的包名或节点，应显示失效状态；目标暂时缺失时实际连接应拒绝或显式失败，不能偷偷切换成 DIRECT 或另一个节点。处理节点重命名、订阅切换、更新失败及并发更新时的状态一致性。应用的选择应能按当前配置动态刷新，也要包含由 Tsubasa 创建的节点。

### 实现定位（已检查分支）

- `app/src/main/java/com/github/kr328/clash/AccessControlActivity.kt` 已使用 PackageManager 枚举本机应用并支持排序、系统应用过滤及导入导出。可复用其应用枚举与现有 AppInfo/设计组件。
- `design/src/main/java/com/github/kr328/clash/design/AccessControlDesign.kt` 可参考现有界面事件处理模式。
- `core/src/main/golang/native/config/load.go` 的 `unmarshalAndPatch` 读取配置并调用 `patchTsubasa`，按顶层 `tsubasa.name` 注入本地 SOCKS 节点。覆写合并应在注入节点后、最终验证前完成。
- `core/src/main/golang/native/config/process.go` 有现有配置处理链和 `patchOverride`；`core/src/main/golang/native/config/override.go` 已提供持久及会话覆写。优先复用可适配的接口，但不要把普通 JSON 覆写中的整个 rules 数组替换成局部规则。
- `core/src/main/java/com/github/kr328/clash/core/model/ConfigurationOverride.kt` 已提供 FindProcessMode。注意实际生效位置。
- `service/src/main/java/com/github/kr328/clash/service/clash/module/ConfigurationModule.kt` 已监听配置/覆写变更、调用 Clash.load 并恢复当前配置保存的选择器。可复用安全重载路径并处理重载失败回退。
- `core/src/main/golang/native/tsubasa/tsubasa.go` 提供现有 Tsubasa SOCKS 代理和 VpnService.protect。必须保留其保护、后台重试、协议版本（v310.30、wire 2）和正常 SS/VLESS 功能。不要新增虚构的 `type: tsubasa-tun`，不要改变服务器脚本、VPN 出站接口与现有连接路径。

## 验收

1. 在定制 APK 中可以从真实安装的应用列表中选择单个应用/多选应用，一个应用一个目标。
2. 在模拟器或真机使用测试订阅检查 VMISS、Taxi-JP-Tsubasa、Taxi-JP-Reality 节点和组显示，设置变化即时可见。Tsubasa 依然是顶层配置注入节点。
3. 验证应用规则、网站规则、直连规则的匹配顺序，覆盖 TCP/UDP、裸 IP、DNS/Fake-IP、重载、掉线和节点丢失。通过日志中的包名、命中规则、出站名核对；没有凭据输出。
4. 原始配置的国内直连、Google 默认 VMISS、默认 PROXY，以及局域网功能继续有效。手动配置网站优先，其他网站遵循应用设置和订阅。
5. 订阅重新下载、进程重启、设备重启、切换配置并返回后，用户自己的设置仍然保留，不出现重复规则；失效规则能被界面识别。
6. 定制 APK 与官方 CMFA 并存；VPN 切换与现有版本一致。提供应用实际路由测试记录、APK 包名与 SHA-256。
7. 使用当前分支已有构建工作流，遵守项目与内嵌组件许可证要求。定制 APK 供个人自用，采用现有安全签名流程。完成代码后注明修改文件、测试方法，以及后续维护方法。

参考 [Mihomo Routing Rules](https://wiki.metacubex.one/en/config/rules/) 和 [Mihomo DNS](https://wiki.metacubex.one/en/config/dns/)。先阅读本仓库最新代码，再按实际架构实现。
