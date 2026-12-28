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

> 启动前需确保 IM 侧已创建机器人并配置好回调，详见 [创建纪要助手（机器人）](#创建纪要助手机器人)。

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

## 创建纪要助手（机器人）

会议纪要服务依赖一个 IM 机器人（默认 ID `robotminutes`，客户端显示名为“纪要助手”）。服务本身不再自动创建机器人，需由运维在 IM 侧手工创建并配置。

### 1. 写入机器人数据

在 IM 服务使用的数据库中执行（库名以实际部署为准，常见为 `wfchat`）：

```sql
-- 机器人用户信息，_type=1 表示机器人；_dt 为更新时间戳（毫秒）
insert into t_user (`_uid`,`_name`,`_display_name`,`_portrait`,`_type`,`_dt`)
values ('robotminutes','robotminutes','纪要助手','',1,UNIX_TIMESTAMP()*1000);

-- 机器人配置，_callback 指向本服务的消息回调地址
insert into t_robot (`_uid`,`_owner`,`_secret`,`_callback`,`_state`,`_dt`)
values ('robotminutes','admin','123456','http://<本服务IP>:8883/robot/recvmsg',0,UNIX_TIMESTAMP()*1000);
```

各字段说明：

| 字段 | 值 | 说明 |
| --- | --- | --- |
| `t_user._uid` / `t_robot._uid` | `robotminutes` | 必须与 `config/application.properties` 的 `robot.im_id` 一致 |
| `t_user._display_name` | `纪要助手` | 客户端显示的机器人名称 |
| `t_user._portrait` | 空或头像 URL | 机器人头像 |
| `t_user._type` | `1` | 固定为 1，表示机器人 |
| `t_robot._owner` | `admin` | 机器人归属用户，需为已存在的 IM 用户 |
| `t_robot._secret` | `123456` | 必须与 `robot.im_secret` 一致，否则机器人调用 IM 接口会鉴权失败 |
| `t_robot._callback` | `http://<本服务IP>:8883/robot/recvmsg` | 消息回调地址，需为本服务可被 IM 访问到的地址 |
| `t_robot._state` | `0` | 正常状态 |
| `t_user._dt` / `t_robot._dt` | `UNIX_TIMESTAMP()*1000` | 更新时间戳（毫秒）；固定值如 `1` 也能插入，但建议用当前时间 |

> 如果使用管理 API 创建机器人，`secret` 由 IM 生成，需把生成结果同步到 `robot.im_secret`。

### 2. 配置会议事件回调

会议事件需要通过 IM 服务的配置文件（`wildfirechat.conf`）回调到本服务，否则机器人收不到入会/离会通知，纪要无法生成：

```properties
## 会议创建事件（必需）
conference.create_callback http://<本服务IP>:8883/robot/recvmsg/conference

## 会议销毁事件（必需，触发纪要生成）
conference.destroy_callback http://<本服务IP>:8883/robot/recvmsg/conference

## 会议成员事件（建议配置，用于追踪参会者进出）
## 回调体为 PojoConferenceMemberEvent，eventName 用于区分事件类型
conference.member_event_callback http://<本服务IP>:8883/robot/recvmsg/conference
```

> - `create_callback` 与 `destroy_callback` 是纪要生成的关键路径，必须配置。
> - 配置了 `conference.member_event_callback` 后，旧的 `member_join_callback` / `member_leave_callback` / `member_publish_callback` / `member_unpublish_callback` 会自动失效，避免同一事件回调两次。
> - 具体配置项名称随 IM 版本略有差异，请以实际部署版本的 `wildfirechat.conf` 中 `conference.` 开头的注释说明为准。
> - 会议回调是**单线程**回调，接收服务必须与 IM 在同一内网，且需快速返回，否则会影响会议事件处理。
> - IM 与本服务分开部署时，上述回调地址中的 `<本服务IP>` 必须是 IM 能访问到的地址；若本服务在容器内且非 host 网络，需改用宿主机 IP 或容器网关地址。

### 3. 确认配置一致

机器人创建完成后，核对 `config/application.properties`：

```properties
robot.im_id=robotminutes
robot.im_secret=123456
robot.api_url=http://<IM服务IP>
```

三项分别对应 `t_robot._uid`、`t_robot._secret` 以及 IM 服务的机器人 API 地址（默认 80 端口）。

## 仅会议主持人可开启/关闭纪要

默认情况下（`owner.check.enabled=true`），服务端会校验调用者是否是会议主持人；客户端也会隐藏非主持人的入口，这里是**防绕过**的兜底。

- 主持人来源：应用服务（wf-app-server）的 **`wfapp.app_conference`** 表 `owner` 字段（客户端建会走应用服务 `/conference/create`，服务端把当前登录用户写成 owner）；
- 与 minutes 库同一个 MySQL 实例 ⇒ 直接跨库只读查询，无需第二个数据源；数据库账号需额外授权：

```sql
GRANT SELECT ON `wfapp`.`app_conference` TO 'wfminutes'@'<db-net 网段>';
```

- 配置项（`config/application.properties`）：

| 配置项 | 默认 | 说明 |
| --- | --- | --- |
| `owner.check.enabled` | `true` | 总开关；`false` = 退回"任何参会人都能开关纪要" |
| `owner.check.table` | `wfapp.app_conference` | 表名（`db.table`）；历史版本实体叫 `conference`，可改配置适配 |
| `owner.check.missing` | `allow` | 查不到会议记录 / 查询异常时：`allow`（放行，只记 WARN）/ `deny`（严格拒绝） |

- 非主持人调用 `/api/minutes/start|stop` 返回业务错误 **`1006 仅会议主持人可开启/关闭会议纪要`**；
- `status` 接口不做该校验（任何参会人都可查询按钮状态）。

## 客户端接口

数据接口的鉴权分两层：

1. **会话鉴权**：`/api/*` 与 `/webapi/*` 由 `AuthFilter` 拦截，按优先级依次接受 `authToken` 请求头、`minutes_session` Cookie、`authCode` 请求头三种凭证；任一有效即放行，并把 `userId` 写入请求上下文。失败返回 HTTP 401（`1001` 缺少凭证 / `1002` 无效 authCode）。
2. **资源权限**：会议详情类接口额外校验当前用户是该会议的参会人。

`authToken` 由 `POST /webapi/login` 用 JSSDK 的 authCode 换取，放在响应头 `authToken` 中返回，有效期 30 分钟。

### 开启会议纪要

```
POST /api/minutes/start
Headers: authToken: <token>
```

```json
{
  "conferenceId": "2613800331",
  "pin": "1234",
  "advanced": false
}
```

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `conferenceId` | 是 | 会议 ID |
| `pin` | 否 | 会议 PIN 码，无 PIN 的会议可不传 |
| `advanced` | 否 | 是否高级版音视频，默认 `false` |

处理逻辑与 IM 推送会议通知（消息类型 408）后的处理**完全一致**：机器人入会、实时音频送 ASR、记录参会人、结束后校正总结并按参会人私聊发送纪要。

响应（与状态接口同结构）：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "conferenceId": "2613800331",
    "joined": false,
    "phase": "JOINING",
    "hasSummary": false,
    "startedAt": 1798443628817,
    "endedAt": null,
    "transcriptionCount": 0,
    "participants": []
  }
}
```

> **返回的是「已受理」而非「已入会」**：入会信令是异步的，`joined` 要等 ICE 建连完成后才变为 `true`。客户端应轮询状态接口确认。
>
> **幂等**：会议已在纪要中、或该会议已经跑过一次纪要（有参会人记录/已有总结），都会直接返回当前状态成功，**不会重复入会**，也不会重复生成纪要。

### 查询是否已加入

```
POST /api/minutes/status
Headers: authToken: <token>
```

```json
{ "conferenceId": "2613800331" }
```

`phase` 取值：

| phase | 含义 | 客户端建议 |
| --- | --- | --- |
| `NOT_STARTED` | 从未开启纪要 | 显示「开启纪要」 |
| `JOINING` | 已发起入会，尚未连通 | 显示「连接中」并轮询 |
| `JOINED` | 已入会，正在转写（`joined=true`） | 显示「纪要中」并禁用按钮 |
| `ENDED` | 已生成纪要（不能再开启） | 显示「查看纪要」 |

`joined` 字段等价于 `phase == JOINED`，客户端只判断这一个字段即可。

> 会议中的客户端也可以直接用会议成员列表判断：成员里存在纪要机器人（`robot.im_id`）即表示纪要已开启，无需调用本接口。

### 关闭会议纪要

```
POST /api/minutes/stop
Headers: authToken: <token>
```

```json
{ "conferenceId": "2613800331" }
```

关闭即**让机器人退出会议、停止转写**，但**不生成纪要**。

纪要只在一种情况下产生：**机器人一直留在会议中，直到会议自然结束**（收到会议销毁事件 / 参会人全部离开）。此时才会根据完整转写生成纪要并私聊发送给参会人。

因此：

| 操作序列 | 结果 |
| --- | --- |
| 开启 → 会议结束 | 生成并发送纪要 |
| 开启 → 关闭 | 不生成纪要 |
| 开启 → 关闭 → 再开启 → 会议结束 | 生成并发送纪要（覆盖两段转写） |
| 开启 → 关闭 → 会议结束（未再开启） | **没有纪要** |

> - 关闭后可以随时再次调用 `/api/minutes/start` 重新开启，转写会接着之前的记录继续累积。
> - 只有已生成纪要（`phase=ENDED`）的会议不能再开启，此时再调 `start` 会返回成功但不入会。
> - 幂等：本就不在纪要中时直接返回当前状态成功。
> - 客户端关闭前建议二次确认，明确告知「若会议结束前未重新开启则没有纪要」。

## 主要功能

- 会议：加入会议，实时把转写内容发送到会议中，结束后校正、总结，并按参会人员私聊发送会议纪要
- 通话：单人通话和多人通话收到来电后自动接听并录音转写（通话过程中不发送任何消息），通话结束后校正、总结，并把纪要发送到该通话对应的会话（单聊通话发到与对方的单聊，群通话发到该群）
- 语音转写内容 LLM 校正、会议纪要自动生成
- Web 端会议详情查看（总结、参会者、转写记录、音频回放）
- 登录认证（通过 Native JSSDK 获取授权码）

## 相关文档

- [音频回放方案](docs/audio-playback.md) — 介绍 Nginx 和 OSS 两种音频文件访问方案
- [upload2oss 工具](upload2oss/README.md) — ASR 音频自动上传 OSS
