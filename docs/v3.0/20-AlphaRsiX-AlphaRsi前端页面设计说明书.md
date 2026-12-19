# AlphaRsiX α-Rsi 前端页面设计说明书

> 文档编号：`docs/v3.0/20-AlphaRsiX-AlphaRsi前端页面设计说明书.md`\
> 技术栈：Vue 3 + TypeScript + Vite + Element Plus + ECharts（按需引入 `utils/echarts.ts`）+ Pinia\
> 状态：**设计提案 v1.0（待评审与变更确认）** · 日期：2026-12-20\
> 遵守规范：[AGENTS.md §6 前端与监控验收](../../AGENTS.md) · [18 α-Rsi 总体架构](18-AlphaRsiX-AlphaRsi自进化总体架构与Phase1规格说明书.md)

---

## 1. 导航菜单与路由集成设计

### 1.1 菜单挂载位置（`alpharsix-web/src/config/adminMenu.ts`）

严格遵循现有 `adminMenu.ts` + `query.tab` 导航体系，在 `domain-mt5`（`MT5 交易`）下方接入 **`α-Rsi`**。提供两种备选方案（默认推荐 **方案 A**，待最终评审确认）：

- **方案 A（推荐：作为紧跟在 `domain-mt5` 下方的顶级领域 `domain-alpha-rsi`）**：因为 `α-Rsi` 既消费 MT5 实盘与回测数据，又包含独立的 AI 进化竞技场、归因实验室与基因库，推荐在 `ADMIN_MENU_TREE` 中紧跟 `domain-mt5` 下方新增顶级 `MenuDomain`：`domain-alpha-rsi`（标签：`α-Rsi 自进化`，图标：`MagicStick`）。
- **方案 B（备选：作为 `domain-mt5.branches` 下的第三个子分组 `branch-mt5-alpha-rsi`）**：与“实盘终端”“策略回测”并列，全部归口在 `MT5 交易` 折叠菜单内。

两种挂载方式共享完全一致的路由与 Tab 结构：

| 菜单项名称 | 路由与 Query Tab | 对应视图模块 | 徽标（Badge） | 关键词搜索 |
| :--- | :--- | :--- | :--- | :--- |
| **归因实验室** | `/alpha-rsi?tab=attribution` | `AlphaRsiAttributionPane.vue` | — | `α-rsi`, `归因`, `热力图`, `atr`, `时段`, `5s波动` |
| **进化竞技场** | `/alpha-rsi?tab=arena` | `AlphaRsiArenaPane.vue` | `rsiRunning`（运行中战役数） | `α-rsi`, `进化`, `agent`, `harness`, `langgraph`, `迭代` |
| **策略基因库** | `/alpha-rsi?tab=registry` | `AlphaRsiRegistryPane.vue` | `rsiPendingApprove`（待人工审批数） | `α-rsi`, `策略`, `ea`, `mq5`, `set`, `晋升`, `审批` |
| **Harness 配置** | `/alpha-rsi?tab=config` | `AlphaRsiConfigPane.vue` | — | `α-rsi`, `harness`, `门禁`, `预算`, `模型`, `插槽` |

### 1.2 路由注册（`alpharsix-web/src/router/index.ts`）

在 `AdminLayout` 的 `children` 中新增：
```ts
{
  path: 'alpha-rsi',
  name: 'alpha-rsi',
  component: () => import('@/views/AlphaRsiView.vue'),
  meta: { group: 'α-Rsi 自进化', title: 'α-Rsi 策略自进化工作台' }
}
```
同时在 `MenuBadgeKey` 中按需新增 `'rsiRunning'` 与 `'rsiPendingApprove'`，复用到侧边栏状态徽标。

---

## 2. UI 视觉规范与资产复用约束（对齐 AGENTS.md §4.2 & §6）

