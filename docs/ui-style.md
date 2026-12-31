# CF Multi UI 风格对照（源自 dsh clone）

来源：`audit-2.5.1/dsh-clone/app/lib` 的 `themes/`（palette / accent /
semantic_colors / surfaces）与 `ui/theme/`（shapes / typography /
app_theme）、`ui/settings/settings_widgets.dart`、`ui/account/account_widgets.dart`。
原则：手工低饱和配色，不用 `ColorScheme.fromSeed`（M3 tonalSpot 会把颜色
推成高彩度，抹掉「静」的感觉）；70% 中性面、25% 文字与细线、≤5% 强调色。

## 颜色 tokens（lib/theme.dart `CfTokens`）

| 角色 | 浅色 | 深色 | dsh 出处 |
|---|---|---|---|
| 页面渐变 | `#EBF1FE → #F6F7FC` 雾蓝 | `#1D222C → #1B1C23` 深海石板 | palette mist/night |
| 面色阶梯 | `#FBFCFF/#F6F9FE/#EEF1F9/#E7EBF4/#DFE4EE` | `#14171E/#232730/#272C36/#2D323C/#343944` | palette surfaceContainer* |
| 主文字 | ink `#1E232E` | paper `#E6E9F0`（非纯白） | palette ink/paper |
| 次/三级文字 | `#4F5562` / `#646974` | `#B6BBC5` / `#9A9EA9` | inkMuted/Faint |
| 发丝线 | `#DCE0E8`，卡片描边 ink 8% | `#343841`，卡片描边白 10% | rule / surfaces hairline |
| 强调色 | seed `#4B67B4`，container `#DEE8FF/#213262` | seedDark `#97B1F0`，container `#2E3C5F/#D8E1F6` | accent 默认雾蓝 |
| 次要/三级 | slate `#545E6F` / 暮紫 `#6B578F` | slateLift `#B3BED2` / `#BEAEDE` | palette slate/dusk |
| 成功/警告/危险 | `#337250/#D9F0E1`、`#936123/#F9E9CE`、`#A54743/#FFE2E0` | 提亮版 `#8BCCA6/#233F2F` 等 | semantic_colors |
| 身份色盘 | 8 组粉彩容器+深色字形（晴蓝/薰衣/藕荷/珊瑚/麦黄/苔绿/薄荷/湖青） | 同左（固定不随主题转） | semantic identity |

卡片 = 玻璃面：浅色白 70%、深色白 6%，无 elevation，靠发丝描边分层；
`surfaceTint` 关闭。纯白只出现在主按钮字与头像字。

## 形状与间距

- 圆角五档（dsh AppShape）：xs 6 / sm 10（chip）/ md 14（输入框、主按钮）/
  lg 20（分组卡、账号卡）/ xl 28（对话框、底部弹层顶部）+ 胶囊。
  dsh 用连续曲率 SquircleBorder，本项目零依赖，用普通圆角近似。
- 间距 4 的倍数：页面左右留白 16，分组间距 24，卡片内边距 14–16，
  列表卡间距 10，分隔线左缩进 60（对齐文字起点）。
- 设置行几何（dsh SettingsMetrics）：图标盘 32dp、字形 18dp、图标与文字
  间距 12、行高 52/64。

## 字体

系统无衬线负责一切（不打包中文字体，理由同 dsh typography：体积与国产
ROM 系统字体质量）；字重只用 400/600 两档；行标题 15/1.4、次级 13/1.4、
页标题 20 w600、分组标签 12 w600 muted。等宽仅用于 Cookie/元数据粘贴框。
`MaterialApp` 声明 `zh-CN` locale 保证汉字字形为简体。

## 组件映射

| CF Multi | dsh 对应 |
|---|---|
| `CfBackdrop` 渐变底 | AppBackdrop 雾蓝/深海渐变 |
| `CfIconDisc` 32dp 身份色图标盘 | SettingsIcon |
| `AccountAvatar` 饱和色盘 + 首字 w600（0.42×尺寸） | AccountAvatar（改为账号自选色） |
| `LoginStateChip` 语义色小 chip（sm 圆角） | status_chip / capsule_chip |
| 账号卡：玻璃卡 + 长按底部弹层菜单 | 列表行 + app_sheet |
| 设置分组卡 + 分隔线缩进 60 | settings 分组卡 |
| 底部 NavigationBar，indicator=primaryContainer | app_theme navigationBarTheme |
| 中文文案：短句、动词开头、说明后果（删除/清除类） | l10n zh 文案风格 |

## 与 dsh 的差异（有意）

- 图标只用 Material Icons（任务约束），不用 dsh 自绘 glyph 字体。
- 不做玻璃模糊（BackdropFilter）：零依赖且 WebView 上叠模糊代价高，
  用半透明实色近似。
- 强调色固定雾蓝一档，不做 dsh 的多 accent 换肤；账号头像色可自选
  （8 个饱和色，取自 dsh accent seed 家族）。
- 导航用底部 NavigationBar（账号/导入/设置三页），dsh 是抽屉+聊天主页，
  不适用于本应用的信息架构。
