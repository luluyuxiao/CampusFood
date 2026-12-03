# 订单实时通信

支付完成、用户催单或商家推进订单后，浏览器需要尽早刷新当前列表和详情。MySQL 保存订单状态，Redis Pub/Sub 为多个后端实例路由事件。WebSocket 通知包含事件 ID、订单 ID、类型和状态。

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant H as HTTP AuthService
    participant R as Redis
    participant S as OrderSocket
    participant M as RabbitMQ 消费者
    B->>H: Bearer JWT 创建握手凭据
    H->>R: 写单次票据，25 秒 TTL
    B->>S: WebSocket 握手
    S->>R: GETDEL 消费票据，验证会话
    B->>S: ping
    S-->>B: pong
    M->>R: 发布已提交订单事件
    R->>S: 每个实例收到发布
    S-->>B: 按用户或商家推送
    B->>H: 从订单 REST 接口查询最新状态
```

`SocketConfig` 管理握手，`AuthService` 将票据键 `cf:auth:ticket:<uuid>` 映射到会话。服务端验证账号与商家，连接绑定到用户或商家受众。新单和催单推给对应商家，状态变化发送给订单用户和同店管理端。服务端在心跳和通知之前重验连接身份；过期、停用或注销后关闭连接。每个受众有连接上限，单连接的缓冲区和发送时间有界，65 秒无心跳的连接由后台清理。

Redis 事件频道 `cf:orders:notifications:v1` 向所有应用实例发布，同一实例只筛选本地会话。QPS 集中时本地通知队列允许丢弃，前端在连接、重连、窗口可见及定期刷新时补拉列表与当前详情，并按事件 ID 去重提醒。浏览器只提交心跳，订单修改通过鉴权 HTTP 接口完成。

单实例直接推送省去 Redis Pub/Sub，但多实例竞争消费时处理进程可能没有目标连接。HTTP 轮询足以恢复最终状态，频率过高会增加读取负载。SSE 更适合纯单向推送，可用标准重连机制；当前 WebSocket 复用了轻量应用心跳和同源部署。

RabbitMQ 或 Redis 发生瞬时故障时，后台重试消息；浏览器断开期间的通知由 REST 补拉恢复。通道及浏览器的接收确认仅影响提醒，订单事务独立提交。当前架构允许通知重复、乱序或错过，因此界面每次以查询结果为准。

**面试问答**

- **怎样阻止伪造商家身份？** 握手票据关联已鉴权的会话 ID，服务端读取账号商家 ID。客户端无法声明订阅目标。
- **多实例都有连接如何推送？** RabbitMQ 业务消费者把已提交的事件发布到 Redis。各实例订阅并筛选本地连接。
- **断网后怎么补？** 客户端用有退避的重连重新获取票据，连接建立即触发补拉。已完成的业务状态可以独立于推送查询。
