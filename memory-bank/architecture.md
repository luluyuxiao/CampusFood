# 仓库结构

- `backend/` 是 Maven 构建的 Spring Boot 模块化单体。Flyway 启动迁移，模块按 auth、catalog、order、coupon、messaging、websocket 划分。
- `frontend/` 提供 Vue 用户端及管理端。开发由 Vite 代理，部署由 Nginx 代理。
- `compose.yaml` 声明应用和三个依赖组件；`scripts/` 放可重复执行的开发或验证入口。
- `docs/` 保存模块技术文档、业务验收和已执行验证的记录。接口与对象边界见 [接口约定](../docs/api-contract.md)。
