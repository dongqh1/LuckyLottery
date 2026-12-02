# 抽奖业务架构与并发设计

本文说明仓库中实际实现的抽奖流程。项目实现了并发正确性保护，但没有附带可复现的压力测试报告，因此不以固定 QPS 数字描述容量。

## 1. 抽奖在项目中的位置

本项目是在黑马商城上新增抽奖营销能力。商城负责用户、商品和订单等基础业务；`lottery-service` 管理抽奖活动、奖品权重、库存、抽奖订单和中奖权益。当前中奖奖励为优惠券、积分、会员权益或额外抽奖次数；不再提供抽奖实物领奖和独立发货流程。

抽奖入口为 `POST /api/lottery/draws`，一次支持抽 1 次或 10 次。请求中的 `requestId` 必须是 UUID；接口先返回 `PROCESSING` 订单，抽奖结果由 Redis Stream 消费端异步生成，再通过 `GET /api/lottery/draws/{requestId}` 查询。

## 2. 一次抽奖如何完成

1. 网关把登录用户身份传给 `lottery-service`。服务校验活动并读取奖品权重、库存快照，再取得 `activityId + userId` 维度的 Redisson 锁。
2. 锁内按 `requestId` 查重、预留奖励抽奖次数、创建 `PROCESSING` 订单，并把不可变的本次抽奖候选快照写入 MySQL `lottery_draw_queue`。订单与队列命令在一个数据库事务中提交。
3. 队列投递器用 Redis Lua 幂等地把待处理命令写入 Redis Stream。Redis 暂时不可用时，MySQL 队列记录仍保持 `PENDING`，后续轮询会重试。
4. Stream 消费组按原有权重规则抽取候选结果，再调用 Lua 原子预占每个中奖奖品的 Redis 库存。库存不足的候选记为未中奖，不会重新抽另一个奖；同一个 `requestId` 重试会复用 Redis 中已保存的预占结果。
5. 消费端在 MySQL 事务里再次执行 `remaining_stock > 0` 条件扣减，并写入抽奖记录、中奖权益、成功订单和 `message_outbox`。事务提交后才确认 Redis Stream 消息；消费端崩溃留下的 pending 消息会被其他消费者认领重试。
6. RabbitMQ 仍负责抽奖完成后的次数确认/释放和奖品发放，不负责抽奖命令排队。接口调用方通过 `GET /api/lottery/draws/{requestId}` 轮询最终结果。

```mermaid
sequenceDiagram
    actor User as 用户
    participant Gateway as HMall 网关
    participant Lottery as lottery-service
    participant Redis as Redis / Redisson / Stream
    participant DB as Lottery MySQL
    participant Relay as MySQL 队列投递器
    participant DrawWorker as Redis Stream 消费组
    participant Outbox as 奖励 Outbox Relay
    participant MQ as RabbitMQ
    participant Worker as 奖励事件消费者
    participant Rewards as 优惠券/积分/会员服务

    User->>Gateway: POST /api/lottery/draws (requestId, activityId, drawCount)
    Gateway->>Lottery: 转发请求和用户身份
    Lottery->>DB: 查询 requestId 是否已有订单
    Lottery->>Redis: 获取活动 + 用户分布式锁
    Lottery->>DB: 预留抽奖次数、创建订单和持久队列命令
    Lottery-->>User: 返回 PROCESSING 与 requestId
    Relay->>DB: 批量读取 PENDING 抽奖命令
    Relay->>Redis: Lua 幂等 XADD 到 lottery:draw:orders
    DrawWorker->>Redis: 消费组读取抽奖命令
    DrawWorker->>Redis: 加权抽奖后 Lua 原子预占奖品库存
    DrawWorker->>DB: 条件扣库存、写结果/权益/成功订单/Outbox
    DrawWorker->>Redis: 数据库提交后 XACK
    User->>Gateway: GET /api/lottery/draws/{requestId}
    Gateway->>Lottery: 查询订单和结果
    Lottery->>DB: 读取抽奖订单和结果
    Lottery-->>User: 返回最终状态和结果
    Outbox->>DB: 批量读取并领取待发送奖励事件
    Outbox->>MQ: 发布事件并等待 broker confirm
    MQ-->>Worker: 投递抽奖事件
    Worker->>DB: 幂等消费、确认或释放次数、更新权益状态
    Worker->>Rewards: 按奖励类型发放优惠券/积分/会员权益
```

## 3. 高并发下的保护措施

| 风险 | 当前实现 | 作用与边界 |
| --- | --- | --- |
| 同一用户快速重复点击 | `requestId` 唯一约束；同一个请求重试时返回已有订单或当前状态 | 防止一次网络重试重复创建抽奖订单；同一 requestId 携带不同用户或活动参数会冲突 |
| 同一用户同时参加同一活动 | Redisson 锁键为 `draw:lock:{activityId}:{userId}`，默认等待时间 3 秒 | 只串行化该用户在该活动上的请求，不用一把全局锁阻塞所有用户 |
| 多人争抢同一个奖品 | Redis Lua 原子检查并预占库存；落库时 MySQL 再做 `remaining_stock > 0` 条件更新 | Redis 快速挡住已售罄请求；MySQL 是最终库存裁决点并防止 Redis 缓存异常导致超卖 |
| Redis 命令投递期间服务故障 | MySQL `lottery_draw_queue` 持久记录 + 按 orderId 幂等 XADD | Redis 故障不会丢抽奖命令；重复投递只对应一条 Stream 消息 |
| Stream 消费时服务故障 | 消费组 pending 消息认领、requestId 预占结果幂等 | DB 事务成功后才 XACK；重复消费不会重复写入中奖记录 |
| 多请求争用奖励抽奖次数 | 账户行 `SELECT ... FOR UPDATE`，预留记录按 requestId 唯一，余额和流水在事务内更新 | 防止并发扣成负数，并能在成功、失败后确认或释放预留次数 |
| 订单、结果和后续事件不一致 | 抽奖结果、库存、权益、订单成功状态和 Outbox 事件放在同一数据库事务 | 事务回滚时这些数据一起回滚；跨服务发奖由后续消息处理 |

