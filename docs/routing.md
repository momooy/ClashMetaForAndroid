# 应用分流、网站分流、连接、流量统计、切换节点、熄屏省电、VPS 流量、Tailscale 登录、备份和日志分享

需求见 [android-routing-handoff.md](android-routing-handoff.md)，这里写实现方式和维护方法。

## 设置存在哪里

每个配置一份：`<应用数据>/files/routing/<配置 UUID>.json`，与配置目录分开，所以更新订阅、重启应用都不会动它。删除配置时一起删除，复制配置时一起复制。订阅原文件从不改写。

```json
{"version": 1,
 "apps": {"com.example.app": {"target": {"type": "proxy", "name": "VMISS"}, "uidName": ""}},
 "sites": [{"type": "suffix", "value": "example.org", "target": {"type": "direct"}, "enabled": true}]}
```

`target.type` 是 `proxy`（按名称指向节点或策略组）、`direct` 或 `reject`。「绕过 VPN」不存在这里，它就是原来的访问控制列表，对所有配置都有效。

## 拷贝到其他配置

「应用分流 → 更多 → 拷贝到其他配置」把当前配置的设置拷贝到另一个已保存的配置，换新订阅时用。

- 合并，不是整份替换：两边都设过的应用以拷过去的为准，对方独有的设置保留。确认前会写明有几个会被改掉。
- 网站分流默认一起拷贝，可以不勾。它优先于应用分流，不带过去的话，同一个应用在新配置里会走别的出口。
- 出口是按名称存的。对方没有的名称照抄过去会变成 `REJECT`，所以要先各选一个代替，全部选好才能拷贝。选「按订阅规则」就是在那边不单独设置。
- 对方的配置读取失败时不拷贝，因为无从知道缺哪些出口。
- 对方不是正在运行的配置，所以不重新载入，切换过去时才生效。
- 计算在 `RoutingCopy.kt`，写入走的是和平时改设置相同的 `patchRouting`。

## 规则怎样合并

每次载入配置时，内核读订阅、注入 tsubasa 节点、应用覆写，然后由 `core/src/main/golang/native/routing` 合并，顺序是：

1. 订阅里的局域网规则，以及直接写出 IP 地址的 `DIRECT` 规则（例如公司设备），复制到最前；
2. 用户的网站规则：完整域名、较长后缀、较短后缀、IP 段；
3. 订阅**开头**连续的其他单项 `DIRECT` 规则（具体域名、端口）；
4. 用户的应用规则（`PROCESS-NAME,<包名>,<出口>`）；
5. 订阅的全部规则，一条不改，`MATCH` 仍在最后。

几条约定：

- 没有任何设置时，配置原样载入，不加规则。
- 每条指向节点的规则后面都跟一条同条件的 `REJECT`。内核遇到不支持 UDP 的节点会跳过该规则继续往下匹配，没有这一条，UDP 就会悄悄走到别的出口。
- 节点或策略组不存在时，规则写成 `REJECT`，界面显示已失效；节点回来后自动恢复。
- 局域网和公司设备规则从订阅后面提前时会加 `no-resolve`，不产生额外的 DNS 查询。界面「优先顺序」里能看到哪些订阅规则排在前面。
- 有应用规则而订阅关闭了进程查找时，会打开（`strict`）。
- 只在载入时合并。下载和校验订阅时不合并，所以用户的规则不会挡住订阅更新。
- 设置文件损坏时不会静默忽略：界面读取时会移走它并提示重新设置。

DNS 不改动。TCP 连接把域名交给出口节点解析（`TestNamesAreResolvedAtTheExit`）。UDP（QUIC）按 mihomo 的做法先在手机上用订阅的 DNS 解析，再发给所选节点。

## 已知限制

