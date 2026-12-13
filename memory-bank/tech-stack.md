# 技术栈

Java 21、Spring Boot 3.5、Spring MVC、MyBatis 和 Flyway 用于模块化单体及可版本化 SQL。MySQL 8 保存订单、库存、用户券、取餐码摘要、积分流水、每日销售统计及 Outbox。Redis 提供菜单缓存、热销榜 ZSet、领券滑动窗口限流和跨实例 Pub/Sub。Redisson 提供按键的菜单和榜单回填锁。RocketMQ 5 定时投递订单超时检查，普通订单事件由订单、积分和销售三个组独立消费。JWT 与 Redis 会话构成请求鉴权，WebSocket 负责通知。Vue 3、TypeScript、Vite、Pinia、Vue Router、Element Plus 和 Axios 提供双端应用。

Maven、Docker Compose、OpenAPI、Actuator、JUnit、Mockito、Testcontainers 与 JMeter 用于构建、部署、检查和量测。采用 Spring Boot 3.5 与 MyBatis Starter 3.0 的兼容组合。[Spring Boot 系统要求](https://docs.spring.io/spring-boot/3.5/system-requirements.html) · [MyBatis 兼容矩阵](https://mybatis.org/spring-boot-starter/mybatis-spring-boot-autoconfigure/index.html)
