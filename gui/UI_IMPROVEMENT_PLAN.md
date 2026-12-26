# Mimicry GUI 界面设计改造方案

> 本方案基于对 Cursor、Claude Code、Windsurf、GitHub Copilot、ChatGPT Desktop 等主流 Coding Agent 工具界面设计的调研，以及对 Avalonia 社区成熟主题（Strata / Semi.Avalonia / TKCode.Arc）的对比分析，为 `gui/Mimicry.Gui` 提供可落地的界面改造清单。

## 一、现状分析

### 1.1 技术栈
- **框架**：Avalonia 11，MVVM 模式
- **视图**：XAML 资源字典，`App.axaml`（47 行）、`MainWindow.axaml`（267 行）
- **ViewModel**：`MainViewModel.cs`（549 行），事件驱动 reducer 模式

### 1.2 存在的问题（按严重程度排序）

| 问题 | 说明 | 对应文件 |
|---|---|---|
| **缺乏设计系统** | 没有颜色 token、间距 scale、阴影层级，所有样式散写在 `App.axaml` 内联硬编码 | `App.axaml` |
| **全篇蓝灰色调，无强调色** | 所有按钮、卡片、边框都靠灰度区分，没有主次视觉重心 | `App.axaml` 样式 |
| **按钮不分级** | `Send`、`New session`、`Approve`、`Deny` 一样大、一样样，无主次 | `MainWindow.axaml` |
| **卡片无阴影，无层次** | 全靠 1px 边框，所有卡片浮在同一平面，平面感强 | `App.axaml` `Border.card` |
| **消息渲染太朴素** | assistant 回复用 `SelectableTextBlock`，无 markdown 渲染、无代码块背景、无语法高亮 | `MainWindow.axaml` 行 173 |
| **间距不统一** | 出现至少 4 种不同的 `Margin`/`Padding` 写法，视觉上散乱 | `MainWindow.axaml` |
| **无图标** | 所有按钮和导航项全文字，无图标辅助识别 | `MainWindow.axaml` |
| **没有暗色模式** | `RequestedThemeVariant="Light"` 硬编码，跟不上系统主题 | `App.axaml` 第 3 行 |

---

## 二、对标大厂设计规律

调研了 Cursor、Claude Code、Windsurf、GitHub Copilot、ChatGPT Desktop，发现它们的界面设计高度趋同，核心规律如下：

### 2.1 颜色系统（Token 化）
所有大厂工具都使用一套颜色 token 管控 UI 颜色，且**明暗双主题**。

| Token 类型 | 大厂典型值示例 | 说明 |
|---|---|---|
| 背景主色 | `#F3F6FA` / `#1e1e1e` | 最底层背景 |
| 背景表面色 | `#FCFDFE` / `#252526` | 卡片、弹窗背景 |
| 主文本 | `#1A2332` / `#cdd6f4` | 标题、正文 |
| 次级文本 | `#607086` / `#6c7086` | 辅助说明 |
| 强调色 | `#3B82F6`（蓝） / `#10a37f`（绿） | 按钮、链接、激活态 |
| 成功色 | `#10B981` | 成功状态 |
| 警告色 | `#F59E0B` | 警告状态 |
| 错误色 | `#EF4444` | 失败状态 |
| 边框色 | `#DFE6EF` / `#3c3c3c` | 分割线、卡片边框 |

### 2.2 间距系统
统一采用 **8px 基础网格**，所有间距按倍数取值：
- XS: 4px
- SM: 8px
- MD: 12px
- LG: 16px
- XL: 24px
- XXL: 32px

### 2.3 按钮分级
| 等级 | 视觉特征 | 适用场景 |
|---|---|---|
| Primary | 强调色填充，白色文字，圆角 | 主要操作（Send、Create） |
| Secondary | 透明底 + 1px 边框，圆角 | 次要操作（Cancel、Settings） |
| Ghost | 透明无边框，hover 背景变浅 | 辅助操作（图标按钮） |

### 2.4 卡片与阴影
- 卡片：1px 边框 + 微阴影（如 `0 1px 3px rgba(0,0,0,0.08)`）
- 阴影用于分层，不用于装饰

### 2.5 字体与图标
- 字体：Inter / Segoe UI / system-ui，标题 14-16px/600，正文 13px/400，代码 13px 等宽
- 图标：16-20px 线性图标（Feather / Lucide 风格），颜色跟随文字层级

---

## 三、改造方案（分优先级）

### P0：设计系统基础（改动最小，视觉提升最大）

预计工作量：200 行 XAML 以内，不改动任何 C# 代码。

#### P0-1：新建 `Colors.axaml` 颜色资源字典
把所有硬编码颜色提取为 XAML 资源，方便统一管理和切换主题。

#### P0-2：新建 `Spacing.axaml` 间距资源字典
统一用 8px 网格，替换所有内联的 `Margin`/`Padding`。

#### P0-3：改造 `App.axaml`
- 给 `Border.card` 加 `BoxShadow`（关键，产生层次感）
- 新增 `Button.primary` / `Button.secondary` / `Button.ghost` 三个按钮样式
- 保留 FluentTheme 作为基础，覆盖自定义资源

