# TunnelFusion Phase 3 (`v0.3.0`) 技术与交互方案

> **分支与版本策略**：
> - `main` 分支已通过 `v0.2.0` Tag 定格“轻量代理 + 组网出站融合”稳定基线。
> - Phase 3 全程在 `feat/phase3` 分支开发与真机验证，确保**零新增外部依赖、零包体膨胀、默认关闭高阶能力零运行时开销**，实测稳定后再合入 `main` 发布 `v0.3.0`。
> - **明确不做的边界**：不做手机充当局域网网关（`advertise-routes`）或公网出口（`advertise-exit-node`），不引入第二套代理内核。

---

## 一、Phase 3 核心目标总览

| 模块 | 解决的核心痛点 | 涉及文件 | 关键设计要点 |
| :--- | :--- | :--- | :--- |
| **1. 本机服务入站与端口映射** | 组网内 Mac / PC 无法访问手机上的 SSH（Termux `:8022`）、HTTP/WebDAV、Syncthing 等服务；且非 Root 安卓无法监听 `<1024` 端口 | `core/mobile/tailnet_inbound.go`（新增）、[tailnet_outbound.go](../core/mobile/tailnet_outbound.go)、[plan.go](../core/mobile/plan.go)、[FusionVpn.kt](../android/src/main/java/dev/tunnelfusion/FusionVpn.kt) | 基于 `tsnet.Server.RegisterFallback{TCP,UDP}Handler` 转发至本机 `127.0.0.1` / `[::1]`（不走 `protectSocket`）；默认关闭，支持端口白名单与免 Root 端口映射（如 `22:8022`）；运行期改端口**原子热生效，不重启 `tsnet` 也不重建 TUN** |
| **2. 免填密钥网页登录与域名自动发现** | 每次注册设备都要去服务器敲命令行生成 `pre-auth key`；用户不知道该填什么 `MagicDNS` 后缀 | [tailnet_outbound.go](../core/mobile/tailnet_outbound.go)、[PhaseTwoPages.kt](../app/src/main/java/dev/tunnelfusion/app/PhaseTwoPages.kt)、[MainActivity.kt](../app/src/main/java/dev/tunnelfusion/app/MainActivity.kt) | `TailnetStatus()` 安全透出 HTTPS `authUrl` 与协调器下发的 `magicDnsSuffix`；`NeedsLogin` 时支持一键拉起系统浏览器完成网页授权，连接后支持一键采纳协调器 MagicDNS 后缀 |
| **3. 组网表单“减法重构”与文案消歧** | 组网配置页一上来平铺 5 个技术输入框压迫感强；“接管子网 / 全部断开”措辞有歧义 | [ConfigurationPages.kt](../app/src/main/java/dev/tunnelfusion/app/ConfigurationPages.kt)、[MainActivity.kt](../app/src/main/java/dev/tunnelfusion/app/MainActivity.kt)、[ui_prototype.html](./ui_prototype.html) | 默认仅露「协调服务器 + 网页登录/可选密钥」（设备名按 `Build.MODEL` 自动预填）；将 MagicDNS、**可访问的对端子网**、**本机服务入站**收进默认折叠的「高级网络与入站设置」；“全部断开”改为「关闭 VPN」 |
| **4. 系统私人 DNS 冲突检测与文档定界** | 用户手机开启系统“私人 DNS（DoT）”导致内网 MagicDNS 解析静默失效，排障困难 | [PhysicalNetworkObserver.kt](../android/src/main/java/dev/tunnelfusion/PhysicalNetworkObserver.kt)、[FusionVpn.kt](../android/src/main/java/dev/tunnelfusion/FusionVpn.kt)、[README.md](../README.md) | 监听 `LinkProperties.isPrivateDnsActive`（API 28+），当组网启用内网域名且系统开启私人 DNS 时在首页顶部给出明确黄条提醒；强化 `README.md` 生态定位与已知边界说明 |

---

## 二、核心模块详细工程设计

### 1. 组网本机服务入站与免 Root 端口映射（`core/mobile/tailnet_inbound.go`）

