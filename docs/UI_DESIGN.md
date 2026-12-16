# TunnelFusion 宿主应用 UI/UX 设计方案

> **配套高保真交互设计稿**：[docs/ui_prototype.html](./ui_prototype.html)（独立可运行 HTML 原型；`:app` 模块承载 Jetpack Compose 客户端界面，`:android` 模块继续保持无界面 VPN SDK 定位）。
>
> **分期落地约定（Phase 1 → Phase 2 → Phase 3）**：
> - **首版（Phase 1，直接基于真实接口交付）**：独立 `:app` Compose 模块、首页双通路开关 + 双路合流路由示意图（仅表达路由模式，未接统计接口前不展示虚构网速/连接数）、系统 VPN 授权、代理 YAML 导入与切换、组网接入配置表单、SDK 托管的本地节点状态清理（`resetTailnetState`），以及 `Starting` / `Running` / `Failed` / `UpdateFailed`（开关按 `activeMode` 回显） / `Revoked`（文案统一为「系统已撤销 VPN 权限」）全状态闭环。
> - **二期（Phase 2，零上游侵入根因方案见 [PHASE2_GUIDE.md](./PHASE2_GUIDE.md)）**：① 在 `core/mobile` 基于公开的 `tsnet.Server` + `outbound.NewBase` 实现自托管 `managedTailnet`（无需修改上游 `mihomo` 分支），解锁 Headscale 实际认证态、启动主动预热、切网 `NetMon.InjectEvent()`、本机分配的 Tailnet IP、对端设备列表及直连/DERP 路径展示；② 接入统计、策略组选点与测速、分应用 VPN 签名闭环、环形诊断日志，以及补齐订阅源增删刷新和同会话预授权密钥保留。
> - **三期（Phase 3，`v0.3.0` 方案见 [PHASE3_GUIDE.md](./PHASE3_GUIDE.md)）**：① 可选的组网本机服务入站与免 Root 端口映射（如 `22:8022` 原子热生效，默认关闭零开销）；② 免填密钥交互式网页登录（`AuthURL` 拉起系统浏览器）与协调器 `MagicDNS` 后缀自动发现；③ 组网表单“减法重构”（机型默认主机名预填、高级网络与入站项默认折叠、“可访问的对端子网”与“关闭 VPN”语义消歧）；④ 系统严格「私人 DNS（DoT）」与组网内网域名冲突提醒。

本文档定义基于 TunnelFusion 核心库的 Android 客户端完整界面架构、视觉设计系统、交互流程、字段校验规范，以及支撑界面展示所需的核心层（Go / Kotlin）数据接口映射。设计目标是在一套克制、高辨识度的移动端界面中，自然融合 **FlClash（公网代理策略、订阅、连接流）** 与 **Tailscale / Headscale（内网设备、P2P/中继路径、内网域名、子网路由）** 的核心体验。

---

## 零、视觉语言与设计系统（基于 `frontend-design` 规范）

为避免同质化的“圆角卡片堆砌（SaaS-Card Kit）”与模板化 AI 界面痕迹，界面视觉从 **“两条独立网络信号汇入同一条系统隧道（Dual-Channel Signal Patch）”** 的产品本质出发：

1. **双信号语义色彩系统（色彩即路由信息，而非装饰）**
   - **底色与文字（矿物中性色）**：
     - 浅色机身：底板 `#F5F6F8`（Slate Paper）、主控面 `#FFFFFF`、分割细线 `#DFE3EC`、主墨色 `#14181F`、次级文字 `#636B78`。
     - 深色机身：底板 `#12151B`（Deep Basalt）、主控面 `#1A1F28`、分割细线 `#2A3140`、主文字 `#EDF0F6`、次级文字 `#8C95A6`。
   - **双通路专属功能色**：
     - **私有组网青（Teal Mesh `#0D9488` / 深色 `#2DD4BF`）**：全应用内凡是属于 Tailnet 内网开关、组网设备在线态、子网标签、命中内网的连接色条，统一且仅使用青色。
     - **公网代理蓝（Cobalt Signal `#1D5BFF` / 深色 `#4D82FF`）**：凡是属于公网代理开关、策略组选中态、订阅流量条、命中代理节点的连接色条，统一使用钴蓝。
     - **告警琥珀 `#B45309` 与故障红 `#DC2626`**：严格保留给“组网密钥过期/走中继提醒”与“系统 VPN 权限被抢占”。
