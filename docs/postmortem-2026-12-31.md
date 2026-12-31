# Postmortem：真机三连红（2026-12-31，v0.1.2 → v0.1.7）

结论先行：三次红屏不是三个独立的框架问题，而是同一个流程问题在三个
位置显形——**没有任何一层验证泵过真实界面并走过真实交互路径，真机
成了唯一的集成测试**。其中 v0.1.6 的归因是误诊，本文更正。

## 事故链

| 版本 | 真机现象 | 真因 |
|---|---|---|
| v0.1.2 | `No MaterialLocalizations found` 红屏 | 声明了 `locale: zh-CN` 却没装 `flutter_localizations` delegates。AppBar/TextField/NavigationBar 运行时才查 MaterialLocalizations |
| v0.1.5 | `'_dependents.isEmpty': is not true` 红屏（无复现路径记录） | 几乎可断定与 v0.1.6 同因：autofocus TextField 弹窗直接 `Navigator.pop`、不 unfocus，焦点 teardown 与弹窗树拆卸竞态；v0.1.5 还叠加 `await showDialog` 后立即 `controller.dispose()`（Future 在 pop 开始时完成，退出动画期间 TextField 还在树上） |
| v0.1.6 | 同断言，大王给出复现：设置 User-Agent→取消、添加账号→取消 | 同上。v0.1.6 修了控制器配对（弹窗自有 Stateful 控制器）但没动 autofocus+无 unfocus，于是原样复现 |
| v0.1.7 | 待真机复验 | 取消/保存按钮先 unfocus 再 pop；但点遮罩/系统返回仍不走 unfocus（v0.1.8 用 PopScope 覆盖全部退出路径） |

## v0.1.6 归因哪里对、哪里错

当时归因：根部 FutureBuilder 在 loading/fatal/main 三棵 MaterialApp
之间整树切换，替换 InheritedWidget 时 dependents 未清。

- **错**：不是该断言的必要条件——v0.1.6 已是单一 MaterialApp，弹窗
  取消仍红，同一断言、同一弹窗代码、根结构已换，病灶在弹窗。
- **错**：也不太可能是充分条件——loading→loaded 是每次冷启动必经
  路径，若整树替换必然触发断言，应用每次开屏就红；但 v0.1.2 的
  locale 红屏恰恰证明转换走完、主树建起来后才抛错。框架正常
  teardown 本就会让 dependent 自行注销；容易踩中该断言的是
  dependent 还挂在别处（Overlay 路由、FocusNode）时父级先拆——
  autofocus 弹窗正是这一类。
- **对**：单一 MaterialApp 本身是正确结构，值得保留：旧 loading
  态那棵 MaterialApp 没主题、没 locale、没 delegates，切换销毁
  Navigator/Overlay/焦点，主题变化要重建整棵 App。它是误诊下的
  顺手改进，不是必要修复。
- **教训**：误诊写进了代码与测试注释（main.dart、root_app_test），
  差点成为下次排查的假史实。v0.1.8 已更正两处注释。没有复现路径
  时不许定根因；先拿到复现，再下结论。

保留不确定性：v0.1.5 没有复现路径与堆栈存档，不能 100% 排除当时
还有第二个触发点；但弹窗焦点（叠加控制器提前 dispose）足以解释
全部现象。

## 为什么每层验证都没拦住

CI 顺序：配置解析门 → `flutter analyze` → `flutter test` → Kotlin
单测 → assembleDebug → 验签。每层只验了上一层的假设：

1. **analyze** 验语法与类型，查不出运行时缺 delegate、焦点竞态。
   且 `analysis_options.yaml` 只有 strict-casts/strict-inference，
   没开 flutter_lints，`use_build_context_synchronously` 等规则
   根本不在门内。
2. **core/adapter 纯 Dart 套件**（1042 行）只 import 逻辑层，
   不泵任何 widget。全绿与界面能不能打开无关。