#### 1.1 为什么基于 `tsnet` 回环转发是安卓最优解
非 Root 安卓系统只允许活跃 `VpnService` 持有唯一一张 TUN 网卡（已被 `sing_tun` 占用）。在用户态 `tsnet.Server` 终结对端发往本机 `100.64.x.y` / `fd7a:...` 的 TCP/UDP 流，再通过标准库 Socket 转发至本机 `127.0.0.1:<localPort>`（或 `[::1]:<localPort>`）：
- 手机上任何监听在 `0.0.0.0`、`::` 或 `127.0.0.1` 的应用（Termux `sshd`、HTTP/FTP/WebDAV 服务、Syncthing、LocalSend 等）均可直接收到连接；
- Linux/Android 内核 `local` 回环路由表优先级为 `0`（高于 Android VPN UID 规则），流量直走 `lo` 接口，**绝不会回环进入 `tun0`**；
- 可在用户态直接把组网侧的 `22`、`80`、`443` 等特权端口映射到本机非特权端口（如 `8022`、`8080`、`8443`），彻底绕开非 Root 安卓无法绑定 `<1024` 端口的限制。

#### 1.2 数据模型与校验规则
- **Kotlin SDK 模型与 JVM 二进制兼容（[FusionVpn.kt](../android/src/main/java/dev/tunnelfusion/FusionVpn.kt)）**：
  ```kotlin
  data class InboundPortRule(
      val tailnetPort: Int,
      val localPort: Int = tailnetPort,
  )

  sealed interface TailnetInbound {
      data object Disabled : TailnetInbound
      data class AllowList(val rules: List<InboundPortRule>) : TailnetInbound
      data class AllowAll(val overrides: List<InboundPortRule> = emptyList()) : TailnetInbound
  }

  class TailnetConfig(
      val controlUrl: String,
      val hostname: String,
      val authKey: String? = null,
      val dnsSuffix: String = "",
      subnetRoutes: List<String> = emptyList(),
      val inbound: TailnetInbound = TailnetInbound.Disabled,
  ) {
      val subnetRoutes: List<String> = subnetRoutes.toList()

      @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
      constructor(
          controlUrl: String,
          hostname: String,
          authKey: String? = null,
          dnsSuffix: String = "",
          subnetRoutes: List<String> = emptyList(),
      ) : this(controlUrl, hostname, authKey, dnsSuffix, subnetRoutes, TailnetInbound.Disabled)
      // ...
  }
  ```
  - **为什么必须显式保留 `DeprecationLevel.HIDDEN` 5 参次构造器**：`v0.2.0` 产物中 `TailnetConfig` 已发布两条 JVM 构造器签名——5 参 `<init>(String, String, String, String, List)` 与默认参数桥接 `<init>(String, String, String, String, List, int, DefaultConstructorMarker)`。仅在主构造器末尾追加默认参数会把两条签名整体变成 6 参 / 8 参，导致未重新编译的宿主调用方触发 `NoSuchMethodError`。保留带默认值的 `HIDDEN` 5 参次构造器可同时生成新旧全部 4 条 JVM `<init>` 字节码签名，且对新编译的 Kotlin 源码零重载歧义。
- **表单文本语法与 Go 侧统一校验（`ValidateTailnetConfig`）**：
  - 用户在 UI 输入框可填写逗号/空格/换行分隔的端口或映射：`8080, 22:8022, 8384`；
  - 校验规则：
    1. `tailnetPort` 与 `localPort` 均必须在 `1..65535` 之间；
    2. 禁止重复声明同一个 `tailnetPort`（防止映射歧义）；
    3. `AllowList` 模式下 `rules` 不能为空（若为空提示“请至少填写一个要开放的端口，或切换为关闭入站”）；
    4. 禁止映射 `tailnetPort == 53` 且目标为 `100.100.100.100`（Quad100 由目标 IP 校验天然隔离）。

#### 1.3 转发实现与安全防护细节
1. **严格校验目标 IP 属于本机节点**：
   ```go
   func (t *managedTailnet) isSelfTailscaleIP(addr netip.Addr) bool {
   	v4, v6 := t.server.TailscaleIPs()
   	return (v4.IsValid() && addr == v4) || (v6.IsValid() && addr == v6)
   }
   ```
   若 `!t.isSelfTailscaleIP(dst.Addr())`，回调直接返回 `nil, true` 拒绝连接，绝不将发往其他地址的流量打向本机 `127.0.0.1`。
2. **不使用 `protectSocket` 的纯回环拨号器**：
   - 使用标准库 `net.Dialer{Timeout: 3 * time.Second}`（**不经过** `mihomo/component/dialer`，避免 `DefaultSocketHook` 将回环 Socket 绑定到外部物理网卡 `fwmark`）；
   - TCP 优先拨号 `127.0.0.1:<localPort>`；若返回 `ECONNREFUSED`，自动回退尝试 `[::1]:<localPort>`（兼容仅监听 IPv6 `::1` 的本地服务）；双向 `io.Copy` 完成后执行 `CloseWrite()` 半关闭透传，同时监听 `<-t.ctx.Done()` 强制关闭连接。
   - UDP 使用 `net.DialUDP("udp", nil, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(localPort)})`，双向包转发维护 `60s` 空闲超时（`SetReadDeadline`），超时或 `t.ctx.Done()` 立即释放句柄。