加权随机规则仍由 Java `WeightedDrawEngine` 执行，Redis Lua 只负责按已选候选原子预占库存和记录幂等结果，不参与随机权重计算。MySQL 条件更新保留为最终库存保护。Redis Stream 平滑抽奖结果写库压力；RabbitMQ 继续处理中奖后的跨服务权益发放。方案不提供固定 QPS 容量数字，实际吞吐仍需压测。

## 4. RabbitMQ 在抽奖里做什么

抽奖命令先进入 Redis Stream，消费端异步完成抽奖记录写库；MySQL 队列表解决“订单已创建但 Redis 暂时不可用”的投递重试。抽奖事务提交后再写 `message_outbox`，RabbitMQ 负责后续权益发放，不参与抽奖库存准入。

当前事件包括：

| 事件 | 处理内容 |
| --- | --- |
| `DRAW_CONFIRMED` | 抽奖成功后确认本次预留的奖励抽奖次数 |
| `DRAW_RELEASE_REQUESTED` | 抽奖失败后释放预留次数，作为失败补偿 |
| `PRIZE_FULFILLMENT_REQUESTED` | 按稳定业务号异步发放优惠券、积分和会员等虚拟奖励；事件名沿用历史命名，不代表独立物流服务 |

发送端每 5 秒扫描一批 Outbox（默认每批 100 条），用 claim token 和租约领取发送权；发布端等待 RabbitMQ publisher confirm，并启用 mandatory returns 检查不可路由消息。发布失败会记录错误并按退避时间重试。Rabbit 拓扑声明了持久化交换机、队列及死信交换机/队列。

消费是至少一次语义，不应描述成“恰好一次”。抽奖服务用 `(event_id, consumer_name)` 唯一记录去重；发放奖励时还使用与中奖权益绑定的稳定业务请求号，降低消息重投造成重复发奖的风险。

## 5. 当前运行配置的限制

Redis Stream 抽奖队列默认启用。RabbitMQ 事件链路仍没有在默认 Compose 中启用：`lottery-service` 的 `LOTTERY_OUTBOX_ENABLED` 被设为 `false`，`LOTTERY_RECONCILIATION_ENABLED` 也被设为 `false`；该服务容器还没有配置 RabbitMQ 主机、账号和健康依赖。因此，默认启动时抽奖结果可以异步生成，但次数确认/释放和下游权益发放的 RabbitMQ relay/消费者并不会运行。

抽奖事务仍会写 Outbox 记录；在上述默认配置下，这些事件不会被 relay 投递，奖励发放、次数确认/释放也不会由这条异步链路完成。要在本地演示 MQ 流程，需要为 `lottery-service` 配置 `RABBITMQ_HOST=rabbitmq`、端口、账号、密码和 vhost，添加 RabbitMQ 健康依赖，并启用 `LOTTERY_OUTBOX_ENABLED`。如果还要自动清理超时的抽奖次数预留，再启用 `LOTTERY_RECONCILIATION_ENABLED`；启用后验证成功抽奖、失败补偿、重复投递和下游发奖。

## 6. 关键实现位置

- 请求入口、持久队列与 Stream 投递：[LotteryDrawController.java](../lottery-service/src/main/java/com/dongqh/lottery/controller/LotteryDrawController.java)、[LotteryDrawService.java](../lottery-service/src/main/java/com/dongqh/lottery/service/draworder/LotteryDrawService.java)、[DrawQueueMapper.java](../lottery-service/src/main/java/com/dongqh/lottery/mapper/draworder/DrawQueueMapper.java)、[LotteryDrawQueueDispatcher.java](../lottery-service/src/main/java/com/dongqh/lottery/service/drawqueue/LotteryDrawQueueDispatcher.java)
- Lua 库存预占、消费组与 MySQL 事务：[LotteryPrizeInventoryReservationService.java](../lottery-service/src/main/java/com/dongqh/lottery/service/drawqueue/LotteryPrizeInventoryReservationService.java)、[LotteryDrawStreamConsumer.java](../lottery-service/src/main/java/com/dongqh/lottery/service/drawqueue/LotteryDrawStreamConsumer.java)、[DrawTransactionService.java](../lottery-service/src/main/java/com/dongqh/lottery/service/drawtransaction/DrawTransactionService.java)、[ActivityPrizeInventoryMapper.java](../lottery-service/src/main/java/com/dongqh/lottery/mapper/drawtransaction/ActivityPrizeInventoryMapper.java)
- Outbox、RabbitMQ 和消费幂等：[OutboxService.java](../lottery-service/src/main/java/com/dongqh/lottery/outbox/service/OutboxService.java)、[OutboxRelayService.java](../lottery-service/src/main/java/com/dongqh/lottery/outbox/service/OutboxRelayService.java)、[LotteryEventConsumeService.java](../lottery-service/src/main/java/com/dongqh/lottery/outbox/service/LotteryEventConsumeService.java)、[LotteryRewardDispatchService.java](../lottery-service/src/main/java/com/dongqh/lottery/reward/LotteryRewardDispatchService.java)
- 超时预留次数对账：[LotteryReconciliationService.java](../lottery-service/src/main/java/com/dongqh/lottery/service/reconciliation/LotteryReconciliationService.java)
- 当前默认开关：[application.yml](../lottery-service/src/main/resources/application.yml)、[compose.yaml](../compose.yaml)