- 规则只能指向 `proxies` 和 `proxy-groups` 里的名称。`proxy-providers` 里的节点要通过策略组选。名称里有逗号的节点不能选。
- 共用系统身份（sharedUserId）的应用无法区分，会一起设置。
- 手机开着指定域名的「私人 DNS」时，内核拿不到域名，网站规则要靠 sniffer 才能匹配。请把私人 DNS 设为自动或关闭。
- 「直连」的应用仍经过 VPN 接口，域名查询也仍用 Clash 的 DNS；要完全不经过 Clash，用「绕过 VPN」。
- 访问控制只在建立 VPN 时生效，所以改动「绕过 VPN」后，离开页面（返回，或直接切到别的应用）时 VPN 会重启一次。
- 全局模式、直连模式下所有规则都不生效，界面会提示。

## 日志分享

停止捕捉后直接询问是否分享。发出的是副本：配置里出现的服务器地址、密码、UUID、密钥、订阅链接，以及日志里正在连接的 IP 都换成 `***`，访问过的域名保留。「导出」给出的是未遮掩的原文。

安卓只告诉应用用户在分享面板里选了哪个应用，之后是否真的发出无从得知。所以选定应用时删除日志（当前页面可以恢复），只关闭面板则不删；给对方读取的副本一小时后，在下次打开应用时清理。

## 延迟测试

显示的是一次往返：在已建立的连接上发出请求到收到第一个字节的时间，取三次的中位数，不含拨号和握手。测试地址用该策略组的 `url`，没有则用内核默认地址。请求走 TLS 直到测试网站，所以经过本地 SOCKS5 的 tsubasa 节点测到的同样是到 VPS 再到网站的真实往返。内核自带的检查默认用统一延迟，订阅或覆写写明 `unified-delay` 时以其为准。


## 连接页面

主页的「连接」列出内核里正在用的连接：应用、域名或 IP、命中的规则、出口、流量，每秒刷新一次。
点一条连接可以改这个应用或这个网站的出口，写的就是「应用分流」「网站分流」的那份数据，改完只断开受影响的连接。

- 内核只在有规则需要时才查应用名。其余连接由 `tunnel/connections.go` 在打开页面时补查，每条只查一次。
- 连接可能很多，一次跨进程调用装不下，所以 `IClashManager.queryConnections` 分段返回 JSON。

「已断开」列出最近 500 条结束的连接，只在内存里，后台进程退出就没有了。分四种：

| 显示 | 含义 |
| --- | --- |
| 断开 · 流量 | 连上过，也收到过数据 |
| 断开 · 没有收到任何数据 | 连上了节点，但网站那头没有回应。节点到网站之间的问题多半是这种 |
| 连接失败：原因 | 没连上节点（直连时是没连上网站）。点开能看到内核的原始错误 |
| 被规则拒绝 | 命中了 `REJECT` |

同一个应用反复连同一个地址失败或被拒绝，合成一条并记次数，免得把别的挤掉。

内核自己不保留断开的连接，也不提供回调。`tunnel/recorder.go` 订阅内核日志：有新连接就立刻去连接表里取它的计数器，断开后计数器仍然能读；连接失败和被拒绝的只有日志里有，所以是从日志行解析的。`routing/recorder_test.go` 在真实内核上测这些，升级 mihomo 后日志格式变了会在那里失败。

为了让每条连接都有应用名，载入配置时把进程查找从 `strict` 改成 `always`（只影响何时查，不影响规则匹配）。订阅明确关闭了进程查找、又没有应用规则时不改。

## 流量统计

主页的「流量统计」，按天或按月看每个节点、每个应用用了多少。点节点看是哪些应用用的，点应用看走了哪些节点。

- 数据来自同一个 recorder。后台进程每 15 秒（熄屏时 5 分钟）取走一次增量，记在取走那一刻的日期上，每分钟写一次文件；熄屏、关机、停止 VPN 和打开页面时立即写。进程被强行结束最多丢一分钟。
- 每天一个文件：`<应用数据>/files/usage/2026-12-24.json`，整份替换写入。最多留 396 天；一天里「节点 × 应用」超过 3000 组的部分并入「其他」。
- 按手机当时的时区算日期。
- 统计的是手机和节点之间的应用数据，不含协议开销。绕过 VPN 的应用不经过 Clash，没有统计。延迟测试不计入。
- 用了 `dialer-proxy` 的节点，中转那一段会另记在中转节点上，属于「Clash 自己的连接」。
- 统计不进备份。