3. **并发会话限流**：
   - `managedTailnet` 内置容量为 `128` 的入站并发信号量 `inboundSem chan struct{}`；超出上限的新入站流直接拒绝，防止组网内异常扫描耗尽手机文件描述符。
4. **活跃入站会话追踪、规则收紧即时断流与零竞态登记**：
   - 原子替换端口表本身只影响后续新建连接；同时必须封死“连接按旧策略获准、却在策略更新遍历完会话表后才写入登记表”的并发 TOCTOU 窗口：
   - **同一把互斥锁（`inboundMu`）统一收敛“最终策略复核 + 会话登记”与“策略替换 + 失配收集”**：
     1. **建连登记路径**：回调快速初筛放行后，在真正拨号/转发前获取 `inboundMu.Lock()`，**在同一临界区内复核当前策略 `policy.resolve(tailnetPort)` 并注册会话句柄 `sessions[id] = sess`**（内置 `context.WithCancel` 与底层双端连接关闭器），随后解锁执行 `DialContext(sess.ctx, ...)`；本地 Socket 建连成功挂载到 `sess` 时若发现 `sess` 已被并发标记关闭则立即释放双端句柄，退出时 `defer` 加锁移除 `sessions[id]`。这样即使连接正处在拨号握手途中，策略收紧也能立即取消并关闭它，不会漏掉任何半开或刚建好的 TCP/UDP 会话。
     2. **策略更新路径（`setInbound(next)`）**：在 `inboundMu.Lock()` 内替换 `policy = next`，遍历 `sessions` 收集所有在新策略下不再允许该 `tailnetPort` 或目标 `localPort` 发生变更的会话并从表中摘除，**先执行 `inboundMu.Unlock()` 解锁，再在锁外逐一调用 `sess.close()`**（避免在锁内执行 Socket `Close` 引发阻塞或死锁）；未受影响端口的活跃会话保持不断流。
5. **独立入站热更新快速路径（绕开 `proxy-providers` 整份配置重载与 TUN 重建）**：
   - **背景约束**：现有 `canReconfigure()` 在订阅包含 `proxy-providers` 等动态节点时会返回 `false` 并回退为重建 Android TUN；此外，`HostModel.chooseProxy()` 在运行期切换节点时只调 `FusionVpn.selectProxy` 而不触发 `Start/Reconfigure`，会导致内存态 `selectedProxies` 与启动时的 `activePlan.selectedProxies` 不同。
   - **独立快速路径设计**：
     1. 计算 `plan.tailnetIdentity` 时**排除 `Inbound`**（仅对 `{ControlURL, Hostname, AuthKey, Domain, SubnetRoutes}` 计算摘要）。
     2. 在 `Plan` 上新增 `coreSignature [32]byte`，仅对 **`{ProxyYAML, ProfileID, RoutingMode, MTU, TailnetIdentity}`** 计算摘要（**同时排除 `Tailnet.Inbound` 与 `SelectedProxies`**）。
     3. 暴露 `func (plan *Plan) TryUpdateInboundOnly() bool`（在 `lifecycleMu` 锁内执行）：当 `listener != nil && activePlan != nil && activeTailnet != nil && plan.tailnet != nil && plan.coreSignature == activePlan.coreSignature` 时，直接调用 `activeTailnet.setInbound(plan.inbound)`、同步 `restoreSelections(activeConfig, plan.selectedProxies)` 并更新 `activePlan = plan` 后返回 `true`——**完全不经过 `supportsHotReload`、`parsePlan` 或 `executor.ApplyConfig`**，即便当前订阅使用了 `proxy-providers` 也能零闪断热更入站规则！
     4. [FusionVpnService.kt](../android/src/main/java/dev/tunnelfusion/FusionVpnService.kt) 在 `owner === this && builderKey == activeBuilderKey` 分支中，**优先尝试 `plan.tryUpdateInboundOnly()`**，未命中时再走原有的 `plan.canReconfigure()` → `plan.reconfigure()` 路径。
     5. 同时在普通 `Reconfigure()` 的 `attachTailnet(plan, cfg, existing)` 分支中，复用 `existing` 时也必须调用 `existing.setInbound(plan.inbound)`，覆盖“同时修改可热更订阅配置与入站端口”的组合场景。

---

### 2. 免填密钥网页登录（`AuthURL`）与 MagicDNS 后缀自动发现