2. **焦点克制与去卡片堆砌（Spend Boldness in One Place）**
   - **唯一视觉焦点**：总览页顶部的 **「双路合流控制台」**——上方并列「私有组网（左，优先级 1）」与「公网代理（右，优先级 2）」两枚触感开关，下方用动态矢量合流线实时呈现两路信号如何汇入单一 Android TUN 主干（仅开组网时右侧公网支路自动变为虚线旁路直连）。
   - **平铺列表代替卡片套娃**：控制台下方的状态摘要、代理节点列表、活跃连接流、组网设备与设置项均采用 **`1px` 细分割线平铺行（Flush Hairline Rows）+ 左侧 4px 路由语义色条**，摒弃层层嵌套的同尺寸圆角框与阴影。
3. **字体排版与用户视角文案准则**
   - 所有网速、延迟、IP 网段与流量配额统一启用等宽数字对齐（`tabular-nums`），普通标签不使用代码等宽字体，不使用全大写眉标（ALL-CAPS）与 Emoji 充当图标（统一使用 `1.75px` 线性几何图标）。
   - **零底层术语泄露**：界面文案从终端用户视角出发，不出现 `hardenProfile`、`StateDir`、`TunnelFusion-Tailnet` 等内部实现词（例如将安全清洗表述为*“自动关闭配置中的本地代理端口，仅通过系统 VPN 安全转发”*）。

---

## 一、核心交互理念：双通路独立开关 + 单隧道自动收敛

传统方案是两个独立 App 抢占同一个系统 VPN；而在 TunnelFusion 中，UI 不设“模式下拉框”，而是将 **「代理分流」** 与 **「私有组网」** 设计为**两个并列的独立引擎开关卡片**，由状态机自动推导底层 `VpnService` 行为：

| 代理开关 | 组网开关 | UI 顶部状态标签 | 底层 SDK 调用行为 | 用户感知的路由提示文案 |
| :---: | :---: | :--- | :--- | :--- |
| 关 | 关 | **已关闭** | `FusionVpn.stop()` | VPN 已释放，全部流量直通物理网络 |
| **开** | 关 | **仅代理** | `start(proxyYaml, tailnet = null)` | 全局流量按订阅规则分流 |
| 关 | **开** | **仅组网** | `start(proxyYaml = null, tailnet)` | 仅接管组网网段与 DNS，公网流量零损耗直通系统网络 |
| **开** | **开** | **融合运行** | `start(proxyYaml, tailnet)` | **组网网段与域名最高优先**，其余流量按订阅规则分流 |

> [!TIP]
> 首页同时提供一个轻量的 **「一键全关」** 按钮（以及通知栏动作按钮、系统下拉磁贴 `TileService`），方便用户在需要临时彻底关闭 VPN 时无需点两次开关。

---

## 二、信息架构与页面导航树

采用 Android Material 3 标准底部四栏导航（`NavigationBar`），避免层级过深或把两个产品的菜单生硬拼凑：

