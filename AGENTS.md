# Repository Guidelines

## 项目结构

映笺是最低支持 Android 9（API 28）的原生 Java 应用，通过照片识别播放绑定媒体。

- `app/src/main/java/com/yingjian/ar/`：应用代码；`Vision`、`ArMath` 处理识别与几何，`Scan`、`VideoPlane` 负责扫描与播放，`Baidu`、`Dav`、`Drive` 对接网盘。
- `app/src/main/res/`：Android 资源；`assets/`：示例图片、视频与许可证。保留素材授权声明。
- `tests/`：桌面 Java 回归、真机记录 `field.csv`、统计脚本及截图。
- `build_sdk.py`：SDK 构建与测试入口；Gradle 配置用于 Android Studio；生成物位于 `build/sdk/`。

## 构建与开发命令

在项目根目录执行。准备 Python 3、JDK 21、Android SDK Platform 35、Build-Tools 35.0.0，并设置 `JAVA_HOME`、`ANDROID_HOME`。首次运行需要下载依赖。

| 命令 | 用途 |
| --- | --- |
| `python build_sdk.py --tests` | 编译并执行桌面回归 |
| `python build_sdk.py` | 构建 ARM 测试包 `build/sdk/YingJian-0.2-arm.apk` |
| `python build_sdk.py --x86` / `--x64` | 分别构建 x86 / x86_64 测试包 |
| `build_windows.cmd --tests` | Windows 启动入口，尝试定位默认 JDK 与 SDK |
| `python tests/field.py tests/field.csv` | 汇总已填写的真机记录 |

Android Studio 可导入根目录 Gradle 工程。README 记录过 Android 插件解析失败；不要把 SDK 脚本成功当作 Gradle 验证通过。安装对应架构 APK 后，通过「试播示例」检查本地播放。

## 编码风格与命名

Java 保持 Java 8 源码兼容，使用四空格缩进，类名采用 `PascalCase`，方法与变量采用 `camelCase`。Python 使用四空格缩进。遵循相邻代码风格，不批量格式化；当前没有配置专用格式化工具。优先复用现有 Android、OpenCV、OkHttp 实现，新增依赖需说明必要性。

## 测试要求

桌面测试是独立的 `*Test.java` 主程序，由脚本启用 Java 断言执行，并非 JUnit。新增测试类时同步更新脚本中的执行列表。当前没有覆盖率门槛；逻辑修改应覆盖相关正常及失败路径，文档修改检查 diff 即可。

网盘回归使用本地模拟响应。桌面 OpenCV 与 Android 版本不同，桌面通过不能代表真机识别、真实账号或弱网验证完成。相机和播放修改需记录设备、系统版本、操作步骤与实测结果；界面修改附截图。

## 提交与 Pull Request

当前源码目录没有既有 Git 历史可归纳。新提交建议使用 `docs: ...`、`fix: ...`、`feat: ...` 等简短祈使式说明，每次只包含一个完整任务。PR 描述问题、行为变化、验证命令及结果，关联已有 issue，并明确未验证范围。

修改前检查状态、分支和远端，保留用户已有改动。验证通过后仅提交本次改动；已配置远端时推送，无远端时先完成本地提交再确认远端及可见性。

## 配置与安全

不得提交访问令牌、开发者密钥、用户媒体或签名私钥。`local.properties`、`*.jks`、`*.keystore`、APK 与构建目录已列入 `.gitignore`。脚本生成的 `preview.jks` 仅供测试，正式发行需独立签名管理。