#### P0-4：更新 `MainWindow.axaml` 关键位置
- `Send` 按钮改用 `Button.primary`
- `Approve`/`Deny` 分别用 Primary / Secondary
- 导航按钮加选中态（`AccentSubtle` 背景 + 左侧竖线）

---

### P1：组件级改造（对标 Copilot / Cursor）

预计工作量：中等，需改动 XAML 和少量 C#。

| 组件 | 改造内容 | 参考工具 |
|---|---|---|
| **消息气泡** | 用户消息右对齐 + 浅色底，assistant 左对齐 + 卡片底，代码块用等宽 + 深色底 | Copilot Chat |
| **输入框** | 加圆角边框，发送按钮改 Primary，加快捷键提示 | ChatGPT Desktop |
| **侧边栏导航** | 选中项高亮，加左侧强调色竖线 | Cursor |
| **工具活动卡片** | 状态用颜色区分（Running/Completed/Failed），加图标 | Windsurf |
| **权限请求** | Warning 色左边框，Approve/Deny 按钮分 Primary/Secondary | Copilot |
| **底部面板** | 默认高度可调，GridSplitter 支持拖拽 | VS Code |

---

### P2：引入成熟组件库（省掉造轮子）

预计工作量：引入 NuGet 包 + 接入调整。

推荐引入 **TKCode.Arc**（MIT 协议，Avalonia 12 兼容，源码可参考）的两个组件：
1. **流式 Markdown 渲染** —— 替换 `SelectableTextBlock`，支持代码块语法高亮、表格、列表
2. **终端组件** —— 替换底部终端的 `TextBox`，支持 ANSI 颜色、滚动锁定

引入方式：
```bash
dotnet add package TKCode.Arc
```

或只拷贝需要的控件源码到项目中，避免引入过多依赖。

---

### P3：暗色模式（对标所有大厂）

预计工作量：中等，需在颜色 token 层做暗色变体。

- `App.axaml` 把 `RequestedThemeVariant="Light"` 改为动态绑定
- 新增 `Colors.Dark.axaml`，所有 token 出暗色变体
- 加设置项切换 Light / Dark / System（跟随 OS）

---

## 四、预期效果对比

| 维度 | 改造前 | 改造后（P0+P1） |
|---|---|---|
| 视觉层次 | 平面，无阴影 | 有阴影、有边框、有主次 |
| 颜色重心 | 全灰色，无强调色 | 有品牌强调色，重点突出 |
| 按钮识别 | 所有按钮一样 | Primary/Secondary/Ghost 清晰分级 |
| 消息可读性 | 纯文本，无格式 | Markdown 渲染，代码块高亮 |
| 主题适配 | 仅亮色 | 亮色 + 暗色（P3） |

---

## 五、实施建议与注意事项

### 5.1 不要一次性改完
建议按 **P0 → P1 → P2 → P3** 顺序实施，每一阶段完成后验证视觉效果，再进入下一阶段。

### 5.2 保持现有架构不变
MVVM 分离、SSE 事件流、会话隔离等架构设计已经很好，**只改视觉层，不改交互逻辑**。

### 5.3 特别注意
- `MainWindow.axaml` 第 4 行 `x:CompileBindings="False"` 关闭了编译期绑定校验，改动 XAML 时要小心属性名拼写
- `MainViewModel.cs` 第 435 行的 `String()` 辅助方法对缺失属性返回空字符串，可能掩盖数据问题，改造时可保留或增强日志
- `Logs` 集合用 `RemoveAt(0)` 做 2000 条上限，O(n) 删除，数据量大时可优化

---

## 六、涉及的文件

| 文件 | 作用 | 改造程度 |
|---|---|---|
| `gui/Mimicry.Gui/App.axaml` | 全局样式与主题 | P0 重点改造 |
| `gui/Mimicry.Gui/MainWindow.axaml` | 主窗口布局与视图模板 | P0-P1 改造 |
| `gui/Mimicry.Gui/ViewModels/MainViewModel.cs` | ViewModel，无视觉逻辑 | 可选微调 |
| `gui/Mimicry.Gui/Models/RuntimeModels.cs` | 数据模型 | 无需改动 |
| `gui/Mimicry.Gui/Services/RuntimeClient.cs` | 运行时客户端 | 无需改动 |

### 建议新增文件
- `gui/Mimicry.Gui/Styles/Colors.axaml` —— 颜色 token
- `gui/Mimicry.Gui/Styles/Spacing.axaml` —— 间距 token
- `gui/Mimicry.Gui/Styles/Buttons.axaml` —— 按钮样式（可合并进 App.axaml）

---

## 七、下一步

商讨完后，如果决定实行：

1. **先做 P0**：新建 Colors/Spacing 资源字典，改造 App.axaml 卡片阴影和按钮分级
2. **再做 P1**：消息气泡、侧边栏选中态、输入框强调
3. **视情况引入 P2**：TKCode.Arc 的 Markdown 渲染和终端组件

需要我把 P0 阶段的完整 XAML 代码写出来供你直接复制使用吗？

---

*方案版本：v1.0*  
*基于调研：Cursor、Claude Code、Windsurf、GitHub Copilot、ChatGPT Desktop、Strata / Semi.Avalonia / TKCode.Arc*