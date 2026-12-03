# 技术栈

Java 21、Spring Boot 3.5、Spring MVC、MyBatis 和 Flyway 用于模块化单体及可版本化 SQL。MySQL 8 保存订单、库存、券和待投递事件。Redis 响应高频缓存和准入，Redisson 提供菜单回填锁，RabbitMQ 广播后台工作并支持延迟检查。JWT 与 Redis 会话构成请求鉴权，WebSocket 负责通知。Vue 3、TypeScript、Vite、Pinia、Vue Router、Element Plus 和 Axios 提供双端应用。

Maven、Docker Compose、OpenAPI、Actuator、JUnit、Mockito、Testcontainers 与 JMeter 用于构建、部署、检查和量测。采用 Spring Boot 3.5 与 MyBatis Starter 3.0 的兼容组合。[Spring Boot 系统要求](https://docs.spring.io/spring-boot/3.5/system-requirements.html) · [MyBatis 兼容矩阵](https://mybatis.org/spring-boot-starter/mybatis-spring-boot-autoconfigure/index.html)
