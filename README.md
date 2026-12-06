# InfiniteCloner

面向未 Root Android 设备的常规应用无限多开**分身管理器**（重点针对 Android 15 / vivo OriginOS 5 `arm64-v8a` 设备设计），支持在同一台物理手机上同时安装并隔离运行任意数量的同款应用**分身实例**，无需修改或重打包官方正版**源应用** APK。

---

## 核心特性

- **一分身一独立轻量代理壳（动态加载未修改源应用）**
  - 每个**分身实例**生成并安装为一个体积数 MB、拥有独立包名与系统 UID 的轻量代理壳 APK，在系统桌面拥有独立图标、独立通知与独立进程。
  - 运行时直接动态加载手机中已安装的官方正版**源应用**（兼容 Base APK 与 Split APKs），完整保留原应用 V2/V3 签名，避免数百 MB 的重复存储占用；通过应用商店升级正版**源应用**后，各**分身实例**自动加载新版代码。
- **存储隔离与双面身份伪装**
  - 在目标应用与加固壳加载之前，通过 Native 层（基于 ByteHook）完成 C/POSIX 文件路径重定向，将源应用私有目录透明映射至分身自身私有存储。
  - 通过 Binder 层双面身份策略，对内（`IPackageManager` 查询）伪装为**源应用**包名与原始签名以兼容常规校验，对外（通知、定位、权限、`AttributionSource` 等系统服务）保持**分身实例**真实包名与系统 UID 一致，适配 Android 14/15 严格校验。
- **独立虚拟设备档案与换机重置**
  - 为每个**分身实例**永久绑定专属**虚拟设备档案**（`ANDROID_ID`、`OAID` / `VAID` / `AAID`、硬件序列号），拦截 `Settings.Secure`、vivo `com.vivo.vms.IdProvider` 及 `IDeviceIdentifiersPolicyService`。
  - 支持对单个**分身实例**执行**换机重置**，彻底清空本地数据并轮换一套全新的**虚拟设备档案**。
- **分身自治运行**
  - 每个**分身实例**将自身元数据与**虚拟设备档案**持久化保存在独立私有存储中，启动与运行期完全不依赖**分身管理器**进程；即便关闭、冻结或卸载管理器，已安装的**分身实例**仍可独立启动并保持身份隔离。
- **无限批量创建与 Shizuku 静默安装**
  - 支持输入任意正整数批量创建**分身实例**，自动按**源应用**递增分配**分身槽位**、在桌面图标叠加槽位角标并支持自定义备注名称。
  - 集成 Shizuku，授权后支持自动静默批量安装与覆盖更新；未安装或未授权 Shizuku 时自动回退系统安装器。
- **全生命周期集中管理**
  - 按**源应用**分组展示已安装分身，支持快速启动、免卸载无损修改备注、引擎升级时的一键无损覆盖升级、单个/整组卸载，以及 OriginOS 耗电与保活/权限快捷引导。
- **本机独享持久化签名密钥与加密备份**
  - 首次初始化在本机随机生成独享 2048 位 RSA 签名密钥，对所有代理壳执行 V1/V2/V3 签名（含 `.so` 16 KB 页对齐），避免与其他用户共享固定证书特征。
  - 支持使用 `PBKDF2WithHmacSHA256` + `AES-256-GCM` 导出 `.ickb` 口令加密备份文件，并在重装管理器后校验导入，无损恢复对既有分身的免卸载覆盖更新能力。
- **脱敏崩溃与环境诊断**
  - 内置诊断面板，集中展示系统环境、签名指纹、Shizuku 状态与各**分身实例**的异常摘要，自动脱敏账号与敏感字段，支持一键复制排查报告。

---

## 架构概览

```mermaid
flowchart LR
    Manager[":app<br/>分身管理器 UI / Shizuku 调度"] --> CoreClone[":core-clone<br/>AXML 改写 / 图标角标 / 密钥管理 / APK 签名"]
    CoreClone --> CoreRuntime[":core-runtime<br/>运行期策略 / 虚拟设备档案 / 诊断协议"]
    StubTemplate[":stub-template<br/>代理壳模板 + ByteHook Native IO Hook"] -->|编译期打包至 assets/stub_template.apk| Manager
    StubTemplate --> CoreRuntime
    CoreClone -->|生成独立包名与 UID 的代理壳 APK| CloneInstance["已安装的分身实例 APK"]
    CloneInstance -->|运行时动态加载只读 APK 与本地库| SourceApp["手机中未修改的正版源应用"]
```

### 模块说明

