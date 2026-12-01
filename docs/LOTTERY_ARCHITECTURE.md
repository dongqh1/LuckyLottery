# 抽奖业务架构与并发设计

本文说明仓库中实际实现的抽奖流程。项目实现了并发正确性保护，但没有附带可复现的压力测试报告，因此不以固定 QPS 数字描述容量。

## 1. 抽奖在项目中的位置

本项目是在黑马商城上新增抽奖营销能力。商城负责用户、商品和订单等基础业务；`lottery-service` 管理抽奖活动、奖品权重、库存、抽奖订单和中奖权益。中奖奖励可以是商品、优惠券、积分、会员权益或额外抽奖次数，由相应服务完成后续处理。

抽奖入口为 `POST /api/lottery/draws`，一次支持抽 1 次或 10 次。请求中的 `requestId` 必须是 UUID；成功后接口同步返回抽奖订单和结果，也可以通过 `GET /api/lottery/draws/{requestId}` 查询。

## 2. 一次抽奖如何完成

1. 网关把登录用户身份传给 `lottery-service`。服务校验活动是否可参与，并读取活动奖品、权重和可用库存作为本次抽奖候选。
2. 服务先按 `requestId` 查已有订单，再取得 `activityId + userId` 维度的 Redisson 锁。锁内再次查重，然后预留可用的奖励抽奖次数并创建 `PROCESSING` 订单。
3. 抽奖事务按权重生成结果。每个中奖候选都执行一条带 `remaining_stock > 0` 条件的库存更新；如果并发请求已经拿走最后一份库存，本次候选记为未中奖，库存不会变成负数。
4. 同一个数据库事务写入抽奖记录、中奖权益、成功订单，并把后续事件写入 `message_outbox`。事务提交后，接口返回抽奖结果。
5. Outbox relay 后续把事件发送到 RabbitMQ。消费端确认或释放预留次数，并异步发放优惠券、积分、会员等权益；实物奖励进入待领取流程。

```mermaid
sequenceDiagram
    actor User as 用户
    participant Gateway as HMall 网关
    participant Lottery as lottery-service
    participant Redis as Redis / Redisson
    participant DB as Lottery MySQL
    participant Relay as Outbox Relay
    participant MQ as RabbitMQ
    participant Worker as 抽奖事件消费者
    participant Rewards as 优惠券/积分/会员服务

    User->>Gateway: POST /api/lottery/draws (requestId, activityId, drawCount)
    Gateway->>Lottery: 转发请求和用户身份
    Lottery->>DB: 查询 requestId 是否已有订单
    Lottery->>Redis: 获取活动 + 用户分布式锁
    Lottery->>DB: 预留奖励抽奖次数、创建 PROCESSING 订单
    Lottery->>DB: 事务内抽奖、扣库存、写记录/权益/成功订单/Outbox
    DB-->>Lottery: 提交事务
    Lottery-->>User: 同步返回抽奖订单和结果
    Relay->>DB: 批量读取并领取待发送 Outbox
    Relay->>MQ: 发布事件并等待 broker confirm
    MQ-->>Worker: 投递抽奖事件
    Worker->>DB: 幂等消费、确认或释放次数、更新权益状态
    Worker->>Rewards: 按奖励类型发放优惠券/积分/会员权益
```

## 3. 高并发下的保护措施

| 风险 | 当前实现 | 作用与边界 |
| --- | --- | --- |
| 同一用户快速重复点击 | `requestId` 唯一约束；同一个请求重试时返回已有订单或当前状态 | 防止一次网络重试重复创建抽奖订单；同一 requestId 携带不同用户或活动参数会冲突 |
| 同一用户同时参加同一活动 | Redisson 锁键为 `draw:lock:{activityId}:{userId}`，默认等待时间 3 秒 | 只串行化该用户在该活动上的请求，不用一把全局锁阻塞所有用户 |
| 多人争抢最后一份奖品 | MySQL 条件更新 `remaining_stock = remaining_stock - 1 WHERE remaining_stock > 0` | 数据库是库存最终裁决点；并发时不会超卖，但热门奖品的库存行仍可能成为数据库热点 |
| 多请求争用奖励抽奖次数 | 账户行 `SELECT ... FOR UPDATE`，预留记录按 requestId 唯一，余额和流水在事务内更新 | 防止并发扣成负数，并能在成功、失败后确认或释放预留次数 |
| 订单、结果和后续事件不一致 | 抽奖结果、库存、权益、订单成功状态和 Outbox 事件放在同一数据库事务 | 事务回滚时这些数据一起回滚；跨服务发奖由后续消息处理 |

