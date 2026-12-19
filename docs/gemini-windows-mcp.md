# Windows 使用教程：让 Gemini 网页连接本机

这是两款独立的第三方开源工具，不是 AlphaRsiX 的运行依赖。只需访问 GitHub 阅读本页，不必为了看教程安装任何东西。本文按 Windows 10/11、PowerShell 和 Tailscale Funnel 编写；启动命令在**被控制的电脑**上执行。以下步骤以只读测试为默认，不涉及实盘 MT5、真实 Tick 或交易账户。

## 先选一个

| 需求 | 建议 |
|---|---|
| 想最快验证 Gemini 能否读到 Windows 上的测试文件 | [gemini-pc-mcp](https://github.com/Waddah0-0/gemini-pc-mcp)：发布页有 Windows 可执行文件，不用单独装 Node 或 Go；仍需配对 PIN。 |
| 已经装好 Hub，或需要本地控制台、审计和分组权限 | [Gemini Local Master Hub](https://github.com/441777523/gemini-local-master-hub)：需要 Node.js，Studio 可管理目录、授权和工具。已有安装可以从本地检查开始，不必重新克隆。 |
| 只想从公司浏览或修改 GitHub 上的代码，不需要碰家里的文件 | 不用这两款工具。直接看 GitHub，或在公司政策允许时使用 [Antigravity Remote Agents](https://antigravity.google/docs/remote-agents/) 等 GitHub 工作流。云环境不会接管家里的 Windows。 |

**从公司控制家里：**工具和 Tailscale 装在你有权管理的家用 Windows 上，家里电脑需要在线且不休眠；公司电脑只用获准的浏览器，不需要装服务端或加入 Tailnet。首次建议在家完成绑定。若是要把公司电脑本身作为被控端，先取得 IT 明确许可；不要在未批准的工作设备上启动公网隧道、接入公司仓库或上传公司资料。网络策略阻止时，不尝试绕过。

**先确认账号资格：**在 [Gemini 网页端](https://gemini.google.com/) 找「设置 → Connected Apps / 关联应用 → Custom apps」；有些界面先进入「Personal Intelligence」。截至本文核对，[Google 官方说明](https://support.google.com/gemini/answer/17209137)列出美国境内、年满 18 岁、个人 Google 账号、开启 History 等要求，并注明目前仅支持英文。若没有入口，先核对官方资格；更换开源项目不会改变资格。新增连接必须从网页版操作。

**Funnel 是公共 HTTPS 入口，不是仅 Tailnet 成员可访问的 Tailscale Serve。** 授权仍靠应用自身的 OAuth 和 PIN。按 [Tailscale Funnel 文档](https://tailscale.com/kb/1223/funnel)启用 HTTPS/Funnel，先确认控制台与服务都仅监听回环地址；别映射控制台端口，别在路由器另开端口。初试不要用管理员身份、开机自启或同时跑两个 Funnel。

## 先准备隔离测试目录

在被控 Windows 上打开普通 PowerShell。以下目录刻意不放代码、密钥或账户文件：

```powershell
$demo = Join-Path $env:USERPROFILE 'gemini-mcp-demo'
New-Item -ItemType Directory -Path $demo -Force | Out-Null
Set-Content -LiteralPath (Join-Path $demo 'hello.txt') -Value 'gemini-mcp-smoke-test' -Encoding utf8
$demo
```

使用下文任一方案。需要额外的配置时，在本机完成，不要把实际目录、PIN、授权回调 URL、密钥、带秘密路径的链接或日志复制进 GitHub 或聊天。

## 方案 A：Gemini Local Master Hub

1. 在被控机安装 [Node.js](https://nodejs.org/)（上游要求 20+，优先仍受支持的 LTS）、Git 和 Tailscale。把 Hub 克隆到 AlphaRsiX 仓库**以外**。已有克隆则直接进入目录并跳过初始化：

   ```powershell
   Set-Location $env:USERPROFILE
   git clone https://github.com/441777523/gemini-local-master-hub.git
   Set-Location .\gemini-local-master-hub
   # 确认当前目录及 setup.ps1 来自你信任的上游版本后，初始化一次：
   powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\setup.ps1 -AllowedRoots "$demo" -AuthMode oauth2 -TunnelMode none
   ```

   这里的 PowerShell 执行策略参数只用于该进程。若组织策略禁止执行，停止并联系 IT。不要带“注册计划任务”或“允许所有目录”的选项。脚本会保留已有的 <code>hub/config.json</code>，所以已有安装不能依赖重复运行脚本来收紧权限。

2. **先仅本地启动**，在同机浏览器打开 <http://127.0.0.1:28791>。Studio 只在被控机访问：

   ```powershell
   node .\hub\run-all.mjs --local --open-ui
   ```

   在 Studio 选择 OAuth 2.1 + 一次性 PIN 和「纯只读」，把允许目录缩到测试目录。关闭终端/命令、桌面、浏览器和派活等非必要工具组，仅保留文件读取所需项。保存，确认未启用全盘访问后，按 Ctrl+C 停止本地进程。
3. 确认自己的 Tailscale 已登录且已获准开启 Funnel，再启动：

   ```powershell
   node .\hub\run-all.mjs --tailscale --open-ui
   ```

   本机健康检查可访问 <http://127.0.0.1:28790/health>。从 Studio 或 <code>hub/current-public-url.txt</code> 取本次实际的**完整公网 MCP 地址**。不要把健康检查地址、本地 Studio 地址或上次遗留的地址贴到 Gemini。Funnel 未就绪时先看当前终端的报错。
4. 在 Gemini 网页添加自定义应用，粘贴实际 HTTPS MCP 地址。OAuth 页面若要求输入「One-Time Approval PIN」，用**当前进程**终端或被控机 Studio 显示的 PIN，按原格式完整输入；确认看到应用已连接，再进入[只读验收](#只读验收)。

上游参考：[Hub README](https://github.com/441777523/gemini-local-master-hub#readme) · [Windows 初始化脚本](https://github.com/441777523/gemini-local-master-hub/blob/main/scripts/setup.ps1)。本教程不采用免配对的秘密链接或 GitHub README 中的「始终允许」设置。

## 方案 B：gemini-pc-mcp

1. 从 [GitHub Releases](https://github.com/Waddah0-0/gemini-pc-mcp/releases) 选择和 Windows 架构匹配的发行包（系统 → 关于 → 系统类型），解压到独立目录。只执行信任的官方发布文件；若系统或公司策略拦截，不关闭防护。进入解压后 <code>gemini-pc-mcp.exe</code> 所在的目录。
2. 在本机生成一份专用配置（若文件已存在，手动核对，不覆盖）。<code>init</code> 有默认配置，**改完并复核再启动**：

   ```powershell
   $cfg = Join-Path $env:LOCALAPPDATA 'gemini-pc-mcp\config.yaml'
   if (-not (Test-Path -LiteralPath $cfg)) { .\gemini-pc-mcp.exe init }
   notepad $cfg
   ```

   保持 <code>server.host</code> 为 <code>127.0.0.1</code>，将 <code>policy.profile</code> 改为 <code>readonly</code>，将 <code>policy.allowed_paths</code> 改成只有上一步的实际测试目录。不要使用空白名单。示例（改的是现有 <code>policy</code> 段，不要再加一个同名段；单引号内换成你的实际绝对路径）：

   ```yaml
   policy:
     profile: readonly
     allowed_paths:
       - 'C:\Users\YOUR_WINDOWS_USER\gemini-mcp-demo'
   ```

3. 用只读参数再明确一遍，启动 Funnel：

   ```powershell
   .\gemini-pc-mcp.exe start --config "$cfg" --profile readonly --tunnel tailscale --tray
   ```

   确认终端显示 <code>readonly</code>、公网 MCP URL 和本次配对 PIN。若首次出现 Tailscale 官方启用页面，按账号和组织权限操作后重试。状态和暂停入口在被控机的 <http://127.0.0.1:8765/ui>，不是 Gemini 要填的地址。
4. 把本次 HTTPS MCP 地址粘贴到 Gemini 自定义应用。常规动态注册不需要自己填写 OAuth Client ID/Secret。确认授权客户端和回调属于 Google，然后把终端显示的**六位配对 PIN（按显示格式）**填进授权页，批准后点 Connect。在聊天输入 <code>@</code> 选择 <code>PC Control</code>。连接成功后，同一 Google 账号可在支持的 Gemini 网页/手机客户端使用。

上游参考：[接入 Gemini](https://github.com/Waddah0-0/gemini-pc-mcp/blob/main/docs/gemini-app-setup.md) · [配置样例](https://github.com/Waddah0-0/gemini-pc-mcp/blob/main/config.example.yaml) · [安全与权限](https://github.com/Waddah0-0/gemini-pc-mcp/blob/main/docs/security.md)。

## 只读验收

1. 在 Gemini 选中对应自定义应用，再发：「只用只读文件工具读取测试目录的 hello.txt，返回一行文本；不要执行命令、截图、写文件或访问其他目录。」需要路径时，仅提供无敏感内容的测试目录。
2. 预期返回 <code>gemini-mcp-smoke-test</code>。在被控机审计中确认是一次只读文件调用。若可见的工具仍含任意命令、写入或屏幕/剪贴板读取，不要尝试授予这些权限；先关闭对应工具再继续。目录白名单不是桌面或命令权限的隔离边界。
3. 真要操作 AlphaRsiX 时，新建独立开发副本，先从只读审查开始。不要开放整个用户目录、公司仓库、已登录浏览器、Git/SSH 凭证、实盘 MT5 或真实交易数据。不要为命令执行、批处理或写入点击「始终允许」。

## 排障与收尾

| 现象 | 先做什么 |
|---|---|
| <code>Invalid approval PIN</code> | 核对授权页对应本次起的服务，取当前 PIN，保留显示的连字符。不要用上一轮 PIN、Windows PIN 或 Google 验证码，也不要把 PIN 发到聊天。 |
| <code>Expired or invalid approval session</code> / <code>Account linking is required</code> | 保持服务和隧道运行；关闭旧授权页和旧回调页，从 Gemini 当前连接的关联/添加入口发起**新会话**，用当次 PIN 尽快完成并点 Connect。不要刷新或手工重放旧回调；服务或 URL 改过就核对新地址，必要时移除旧连接再添加。 |
| Gemini 找不到服务 | 确认进程未退出、实际公网 URL 是 HTTPS、Funnel 已启用且未换地址。<code>tailscale funnel status</code> 用于在被控机核对状态。用错 <code>localhost</code> 或仅 Tailnet 可访问的 Serve 地址，Google 无法连接。 |
| 只有某些工具或文件不可用 | 先确认只读限制与目录白名单、Windows 文件权限，以及 Gemini 当前是否确实选中连接器。不要为排错而切到全权限。 |
| 家里电脑睡眠或重启后不可用 | 检查电脑是否在线、交互用户是否登录、服务与 Funnel 是否仍运行。重新启动后核对地址；只在确定需要且设备策略允许时再考虑自启。 |

**用完就停：**在 Gemini 解除关联或移除自定义应用；在被控机暂停访问并停掉工具。需要让旧令牌失效时，Hub 在 Studio 选择撤销授权；gemini-pc-mcp 可在停止服务后用 <code>.\gemini-pc-mcp.exe revoke</code> 撤销所有配对。复查 Funnel 状态；仍有公开入口时，按 [Tailscale 官方关闭说明](https://tailscale.com/kb/1223/funnel)只关闭此次新建的入口，不影响其他已有服务。不要把终端日志或 OAuth 回调作为截图对外分享。

本文核对了上游文档与命令参数；管理员权限、企业网络、Google 账号资格与实际连通性仍需在自己的设备上按上面的只读验收确认。