1. **禁止私建样式体系**：必须复用 `AdminPageHeader`、共享 `card-hdr`、Element Plus 组件与 `theme.css` / `apple-tokens.css` 变量，确保**深浅主题切换**与**窄屏自适应**开箱即用。
2. **离线零 CDN**：不引入外部字体或 CDN 图表库；ECharts 统一从 `src/utils/echarts.ts` 按需导入（需补充确认 `HeatmapChart`、`VisualMapComponent` 是否已注册）。
3. **接口与轮询规范**：所有请求统一经 `src/api/client.ts`（新建 `src/api/alphaRsi.ts` 模块），禁止裸写 `fetch`；进化战役实时日志优先走 SSE，降级走 `usePolling`。
4. **状态真实性红线**：
   - 顶部状态栏必须分别独立展示：**Python AI Harness 健康态**、**本机 MT5 Worker 在线态**、**当前数据集模式（`LIVE` / `BACKTEST` / `TRAIN` / `VALID`）**；
   - 严禁在连接断开或超时时显示绿色旧状态；
   - 所有图表与结论卡片强制显示**样本笔数 $N$**，当某分桶样本数 $< 15$ 时以斜线/低透明度标灰，提示“样本不足，不具统计意义”。

---

## 3. 页面布局与四大核心 Tab 详细设计

整体采用 `AlphaRsiView.vue` 作为容器页：顶部为 `AdminPageHeader`（含双状态胶囊：AI Harness 状态 + MT5 Worker 状态，以及快捷按钮“+ 导入快照”、“+ 发起进化战役”），下方为 4 个主 Tab。

### Tab 1：归因实验室（`tab=attribution` · Phase 1 核心页）

**使用场景**：查看实盘与回测的盈利分布规律，回答“哪个时段、哪个 ATR 区间、5 秒波动/ATR 在什么范围收益高，以及实盘比回测多亏了多少滑点”。

- **顶部筛选工具条**：
  - 数据来源切换：`全部` / `实盘 (LIVE)` / `回测存档 (BACKTEST)` / `实盘 vs 回测对照`
  - 品种选择（默认 `XAUUSD`）、Magic 槽位、时间范围（UTC / 北京时间一键切换）、信号类型（`已成交` / `被过滤拦截`）
- **第一行：核心 KPI 概览卡片（6 格）**：
  - 有效交易笔数 $N$、净期望（USD / R 倍数）、Profit Factor、胜率 & 盈亏比、**过滤器净救回收益（Filter Value-Add，基于 `FILTERED_BY_SLOT` 影子回填）**、**实盘平均滑点损耗与信号对齐率（仅 LIVE/对照模式高亮）**
- **第二行：2D 因子归因热力图 + 1D 分桶收益图（核心视觉区，左右 7:5 布局）**：
  - **左侧 · 2D 交叉热力图（ECharts Heatmap）**：
    - X 轴 / Y 轴支持自由组合下拉切换（预设快捷组合：`交易时段 × ATR分位`、`5s波动/ATR × 点差/ATR`、`高影响事件距离 × ATR分位`、`偏离EMA20(ATR) × 持仓时长`）；
    - 颜色映射指标可切换：`净期望(R)` / `Profit Factor` / `胜率(%)`；
    - 每个格子内直接显示 `数值 (n=笔数)`，低样本格子自动灰化并加提示；Hover 浮层显示均值、中位数、最大单笔亏/赚与 95% 置信区间。
  - **右侧 · 单因子分桶期望与样本量双轴图（ECharts Bar + Line）**：
    - 柱状图表示该分桶净期望（盈利绿/红随主题一致），折线表示样本笔数，直观看清“参数高原”还是“样本孤峰”。
- **第三行：MFE/MAE 出场效率诊断 + 实盘-回测逐单对齐面板（左右 6:6 布局）**：
  - **左侧 · MAE vs MFE 散点与止损/止盈效率曲线**：直观标出“90% 盈利单最大 MAE 下限”与“盈利单 MFE 回吐比例”，直接指导 `AlphaExitRule.mqh` 优化；
  - **右侧 · 逐单对齐偏差诊断（`实盘 vs 回测对照` 模式激活）**：按 `±5s` 同方向配对展示信号对齐率、漏单/幽灵单列表、入场与出场滑点分位分布。
