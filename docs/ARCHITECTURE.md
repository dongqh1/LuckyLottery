# HMall Lottery 微服务架构

## 1. 服务边界

商城服务由 item-service、cart-service、user-service、trade-service 和 pay-service 组成。抽奖及虚拟奖励由 lottery-service、points-service、coupon-service 和 membership-service 提供；独立履约服务已移除。商城订单的地址快照、承运商和运单号仍由 trade-service 管理。下单后 trade-service 通过事务 Outbox 发布 `trade.order.created`，cart-service 消费后清除已购买商品。

hm-gateway 是 API 入口，hm-api 存放服务契约，hm-security 提供安全组件。`hmall-parent` 只提供 Maven 父工程和共享库 `hm-common`，不作为业务服务运行。

## 2. 请求路由

- /items/**、/search/** → item-service
- /carts/** → cart-service
- /addresses/**、/users/** → user-service
- /orders/** → trade-service
- /pay-orders/** → pay-service
- /api/coupons/** → coupon-service
- /api/points/** → points-service
- /api/memberships/** → membership-service
- /api/lottery/**、/api/benefits/** → lottery-service

Nginx 保留 /api/marketing/** 兼容路径，并将它改写到网关的 /api/**；业务请求最终由网关路由到对应拆分服务。浏览器不直接访问容器内部地址。

## 3. 数据与迁移

商城业务库由 mysql/migrations 初始化。抽奖、积分、优惠券和会员服务各自管理数据库连接及 Flyway 迁移。marketing-data-migration 是一次性数据迁移任务，执行 V014__migrate_marketing_domain_data.sql，将旧业务数据迁入拆分后的服务数据库；它不是常驻业务微服务。

## 4. 本地运行

Compose 的 marketing-extraction profile 启动抽奖、积分、优惠券和会员服务。完整栈还包含商城服务、网关、Nacos、MySQL、Redis、RabbitMQ、Seata 和 Nginx。商城原生购物与订单能力保持在商城微服务中。

## 5. 抽奖业务

抽奖是本项目在黑马商城上新增的核心营销能力。`lottery-service` 处理活动资格、权重抽奖、库存扣减、抽奖订单和中奖权益；RabbitMQ 代码用于抽奖提交后的次数结算、失败补偿和奖励发放，不参与中奖计算本身。

并发保护和消息队列事件的完整链路，以及默认 Compose 配置中的启用限制，见[抽奖架构说明](LOTTERY_ARCHITECTURE.md)。
