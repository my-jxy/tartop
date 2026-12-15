# channel-tsnet：无电脑通道 Go 子进程

挞控无电脑通道的网络子进程。App 把它编成 `libtartop_tsnet.so` 放进
`app/src/main/jniLibs/<abi>/`，运行时由 `TsnetService` 以子进程方式拉起
（`TsnetService.kt` 负责监督与退避重启）。子进程用 tsnet 加入尾网，
在尾网接口上监听 HTTP 命令通道，App 侧的守护进程经它对外提供操控命令。

## 文件

- `main.go`：子进程入口与模式分发（server / dial / provision / 验收拨号器）
- `auth.go`：配对与权限闸门（令牌哈希存储、只读/操控分级、暂停、敏感名单、配对锁定）
- `config.go`：配置 API（控制面三选一、配对开关、令牌分级与吊销、敏感名单增删）
- `provision.go`：托管模式领钥匙（Go TLS 代发，避开 App 侧 Conscrypt 指纹被重置的问题）
- `stage4test.go` / `stage3test.go` / `auditf2test.go`：验收拨号器，只经命令通道跑全流程断言

## 构建

需要 Go 与 Android NDK。双架构各编一份，16KB 页对齐的链接参数不能省，
省了会在 16KB 页设备上弹兼容警告：

```sh
CGO_ENABLED=1 GOOS=android GOARCH=arm64 \
  CC=<ndk>/toolchains/llvm/prebuilt/<host>/bin/aarch64-linux-android29-clang \
  CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
  go build -o ../app/src/main/jniLibs/arm64-v8a/libtartop_tsnet.so .
```

x86_64 同理换 `GOARCH=amd64` 与 x86_64 clang，产物放 `jniLibs/x86_64/`。
编好的 `.so` 不进仓库（见 `.gitignore`），构建 APK 前先编这一份。

托管端点构建期注入（公开代码脱敏）：源码默认 example.com 占位，正式包
经 `-ldflags "-X main.hostedProvisionHost=<prov主机> -X main.hostedControlHost=<hs主机> -X main.hostedControlURL=https://<hs主机>"`
注入真实值；Kotlin 侧对应值在未入库的 `local.properties`
（`tartop.hostedControlUrl` / `tartop.provisionUrl`）。未注入构建的托管模式不可用。

## 运行约定

子进程只读环境变量：`TS_MODE`、`TS_HOSTNAME`、`TS_AUTHKEY`、
`TS_CONTROL_URL`（空 = 官方控制面）、`TS_DIR`（tsnet 状态目录）、
`TS_PORT`、`TS_AUTH_FILE`（App 侧维护的鉴权状态文件）。鉴权状态文件
的格式与读写分工见 `auth.go` 头注释。