3. **localizations_test**（v0.1.3 后加）泵的是手写复刻的
   MaterialApp，只 import delegates 常量：main 若把 delegates 删了
   它照样绿；且无 autofocus、无弹窗、无 pop，交互为零。它拦的是
   "常量对不对"，不是"真根装没装、真路径走没走"。
4. **root_app_test 的根转换两条**（v0.1.6）泵的是被误诊的路径——
   那条路本来就不红，修复前后都会绿，对真病灶零拦截。弹窗取消
   测试直到 v0.1.7 才补。
5. **无 integration_test、无模拟器/真机冒烟、无 release 构建**。
   CI 出 debug 包，断言全开——这反而是好事（见下）。

一句话：真根 + 真交互从未在 CI 泵过。

## debug 断言 vs release 行为

- locale 缺 delegates：release 下断言剥离后紧接着空检查抛
  TypeError，**照样崩**，只是灰屏信息更差。不是 debug 专属。
- `_dependents.isEmpty`：纯 assert。release 下 teardown 继续走完、
  元素本就要丢弃，**大概率无可见症状**——release 会掩盖而非修复
  此类 bug，同时失去暴露机会。出 release 包后更要靠 widget 测试
  交互路径拦，不能指望真机报错。
- const NavigationBar（v0.1.5 CI 注解）：编译期错误，与模式无关，
  不是真机红。

## 提炼成可执行规则

1. **每个可点路径必须有 widget 测试泵真实根/真实页面**，断言
   `takeException() == null`。清单与测试在
   `test/path_coverage_test.dart`；新增 UI 路径同批加用例，不许
   只加功能不加路径测试。
2. **弹窗/表单焦点生命周期**：autofocus 或可能聚焦的弹窗，全部
   退出路径（按钮、遮罩、系统返回）先 unfocus 再 pop——用
   PopScope 统一拦截，不靠每个按钮自觉。折叠/卸载含输入框的
   子树（手风琴卡、切 tab）同样先 unfocus。
3. **locale/delegates 成对**：声明非英文 locale 必须同批装
   delegates，并有泵真实根的测试（复刻树不算）。
4. **控制器归弹窗 State 所有**，dispose 在 State.dispose；
   不许 `await showDialog` 后立即 dispose（与 pop 动画竞态）。
5. **没有复现路径不定根因**；归因写进注释前先有能复现的测试或
   真机路径。误诊注释比没注释更害人。
6. **测试要能拦住才算数**：新回归测试应验证"回退修复会红"
   （widget 测试无真 IME，焦点类问题未必复现得了断言本身；
   此时测试锁定的是路径可走通 + 结构约束，真机仍需按路径清单
   复验遮罩/返回/取消三条）。
7. **真机路径清单**（每次发版照走）：冷启动、双账号添加/切换/
   删除、设置每行弹窗取消+遮罩+返回、导入四路由展开与提交、
   Dashboard 打开/切换/清除。清单即 path_coverage_test 的用例名。

## v0.1.8 复审覆盖与未覆盖

覆盖：三 tab、账号空/有/搜索/排序、添加/编辑/删除弹窗全部退出
路径、菜单 sheet 每项、设置每行（含非法 URL、主题三档、清缓存、
关于）、导入四路由与全部校验分支（fake handler）、Dashboard
降级宿主全部控件与原生回调模拟、小屏/横屏/大字号/深色、长名。
静态复审另修：搜索中排序子集写回删账号、持久化并发串行化、
选中账号被删静默回退、密钥清理与 busy 锁输入、Dashboard
channel handler 栈、系统返回走 WebView 历史等（见提交说明）。

未覆盖（不许说"没有任何问题"）：真 AndroidView 与 MULTI_PROFILE
隔离、真 IME 键盘时序、原生 channel 实现、release 模式、双账号
真登录不串话。这些只能真机验，CI 绿 ≠ 真机交付。