#### 2.1 `TailnetStatus()` 安全增强（[tailnet_outbound.go](../core/mobile/tailnet_outbound.go)）
在 `managedTailnet.status()` 解析 `client.Status(ctx)` 时新增两个只读字段：
1. **`authUrl`（严格校验 HTTPS Scheme）**：
   ```go
   if parsed, err := url.Parse(state.AuthURL); err == nil && parsed.Scheme == "https" && parsed.Host != "" {
   	result["authUrl"] = parsed.String()
   }
   ```
   - *安全边界*：仅允许 `https://` 授权链接透传给 UI，防止恶意或配置错误的控制面返回 `intent://`、`file://`、`javascript:` 等危险 Scheme 触发 Android Intent 劫持；内核日志环形缓冲继续对所有 URL 保持 `[redacted]` 脱敏。
2. **`magicDnsSuffix`**：
   ```go
   if state.CurrentTailnet != nil {
   	suffix := strings.Trim(strings.ToLower(state.CurrentTailnet.MagicDNSSuffix), ".")
   	if suffix != "" && validHostname(suffix) {
   		result["magicDnsSuffix"] = suffix
   	}
   }
   ```

#### 2.2 客户端免密钥登录交互流
1. **表单允许留空 `authKey` 直接启动**：
   - 用户选择 `Tailscale 官方`（或填好自建 Headscale 地址）后，**无需填写预授权密钥**，保存并打开「私有组网」开关。
   - `managedTailnet.startAsync()` 启动后，`tsnet` 自动进入 `StartLoginInteractive` 并在 `Status.AuthURL` 中生成一次性注册链接。
2. **一键跳转浏览器授权**：
   - 首页顶部告警卡与组网页状态区检测到 `backendState == "NeedsLogin"`：
     - 若 `authUrl` 非空：展示 **「打开浏览器完成组网登录」** 主按钮（点击通过 `Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))` 拉起系统浏览器）及「复制登录链接」辅助动作；用户在浏览器点确认后，App 内 `tailnetStatus()` 轮询会自动变成 `协调器已连接` 并落盘 `tailscaled.state`。
     - 若 `authUrl` 暂未生成或协调器仅支持密钥：保留「填写预授权密钥」提示。
3. **MagicDNS 后缀一键采纳**：
   - 当组网已连接（`Running`），若协调器返回了 `magicDnsSuffix`（如 `tail1234.ts.net` 或 `home.example.org`），且用户当前 `Enrollment.dnsSuffix` 为空，在组网页状态卡下方直接展示提示行：**`协调器内网域名 <magicDnsSuffix>` +「启用域名解析」** 按钮（点击后自动填入 `dnsSuffix` 并触发平滑重配，无需用户手敲）。

---

### 3. 组网界面“减法重构”与全局细节打磨

为确保合入功能后应用整体观感**比 `v0.2.0` 更轻量易用**：

1. **组网接入表单分层（默认极简 + 高级项折叠）**
   - **默认可见区（仅 3 项，新手 5 秒配完）**：
     - 协调器切换胶囊：`Headscale 自建` / `Tailscale 官方`；
     - `协调服务器 URL`（选官方时自动填好并可只读/折叠）；
     - `本机设备名称`：**首次未配置时自动根据 `Build.MODEL` 生成合法默认名**（例如 `"Pixel 9 Pro"` → `"pixel-9-pro"`，过滤非 ASCII 字符并收敛连字符，兜底 `"android-phone"`），避免用户手填报错；
     - `预授权密钥（选填，留空可通过浏览器登录）`。
   - **折叠区：「高级网络与入站设置」（默认收起；当内部任一字段非空/非默认或存在校验错误时自动展开）**：
     - `MagicDNS 后缀（选填）`；
     - `可访问的对端子网（选填）`（原“接管子网”措辞更正，明确提示*“填写对端路由节点已批准的子网 CIDR，供本机主动访问”*）；
     - `本机服务入站`：三段胶囊 `关闭（默认）` / `指定端口` / `全部端口`；选中非关闭态时展示 `端口或映射规则` 输入框（占位提示：`例如 8080, 22:8022（外部访问 22 转发至本机 8022）`）。
2. **首页与代理页语义优化**
   - 首页主控卡底部的 `"全部断开"` 按钮更名为 **「关闭 VPN」**（消除“清零流量统计”与“断开连接流”的歧义）。
   - 首页「公网代理」通路卡片与代理策略组在运行态显示当前生效的实时出口（例如策略组选中 `自动选优` 时，副标题展示实际测速命中的落地节点名）。

---

### 4. 系统「私人 DNS（Private DNS）」冲突检测与 README 完善