抽奖随机选择本身在服务内完成。RabbitMQ 不替代 Redisson 锁、数据库事务或库存条件更新。当前实现没有用 Redis 预扣奖品库存；MySQL 条件更新是库存最终裁决点。方案重点是并发下不重复抽单、不超卖、次数不乱账；实际吞吐仍受 MySQL、Redis、热门库存行和服务容量限制，需要压力测试后才能给出容量数字。

## 4. RabbitMQ 在抽奖里做什么

抽奖接口不等待下游服务完成奖励发放。数据库事务先写 `message_outbox`，定时 relay 再发布事件，避免“订单提交成功但消息没发出去”的双写窗口。

当前事件包括：

| 事件 | 处理内容 |
| --- | --- |
| `DRAW_CONFIRMED` | 抽奖成功后确认本次预留的奖励抽奖次数 |
| `DRAW_RELEASE_REQUESTED` | 抽奖失败后释放预留次数，作为失败补偿 |
| `PRIZE_FULFILLMENT_REQUESTED` | 异步处理中奖权益；优惠券、积分和会员通过服务契约发放，实物奖励转入待领取状态 |
| `FulfillmentStatusChangedEventV1` | 履约服务回传实物订单状态，抽奖服务更新用户权益状态 |

发送端每 5 秒扫描一批 Outbox（默认每批 100 条），用 claim token 和租约领取发送权；发布端等待 RabbitMQ publisher confirm，并启用 mandatory returns 检查不可路由消息。发布失败会记录错误并按退避时间重试。Rabbit 拓扑声明了持久化交换机、队列及死信交换机/队列。

消费是至少一次语义，不应描述成“恰好一次”。抽奖服务用 `(event_id, consumer_name)` 唯一记录去重；发放奖励时还使用与中奖权益绑定的稳定业务请求号，降低消息重投造成重复发奖的风险。

## 5. 当前运行配置的限制

RabbitMQ 事件链路已经写在代码中，但默认 Compose 当前没有启用它：`lottery-service` 的 `LOTTERY_OUTBOX_ENABLED` 被设为 `false`，`LOTTERY_RECONCILIATION_ENABLED` 也被设为 `false`；该服务容器还没有配置 RabbitMQ 主机、账号和健康依赖。因此，默认启动时 RabbitMQ 容器虽然存在，抽奖 Outbox relay 和消费者并不会运行。

抽奖事务仍会写 Outbox 记录；在上述默认配置下，这些事件不会被 relay 投递，奖励发放、次数确认/释放也不会由这条异步链路完成。要在本地演示 MQ 流程，需要为 `lottery-service` 配置 `RABBITMQ_HOST=rabbitmq`、端口、账号、密码和 vhost，添加 RabbitMQ 健康依赖，并启用 `LOTTERY_OUTBOX_ENABLED`。如果还要自动清理超时的抽奖次数预留，再启用 `LOTTERY_RECONCILIATION_ENABLED`；启用后验证成功抽奖、失败补偿、重复投递和下游发奖。

## 6. 关键实现位置

- 请求入口与流程编排：[LotteryDrawController.java](../lottery-service/src/main/java/com/dongqh/lottery/controller/LotteryDrawController.java)、[LotteryDrawService.java](../lottery-service/src/main/java/com/dongqh/lottery/service/draworder/LotteryDrawService.java)
- 分布式锁与抽奖事务：[DrawLockService.java](../lottery-service/src/main/java/com/dongqh/lottery/lock/DrawLockService.java)、[DrawTransactionService.java](../lottery-service/src/main/java/com/dongqh/lottery/service/drawtransaction/DrawTransactionService.java)、[ActivityPrizeInventoryMapper.java](../lottery-service/src/main/java/com/dongqh/lottery/mapper/drawtransaction/ActivityPrizeInventoryMapper.java)
- Outbox、RabbitMQ 和消费幂等：[OutboxService.java](../lottery-service/src/main/java/com/dongqh/lottery/outbox/service/OutboxService.java)、[OutboxRelayService.java](../lottery-service/src/main/java/com/dongqh/lottery/outbox/service/OutboxRelayService.java)、[LotteryEventConsumeService.java](../lottery-service/src/main/java/com/dongqh/lottery/outbox/service/LotteryEventConsumeService.java)、[LotteryRewardDispatchService.java](../lottery-service/src/main/java/com/dongqh/lottery/reward/LotteryRewardDispatchService.java)
- 超时预留次数对账：[LotteryReconciliationService.java](../lottery-service/src/main/java/com/dongqh/lottery/service/reconciliation/LotteryReconciliationService.java)
- 当前默认开关：[application.yml](../lottery-service/src/main/resources/application.yml)、[compose.yaml](../compose.yaml)