- **第四行：AI 只读归因诊断抽屉/卡片（Phase 1 即可用）**：
  - 点击“AI 归因分析”按钮，调用 `POST /api/mt5/alpha-rsi/attribution/ai-diagnose`；
  - 输出结构化卡片：**Top 3 盈利优势区间**、**Top 3 失血黑洞区间（含高影响宏观事件窗口）**、**MFE/MAE 出场与实盘-回测偏差诊断**、以及**可证伪改进假设建议（每条均附带确定性统计证据与一键“以此假设发起进化”按钮）**。

### Tab 2：进化竞技场（`tab=arena` · Phase 2–3 核心页）

**使用场景**：监控 LangGraph + AI Harness 的自动递归进化全过程，透明审计每一代 AI 为什么这么改、回测结果如何、为什么被裁判门拒绝。

- **左侧栏（280px）：进化战役列表（Campaign List）**：
  - 显示战役名称、进化层级标签（`L1 参数` / `L2 模板` / `L3 插槽`）、当前代数（如 `Gen 8 / 20`）、最佳 OOS Fitness、状态徽标（运行中/早停收敛/预算熔断/已完成）及操作按钮（启动/暂停/中止）。
- **主工作区上部：代际演进曲线与预算仪表盘**：
  - **代际适应度折线图（ECharts）**：X 轴为 `Trial #1..N`，同时绘制 `IS Fitness`、`WFA OOS Fitness` 与 `当前历史最佳线`，一眼看出是否出现“IS 飙升但 OOS 掉头”的过拟合迹象；
  - 右上角显示实时预算条：`Token 消耗`、`已运行耗时`、`连续无提升代数（Early Stop 进度）`。
- **主工作区中部：LangGraph 实时执行流水线（SSE 驱动）**：
  - 步骤条实时高亮当前所处 Harness 节点：`上下文与归因 → 提出假设 → 静态审计门 → 红队审查 → MT5编译(内环重试) → 真实Tick回测 → 四道裁判门 → 沉淀记忆`；
  - 可展开查看本代结构化 `HypothesisSpec`、编译日志、以及四道硬闸门（显著性 / WFA衰减 / 滑点压力 / 参数高原）的逐项绿灯/红灯明细。
- **主工作区下部：不可擦除试错账本（Trials Ledger Table）**：
  - 展示全部试错记录（含失败与拦截，支持筛选 `全部 / 仅通过 / 仅拦截`），点击任意行弹出侧边抽屉查看 **参数 `.set` Diff / `.mqh` 代码 Diff** 与 **WFA 各折净值曲线**。

### Tab 3：策略基因库与晋升审批（`tab=registry` · Phase 2–4 核心页）

**使用场景**：管理所有通过 Harness 裁判门的冠军候选策略，执行严格的人工晋升审批流，杜绝 AI 私自改实盘。