1. **私人 DNS 状态感知（[PhysicalNetworkObserver.kt](../android/src/main/java/dev/tunnelfusion/PhysicalNetworkObserver.kt) & [FusionVpn.kt](../android/src/main/java/dev/tunnelfusion/FusionVpn.kt)）**
   - 在 `PhysicalNetwork` 快照中增加 `val privateDnsActive: Boolean`（`Build.VERSION.SDK_INT >= 28 && links?.isPrivateDnsActive == true`）；
   - `FusionVpn` 暴露只读状态流 `val privateDnsActive: StateFlow<Boolean>`（仅在隧道运行期间反映当前底层网络状态，停止时重置为 `false`）；
   - `:app` 首页在 `mode.hasTailnet() && !settings.enrollment?.dnsSuffix.isNullOrBlank() && privateDnsActive` 时展示琥珀色提示卡：**「系统“私人 DNS”已开启」** + *“Android 加密私人 DNS 可能会绕过组网内网域名解析；若内网域名无法访问，请将系统私人 DNS 设为自动或关闭。”*
2. **`README.md` 结构升级**
   - 顶部增加一句话核心价值定位（面向 Clash/mihomo 存量订阅生态的零转换组网融合方案）；
   - 更新功能范围表（补充可选的本机指定端口入站与免 Root 端口映射、交互式网页登录）；
   - 新增 **「已知限制与选型边界」** 小节（明确说明系统严格私人 DNS / 应用内置 DoH 的影响、不做手机充当局域网子网网关或 Exit Node、不支持系统 Always-on VPN）。

---

## 三、分步实施与验证清单

1. **Step 1：Go 核心层入站转发与 `TailnetStatus` 扩展**
   - 实现 `core/mobile/tailnet_inbound.go` 与 `core/mobile/tailnet_inbound_test.go`；
   - **单元测试必须覆盖**：
     - `Disabled`、`AllowList`（含 `22:8022` 端口映射）、`AllowAll`（含覆盖映射）三档解析与非法端口/重复端口校验；
     - 目标 IP 非本机 Tailscale IP（如 `100.100.100.100` 或其他节点 IP）时严格拒绝转发；
     - 本地临时监听 `127.0.0.1:<ephemeral>` 的真实 TCP 与 UDP 回环端到端双向读写测试；
     - **活跃连接即时踢下线与并发封窗测试**：建立活跃的入站 TCP 与 UDP 会话（以及正处于拨号阻塞中的半开会话）后，并发调用 `setInbound` 切换为 `Disabled`、删去该端口或修改其 `localPort` 映射（配合 `go test -race`），断言在途与已建立的失配会话均被立即主动关闭、零漏网，而未受影响端口的活跃会话保持不断；
     - **`proxy-providers` 独立快速路径测试**：构造包含 `proxy-providers`（`supportsHotReload == false`）且中间发生过 `SelectProxy` 选点变化的运行态配置，验证仅修改 `Tailnet.Inbound` 时 `TryUpdateInboundOnly()` 命中成功，不触发 `Reconfigure` 失败或 TUN 重建；
     - `authUrl` 过滤非 `https://` 恶意链接的单元测试。
2. **Step 2：`:android` SDK 模型、JVM 二进制兼容与私人 DNS 状态流扩展**
   - `TailnetConfig` 增加 `TailnetInbound` 及 `DeprecationLevel.HIDDEN` 5 参兼容次构造器（可通过 `javap -p` 或反射单测校验新旧 4 条 `<init>` 构造签名均存在），`FusionVpn` 暴露 `privateDnsActive: StateFlow<Boolean>`。
3. **Step 3：`:app` 界面减法重构与真机验证**
   - 完成组网表单极简化折叠、浏览器 `AuthURL` 一键登录、MagicDNS 自动发现一键启用、本机服务入站配置以及私人 DNS 告警提示；
   - **真机验收用例**：
     - 手机 Termux 启动 `sshd`（默认监听 `8022`），配置入站映射 `22:8022`，从组网内的 Mac 直接执行 `ssh <手机Tailnet-IP>`（默认 22 端口）验证免 `-p` 直连成功；**保持该 SSH 会话不断，在手机端将入站切回「关闭」或删去 `22:8022` 保存，验证该已建立的 SSH 会话立即断开且手机 VPN 隧道不重连**；
     - 在启用含 `proxy-providers` 机场订阅的双路融合态下修改入站端口，验证不触发 Android TUN 重建或组网重握手；
     - 清除本地节点状态且不填预授权密钥，开启组网后点击「打开浏览器完成组网登录」验证交互式注册闭环；
     - 打开手机系统设置中的严格「私人 DNS」，验证首页自动弹出冲突提醒。
