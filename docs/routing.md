# 应用分流、网站分流和日志分享

需求见 [android-routing-handoff.md](android-routing-handoff.md)，这里写实现方式和维护方法。

## 设置存在哪里

每个配置一份：`<应用数据>/files/routing/<配置 UUID>.json`，与配置目录分开，所以更新订阅、重启应用都不会动它。删除配置时一起删除，复制配置时一起复制。订阅原文件从不改写。

```json
{"version": 1,
 "apps": {"com.example.app": {"target": {"type": "proxy", "name": "VMISS"}, "uidName": ""}},
 "sites": [{"type": "suffix", "value": "example.org", "target": {"type": "direct"}, "enabled": true}]}
```

`target.type` 是 `proxy`（按名称指向节点或策略组）、`direct` 或 `reject`。「绕过 VPN」不存在这里，它就是原来的访问控制列表。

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

## 备份和恢复

「设置 → 备份和恢复」。内容：订阅（`imported` 目录和数据库里的链接、已选节点）、分流设置、访问控制、网络设置、覆写、界面设置。
不包含：自己导入的 Geo 数据库、「隐藏应用图标」。

- 设了密码：PBKDF2-HMAC-SHA256（31 万轮）得到密钥，64 KB 一段用 AES-256-GCM 加密，段的顺序和结尾都受保护。格式见 `service/backup/BackupFile.kt`。需要 Android 8 以上。
- 没设密码：就是一个 zip，任何人都能读，所以界面会再确认一次。
- 恢复时先整份读完并检查，再写入。相同的订阅被替换，手机上其他订阅保留。
- 改了 `BackupData` 的含义就把 `VERSION` 加一；只加字段并给默认值则不用。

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
go test -tags foss,with_gvisor,cmfa cfa/native/routing cfa/native/tunnel
```

`core_test.go` 在真实内核里跑合并后的规则，用本机的 SOCKS5 服务器代替节点，覆盖 TCP、UDP、裸 IP、Fake-IP、重载、节点缺失和掉线。Kotlin 部分：

```
./gradlew core:testAlphaReleaseUnitTest service:testAlphaReleaseUnitTest app:testAlphaReleaseUnitTest
```

每次编译后，还会在安卓模拟器上按用户的操作走一遍（`.github/e2e/run.py`）。只改这个测试时不重新编译，直接拿上一次的 APK 来测。

## 以后维护

- **合并上游 CMFA：** 冲突多半在 `config/load.go`、`tunnel/proxies.go`、`tunnel/connectivity.go`、`ClashManager.kt`、`LogcatActivity.kt`、`LogcatService.kt` 和 `strings.xml`。其余都是新文件。
- **升级 mihomo：** 先跑 `cfa/native/routing` 的测试。它依赖的内核行为是：`PROCESS-NAME` 用 `DefaultPackageNameResolver`、不支持 UDP 的节点会被跳过、规则文本的解析方式。
- **改设置文件格式：** `routing/file.go` 和 `Routing.kt` 要一起改，并提高 `VERSION`；`RoutingTest.format` 固定了现在的格式。
- **不要提交** 真实订阅、服务器地址、UUID、密码。测试里只用文档保留地址。
- 许可证限制同 [tsubasa.md](tsubasa.md)：APK 只供自己非商业使用，不要公开发布。
