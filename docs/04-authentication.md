# 身份认证与权限

用户和员工分别在 `user`、`employee` 表登记。后台读取员工所在商家的启用状态；账号实际权限每次从数据库检查。账号密码采用 BCrypt 工作因子 11，输入限制 72 个 UTF-8 字节。员工变更权限、启用状态或密码时递增 `auth_version`。

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant A as AuthService
    participant D as MySQL
    participant R as Redis
    participant I as JWT 拦截器
    B->>A: 登录
    A->>D: 读取账号和密码摘要
    A->>A: 校验 BCrypt，签发 JWT
    A->>R: 按 sessionId 写会话与 TTL
    A-->>B: JWT、过期时间、账号资料
    B->>I: Bearer JWT
    I->>I: 验签、issuer 和有效期
    I->>R: 校验会话、身份和版本
    I->>D: 重读账号与商家状态
    I->>I: 绑定请求身份
    I-->>B: 返回业务结果并清理
```

`AuthService` 通过 JJWT 签发 HS256 JWT，包含 subject、issuer、签发及过期时间、入口类型和随机会话 ID。会话键 `cf:auth:session:<uuid>` 存入口、账号 ID、版本，与凭证同期过期。JWT 负责识别受信凭证，Redis 负责在线状态和主动退出。退出删除会话键，停用和权限变化影响后续验证。默认两小时后重新登录，部署者可配置 TTL。

`AuthWebConfig` 的拦截器绑定 `RequestUser`，同步结束和异步移交线程时均执行 `remove()`。后台定时器、RabbitMQ 消费者和 WebSocket 由参数或握手保存各自身份。管理端通过 `RequestUser.staff()` 或 `RequestUser.admin()` 获得身份与商家，用户端通过 `RequestUser.user()` 获得用户 ID。Service 和 Mapper 进一步限定订单及优惠券归属。员工权限调整先锁商家行再核对操作人，避免两名管理员同时撤销对方权限。

短寿命无状态 JWT 简化服务端组件，签发后需要等待过期才能撤销。纯随机会话凭据也支持即时撤销，但每次请求都要以随机句柄访问状态存储并据此确认身份。可以增加刷新凭据轮换和被盗凭据检测，当前实现以短期 Access Token 和显式重登降低会话策略复杂度。Redis 暂时不可用时私有接口返回 503，菜单公开读取继续工作。注册账号行已经提交时，签发失败可以在会话服务恢复后用新密码登录。

**面试问答**

- **有 Redis 会话为何还需要 JWT？** 验签和有效期校验在访问会话和用户表之前完成，Redis 制定撤销边界。因为已有逐请求会话查询，纯随机会话令牌在这个系统也属于可行替代。
- **禁用后为何立即生效？** 下一次鉴权从 MySQL 读取启用状态并检查版本。已经进入业务事务的请求按各自事务边界完成。
- **ThreadLocal 在线程池中怎么用？** 只绑定当前 Servlet 派发，请求退出及异步移交各清理一次。任务提交和消息传播使用显式业务参数。
