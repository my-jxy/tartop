# 挞控状态 app（app-ui 分支）

只读状态页：隧道、接口、挞控守护进程、监听 watcher 四项，每 3 秒刷新。
数据读应用外部目录的 `status.json`（由手机侧发布进程写入），文件过期时
本地探接口端口兜底，其余如实标未知。界面没有任何控制按钮。

这是以后挞控 app 的界面起点，类与函数按挞控命名
（`TartopStatusActivity`、`TartopStatusScreen`、`TartopStatusPane`），
后期界面完善后再合回 main 做正式版。

## UI 组件来源

液态玻璃组件直接使用 [LiquidDroid](https://github.com/NiladriHazra/LiquidDroid)
仓库的官方 Compose 包 v0.4.0（`LiquidDroidApp`、`LiquidGlassHost`、
`LiquidPane`），没有仿写玻璃效果。`vendor/liquiddroid/` 是官方包原样
引入的本地库，含 Apache-2.0 LICENSE 与第三方声明，升级时整目录替换。

## 构建

需要 JDK 21、Android SDK 37.1+，只出 arm64 包，minSdk 31。

```bash
JAVA_HOME=<jdk21> ./gradlew assembleDebug
```

包名 `com.an.picklestatus`，应用名「Pickle 状态」。
