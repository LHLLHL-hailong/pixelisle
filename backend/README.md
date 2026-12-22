# pixelisle-backend

像素屿后端服务 — Spring Boot 2.7.6

## 本地运行

### 环境要求

- 推荐 JDK 17 和 Maven 3.9.9。编译插件的 `source` 和 `target` 都为 9，JDK 8 无法编译。
- MySQL 8.0 和支持 Lua 脚本的 Redis 7.0。以下命令均在 `backend/` 下执行。

### 首次配置

1. 准备 `pixel_isle` 数据库。现有 [schema.sql](./database/schema.sql) 只包含 `user`、`space`、`picture` 三张表，使用下划线列名。当前实体使用驼峰列名，如 `userAccount`、`spaceId` 和 `isDelete`。新建库时请按 [实体定义](./src/main/java/cn/lhllhl/pixelisle/model/entity) 对齐列名和约束，补齐 `space_user`，并执行 [notification.sql](./src/main/resources/sql/notification.sql)。公共图库使用 `spaceId = 0`，旧脚本中指向空间表的外键可能阻止这类图片写入。
2. 在 `src/main/resources/` 下新建 `application-local.yml`。参考 `application.yml` 配置 `spring.datasource` 和 `spring.shardingsphere.datasource.pixel_isle`，两处应指向同一个库。配置 `spring.redis`，并提供 `cos.client` 的 `host`、`secretId`、`secretKey`、`region`、`bucket` 及 `aliYunAi.apiKey`。本地配置已加入忽略规则，请勿提交密钥。
3. 若多个本地项目共用 Redis 和浏览器域名，可将下面两项合并到本地配置，隔离登录会话。图片编辑锁和画布快照使用独立的 `ws:lock:` 与 `ws:snap:` 前缀。

```yaml
server:
  servlet:
    session:
      cookie:
        name: PIXELISLE_SESSION
spring:
  session:
    redis:
      namespace: pixelisle:session
```

### 启动

```bash
mvn spring-boot:run "-Dspring-boot.run.profiles=local"
```

启动后访问 [API 文档](http://localhost:8123/api/doc.html)。

## 协同编辑测试

[PictureEditLockTest](./src/test/java/cn/lhllhl/pixelisle/management/webscoket/PictureEditLockTest.java) 使用真实 Redis 和模拟的 WebSocket 连接，覆盖并发申请、旧令牌失效、同账号多窗口竞争，以及保存后立即断连的处理顺序。测试不需要启动完整应用或连接 MySQL。

先在 `127.0.0.1` 上启动独立的无密码测试 Redis，再将端口传给 Maven。以下以端口 6389 为例，未设置 `PIXELISLE_TEST_REDIS_PORT` 时 JUnit 会跳过该测试类。

```bash
PIXELISLE_TEST_REDIS_PORT=6389 mvn -Dtest=PictureEditLockTest test
```

PowerShell 下使用以下命令。

```powershell
$env:PIXELISLE_TEST_REDIS_PORT = '6389'
mvn "-Dtest=PictureEditLockTest" test
```

## 项目结构

```
backend/
├── database/schema.sql          # 建表脚本
├── src/main/java/.../pixelisle/ # 源码
│   ├── controller/              # REST 控制器
│   ├── service/                 # 业务逻辑
│   ├── management/              # 鉴权 / 分表 / 协同引擎
│   └── model/                   # 实体 / DTO / VO
├── src/main/resources/
│   ├── application.yml          # 主配置
│   ├── lua/picture-edit/        # 编辑锁续期、释放和快照写入、删除
│   └── biz/                     # RBAC 配置
└── pom.xml
```

详见根目录 [README.md](../README.md)。
