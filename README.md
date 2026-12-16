# NCM Profile Fix

网易云音乐 Android **8.10.50** · **LSPosed Modern API 102**

修复旧版网易云音乐进入自己的个人主页时提示 **“加载失败，请稍后再试”** 的问题，同时保留个人评论模块。

另修复 8.10.50 普通音乐歌单点击「播放全部」时首批歌曲先播放、剩余歌曲随后加载的问题（实验功能，待真机验证）。

## 原因与验证

网易云服务端为本人主页下发 `PERSONAL_MY_COMMENT` 模块，其中部分歌曲、歌手或专辑信息的 `alias` 属性现在可能为 JSON 字符串或 `null`。旧版客户端在 `Comment.fromJson()` 中把它作为 `JSONArray` 读取，触发 `JSONException`，使个人主页加载失败。

问题定位与验证过程：

1. 访问他人主页正常（没有返回该评论模块），访问本人主页失败。
2. Android `logcat` 记录到 `Comment.fromJson()` / `getJSONArray("alias")` 类型转换异常。
3. 本机 MITM 测试：删除评论模块，主页可正常加载。
4. 本机 MITM 测试：保留评论模块，仅纠正 `alias` 类型，主页仍可正常加载。

## 修复方式

- 仅作用于网易云音乐进程：`com.netease.cloudmusic`。
- 使用 `io.github.libxposed:api:102.0.0`（Modern API），不使用旧版 `IXposedHookLoadPackage`。
- Hook `JSONObject.getJSONArray(String)`，仅当参数是 `alias` 且调用栈包含 `com.netease.cloudmusic.meta.Comment.fromJson` 时修正类型。
- 空字符串与 `null` 转为 `[]`，其他非空字符串转为包含该字符串的数组；原本正确的数组及其他字段保持不变。
- 不需要网络权限，不读取账号 Cookie，也不收集或上传个人信息。

## 大歌单播放全部（实验功能）

- 仅在 8.10.50 普通音乐歌单、超过 1000 首且尚未全部加载时触发。
- 复用客户端原生全量加载方法，在后台完成请求后刷新歌单，再进入原有播放全部流程。
- 保持原生请求批次、歌曲权限检查及随机算法不变；不修改视频歌单或一起听。
- 加载期间显示可取消的进度提示。取消后不自动播放；加载不完整时提示重试。
- v0.2.0 真机反馈：1089、1945 首均成功预加载，但播放队列仍为 1000 首。
- v0.2.1 复用原生权限检查结果，针对普通歌单跳过播放入口中对超过 1000 首歌曲的二次裁剪，保留起播索引与原生随机算法。
- 日志 `Playlist queue resize: kept ...` 和 `Playlist queue prepare: ... -> ...` 用于验证实际播放入口数量；服务端分页不变。
- 另记录播放服务的原始列表数量和 AIDL 返回数量，暂不改动 AIDL 截断或跨进程传输机制。二次裁剪修复待真机验证。

### v0.2.2 诊断版

记录普通歌单入口、加载辅助类、播放参数处理、裁剪方法及播放服务的实际列表数量。诊断不改变调用参数或返回结果；保留 v0.2.1 的既有行为。服务日志在列表数量变化时输出，包括 1000 首及以下。仅记录数量、类型、起播索引和来源类型，不记录歌曲名称或账号数据。

## 下载安装

前往 **[Releases](https://github.com/Scluzlep/NCM-Profile-Fix/releases)**，下载最新版本的 **`NCM-Profile-Fix-v*.apk`**。

安装 APK → 在支持 Modern API 102 的 LSPosed 管理器中启用模块 → 作用域选择 **网易云音乐** → 强制停止网易云音乐并重新打开 → 进入自己的个人主页。

如果要排查运行状态，可使用：

```sh
adb logcat -s NCMProfileFix:I '*:S'
```

若模块未生效，先检查作用域、LSPosed API 102 支持情况及日志。无需清除网易云账号数据。

## 兼容性

| 项目 | 状态 |
|---|---|
| 网易云音乐 Android 8.10.50 | 已真机验证 |
| LSPosed Modern API 102 | 已真机验证 |
| 其他版本网易云音乐 | 尚未逐个测试 |
| 大歌单全量预加载 | 8.10.50 真机验证通过 |
| 播放队列二次裁剪修复 | 待真机验证 |

## 自行编译

需要 JDK 17、Android SDK Platform 36、Gradle 8.13：

```sh
gradle :app:assembleDebug
```

推送至 `main` 会在 GitHub Actions 构建测试 APK；推送版本标签 `vX.Y.Z` 时，在签名配置完成且构建通过后自动发布 GitHub Release。
