# Minutes Server

会议记录服务端项目，包含后端 API 和 Web 管理页面。

## 项目结构

```
minutes-server/
├── config/
│   └── application.properties          # 后端配置文件
├── docs/
│   └── audio-playback.md               # 音频回放方案文档
├── src/
│   ├── lib/                            # 本地依赖 jar
│   └── main/
│       ├── java/                       # Java 后端代码
│       └── resources/static/           # Web 前端构建产物
├── upload2oss/                         # ASR 音频上传 OSS 工具
│   └── README.md
├── web/                                # Vue 3 前端源码
├── pom.xml
└── README.md
```

## 技术栈

| 端 | 技术 |
|----|------|
| 后端 | Spring Boot 2.2 + JPA + MySQL |
| 前端 | Vue 3 + Vite + Element Plus + Pinia |
| 通信 | WildfireChat SDK 1.4.9 + avenginekit 1.2.2（音视频，支持多实例） |

## 快速开始

### 后端

```bash
# 编译运行
mvn spring-boot:run

# 或打包后运行（默认 linux-x86_64）
mvn clean -Djavacpp.platform=linux-x86_64 -Dmaven.test.skip=true package
java -jar target/minutes-server-0.1.jar
```

需要分平台打包，支持 `linux + x86_64`、`linux + aarch64`、`macos + arm64` 和 `windows + x86_64` 平台，分别如下：

```bash
mvn -Djavacpp.platform=linux-x86_64 -Dmaven.test.skip=true package
mvn -Djavacpp.platform=linux-arm64 -Dwebrtc.platform=linux-aarch64 -Dmaven.test.skip=true package
mvn -Djavacpp.platform=macosx-arm64 -Dwebrtc.platform=macos-aarch64 -Dmaven.test.skip=true package
mvn -Djavacpp.platform=windows-x86_64 -Dwebrtc.platform=windows-x86_64 -Dmaven.test.skip=true package
```

> 注意：在 Windows PowerShell 中，带点的 `-D` 参数必须加引号，否则会被错误拆分：
> ```powershell
> mvn "-Djavacpp.platform=windows-x86_64" "-Dwebrtc.platform=windows-x86_64" -Dmaven.test.skip=true package
> ```
> 或在 cmd 中执行原命令即可。
>
> linux 系统对 glibc 版本有要求：`linux + x86_64` 和 `linux + aarch64` 均要求 glibc 2.29 及以上（即 Debian 11+ / Ubuntu 20.04+，不支持 CentOS 8、Debian 10）。

### 前端

```bash
cd web
npm install
npm run dev        # 开发
npm run build      # 构建（产物输出到 src/main/resources/static）
```

## 主要功能

- 会议：加入会议，实时把转写内容发送到会议中，结束后校正、总结，并按参会人员私聊发送会议纪要
- 通话：单人通话和多人通话收到来电后自动接听并录音转写（通话过程中不发送任何消息），通话结束后校正、总结，并把纪要发送到该通话对应的会话（单聊通话发到与对方的单聊，群通话发到该群）
- 语音转写内容 LLM 校正、会议纪要自动生成
- Web 端会议详情查看（总结、参会者、转写记录、音频回放）
- 登录认证（通过 Native JSSDK 获取授权码）

## 相关文档

- [音频回放方案](docs/audio-playback.md) — 介绍 Nginx 和 OSS 两种音频文件访问方案
- [upload2oss 工具](upload2oss/README.md) — ASR 音频自动上传 OSS
