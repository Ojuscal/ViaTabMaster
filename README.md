# ViaTabMaster（标签组与标签锁定）

Via 浏览器的 Xposed / LSPosed 模块：给标签页增加**分组收纳、折叠展开、标签锁定**功能。

## 功能

- **标签分组**：长按标签 →「设为标签组」，把标签变成组壳，拖动其他标签到组上即可加入
- **收纳 / 展开**：点击组标题折叠或展开成员，折叠时只在列表占一行，角标显示组内成员数
- **组内管理**：重命名、锁定整组、解散组、组内成员单独删除、拖动排序
- **标签锁定**：长按标签 →「锁定标签」，防止误关（点击 X、滑动删除均拦截）
- **持久化**：组名、成员归属、折叠状态、锁定状态跨重启保存；成员身份使用 Via 会话键 UUID，
  系统杀后台后 Via 重新分配数字 ID 也不串组、不丢成员

## 支持版本

- Via 7.6.0 / 7.6.1 / **7.7.0**（`mark.via` 国内版）
- Via 7.5.0 及更早版本未适配，请使用对应历史版本

## 安装

1. 安装 LSPosed（或其他兼容 Xposed 框架）
2. 安装本模块 APK
3. 在 LSPosed 中启用本模块，作用域勾选 Via（`mark.via`）
4. 强制停止 Via 后重新打开

## 构建

需要 JDK 17、Android SDK（platform 34）、Xposed API 82 jar。

```powershell
$env:JAVA_HOME = 'C:\Program Files\Microsoft\jdk-17.0.5.8-hotspot'
$env:ANDROID_HOME = 'E:\Android\sdk'
$env:VIAMENUFIX_KEYSTORE = 'E:\android-work\keystore\viamenufix.jks'
.\build.ps1
```

产物在 `out/ViaTabMaster-1.0.0.apk`。

## 已知限制

- 仅适配 Via 国内版 `mark.via`；Via 升级后如混淆名变化需重新适配
- 与 Via 的会话保存机制协同工作，但 Via 原生会话写盘是异步的，极端情况下（进组动作尚未完成时进程被杀）可能无法保证

## 许可

见 [LICENSE](LICENSE)。