## 切换节点

不用打开 Clash 就能换节点，都由用户手动切换，不会自动换。

- **通知：** 标题是「配置 · 当前节点」，按钮是其他节点。其他节点超过三个时显示前两个和「更多」，后者打开节点列表。
- **快捷开关：** 「切换节点」是另一个磁贴（`NodeTileService`），原来的开关不变。点它会在当前应用上面弹出节点列表（`NodeSwitchActivity`）。「设置 → 应用」里可以添加，Android 13 起由系统询问，更早的要自己拖进去。
- **切的是哪个策略组：** 规则模式下是最后的 `MATCH` 指向的策略组；它不是手选组时，取规则里用得最多的手选组（不算只管单个应用的规则）；全局模式是 `GLOBAL`。在列表里点「换一个策略组」可以改，按配置记住。规则见 `tunnel/quick.go`。
- 和代理页一样，切换后关掉这个策略组的旧连接，选择会保存。给应用或网站单独设的出口排在策略组前面，不受影响。
- `QuickSwitch.kt` 是通知、磁贴和代理页共用的切换入口。

## 熄屏省电

「设置 → 应用 → 熄屏省电」，默认打开，运行中也能改。熄屏后连接不断开，能等的事约一分钟才做一次，亮屏或换网络时马上检查隧道。原理见 [tsubasa.md](tsubasa.md) 的 With the screen off。

- 应用自己的部分：记录连接的 recorder 从每秒一次改为 30 秒一次，流量统计从 15 秒改为 5 分钟，通知本来就不刷新。
- mihomo 自己的流量计数器每秒跑一次，不改内核关不掉，所以没有动。
- 实际省多少电、消息会不会变慢，只能在真手机上看；各家系统熄屏后的限制也不同。

## VPS 流量