- **状态看板/筛选栏**：`候选草稿 (BACKTEST_PASS)` → `待盲测申请 (OOS_PENDING)` → `盲测通过 (OOS_PASS)` → `模拟盘观察中 (DEMO_OBSERVE)` → `已签发导出 (APPROVED_EXPORT)` → `已归档/回退 (RETIRED)`。
- **候选详情对比抽屉**：
  - **五维红线与蒙特卡洛体检单**：IS vs OOS 收益衰减比、去极值期望、压力滑点后 PF、参数高原稳定率、与现役实盘策略的相关性，以及 **1,000 次蒙特卡洛路径重排输出（DD95 / DD99 最大回撤、触及日亏熔断概率、建议单笔风险仓位上限）**；
  - **只读源码与参数 Diff**：高亮展示相对基线版本的改动（确认 `Core/` 哈希未变）；
  - **在线漂移雷达卡片（`DEMO_OBSERVE` / `APPROVED_EXPORT` 状态展示）**：实时对比最近 30–50 笔真实交易与 OOS 基准分布（**PSI 特征偏移 + CUSUM 期望值突变 + 实盘滑点超限率**）；触发 `WARN` / `RETIRE_SUGGESTED` 时高亮告警，并提供一键“以最新实盘区间排队离线再进化”（严禁盘中自动调参）；
  - **人工审批操作区（仅 `ADMIN` 角色可见）**：
    - `申请一次性 HOLDOUT 盲测`（弹出二次确认、预登记理由输入框及盲测分区可用状态核验，消耗后自动锁定）；
    - `转入 Demo 模拟盘观察`；
    - `人工签发并下载 .set / .mq5 制品包`（附带源码/`.set`/数据版本 SHA-256 校验码与部署说明，明确提示“系统不自动覆盖实盘，请人工核对后加载至 MT5”）。

### Tab 4：Harness 与插槽配置（`tab=config` · Phase 1–3）

- **EA 插槽基线管理**：登记受管 EA 路径、锁定 `Core/` 只读文件哈希、`Slots/` 可进化文件白名单与参数可调边界（Min/Max/Step）。
- **四道硬裁判门阈值配置**：配置最小 OOS 交易笔数（默认 100）、最大参数自由度、WFA 衰减比下限（0.50）、滑点压力倍率、参数高原扰动幅度（±10%）。
- **AI 模型与预算熔断配置**：分别绑定 `Analyst / Strategist / Critic / Reflector` 使用的模型 Provider、单战役最大代数、最大 Token 预算、早停耐心值（Patience）。

---

## 4. 前端代码文件组织规划

```text
alpharsix-web/src/
├── api/
│   └── alphaRsi.ts                         # 统一封装 /api/mt5/alpha-rsi/** 请求与 SSE 订阅
├── types/
│   └── alphaRsi.ts                         # TypeScript 接口定义（对齐后端 DTO）
├── stores/
│   └── alphaRsiStore.ts                    # Pinia 状态（活跃战役、筛选条件、服务健康态）
├── views/
│   └── AlphaRsiView.vue                    # 主容器页（AdminPageHeader + 4 Tab 路由联动）
└── components/alpha-rsi/
    ├── AlphaRsiAttributionPane.vue         # Tab 1: 归因实验室
    ├── FactorHeatmapCard.vue               # ECharts 2D 交叉热力图组件（含低样本灰化）
    ├── AttributionAiDrawer.vue             # AI 只读归因诊断结果抽屉
    ├── AlphaRsiArenaPane.vue               # Tab 2: 进化竞技场
    ├── HarnessPipelineStepper.vue          # LangGraph + Harness 实时节点状态条
    ├── TrialDiffDrawer.vue                 # 参数/代码 Diff 与四道裁判门详情抽屉
    ├── AlphaRsiRegistryPane.vue            # Tab 3: 策略基因库与人工审批流
    └── AlphaRsiConfigPane.vue              # Tab 4: Harness 门禁与预算配置
```

---

## 5. 前端验收清单（对齐 AGENTS.md §5 & §6）

- [ ] `npm run typecheck`、`npm test`（含 `adminMenu.spec.ts` 新增菜单断言与热力图低样本掩码单测）、`npm run build` 全部通过；
- [ ] 深色 / 浅色主题及 1280px 窄屏下无文字重叠、热力图清晰可读；
- [ ] 模拟 Python AI Harness 离线或 SSE 断连时，顶部胶囊立即变红/灰并提示降级原因，绝不残留绿色假在线状态；
- [ ] 非 `ADMIN`（如 `VIEWER`）角色下，启动进化战役、修改 Harness 门禁、审批签发策略按钮均不可操作且后端同步拦截。
