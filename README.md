# HMall Lottery 微服务工程

本项目以“在黑马商城中增加抽奖营销”为主线。黑马商城提供用户、商品、购物车、订单和支付；抽奖服务负责活动、奖池、库存和抽奖订单，积分、优惠券、会员服务承接虚拟奖励。实物发货沿用商城交易服务的订单地址快照和物流单号，不再单独部署履约服务。

商城下单后，`trade-service` 通过事务 Outbox 发布 `trade.order.created`，由 `cart-service` 清除已下单商品；这条 RabbitMQ 消息负责购物车同步，不负责发货。

## 抽奖是项目的核心新增业务

- 用户通过 `POST /api/lottery/draws` 参加活动，支持单抽和十连抽；请求携带 UUID `requestId`，先返回 `PROCESSING`，可用它查询或安全重试同一笔抽奖。
- 抽奖命令先持久化到 MySQL 队列表，再进入 Redis Stream；消费端按奖品权重抽取结果，用 Lua 原子预占 Redis 奖品库存，最后在 MySQL 事务中保存抽奖结果、中奖权益和订单。
- 并发控制由按“活动 + 用户”隔离的 Redisson 锁、请求幂等、Redis Lua 库存预占、MySQL 条件扣减兜底和抽奖次数账户行锁共同完成。RabbitMQ 不负责抽奖算法或库存裁决；它承接提交后的次数确认、失败补偿和奖励发放事件。
- 抽奖涉及的业务流程、并发保护、Outbox 与 RabbitMQ 链路，以及当前 Compose 的启用状态，见[抽奖架构说明](docs/LOTTERY_ARCHITECTURE.md)。

> Redis Stream 抽奖队列默认启用。默认 Compose 把 `LOTTERY_OUTBOX_ENABLED` 设为 `false`，因此 RabbitMQ 后续次数结算和奖励发放链路没有启用；启用条件见抽奖架构说明。

## 当前目录

- item-service、cart-service、user-service、trade-service、pay-service：商城微服务。
- coupon-service、points-service、membership-service、lottery-service：抽奖及虚拟奖励服务。
- hm-api、hm-gateway、hm-security：服务契约、网关和安全组件。
- hmall-parent：黑马商城 Maven 父工程与共享 hm-common；业务均由上面的微服务提供。
- mysql：数据库初始化、分库迁移和历史业务数据迁移。
- nginx：Portal/Admin 静态前端和 Nginx 配置。
- tests：融合工作区结构与集成契约测试。

## 本地运行与验证

本仓库统一使用 JDK 17、Spring Boot 4.0.8 和 Maven 3.9+。运行 `mvn -version` 时必须显示 Java 17；IDEA 的 Project SDK、Maven Runner JRE 和各 Spring Boot 运行配置也应选择 JDK 17。

在仓库根目录执行全仓编译：

```powershell
mvn -B -ntp clean test-compile -DskipTests
```

先根据 `.env.example` 准备被 Git 忽略的 `.env`，并为数据库、Redis、JWT 配置本地开发值。抽奖、积分、优惠券和会员服务位于 `marketing-extraction` profile；默认启动命令不会启动这些服务。前后端完整联调请使用：

```powershell
docker compose --env-file .env --profile marketing-extraction up --build -d
```

该 profile 会启动商品、购物车、用户、交易、支付、抽奖、积分、优惠券和会员服务，以及商城网关、Nacos、MySQL、Redis、RabbitMQ 和 Nginx。Nginx 将商城 API 转发到网关，由网关校验登录令牌并向业务服务传递用户身份。订单发货信息保存在商城交易订单中。

容器启动并健康后，通过 Portal/Admin 静态页、登录以及各服务边界执行冒烟验证：

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File .\scripts\Smoke-Test.ps1
```

## Seata TC

默认 Docker 栈会初始化 `seata` 数据库，并启动基于
`apache/seata-server:2.5.0.jdk17` 构建的 TC。MySQL、Nacos、Seata 和各业务服务
统一通过 `hmall-lottery_default` 网络通信。当前 2.5 运行镜像以非 Web 模式启动 TC，
事务通信使用容器内 `8091` 端口，并映射到宿主机 `18091`；不提供内置 Web 控制台。

Start or refresh only the TC infrastructure:

```powershell
docker compose --env-file .env up -d --build seata-server
docker compose ps mysql nacos seata-server
docker compose logs --tail 100 seata-server
```

宿主机上的 TC RPC 地址为 `localhost:18091`。TC 在 `seata` 数据库中使用
`global_table`、`branch_table`、`lock_table`、
`distributed_lock` 和 `vgroup_table`。

商品、购物车、用户、交易和支付服务均已接入 Seata AT 客户端，
统一使用事务组 hmall_tx_group，并通过 Nacos 发现 seata-server。五个 HMall 业务库
由初始化迁移创建各自的 undo_log。
交易创建、结算优惠券、订单取消和余额支付是当前全局事务入口；AT 只回滚同一 XID
下的关系型数据库写入，Redis、消息队列、Outbox 及外部 HTTP 副作用仍需业务补偿或最终一致性处理。

## 来源

- LuckyHub：`E:\ANotes\software\luckyhub`
- 黑马商城：`E:\ANotes\后端\后端开发\SpringCloud微服务—资料\day02-Docker\资料\hmall - 副本`
- MySQL：`E:\ANotes\后端\后端开发\SpringCloud微服务—资料\day02-Docker\资料\mysql - 副本`
- Nginx：`E:\ANotes\后端\后端开发\SpringCloud微服务—资料\day02-Docker\资料\nginx - 副本`

> LuckyHub 来源分支为 `feature/frontend-contract-remediation`，复制时来源工作树已有修改和未跟踪文件。本仓库提交保存的是实际工作树快照，不等同于来源仓库 HEAD。