| 模块 / 目录 | 说明 |
| --- | --- |
| [app](app) | Android 主控应用（**分身管理器**），包含分组管理界面、批量创建与生命周期对话框、Shizuku 静默安装服务、签名密钥设置页、脱敏诊断页与 OriginOS 保活导航。 |
| [core-clone](core-clone) | 纯 JVM 模块，负责 ABI 兼容性检测、二进制 `AndroidManifest.xml`（AXML）包名/标签/Authority 改写、桌面图标槽位角标合成、本机独享签名密钥管理与 `.ickb` 加密备份、对齐及 APK V1/V2/V3 签名。 |
| [core-runtime](core-runtime) | 纯 JVM 模块，承载管理器与代理壳共享的领域模型与核心策略：种子配置编解码、路径重定向规则、双面身份策略、设备标识拦截策略、**虚拟设备档案**生成与脱敏崩溃日志存储。 |
| [stub-template](stub-template) | 轻量代理壳模板模块，包含动态加载 `CloneClassLoader`、Binder/ContentProvider 拦截、`HiddenApiBypass` 适配与基于 ByteHook 的 Native 层文件系统重定向库（`ic_iohook.cpp`）。构建 `:app` 时会自动编译并内嵌为 `stub_template.apk`。 |
| [GLOSSARY.md](GLOSSARY.md) | 项目统一领域术语表。 |
| [docs/adr](docs/adr) | 关键架构决策记录（ADR），说明技术选型与权衡背景。 |

---

## 环境要求

### 运行环境

- **系统版本**：Android 9.0 及以上（`minSdk = 28`，`targetSdk = 35`，重点验证环境为 Android 15 / vivo OriginOS 5）
- **CPU 架构**：`arm64-v8a`（64 位）
- **可选组件**：[Shizuku](https://shizuku.rikka.app/)（用于免确认静默批量安装与覆盖升级）

### 编译环境

- **JDK**：17
- **Gradle**：8.10.2（仓库内置 Gradle Wrapper）
- **Android Gradle Plugin / Kotlin**：AGP `8.7.2` / Kotlin `2.0.21`
- **Android SDK**：Compile SDK `35`
- **Android NDK**：`27.2.12479018`
- **CMake**：`3.22.1`

---

## 构建与测试

1. 克隆仓库并确保本地 `local.properties` 配置了正确的 `sdk.dir`（Android Studio 打开项目时会自动生成）。
2. 构建**分身管理器** APK（构建 `:app` 时会自动先编译 `:stub-template:assembleRelease` 并将其打包到管理器 `assets` 中）：

```bash
# 构建 Debug APK
./gradlew :app:assembleDebug

# 构建 Release APK
./gradlew :app:assembleRelease
```

在 Windows PowerShell 下可使用 `.\gradlew.bat` 替代 `./gradlew`。

3. 运行核心模块单元测试：

```bash
./gradlew :core-clone:test :core-runtime:test
```

构建完成后，管理器 APK 位于 `app/build/outputs/apk/`。

---

## 快速上手

1. **安装并启动分身管理器**：将构建好的 `app` 安装到手机，并允许「安装未知应用」权限。
2. **可选配置 Shizuku**：如需批量创建多个分身时免去逐个点击系统安装弹窗，先启动 Shizuku 并在管理器顶部点击「立即授权」。
3. **选择源应用并批量创建**：切换到「新建分身」，选择已安装的兼容 64 位**源应用**，填写创建数量与可选备注，开始创建。
4. **日常维护**：
   - 在「已装分身」中按源应用分组启动分身、修改备注、执行**换机重置**、整组无损覆盖升级或卸载。
   - 在右上角「设置」中及时导出 `.ickb` 本机签名密钥加密备份，以便重装管理器后恢复既有分身的免卸载覆盖升级能力。
   - 遇到启动或运行异常时，可在「诊断」中一键复制脱敏诊断摘要用于排查。

---

## 使用边界与注意事项

- **保留官方正版源应用**：请始终保留手机中的官方正版**源应用**不要卸载；若源应用被卸载，对应分身将无法动态加载并提示恢复引导。
- **架构限制**：当前仅支持 64 位（`arm64-v8a` 或纯 Java/Kotlin 无 Native 库）**源应用**，不支持仅含 32 位 Native 库的应用。
- **跨应用签名校验限制**：依赖主客户端反查调用方真实系统 UID 签名的能力（如拉起微信/QQ 客户端快捷授权登录或跨应用跳转支付）不在支持范围内，请在**分身实例**内使用账号密码、学号或手机号验证码登录。
- **合规声明**：本项目仅供个人合法合规的多账号隔离管理、移动安全研究与开发测试使用，请遵守目标应用的用户协议及相关法律法规。

---

## 相关文档

- [领域术语表 (GLOSSARY.md)](GLOSSARY.md)
- [ADR 0001：采用一分身一独立轻量代理壳动态加载未修改源应用](docs/adr/0001-per-clone-stub-apk-loading-unmodified-source.md)
- [ADR 0002：分身实例自治运行与本机独享持久化签名密钥](docs/adr/0002-autonomous-clone-runtime-and-local-signing-key.md)