```mermaid
flowchart TD
    Root["底部四栏主导航"] --> T1["1. 首页 (Dashboard)"]
    Root --> T2["2. 代理 (FlClash)"]
    Root --> T3["3. 组网 (Tailnet)"]
    Root --> T4["4. 设置 (Settings)"]

    T1 --> M_Logs["内核实时日志与网络诊断页"]
    T1 --> Sys_Auth["Android VPN 授权 / 局域网权限引导"]

    T2 --> P_Nodes["子页签: 节点策略 (规则/全局/直连 + 策略组测速)"]
    T2 --> P_Profiles["子页签: 订阅配置 (URL/本地导入 + 流量额度 + 覆写)"]
    T2 --> P_Conns["子页签: 活跃连接 (区分走 Tailnet / 代理 / 直连)"]

    T3 --> N_Self["本机节点卡片 (Tailnet IP / MagicDNS / 连接态)"]
    T3 --> N_Subnets["已接管子网路由栏 (CIDR 快捷管理)"]
    T3 --> N_Peers["对端设备列表 (在线态 / 直连 P2P vs DERP 中继 / 一键采纳子网)"]
    T3 --> M_TailnetCfg["弹窗/子页: Tailnet 协调器接入配置与身份重置"]

    T4 --> S_PerApp["分应用 VPN 页 (黑名单绕过 / 白名单代理)"]
    T4 --> S_Net["网络栈与融合 DNS 设置 (IPv6 策略 / MTU / 预热登录)"]
    T4 --> S_Sys["通知栏网速 / 快捷磁贴 / 配置备份与导出"]
```

---

## 三、分页面详细设计规格

### 1. 首页（总览控制台 / Dashboard）

首页聚焦“3 秒内看清当前双引擎状态并完成日常开关切换”，不堆砌复杂参数：

1. **顶部异常/引导横幅区（按需动态出现，平时隐藏）**
   - **系统撤销 VPN 权限（`TunnelState.Revoked`）**：统一使用文案 **「系统已撤销 VPN 权限」**（同时覆盖用户在系统设置中手动断开 VPN 及被其他 VPN 应用抢占两种情况），两个通路开关回落为关闭态，重新打开任意通路即可恢复。
   - **配置热更新回滚提示（`TunnelState.UpdateFailed`）**：当切换订阅或规则热更新失败、内核自动保留旧配置继续运行时，展示非阻断提示条（如*“新配置未生效（原因），已继续按原配置运行”*），且**两个通路开关必须按 `activeMode` 回显真实运行态**（而非失败的 `requestedMode`）。
   - **首次开启未完成必要配置**：例如用户点击开启“私有组网”但尚未填写 `controlUrl` 与 `hostname`，直接弹出「私有组网接入设置」半屏抽屉，而不是报错崩溃。
   - **Tailnet 认证引导告警（Phase 2/3）**：当处于 `NeedsLogin` 时，若协调器生成了 HTTPS `authUrl`，直接提供 **「打开浏览器完成组网登录」** 主按钮（免命令行生成密钥），并保留「改填预授权密钥」次级动作；严格区分 **「VPN 已启动」** 与 **「协调器已连接」**。
   - **系统“私人 DNS”冲突提醒（Phase 3）**：当组网开启、配置了 `dnsSuffix` 且检测到 `FusionVpn.privateDnsActive` 为 `true` 时，顶部展示琥珀色提醒，告知加密私人 DNS 可能绕过内网域名解析。
   - **Android 17+ 局域网权限提示**：目标系统为 Android 17 及以上且未授予 `ACCESS_LOCAL_NETWORK` 时，提示授权以支持局域网 P2P 直连和内网 Headscale 访问。
2. **双路信号合流控制台（唯一主视觉卡片，对照 `ui_prototype.html` `renderHome()`）**
   - 左侧 **「私有组网」通路开关（青色 `#0D9488`，优先级 1）**：展示开关拨杆、本机配置的 `hostname`；状态副标题显示实际分配的 `100.64.x.y`（未登录时显示「等待网页登录」）。
   - 右侧 **「公网代理」通路开关（钴蓝 `#1D5BFF`，优先级 2）**：展示开关拨杆、当前策略组生效出口节点（当策略组选中 `自动选优` 等自动测速组时，括号内附带当前实际命中的落地节点名）。
   - 中部 **动态双路合流管线图（SVG / Compose Canvas）**：用来直观表达当前生效的路由拓扑（两路合流 / 仅组网且公网虚线旁路直连 / 仅代理 / 已关闭）。
   - 底部主干控制栏：提供 **「关闭 VPN」** 胶囊按钮（调用 `FusionVpn.stop()` 释放 Android VPN，与连接页仅重置活跃连接流但不关 VPN 的操作严格区分），左侧显示实时上下行速率。