主页的「VPS 流量」，从用户自己的 [Komari](https://github.com/komari-monitor/komari) 读每台 VPS 的用量和上限，快用完时发通知。代码在 `service/komari/`。

- 只读三样：`GET /api/nodes`（名称、上限）、`POST /api/rpc2` 的 `common:getNodesLatestStatus`（用量、周期）和 `common:getMe`、`common:getVersion`（密钥对不对、版本）。需要 Komari 1.1.0 以上。
- 用量一律按双向累计（上传加下载）算，不管 Komari 里设的是哪种算法；Komari 网页自己的百分比和提醒仍按它的设置。在 app 里给某一台另设上限，只影响这里的提醒。
- Komari 1.7.0 起可以由服务端按周期计数，页面会写明起止日期；否则是 VPS 上的探针自己累计。
- Clash 运行并且亮屏时每半小时看一次，熄屏时不看，打开页面时也看。到提醒线（默认 80%）、95% 和 100% 各提醒一次，新周期重新开始。
- **密钥：** 1.7.0 起用只有 `nodes:read` 的密钥。更早的版本里，密钥等于管理员，能在 VPS 上执行命令，页面会提醒。app 还会试两个不改变任何东西的请求（`admin:getLastRunVersion`、`admin:terminalList`），有一个能通过就提醒权限过大；写入类的权限没法这样试出来。
- 地址和密钥在 `<应用数据>/no_backup/komari.json`，不进备份，也不进系统的云备份；界面进程拿不到密钥，分享日志时地址和密钥都会遮掉。换地址时旧密钥一起删掉。
- 不跟随跳转，免得密钥发到别的地址。允许 `http://`（`network_security_config.xml`），但会先提醒不加密。
- 请求从 VPN 里走，按用户自己的规则选出口。

## Tailscale 登录

配置里有 `type: tailscale` 的节点、又没有写 `auth-key` 时，要由用户在浏览器里登录一次。内核只在节点第一次启动时把链接写进日志，所以由 `core/src/main/golang/native/tailnet` 盯着，需要登录时发通知，并在主页显示一张卡片，点开可以打开或复制链接。

- 从没登录过的节点，配置一载入就启动，不等有连接用到它。登录过的照旧，用到才启动。
- 链接来自节点自己的消息（IPN bus），总是现在有效的那一条；重新载入配置后会换新的。登录后、配置里去掉节点后，提示自动消失。授权到期（Tailscale 默认半年）时会再提示。
- 登录状态在 `<应用数据>/files/clash/tailscale/`，重新载入、更新订阅、重启和覆盖安装都不清除，卸载或清除数据才会没有。不进备份。
- 等登录时，连接页面里失败的原因写「Tailscale 还没登录」，原始错误前加 `tailscale needs a login`。
- 分享的日志遮掉登录链接、账号、`auth-key` 和 `control-url`。
- 为了不改内核，`tailnet.go` 用反射取节点里的 `server`。升级 mihomo 后 `TestReachesTheServer` 不过，就是它改了名。
- Tailscale 的保活不归熄屏省电管：节点启动后，熄屏时仍按它自己的节奏发包。

## 备份和恢复

「设置 → 备份和恢复」。内容：订阅（`imported` 目录和数据库里的链接、已选节点）、分流设置、访问控制、网络设置、覆写、界面设置。
不包含：自己导入的 Geo 数据库、「隐藏应用图标」、Komari 的地址和密钥、通知里切换的是哪个策略组。

- 设了密码：PBKDF2-HMAC-SHA256（31 万轮）得到密钥，64 KB 一段用 AES-256-GCM 加密，段的顺序和结尾都受保护。格式见 `service/backup/BackupFile.kt`。需要 Android 8 以上。
- 没设密码：就是一个 zip，任何人都能读，所以界面会再确认一次。
- 恢复时先整份读完并检查，再写入。相同的订阅被替换，手机上其他订阅保留。
- 自动备份的设置（文件夹、密码）不在备份里：换了手机，文件夹权限也不在了。
- 改了 `BackupData` 的含义就把 `VERSION` 加一；只加字段并给默认值则不用。

### 自动备份

`service/backup/AutoBackup.kt`。离开应用时，界面进程给后台进程发一条广播；后台算出设置的指纹，和上次存的不同才存一份 `clash-auto-<时间>.backup`。

- 指纹包括：订阅链接和名称、已选节点、分流、访问控制、网络设置、覆写、界面设置，以及自己导入的配置文件的内容。订阅自动更新不算改动。
- 每份写完读回来比对。只留自己建的最新 10 份，不碰文件夹里的其他文件。
- 失败时不打扰，下次打开主页提示一次，备份页面写明原因。
- **密码不留在手机上。** 只存 PBKDF2 算出的密钥和它的盐；每份文件另有自己的盐，用 HMAC-SHA256 从这把密钥得到该文件的密钥，文件头是 `CMFABAK2`。恢复时照常输入密码。拿到这把密钥的人能打开自动备份，但看不出密码；它和订阅一样放在应用私有目录里。
- 设置在 `<应用数据>/no_backup/auto-backup.json`，不进系统的云备份。

## 签名密钥

安卓只允许同一密钥签名的 APK 覆盖安装，密钥丢了就只能卸载重装。工作流先用仓库 secret，没有时用 Actions 缓存里的密钥；缓存一周没有编译就会被清掉，所以应当设置 secret。只需做一次：

1. 在自己的电脑上，整段粘贴运行（Linux，只用系统自带的 `openssl`，密码自动生成）：

   ```
   (
   umask 077
   openssl rand -hex 16 | tr -d '\n' > tsubasa-password.txt
   openssl req -x509 -newkey rsa:2048 -nodes -keyout tmp-key.pem -out tmp-cert.pem -days 10950 -subj "/CN=Clash Tsubasa"
   openssl pkcs12 -export -inkey tmp-key.pem -in tmp-cert.pem -name tsubasa -out tsubasa.keystore -passout file:tsubasa-password.txt
   rm tmp-key.pem tmp-cert.pem
   base64 -w0 tsubasa.keystore > tsubasa-base64.txt
   )
   ```

2. 打开仓库的 Settings → Secrets and variables → Actions，新建两个 secret：`TSUBASA_KEYSTORE_BASE64` 填 `tsubasa-base64.txt` 的内容，`TSUBASA_KEYSTORE_PASSWORD` 填 `tsubasa-password.txt` 的内容。
3. 把 `tsubasa.keystore` 和 `tsubasa-password.txt` 另存一份。GitHub 不会再把 secret 显示出来。不要把这些文件放进仓库。

装了 JDK 也可以用 `keytool` 生成 PKCS12 密钥库，存储密码和密钥密码要相同。secret 填错时，编译会停在「Signing key」一步并说明是哪一个。

别名必须是 `tsubasa`。密钥不要提交到仓库：仓库是公开的。每次编译的「Identify the APKs」一步会列出 APK 的 SHA-256、包名和签名证书指纹，指纹不变就能覆盖安装。

## 测试

```
cd core/src/foss/golang
go test -tags foss,with_gvisor,cmfa cfa/native/routing cfa/native/tunnel cfa/native/tailnet
```

`core_test.go` 在真实内核里跑合并后的规则，用本机的 SOCKS5 服务器代替节点，覆盖 TCP、UDP、裸 IP、Fake-IP、重载、节点缺失和掉线。`tailnet` 的 `TestLogin` 要先编译 `.github/e2e/tailnet-control`（Tailscale 自己的测试服务器），用环境变量 `TAILNET_CONTROL` 指给它，否则跳过。Kotlin 部分：

```
./gradlew core:testAlphaReleaseUnitTest service:testAlphaReleaseUnitTest app:testAlphaReleaseUnitTest
```

每次编译后，还会在安卓模拟器上按用户的操作走一遍（`.github/e2e/run.py`）。只改这个测试时不重新编译，直接拿上一次的 APK 来测。其中 `upgrade` 和 `upgrade-latest` 先装手机上可能有的那一版（`try-tsubasa.yaml` 的 `UPGRADE_FROM` 和 `UPGRADE_FROM_LATEST`），再覆盖安装新的；`rest` 测熄屏和亮屏，`nodes` 测两个 tsubasa 节点，这两组还各有一个连 310.30 服务器的（`nodes-310`、`rest-310`），`quick` 测通知和磁贴，`servers` 用一个假的 Komari 测 VPS 流量，`tailnet` 用测试服务器测 Tailscale 登录（真的 Tailscale 帐号没有测）；GitHub 只保留 APK 30 天，过期后把它改成较新的一次编译。

## 以后维护

- **合并上游 CMFA：** 冲突多半在 `config/load.go`、`tunnel/proxies.go`、`tunnel/connectivity.go`、`ClashManager.kt`、`LogcatActivity.kt`、`LogcatService.kt` 和 `strings.xml`。其余都是新文件。
- **升级 mihomo：** 先跑 `cfa/native/routing` 的测试。它依赖的内核行为是：`PROCESS-NAME` 用 `DefaultPackageNameResolver`、不支持 UDP 的节点会被跳过、规则文本的解析方式；还有连接日志的写法（`recorder_test.go`），再跑 `cfa/native/tailnet`。
- **改设置文件格式：** `routing/file.go` 和 `Routing.kt` 要一起改，并提高 `VERSION`；`RoutingTest.format` 固定了现在的格式。
- **不要提交** 真实订阅、服务器地址、UUID、密码、Komari 地址和密钥。测试里只用文档保留地址。
- 许可证限制同 [tsubasa.md](tsubasa.md)：APK 只供自己非商业使用，不要公开发布。