3. **平铺细线状态行（Flush Hairline Rows，不套圆角卡片）**
   - **当前代理订阅行**：显示激活订阅名、已用/总额度与「更换订阅」动作。
   - **本机内网域名与入站行**：显示完整 MagicDNS 域名、可访问的对端子网数量（及入站开放状态摘要）与「接入设置」动作。
   - **实时活跃连接行**：显示内网连接数与公网连接数摘要，点击直达「代理 → 连接明细」。

---

### 2. 代理页（兼顾 FlClash 核心展示与操作）

顶部采用紧凑的三段式切换器（`SegmentedButton`）：**节点策略** | **订阅配置** | **活跃连接**。

#### A. 节点策略（Proxies）
- **出站模式切换栏**：`规则 (Rule)` / `全局 (Global)` / `直连 (Direct)`。
  - *融合态专属交互细节*：当组网开关同时开启时，模式栏下方展示一行柔和提示——*“组网已开启：Tailnet 网段与域名始终优先匹配，不受全局代理/全局直连覆盖”*（与 [plan.go](../core/mobile/plan.go#L169-L176) 的置顶合成逻辑完全一致）。
- **策略组切换（Proxy Groups）**：
  - 顶部横向可滚动策略组胶囊（如 `主力出口`、`流媒体服务`、`开发与 AI`，不使用装饰性 Emoji），注意在 UI 层**自动隐藏系统内部托管的 `TunnelFusion-Tailnet` 保留节点**，防止用户在普通公网策略组里误选它作为通用公网出口（因为本库不支持 Exit Node）。
- **平铺节点列表与测速**：
  - 右侧提供纯文字胶囊 **「测速」**（并发 URL-Test）及排序切换。
  - 节点行采用 `1px` 分割线平铺列表 + 左侧钴蓝选中竖条：展示节点名称、协议类型与 `支持 UDP` 说明，右侧以等宽数字展示着色延迟（`< 90ms` 青色、`>= 90ms` 琥珀色）。

#### B. 订阅配置（Profiles）
- **订阅卡片列表**：
  - 展示配置名称、来源类型（`URL 远程订阅` / `本地 YAML`）、规则条数、上次更新时间。
  - 若远程订阅响应头包含 `Subscription-Userinfo`，渲染可视化流量进度条（`已用 42.8 GB / 200 GB`）及到期日期。
  - 单卡操作菜单：`立即更新`、`查看/编辑 YAML`、`订阅定时自动更新设置`、`导出`、`删除`。
- **新增/导入配置弹窗**：
  - 支持 **URL 链接导入**（可自定义 User-Agent 与自动更新间隔）、**扫描二维码**、**导入本地 `.yaml` 文件**、**从剪贴板粘贴**。
  - 底部附带一行透明化安全说明：*“为保障移动端安全，导入的配置在运行时会自动剥离本地端口监听（mixed-port / external-controller）并由系统 VPN 统一接管 TUN 与 DNS。”*

#### C. 活跃连接（Connections，Phase 2）
- 顶部提供搜索框（按域名、目标 IP、规则或节点名过滤）、暂停刷新按钮与 **「关闭全部连接」**（调用独立的连接清理接口断开现有流，**保持 Android VPN 继续运行**，不调用 `FusionVpn.stop()`）。
- 单条连接卡片展示：
  - 目标地址（如 `nas-synology.home.example.org:5001` 或 `api.github.com:443`）与协议（`TCP` / `UDP`）。
  - 命中规则（如 `DOMAIN-SUFFIX,home.example.org` 或 `GEOSITE,github`）。
  - **差异化语义色条**：左侧 `4px` 圆角竖条与右侧出站文字统一按通路着色——内网组网用青色（`#0D9488`）、公网代理用钴蓝（`#1D5BFF`）、物理网卡直连用中性灰，让用户一眼验证融合分流是否符合预期。
  - 实时累计上下行字节数与单条断开按钮。

---

### 3. 组网页（兼顾 Tailscale / Headscale 核心展示与配置）

由于本库明确不做“手机充当局域网子网网关（`advertise-routes`）或 Exit Node”，组网界面去除了官方客户端中无用的 Exit Node 选择器，聚焦于**连接状态、链路质量（直连 vs 中继）、对端子网可达性，以及按需开启的本机服务入站**：

#### A. 本机节点状态卡（This Device）
- **核心展示项**：
  - 设备主机名（如 `pixel-9`）与协调器连接徽章（`协调器在线` / `等待网页登录` / `未连接`）。
  - 协调服务器 URL（如 `https://headscale.example.org`）；处于 `NeedsLogin` 且存在 HTTPS `authUrl` 时内嵌「打开浏览器完成组网登录」快捷入口。
  - **本机 Tailnet IPv4**（`100.64.x.y`）与 **Tailnet IPv6**（`fd7a:115c:a1e0::...`），单击直接复制。
  - **内网域名后缀**：若当前未填 `dnsSuffix` 且协调器已下发 `magicDnsSuffix`，直接展示 **「协调器内网域名 `<suffix>`」+「启用域名解析」** 一键采纳提示行。
- **可访问的对端子网栏（Peer Subnet Routes）**：
  - 以标签（Chip）展示当前 `TailnetConfig.subnetRoutes` 中的所有对端网段（如 `192.168.80.0/24`），点击 `管理网段` 快速增删。
- **本机服务入站摘要栏（Phase 3）**：
  - 默认显示 `未开放（默认阻止外部连入）`；启用后显示开放端口与端口映射摘要（如 `已开放 22 映射至 8022，8080`），点击 `入站设置` 直接展开表单高级区。

#### B. 组网设备列表（Peers / Machines）
- 支持按设备名或 IP 搜索过滤，在线设备置顶。
- **单台对端设备卡片展示项**：
  - 在线绿点 / 离线灰点、设备名（`HostName`）、操作系统标签（`Linux` / `macOS` / `Windows` / `OpenWrt`）。
  - 对端 Tailnet IP 与 MagicDNS 域名（点击可复制 IP 或域名，长按可发起 `Tailscale Ping` 探测）。
  - **连接路径质量徽章（关键体验）**：
    - 若 `CurAddr` 非空，展示绿色 **`直连 P2P · 4 ms`**；
    - 若走中继，展示 **`DERP 中继 · Tokyo (47 ms)`**，方便用户立刻判断打洞是否成功。
  - **对端子网宣告联动（特色交互）**：
    - 当检测到某台对端节点（如家里路由器或 NAS）向协调器宣告了子网（`PrimaryRoutes`，例如 `192.168.80.0/24`）：
      - 若本机 `subnetRoutes` 尚未包含该网段，卡片底部直接显示 **「宣告子网: 192.168.80.0/24」+「一键接入本机路由」** 按钮；
      - 若已包含，显示绿色 **`✓ 已接入本机路由`**。这能大幅降低用户手敲 CIDR 的门槛与出错率。

#### C. Tailnet 接入配置页 / 弹窗（减法分层设计，Phase 3）
为保持轻量体验，默认仅展示最核心的 3 项（首次按 `Build.MODEL` 自动预填合法设备名，留空密钥即可走浏览器登录），其余进阶能力收进默认折叠的 **「高级网络与入站设置」**（当内部存在非默认配置或校验错误时自动展开）：

| 分层 | 表单字段 | 对应 `TailnetConfig` 属性 | UI 控件与实时校验规则 |
| :---: | :--- | :--- | :--- |
| **默认区** | **协调器预设与 URL** | `controlUrl` | 单选胶囊：`Headscale 自建`（自定义 `https://` URL，禁止携带用户名密码、`?query` 或 `#fragment`） / `Tailscale 官方`（自动固定 `https://controlplane.tailscale.com`） |
| **默认区** | **本机设备名称** | `hostname` | 必填；首次根据 `Build.MODEL` 自动规范化预填（如 `pixel-9`），校验正则 `^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$` |
| **默认区** | **预授权密钥（选填）** | `authKey` | 密码输入框；**允许留空保存**（留空启动后可通过协调器生成的 HTTPS `AuthURL` 在系统浏览器完成交互式授权；同会话二次修改其他字段留空时自动保留内存中已有密钥） |
| **高级折叠区** | **内网域名后缀** | `dnsSuffix` | 选填；例如 `home.example.org`（也可在连接后通过组网页自动发现一键填入） |
| **高级折叠区** | **可访问的对端子网** | `subnetRoutes` | 选填；填写对端路由节点已批准的子网 CIDR，逐条校验合法前缀并明确拦截 `0.0.0.0/0`、`::/0` 及 IPv4-in-IPv6 地址 |
| **高级折叠区** | **本机服务入站** | `inbound` | 三段胶囊：`关闭（默认）` / `指定端口` / `全部端口`；支持填写端口或免 Root 端口映射（如 `8080, 22:8022`），运行期修改**原子热生效，不重启 `tsnet` 也不重建 TUN** |
| **底部操作** | **清除本地节点状态** | 调用 SDK `resetTailnetState` | 底部红色次级按钮（UI 二次确认）：由 `:android` SDK 统一负责校验与删除 |

---

### 4. 设置与诊断页（Settings & System Integration）

涵盖日常长期使用必不可少的系统级配置：

1. **分应用 VPN（应用分流 / Per-App Proxy）**
   - 模式三选一：`代理全部应用` / `绕过选中应用（黑名单，推荐）` / `仅接管选中应用（白名单）`。
   - 应用选择器：支持按应用名/包名搜索、按已勾选置顶、“显示系统应用”开关（方便用户将微信、网银、Android Auto 等加入黑名单，或仅让浏览器/SSH/NAS 客户端走隧道）。
2. **网络栈与融合 DNS 设置**
   - **公网 IPv6 覆写开关**：默认遵循订阅配置（当订阅设为 `ipv6: false` 时，核心层已在 TUN 内自动拦截拒绝公网 `::/0` 防止流量绕过代理泄露，同时在融合模式下完整保留组网 `fd7a:115c:a1e0::/48` 及内网域名 `AAAA` 解析）；同时允许用户在 UI 一键强制关闭公网 IPv6。
   - **启动时异步预热 Tailnet 登录**：开关（默认开启，VPN 建立后后台立即连接协调器，避免首次访问组网域名等待数秒握手）。
   - **自定义 DNS 覆写（高级可选）**：允许用户在订阅未配好 DNS 时一键启用内置安全 DNS 模板（仍自动保留 `controlUrl` 走受保护物理网卡 `system://` 与 MagicDNS 走 `ts://` 的最高优先级）。
   - **MTU 调整**：默认 `1500`（允许针对特殊蜂窝网络微调如 `1400` / `1280`，调整时需同步写入 `InterfaceSignature` 触发重建 TUN）。
3. **系统集成与外观**
   - **常驻通知栏定制**：在宿主传入的 `Notification` 中动态刷新当前模式（`融合运行` / `仅代理` / `仅组网`）与实时上下行网速，并附带 `断开` 通知栏快捷按钮。
   - **快捷设置磁贴（`TileService`）**：支持从 Android 下拉控制中心一键启停上次保存的开关组合。
   - **主题外观**：跟随系统 / 浅色 / 纯黑（AMOLED）深色模式 + Material You 动态配色。
   - **配置备份与恢复**：支持将订阅列表、组网表单参数与分应用名单导出为 JSON 备份（**注**：出于安全规范，不导出 `noBackupFilesDir` 中的 Tailscale 节点私钥）。
4. **内核日志与诊断页（从首页右上角或设置进入）**
   - 顶部快照卡片：显示当前 `TunnelState`、底层活跃物理网卡（如 `wlan0` / `rmnet_data0`）、系统探测到的物理 DNS 列表、TUN 生效路由表摘要。
   - 实时滚动日志流：支持按来源（`全部` / `Mihomo` / `Tailscale`）和级别（`INFO` / `WARN` / `ERROR`）过滤，支持一键复制或导出脱敏诊断日志。

---

## 四、支撑该 UI 所需的 SDK / Go 桥接接口扩展清单

当前 `:android` 库（[FusionVpn.kt](../android/src/main/java/dev/tunnelfusion/FusionVpn.kt)）仅暴露了最基础的 `prepare`、`start`、`stop` 与 `state` 状态流。为驱动上述完整 UI，建议在 `core/mobile`（`gomobile`）与 `FusionVpn` 门面层按模块补齐以下轻量接口（返回统一 JSON 字符串以适配 `gomobile` 类型限制）：

| UI 模块 | 分期 | 建议在 `core/mobile` 或 `:android` 新增的能力 | 底层实现约束与上游 API |
| :--- | :---: | :--- | :--- |
| **检查/清理组网本地状态** | **Phase 1** | `FusionVpn.hasTailnetState(context, controlUrl, hostname): Boolean`、`FusionVpn.resetTailnetState(context, controlUrl, hostname): Boolean` | 由 Go 核心层复用 `tailnetStateDir` 计算路径并在 `lifecycleMu` 锁内校验当前运行中的 `activePlan` 未占用该身份后安全删除，宿主 UI 不直接操作底层目录 |
| **分应用 VPN** | Phase 1/2 | `TunnelConfig` 增加 `allowedPackages` / `disallowedPackages` | Android `VpnService.Builder.addAllowedApplication` / `addDisallowedApplication`（注意变更名单需计入 `InterfaceSignature` 触发重建 TUN） |
| **首页速率 & 连接数** | Phase 2 | `Mobile.trafficSnapshot(): String` | `statistic.DefaultManager.Now()`（上下行速率）与 `Snapshot()`（总流量与活跃连接数） |
| **代理活跃连接管理** | Phase 2 | `Mobile.connections(): String`、`Mobile.closeAllConnections()` | `statistic.DefaultManager.Snapshot()` 及遍历 `tracker.Close()`（仅重置连接流，保持 VPN 继续运行） |
| **代理策略组展示与切节点** | Phase 2 | `Mobile.proxyGroups(): String`、`Mobile.selectProxy(group, name)` | `tunnel.Proxies()` 读取策略组（过滤内部保留节点 `TunnelFusion-Tailnet`），调用 `Selector.Set(name)` |
| **代理节点一键测速** | Phase 2 | `Mobile.urlTest(groupOrProxy, url, timeoutMs): String` | `proxy.URLTest(ctx, url, expectedStatus)` |
| **实时内核日志流** | Phase 2 | `Mobile.setLogger(callback)` | `github.com/metacubex/mihomo/log.Subscribe()` 订阅日志事件 |
| **组网认证态与对端设备列表** | Phase 2 | `Mobile.tailnetStatus(): String` | 无需改动上游分支：在 `core/mobile` 自建 `managedTailnet`（包装公开的 `tsnet.Server` + `outbound.NewBase`）直接持有 `LocalClient().Status(ctx)`，详见 [PHASE2_GUIDE.md](./PHASE2_GUIDE.md) |
| **本机服务入站与免 Root 端口映射** | **Phase 3** | `TailnetConfig.inbound: TailnetInbound`（`Disabled` / `AllowList` / `AllowAll`） | 基于 `tsnet.Server.RegisterFallback{TCP,UDP}Handler` 纯回环转发至 `127.0.0.1` / `[::1]`（不走 `protectSocket`），不计入 `tailnetIdentity` 以支持原子热替换，详见 [PHASE3_GUIDE.md](./PHASE3_GUIDE.md) |
| **网页登录 `AuthURL` 与域名自动发现** | **Phase 3** | `Mobile.tailnetStatus()` 扩展 `authUrl`（仅限 `https://`）与 `magicDnsSuffix` | `NeedsLogin` 时拉起系统浏览器完成网页授权；连接后一键采纳协调器 MagicDNS 后缀 |
| **系统私人 DNS 冲突检测** | **Phase 3** | `FusionVpn.privateDnsActive: StateFlow<Boolean>` | `PhysicalNetworkObserver` 读取 `LinkProperties.isPrivateDnsActive`（API 28+），提示加密私人 DNS 对内网域名的绕过影响 |
