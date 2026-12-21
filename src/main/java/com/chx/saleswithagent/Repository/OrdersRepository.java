package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.AfterSaleStatus;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.OrdersDTO;
import com.chx.saleswithagent.DTO.OrdersItemsDTO;
import com.chx.saleswithagent.Entity.AddressEntity;
import com.chx.saleswithagent.Entity.AfterSaleTicketEntity;
import com.chx.saleswithagent.Entity.OrdersEntity;
import com.chx.saleswithagent.Entity.OrdersItemsEntity;
import com.chx.saleswithagent.Outbox.OutboxEventTypes;
import com.chx.saleswithagent.Outbox.OutboxRepository;
import com.chx.saleswithagent.VO.*;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.BeanUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 订单仓储。
 *
 * 阶段 0 的目标：把“交易事实”写对，之后才谈事件与拆分。
 * 这里集中做四件事：
 * 1. 库存、优惠券都用带条件的 UPDATE 原子扣减，失败即回滚整单；
 * 2. 普通订单按 待发货 → 待收货 → 已完成 / 已取消 迁移；秒杀订单先落 待支付，
 *    支付回调成功后再进入 待发货（见 confirmSeckillPayment）；
 * 3. 下单幂等（user_id + idempotency_key 唯一索引），重放返回同一张订单；
 * 4. 预结算与下单共用同一份计价逻辑，避免两处算钱不一致。
 */
@Repository
@Slf4j
public class OrdersRepository {

    public static final String STATUS_PENDING_PAYMENT = "待支付";
    public static final String STATUS_PENDING_SHIP = "待发货";
    public static final String STATUS_SHIPPED = "待收货";
    public static final String STATUS_DONE = "已完成";
    public static final String STATUS_CANCELED = "已取消";

    /** 订单类型：普通订单（旧流程，下单即待发货并计销量） */
    public static final int ORDER_TYPE_NORMAL = 0;
    /** 订单类型：秒杀订单（先落待支付，支付成功后再待发货并计销量） */
    public static final int ORDER_TYPE_SECKILL = 1;

    private static final DateTimeFormatter ORDER_NO_TIME =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");
    private static final int ORDER_NO_MAX_RETRY = 3;
    private static final int IDEMPOTENCY_KEY_MAX_LENGTH = 64;
    /** 秒杀落单后的待支付时长（与审批的支付超时规则一致：落单时间 + 15 分钟） */
    private static final int SECKILL_PAY_TIMEOUT_MINUTES = 15;

    private static final String ORDER_COLUMNS =
            "id, order_no, user_id, status, order_type, seckill_qualification_id, " +
                    "pay_expire_at, paid_at, payment_no, item_amount, ship_fee, discount, pay_amount, " +
                    "address_snapshot, user_coupon_id, stock_deducted, sales_counted, idempotency_key, " +
                    "created_at, ship_time, receive_time";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    @Resource
    private CouponsRepository couponsRepository;
    @Resource
    private AddressRepository addressRepository;
    @Resource
    private OutboxRepository outboxRepository;
    @Resource
    private AfterSaleRepository afterSaleRepository;

    public OrdersRepository(JdbcTemplate jdbc,
                            ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    // 内部定价模型：预结算和下单都走 priceOrder，只维护一份金额算法
    private record ProductRow(long id, String name, String spec, BigDecimal price, int stock) {
    }

    private record OrderLine(long productId, String name, String spec, BigDecimal price, int quantity) {
    }

    private record OrderPricing(List<OrderLine> lines,
                                BigDecimal itemAmount,
                                BigDecimal shipFee,
                                BigDecimal discount,
                                BigDecimal payAmount,
                                Long appliedCouponId,
                                boolean couponApplied,
                                String couponMessage) {
    }

    private record InsertResult(String orderNo, boolean created) {
    }

    /*
    *获取每个用户的全部订单详细
     */
    public List<OrdersEntity> getOrders(Long userId, String status) {
        StringBuilder sql = new StringBuilder("SELECT " + ORDER_COLUMNS + " FROM orders WHERE user_id = ? ");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (status != null && !status.equalsIgnoreCase("all")
                && !status.equals("全部") && !status.isBlank()) {
            sql.append("AND status = ? ");
            args.add(status);
        }
        sql.append("ORDER BY created_at DESC");
        return jdbc.query(sql.toString(), (rs, i) -> mapOrder(rs), args.toArray());
    }

    /*
    *根据订单号获取订单（还不包含items）
     */
    public OrdersEntity getOrderById(String orderNo) {
        String sql = "SELECT " + ORDER_COLUMNS + " FROM orders WHERE order_no = ?";
        List<OrdersEntity> list = jdbc.query(sql, (rs, i) -> mapOrder(rs), orderNo);
        return list.isEmpty() ? null : list.get(0);
    }

    /*
    *获取每个订单的详细
     */
    public Map<Long, List<OrdersItemsEntity>> getOrdersItems(List<Long> orderIds) {
        Map<Long, List<OrdersItemsEntity>> itemMap = new HashMap<>();
        if (!orderIds.isEmpty()) {
            String sql = "SELECT oi.id AS order_item_id, oi.order_id, oi.product_id, oi.product_name, oi.spec, oi.price, oi.quantity, " +
                    "EXISTS (SELECT 1 FROM reviews r " +
                    "        WHERE r.order_id = oi.order_id " +
                    "          AND r.product_id = oi.product_id " +
                    "          AND r.status = 1 " +
                    "          AND COALESCE(TRIM(r.spec),'') = COALESCE(TRIM(oi.spec),'')) AS reviewed " +
                    "FROM order_items oi WHERE oi.order_id IN (" + placeholders(orderIds.size()) + ") ORDER BY oi.id";
            jdbc.query(sql, rs -> {
                OrdersItemsEntity item = new OrdersItemsEntity();
                item.setOrderItemId(rs.getLong("order_item_id"));
                item.setProductId(rs.getLong("product_id"));
                item.setProductName(rs.getString("product_name"));
                item.setSpec(rs.getString("spec"));
                item.setQuantity(rs.getInt("quantity"));
                item.setPrice(rs.getBigDecimal("price"));
                item.setReviewed(rs.getBoolean("reviewed"));
                long orderId = rs.getLong("order_id");
                itemMap.computeIfAbsent(orderId, k -> new ArrayList<>()).add(item);
            }, orderIds.toArray());
        }
        return itemMap;
    }

    /*
    *添加订单
    *
    * 事务内的顺序刻意设计成“先只读定价 → 插订单壳 → 扣库存 → 核销券 → 写明细”：
    * - 插订单壳时如果撞唯一键（同一幂等键并发），此时还没有任何副作用，可以直接返回已有订单；
    * - 扣库存/核销券任何一步失败都会抛异常，整个事务回滚，已插入的订单壳和已扣的库存一起撤销；
    * - 明细使用定价时读到的价格快照，商品改价不会污染历史订单。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public OrdersVO addOrders(OrdersDTO ordersDTO, Long userId, String idempotencyKey) {
        String idemKey = normalizeIdempotencyKey(idempotencyKey);

        // 幂等快路径：同一个键已经下过单，直接返回原单，不再走任何扣减
        if (idemKey != null) {
            String existing = findOrderNoByIdempotencyKey(userId, idemKey, false);
            if (existing != null) {
                log.info("幂等命中，返回已有订单 userId={} orderNo={}", userId, existing);
                return getTrueOrdersVO(existing);
            }
        }

        OrderPricing pricing = priceOrder(ordersDTO, userId);

        // 地址必须属于当前用户，防止用别人的地址 id 下单
        if (ordersDTO.getAddressId() == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "请先选择收货地址");
        }
        AddressEntity addressEntity = addressRepository.getAddressByIdAndUserId(ordersDTO.getAddressId(), userId);
        if (addressEntity == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "收货地址不存在");
        }
        AddressVO addressVO = new AddressVO();
        BeanUtils.copyProperties(addressEntity, addressVO);
        String addressJson = objectMapper.writeValueAsString(addressVO);

        // 订单壳：成功后有 orderNo；幂等冲突时 created=false，直接返回已有订单
        InsertResult insertResult = insertOrder(pricing, userId, idemKey, addressJson);
        String orderNo = insertResult.orderNo();
        if (!insertResult.created()) {
            return getTrueOrdersVO(orderNo);
        }

        // 1) 原子扣库存：库存不足时这条 UPDATE 影响 0 行，抛异常回滚整单
        for (OrderLine line : pricing.lines()) {
            int rows = jdbc.update(
                    "UPDATE products SET stock = stock - ? WHERE id = ? AND stock >= ?",
                    line.quantity(), line.productId(), line.quantity());
            if (rows != 1) {
                throw new BizException(ErrorCode.STOCK_NOT_ENOUGH,
                        "商品「" + line.name() + "」库存不足，请调整数量后重试");
            }
        }

        // 2) 原子核销优惠券：并发下单同一张券时只有一单能成功
        if (pricing.couponApplied()) {
            int rows = couponsRepository.consumeCoupon(userId, pricing.appliedCouponId(), orderNo);
            if (rows != 1) {
                throw new BizException(ErrorCode.COUPON_INVALID, "优惠券已被使用或已过期");
            }
        }

        // 3) 普通订单计入销量：当前普通下单没有支付环节，创建即视为支付成功，
        //    按商品件数累加 products.sales；取消订单时按同一口径回退。
        //    秒杀订单走独立落单路径：创建时 sales_counted=0，支付回调成功后才在这里的
        //    increaseSales 口径上计销量（confirmSeckillPayment），由 sales_counted 防止重复。
        increaseSales(pricing.lines());

        // 4) 写订单明细（价格、名称、规格都是下单那一刻的快照）
        Long orderId = jdbc.queryForObject("SELECT id FROM orders WHERE order_no = ?", Long.class, orderNo);
        List<Object[]> itemArgs = pricing.lines().stream()
                .map(line -> new Object[]{
                        orderId, line.productId(), line.name(), line.spec(), line.price(), line.quantity()
                })
                .toList();
        jdbc.batchUpdate(
                "INSERT INTO order_items (order_id, product_id, product_name, spec, price, quantity) " +
                        "VALUES (?, ?, ?, ?, ?, ?)",
                itemArgs);

        // 5) 写 Outbox 事件：清购物车、通知、索引、AI 上下文预热全部由消费者异步处理。
        //    这里只记录“下单那一刻命中的 cart_item.id”，消费者精确删除，避免误删用户新加的商品。
        List<Long> cartItemIds = "cart".equals(ordersDTO.getSource())
                ? loadCartItemIds(userId, pricing.lines())
                : List.of();
        appendOrderEvent(OutboxEventTypes.ORDER_CREATED, orderNo, userId, pricing.lines(), cartItemIds);

        return getTrueOrdersVO(orderNo);
    }

    /**
     * 秒杀落单：只创建“待支付”秒杀单，不扣 products.stock、不计销量、不写普通 order.created 事件。
     *
     * 与普通下单的边界：
     * - 普通 addOrders 是“下单即待发货、扣商品库存、计销量、清购物车/通知”的完整交易链路；
     * - 秒杀落单前，商品库存已在创建活动时划出，资格受理时已在活动池预扣；
     *   因此这里 stock_deducted=0、sales_counted=0，订单状态为待支付，
     *   支付成功由 confirmSeckillPayment 完成“待支付→待发货”和计销量。
     *
     * 幂等：
     * - idempotency_key = qualificationId，复用 uk_orders_idempotency(user_id,idempotency_key)；
     * - seckill_qualification_id 唯一索引保证一张资格最多一张订单；
     * - 订单号冲突换号重试；撞资格唯一键时用锁定读返回已有订单（created=false）。
     */
    @Transactional
    public SeckillOrderCreation createSeckillPendingOrder(String qualificationId,
                                                          Long userId,
                                                          Long productId,
                                                          String productName,
                                                          String spec,
                                                          BigDecimal seckillPrice,
                                                          String addressJson) {
        String safeSpec = (spec == null || spec.isBlank()) ? "默认" : spec;
        String sql = "INSERT INTO orders (order_no, user_id, status, order_type, seckill_qualification_id, " +
                "pay_expire_at, item_amount, ship_fee, discount, pay_amount, address_snapshot, " +
                "user_coupon_id, stock_deducted, sales_counted, idempotency_key, created_at) " +
                "VALUES (?, ?, ?, " + ORDER_TYPE_SECKILL + ", ?, " +
                "DATE_ADD(NOW(), INTERVAL " + SECKILL_PAY_TIMEOUT_MINUTES + " MINUTE), " +
                "?, 0, 0, ?, ?, NULL, 0, 0, ?, NOW())";

        for (int attempt = 1; attempt <= ORDER_NO_MAX_RETRY; attempt++) {
            String orderNo = newOrderNo();
            try {
                jdbc.update(sql,
                        orderNo, userId, STATUS_PENDING_PAYMENT, qualificationId,
                        seckillPrice, seckillPrice, addressJson, qualificationId);
                Long orderId = jdbc.queryForObject(
                        "SELECT id FROM orders WHERE order_no = ?", Long.class, orderNo);
                jdbc.update(
                        "INSERT INTO order_items (order_id, product_id, product_name, spec, price, quantity) " +
                                "VALUES (?, ?, ?, ?, ?, 1)",
                        orderId, productId, productName, safeSpec, seckillPrice);
                return new SeckillOrderCreation(orderNo, true);
            } catch (DuplicateKeyException e) {
                // 锁定读确保看到并发事务刚提交的订单（REPEATABLE READ 快照读看不到）
                String existing = findOrderNoBySeckillQualificationId(qualificationId, true);
                if (existing != null) {
                    return new SeckillOrderCreation(existing, false);
                }
                log.warn("秒杀订单号冲突，重新生成 attempt={} qualificationId={}",
                        attempt, qualificationId);
            }
        }
        throw new BizException(ErrorCode.COMMON_ERROR, "秒杀订单创建冲突，请稍后重试");
    }

    /** 按资格 id 查已落订单号（幂等快路径） */
    public String findOrderNoBySeckillQualificationId(String qualificationId) {
        return findOrderNoBySeckillQualificationId(qualificationId, false);
    }

    private String findOrderNoBySeckillQualificationId(String qualificationId, boolean forUpdate) {
        String sql = "SELECT order_no FROM orders WHERE seckill_qualification_id = ?"
                + (forUpdate ? " FOR UPDATE" : "");
        List<String> list = jdbc.query(sql, (rs, i) -> rs.getString(1), qualificationId);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 秒杀落单结果：orderNo + 是否本次新建（false 表示命中已有订单，属幂等重放） */
    public record SeckillOrderCreation(String orderNo, boolean created) {
    }

    /*
     *插入订单壳。订单号冲突时换一个号重试；幂等键冲突时把已有订单号读出来（锁定读，避免 RR 快照看不到刚提交的单）。
     */
    private InsertResult insertOrder(OrderPricing pricing, Long userId, String idemKey, String addressJson) {
        String sql = "INSERT INTO orders (order_no, user_id, status, item_amount, ship_fee, discount, " +
                "pay_amount, address_snapshot, user_coupon_id, stock_deducted, sales_counted, idempotency_key) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 1, ?)";

        for (int attempt = 1; attempt <= ORDER_NO_MAX_RETRY; attempt++) {
            String orderNo = newOrderNo();
            try {
                jdbc.update(sql,
                        orderNo, userId, STATUS_PENDING_SHIP,
                        pricing.itemAmount(), pricing.shipFee(), pricing.discount(), pricing.payAmount(),
                        addressJson, pricing.appliedCouponId(), idemKey);
                return new InsertResult(orderNo, true);
            } catch (DuplicateKeyException e) {
                if (idemKey != null) {
                    String existing = findOrderNoByIdempotencyKey(userId, idemKey, true);
                    if (existing != null) {
                        log.info("幂等键并发命中 userId={} orderNo={}", userId, existing);
                        return new InsertResult(existing, false);
                    }
                }
                log.warn("订单号冲突，重新生成 attempt={} orderNo={}", attempt, orderNo);
            }
        }
        throw new BizException(ErrorCode.COMMON_ERROR, "订单提交冲突，请稍后重试");
    }

    /*
     *读取已有幂等订单号。forUpdate=true 用锁定读，确保能看到并发事务刚提交的行。
     */
    private String findOrderNoByIdempotencyKey(Long userId, String idemKey, boolean forUpdate) {
        String sql = "SELECT order_no FROM orders WHERE user_id = ? AND idempotency_key = ?"
                + (forUpdate ? " FOR UPDATE" : "");
        List<String> list = jdbc.query(sql, (rs, i) -> rs.getString("order_no"), userId, idemKey);
        return list.isEmpty() ? null : list.get(0);
    }

    private String normalizeIdempotencyKey(String raw) {
        if (raw == null) {
            return null;
        }
        String key = raw.trim();
        if (key.isEmpty()) {
            return null;
        }
        return key.length() <= IDEMPOTENCY_KEY_MAX_LENGTH
                ? key
                : key.substring(0, IDEMPOTENCY_KEY_MAX_LENGTH);
    }

    private String newOrderNo() {
        // SG + 毫秒时间 + 3 位随机，22 位；唯一索引 uk_order_no 兜底，冲突由 insertOrder 重试
        return "SG" + LocalDateTime.now().format(ORDER_NO_TIME)
                + String.format("%03d", ThreadLocalRandom.current().nextInt(1000));
    }

    /*
     *预结算：只算金额，不落库、不核销优惠券
     */
    @Transactional(readOnly = true)
    public OrderPreviewVO previewOrders(OrdersDTO ordersDTO, Long userId) {
        OrderPricing pricing = priceOrder(ordersDTO, userId);
        OrderPreviewVO vo = new OrderPreviewVO();
        vo.setItemAmount(pricing.itemAmount());
        vo.setShipFee(pricing.shipFee());
        vo.setDiscount(pricing.discount());
        vo.setPayAmount(pricing.payAmount());
        vo.setUserCouponId(pricing.couponApplied() ? pricing.appliedCouponId() : null);
        vo.setCouponMessage(pricing.couponMessage());
        return vo;
    }

    /*
     *统一计价：读商品价格 → 校验优惠券 → 算商品总额/优惠/应付。
     *下单和预结算共用，避免“两处一起改”的漂移。
     */
    private OrderPricing priceOrder(OrdersDTO ordersDTO, Long userId) {
        List<OrdersItemsDTO> rawItems = ordersDTO.getItems();
        if (rawItems == null || rawItems.isEmpty()) {
            throw new BizException(ErrorCode.ORDER_ITEMS_EMPTY);
        }

        Map<Long, ProductRow> products = loadProducts(rawItems);
        List<OrderLine> lines = new ArrayList<>(rawItems.size());
        BigDecimal itemAmount = BigDecimal.ZERO;

        for (OrdersItemsDTO item : rawItems) {
            if (item.getProductId() == null || item.getQuantity() == null || item.getQuantity() <= 0) {
                throw new BizException(ErrorCode.COMMON_ERROR, "商品数量不合法");
            }
            ProductRow product = products.get(item.getProductId());
            if (product == null) {
                throw new BizException(ErrorCode.COMMON_ERROR, "商品不存在或已下架");
            }
            String spec = (item.getSpec() == null || item.getSpec().isBlank())
                    ? product.spec() : item.getSpec();
            lines.add(new OrderLine(product.id(), product.name(), spec, product.price(), item.getQuantity()));
            itemAmount = itemAmount.add(
                    product.price().multiply(BigDecimal.valueOf(item.getQuantity()))
                            .setScale(2, RoundingMode.HALF_DOWN));
        }

        // 运费暂时为 0，后续按收货地址和活动规则计算
        BigDecimal shipFee = BigDecimal.ZERO;
        BigDecimal discount = BigDecimal.ZERO;
        Long appliedCouponId = null;
        boolean couponApplied = false;
        String couponMessage = null;

        if (ordersDTO.getCouponId() != null) {
            UserCouponsVO coupon = couponsRepository.queryUserCouponById(userId, ordersDTO.getCouponId());
            if (coupon == null || Boolean.TRUE.equals(coupon.getUsed())) {
                throw new BizException(ErrorCode.COUPON_INVALID, "优惠券已过期或已被使用");
            }
            BigDecimal minAmount = coupon.getMinAmount() == null ? BigDecimal.ZERO : coupon.getMinAmount();
            BigDecimal offAmount = coupon.getOffAmount() == null ? BigDecimal.ZERO : coupon.getOffAmount();
            if (itemAmount.compareTo(minAmount) >= 0) {
                discount = offAmount;
                appliedCouponId = ordersDTO.getCouponId();
                couponApplied = true;
            } else {
                // 没到门槛不算报错，只告诉前端为什么没优惠；这张券也不会被核销
                couponMessage = "满" + minAmount.stripTrailingZeros().toPlainString() + "元可用";
            }
        }

        BigDecimal payAmount = itemAmount.add(shipFee).subtract(discount);
        if (payAmount.signum() < 0) {
            payAmount = BigDecimal.ZERO;
        }

        return new OrderPricing(lines, itemAmount, shipFee, discount, payAmount,
                appliedCouponId, couponApplied, couponMessage);
    }

    private Map<Long, ProductRow> loadProducts(List<OrdersItemsDTO> items) {
        List<Long> ids = items.stream()
                .map(OrdersItemsDTO::getProductId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, ProductRow> products = new HashMap<>();
        jdbc.query(
                "SELECT id, name, spec, price, stock FROM products WHERE id IN (" + placeholders(ids.size()) + ")",
                rs -> {
                    products.put(rs.getLong("id"), new ProductRow(
                            rs.getLong("id"), rs.getString("name"), rs.getString("spec"),
                            rs.getBigDecimal("price"), rs.getInt("stock")));
                },
                ids.toArray());
        return products;
    }

    /*
    *根据订单号获取可以返回前端的订单（包含items）
     */
    public OrdersVO getTrueOrdersVO(String orderNo) {
        OrdersEntity ordersEntity = getOrderById(orderNo);
        if (ordersEntity == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND);
        }
        OrdersVO vo = new OrdersVO();
        BeanUtils.copyProperties(ordersEntity, vo);

        Map<Long, List<OrdersItemsEntity>> ordersItems
                = getOrdersItems(Collections.singletonList(ordersEntity.getId()));
        List<OrderItemsVO> items = new ArrayList<>();
        for (OrdersItemsEntity item : ordersItems.getOrDefault(ordersEntity.getId(), List.of())) {
            OrderItemsVO iv = new OrderItemsVO();
            BeanUtils.copyProperties(item, iv);
            items.add(iv);
        }
        vo.setItems(items);
        fillAfterSaleSummaries(List.of(vo));
        return vo;
    }

    /**
     * 批量补齐订单售后摘要：履约状态 status 不变，售后状态单独给出，供订单列表/详情及 Agent 展示。
     * 无有效售后单时 afterSaleActive=false，其余售后字段保持 null。
     */
    public void fillAfterSaleSummaries(List<OrdersVO> orders) {
        if (orders == null || orders.isEmpty()) {
            return;
        }
        List<String> orderNos = orders.stream()
                .map(OrdersVO::getOrderNo)
                .filter(no -> no != null && !no.isBlank())
                .distinct()
                .toList();
        Map<String, AfterSaleTicketEntity> summary = afterSaleRepository.findLatestRelevantByOrderNos(orderNos);
        for (OrdersVO vo : orders) {
            AfterSaleTicketEntity ticket = summary.get(vo.getOrderNo());
            if (ticket == null) {
                vo.setAfterSaleActive(false);
                continue;
            }
            AfterSaleStatus status = AfterSaleStatus.parse(ticket.getStatus());
            vo.setAfterSaleStatus(status != null ? status.name() : ticket.getStatus());
            vo.setAfterSaleStatusText(status != null ? status.displayText(ticket.getAfterSaleType()) : null);
            vo.setAfterSaleType(ticket.getAfterSaleType());
            vo.setAfterSaleTicketNo(ticket.getTicketNo());
            vo.setAfterSaleActive(status != null && status.isActive());
        }
    }

    /*
     *取消订单（仅 待发货 可取消）：
     * 1. 回补库存（只回补新逻辑扣过库存的单，历史单 stock_deducted=0 跳过）；
     * 2. 回退销量（只回退计入过销量的单，历史单 sales_counted=0 跳过）；
     * 3. 退回未过期优惠券；
     * 4. 不再删除 order_items —— 取消是业务状态，不是数据删除，明细必须保留用于对账。
     */
    @Transactional
    public OrdersVO cancelOrders(String orderNo, Long userId) {
        OrdersEntity order = lockOrderForTransition(orderNo, userId, STATUS_PENDING_SHIP, "取消");
        // 秒杀单的库存来自活动池，不走普通取消的 products.stock 回补与销量回退；
        // 后续由秒杀取消/超时/结束任务按活动状态统一释放，这里先挡住普通取消入口。
        if (Integer.valueOf(ORDER_TYPE_SECKILL).equals(order.getOrderType())) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID,
                    "秒杀订单不支持普通取消，请等待秒杀订单关闭流程处理");
        }
        if (hasActiveAfterSale(orderNo)) {
            throw new BizException(ErrorCode.AFTER_SALE_IN_PROGRESS);
        }

        List<OrderLine> lines = loadOrderLines(order.getId());
        releaseStock(order, lines);
        decreaseSales(order, lines);
        if (order.getUserCouponId() != null) {
            int couponRows = couponsRepository.releaseCoupon(orderNo);
            log.info("取消订单退回优惠券 orderNo={} rows={}", orderNo, couponRows);
        }

        updateOrderStatus(order, STATUS_PENDING_SHIP, STATUS_CANCELED, null);

        // 取消事件同样走 Outbox：通知、索引、AI 上下文由消费者异步更新
        appendOrderEvent(OutboxEventTypes.ORDER_CANCELED, orderNo, order.getUserId(), lines, List.of());
        return getTrueOrdersVO(orderNo);
    }

    /*
     *秒杀订单支付回调入账。
     *
     * 迁移只有一条：待支付 → 待发货（复用现有“待发货及之后”的履约/退货状态机）。
     * 关键约束：
     * 1. 先 FOR UPDATE 锁单，与将来的超时关单/活动结束关单串行化，谁先提交谁生效；
     * 2. 只有 status=待支付 且 sales_counted=0 才允许更新，同时写 paid_at/payment_no/sales_counted=1；
     * 3. 销量用现有 increaseSales 口径（products.sales += 件数），与状态更新同事务；
     * 4. 已支付订单重复回调按支付流水号幂等；不同流水号拒绝重复入账；
     * 5. 订单已是已取消（关单先赢）时返回 LATE_PAYMENT_REFUND：拒绝入账，由支付侧按失败交易退款；
     * 6. 普通订单本来就是下单即待发货并计销量，不接受该回调。
     */
    @Transactional
    public SeckillPaymentCallbackVO confirmSeckillPayment(String orderNo,
                                                          String paymentNo,
                                                          LocalDateTime paidAt,
                                                          String result) {
        OrdersEntity order = lockOrder(orderNo, null);
        if (order == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (!Integer.valueOf(ORDER_TYPE_SECKILL).equals(order.getOrderType())) {
            throw new BizException(ErrorCode.COMMON_ERROR, "非秒杀订单不支持该支付回调");
        }

        // 已入账：同一流水号重复回调幂等返回；不同流水号说明支付冲突，拒绝二次入账
        if (order.getPaidAt() != null || order.getPaymentNo() != null) {
            if (order.getPaymentNo() != null && !order.getPaymentNo().equals(paymentNo)) {
                throw new BizException(ErrorCode.COMMON_ERROR, "订单已由其他支付流水支付，拒绝重复入账");
            }
            return paymentCallbackVO(order, paymentNo,
                    SeckillPaymentCallbackVO.OUTCOME_ALREADY_PAID, true,
                    "订单已支付，重复回调按幂等处理");
        }

        // 支付失败回调：只确认收到，不改订单；订单继续待支付，由用户重付或超时关单
        if (!"SUCCESS".equals(result)) {
            return paymentCallbackVO(order, paymentNo,
                    SeckillPaymentCallbackVO.OUTCOME_PAYMENT_FAILED, true,
                    "支付失败回调已确认，订单保持待支付");
        }

        // 关单先赢：迟到支付一律拒绝入账
        if (STATUS_CANCELED.equals(order.getStatus())) {
            log.warn("秒杀订单已关闭，收到迟到支付成功回调，拒绝入账并按失败交易退款 orderNo={} paymentNo={}",
                    orderNo, paymentNo);
            return paymentCallbackVO(order, paymentNo,
                    SeckillPaymentCallbackVO.OUTCOME_LATE_PAYMENT_REFUND, false,
                    "订单已关闭，拒绝入账，请按失败交易退款");
        }

        if (!STATUS_PENDING_PAYMENT.equals(order.getStatus())) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID,
                    "当前状态为「" + order.getStatus() + "」，不能确认支付");
        }

        Integer used = jdbc.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE payment_no = ? AND order_no <> ?",
                Integer.class, paymentNo, orderNo);
        if (used != null && used > 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "支付流水号已被其他订单使用");
        }

        LocalDateTime paidTime = paidAt == null ? LocalDateTime.now() : paidAt;
        try {
            int rows = jdbc.update(
                    "UPDATE orders SET status = ?, paid_at = ?, payment_no = ?, sales_counted = 1 " +
                            "WHERE id = ? AND status = ? AND sales_counted = 0",
                    STATUS_PENDING_SHIP, paidTime, paymentNo, order.getId(), STATUS_PENDING_PAYMENT);
            if (rows != 1) {
                throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "订单状态已变化，请刷新后重试");
            }
        } catch (DuplicateKeyException e) {
            throw new BizException(ErrorCode.COMMON_ERROR, "支付流水号已被其他订单使用");
        }

        // 与订单状态 CAS 同事务：商品已删除/下架会抛业务异常并回滚整个入账。
        increaseSales(loadOrderLines(order.getId()));

        order.setStatus(STATUS_PENDING_SHIP);
        order.setPaidAt(paidTime);
        order.setPaymentNo(paymentNo);
        order.setSalesCounted(true);
        // 秒杀订单支付成功事件：通知/搜索/Agent 上下文走现有 Outbox 异步链路
        appendOrderEvent(OutboxEventTypes.ORDER_PAID, orderNo, order.getUserId(),
                loadOrderLines(order.getId()), List.of());
        log.info("秒杀订单支付成功，已转入待发货并计入销量 orderNo={} paymentNo={}", orderNo, paymentNo);
        return paymentCallbackVO(order, paymentNo,
                SeckillPaymentCallbackVO.OUTCOME_PAID, true,
                "支付成功，订单已转入待发货");
    }

    private SeckillPaymentCallbackVO paymentCallbackVO(OrdersEntity order,
                                                        String paymentNo,
                                                        String outcome,
                                                        boolean accepted,
                                                        String message) {
        SeckillPaymentCallbackVO vo = new SeckillPaymentCallbackVO();
        vo.setOrderNo(order.getOrderNo());
        vo.setPaymentNo(paymentNo);
        vo.setOrderStatus(order.getStatus());
        vo.setOutcome(outcome);
        vo.setAccepted(accepted);
        vo.setMessage(message);
        return vo;
    }

    /*
     *模拟发货（仅 待发货 可发货）：正式环境应放在内部/管理端接口并加角色校验
     */
    @Transactional
    public OrdersVO shipOrders(String orderNo) {
        OrdersEntity order = lockOrderForTransition(orderNo, null, STATUS_PENDING_SHIP, "发货");
        if (hasActiveAfterSale(orderNo)) {
            throw new BizException(ErrorCode.AFTER_SALE_IN_PROGRESS, "订单存在进行中的售后，暂不能发货");
        }
        updateOrderStatus(order, STATUS_PENDING_SHIP, STATUS_SHIPPED, "ship_time");
        return getTrueOrdersVO(orderNo);
    }

    /*
     *确认收货（仅 待收货 → 已完成）
     */
    @Transactional
    public OrdersVO receiveOrders(String orderNo, Long userId) {
        OrdersEntity order = lockOrderForTransition(orderNo, userId, STATUS_SHIPPED, "确认收货");
        if (hasActiveAfterSale(orderNo)) {
            throw new BizException(ErrorCode.AFTER_SALE_IN_PROGRESS, "订单存在进行中的售后，暂不能确认收货");
        }
        updateOrderStatus(order, STATUS_SHIPPED, STATUS_DONE, "receive_time");
        return getTrueOrdersVO(orderNo);
    }

    /*
     *状态迁移前校验：锁单 + 归属 + 当前状态，任何一步不满足都按业务异常返回
     */
    /**
     * 待发货/待收货订单的“仅退款”审批通过后，按取消订单的同一套领域副作用收尾：
     * 回补库存、回退销量、退回未过期优惠券、订单置为已取消、发 ORDER_CANCELED 事件。
     * 不做售后单状态更新（由 AfterSaleService 在同一事务内完成），这里只负责订单域事实。
     */
    @Transactional
    public OrdersVO completeUnreceivedAfterSaleRefund(String orderNo, Long userId) {
        OrdersEntity order = lockOrder(orderNo, userId);
        if (order == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权查看");
        }
        String currentStatus = order.getStatus();
        if (!STATUS_PENDING_SHIP.equals(currentStatus) && !STATUS_SHIPPED.equals(currentStatus)) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID,
                    "当前状态为「" + currentStatus + "」，不能完成售后退款");
        }
        if (Integer.valueOf(ORDER_TYPE_SECKILL).equals(order.getOrderType())) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "秒杀订单暂不支持普通售后");
        }
        List<OrderLine> lines = loadOrderLines(order.getId());
        releaseStock(order, lines);
        decreaseSales(order, lines);
        if (order.getUserCouponId() != null) {
            int couponRows = couponsRepository.releaseCoupon(orderNo);
            log.info("售后退款退回优惠券 orderNo={} rows={}", orderNo, couponRows);
        }
        updateOrderStatus(order, currentStatus, STATUS_CANCELED, null);
        appendOrderEvent(OutboxEventTypes.ORDER_CANCELED, orderNo, order.getUserId(), lines, List.of());
        return getTrueOrdersVO(orderNo);
    }

    /**
     * 订单是否存在未关闭的售后单；必须在锁定订单行之后调用，保证与售后单创建串行。
     */
    public boolean hasActiveAfterSale(String orderNo) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM after_sale_tickets WHERE order_no = ? " +
                        "AND status IN ('PENDING_REVIEW','APPROVED','RETURNING')",
                Integer.class, orderNo);
        return count != null && count > 0;
    }

    private OrdersEntity lockOrderForTransition(String orderNo, Long userId, String expectedStatus, String action) {
        OrdersEntity order = lockOrder(orderNo, userId);
        if (order == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (!expectedStatus.equals(order.getStatus())) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID,
                    "当前状态为「" + order.getStatus() + "」，不能" + action);
        }
        return order;
    }

    /*
     *带旧状态条件更新订单，影响 0 行说明状态已被并发请求改掉
     *timeColumn 为空表示只改状态，如取消；发货/收货额外写对应时间列
     */
    private void updateOrderStatus(OrdersEntity order, String expectedStatus, String nextStatus, String timeColumn) {
        String sql = timeColumn == null
                ? "UPDATE orders SET status = ? WHERE id = ? AND status = ?"
                : "UPDATE orders SET status = ?, " + timeColumn + " = NOW() WHERE id = ? AND status = ?";
        int rows = jdbc.update(sql, nextStatus, order.getId(), expectedStatus);
        if (rows != 1) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "订单状态已变化，请刷新后重试");
        }
    }

    /*
     *按订单号取订单详情，同时校验归属
     *不是本人的订单和查不到一样处理，不暴露订单是否存在
     */
    public OrdersVO getOrderDetail(String orderNo, Long userId) {
        String sql = "SELECT COUNT(*) FROM orders WHERE order_no = ? AND user_id = ?";
        Integer exist = jdbc.queryForObject(sql, Integer.class, orderNo, userId);
        if (exist == null || exist == 0) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权查看");
        }
        return getTrueOrdersVO(orderNo);
    }

    /*
     *锁定订单行：所有状态迁移先 FOR UPDATE，避免两个请求同时看到旧状态。
     */
    public OrdersEntity lockOrder(String orderNo, Long userId) {
        StringBuilder sql = new StringBuilder("SELECT " + ORDER_COLUMNS + " FROM orders WHERE order_no = ? ");
        List<Object> args = new ArrayList<>();
        args.add(orderNo);
        if (userId != null) {
            sql.append("AND user_id = ? ");
            args.add(userId);
        }
        sql.append("FOR UPDATE");
        List<OrdersEntity> list = jdbc.query(sql.toString(), (rs, i) -> mapOrder(rs), args.toArray());
        return list.isEmpty() ? null : list.get(0);
    }

    /*
     *取消订单时回补库存。历史订单（stock_deducted=0）不能回补，
     *否则会把从未扣过的库存凭空加上去。
     */
    private void releaseStock(OrdersEntity order, List<OrderLine> lines) {
        if (!Boolean.TRUE.equals(order.getStockDeducted())) {
            log.info("历史订单未扣过库存，跳过回补 orderNo={}", order.getOrderNo());
            return;
        }
        for (OrderLine line : lines) {
            int rows = jdbc.update("UPDATE products SET stock = stock + ? WHERE id = ?",
                    line.quantity(), line.productId());
            if (rows != 1) {
                log.warn("取消订单回补库存失败，商品可能已删除 orderNo={} productId={}",
                        order.getOrderNo(), line.productId());
            }
        }
    }

    /*
     *按订单号载入明细行（只取回补/回退需要的商品与数量）。
     */
    private List<OrderLine> loadOrderLines(Long orderId) {
        return jdbc.query(
                "SELECT product_id, product_name, quantity FROM order_items WHERE order_id = ?",
                (rs, i) -> new OrderLine(rs.getLong("product_id"), rs.getString("product_name"),
                        null, null, rs.getInt("quantity")),
                orderId);
    }

    /*
     *下单时命中的购物车行 id。异步清购物车必须按 id 精确删除，
     *不能按 user+product+spec 盲删，否则会误删用户在清理前重新加回的商品。
     */
    private List<Long> loadCartItemIds(Long userId, List<OrderLine> lines) {
        List<Long> ids = new ArrayList<>();
        for (OrderLine line : lines) {
            ids.addAll(jdbc.query(
                    "SELECT id FROM cart_items WHERE user_id = ? AND product_id = ? AND spec = ?",
                    (rs, i) -> rs.getLong(1),
                    userId, line.productId(), line.spec()));
        }
        return ids;
    }

    /*
     *秒杀订单生命周期事件统一入口：在业务事务内调用，事件与订单/资格/库存同提交/回滚。
     *created：落待支付单；paid：支付成功；canceled：待支付关单；refunded：售后退款完成。
     */
    public void appendSeckillOrderEvent(String eventType, String orderNo) {
        OrdersEntity order = getOrderById(orderNo);
        if (order == null) {
            log.warn("秒杀订单事件写入跳过：订单不存在 orderNo={} eventType={}", orderNo, eventType);
            return;
        }
        appendOrderEvent(eventType, orderNo, order.getUserId(),
                loadOrderLines(order.getId()), List.of());
    }

    /*
     *写 Outbox 事件（与订单/库存/券同一事务）。
     *事件体是消费者契约：只放它们需要的字段，后续扩展只加字段不删字段。
     */
    private void appendOrderEvent(String eventType,
                                  String orderNo,
                                  Long userId,
                                  List<OrderLine> lines,
                                  List<Long> cartItemIds) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderNo", orderNo);
        payload.put("userId", userId);
        // 只增字段：让通知消费者能区分秒杀待支付/普通已提交订单
        OrdersEntity current = getOrderById(orderNo);
        if (current != null) {
            payload.put("orderType", current.getOrderType());
            payload.put("status", current.getStatus());
            if (current.getPaymentNo() != null) {
                payload.put("paymentNo", current.getPaymentNo());
                payload.put("paidAt", current.getPaidAt() == null ? null : current.getPaidAt().toString());
                payload.put("payAmount", current.getPayAmount());
            }
        }

        List<Map<String, Object>> items = new ArrayList<>(lines.size());
        for (OrderLine line : lines) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("productId", line.productId());
            item.put("productName", line.name());
            item.put("quantity", line.quantity());
            items.add(item);
        }
        payload.put("items", items);
        if (cartItemIds != null && !cartItemIds.isEmpty()) {
            payload.put("cartItemIds", cartItemIds);
        }
        payload.put("occurredAt", LocalDateTime.now().toString());

        outboxRepository.append(
                UUID.randomUUID().toString(),
                OutboxEventTypes.AGGREGATE_ORDER,
                orderNo,
                eventType,
                objectMapper.writeValueAsString(payload),
                MDC.get("traceId"));
    }

    /*
     *计入销量：按商品件数累加 products.sales。
     *普通订单在下单事务里调用；秒杀订单在支付成功回调里调用（confirmSeckillPayment），
     *两者都靠 orders.sales_counted 防止同一订单重复计入。
     */
    private void increaseSales(List<OrderLine> lines) {
        List<Object[]> args = lines.stream()
                .map(line -> new Object[]{line.quantity(), line.productId()})
                .toList();
        int[] counts = jdbc.batchUpdate("UPDATE products SET sales = sales + ? WHERE id = ?", args);
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] == 0) {
                throw new BizException(ErrorCode.COMMON_ERROR,
                        "商品「" + lines.get(i).name() + "」已下架，请刷新后重试");
            }
        }
    }

    /*
     *取消订单回退销量：只回退 sales_counted=1 的单，历史单不回退。
     *用 sales >= ? 防止计数器被减成负数；减不动只告警，不阻塞用户取消。
     */
    private void decreaseSales(OrdersEntity order, List<OrderLine> lines) {
        if (!Boolean.TRUE.equals(order.getSalesCounted())) {
            log.info("历史订单未计入销量，跳过回退 orderNo={}", order.getOrderNo());
            return;
        }
        for (OrderLine line : lines) {
            int rows = jdbc.update(
                    "UPDATE products SET sales = sales - ? WHERE id = ? AND sales >= ?",
                    line.quantity(), line.productId(), line.quantity());
            if (rows != 1) {
                log.warn("销量回退失败（计数器与订单不一致）orderNo={} productId={} qty={}",
                        order.getOrderNo(), line.productId(), line.quantity());
            }
        }
    }

    /*
     *IN 查询占位符：订单明细和商品批量查询共用
     */
    private static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    private OrdersEntity mapOrder(ResultSet rs) throws SQLException {
        OrdersEntity e = new OrdersEntity();
        e.setId(rs.getLong("id"));
        e.setOrderNo(rs.getString("order_no"));
        e.setUserId(rs.getLong("user_id"));
        e.setStatus(rs.getString("status"));
        e.setOrderType(rs.getInt("order_type"));
        e.setSeckillQualificationId(rs.getString("seckill_qualification_id"));
        e.setPayExpireAt(toLocalDateTime(rs.getTimestamp("pay_expire_at")));
        e.setPaidAt(toLocalDateTime(rs.getTimestamp("paid_at")));
        e.setPaymentNo(rs.getString("payment_no"));
        e.setItemAmount(rs.getBigDecimal("item_amount"));
        e.setShipFee(rs.getBigDecimal("ship_fee"));
        e.setDiscount(rs.getBigDecimal("discount"));
        e.setPayAmount(rs.getBigDecimal("pay_amount"));

        String json = rs.getString("address_snapshot");
        e.setAddressSnapshot(json == null ? null : objectMapper.readValue(json, AddressVO.class));

        long userCouponId = rs.getLong("user_coupon_id");
        e.setUserCouponId(rs.wasNull() ? null : userCouponId);
        e.setStockDeducted(rs.getBoolean("stock_deducted"));
        e.setSalesCounted(rs.getBoolean("sales_counted"));
        e.setIdempotencyKey(rs.getString("idempotency_key"));

        e.setCreatedAt(toLocalDateTime(rs.getTimestamp("created_at")));
        e.setShipTime(toLocalDateTime(rs.getTimestamp("ship_time")));
        e.setReceiveTime(toLocalDateTime(rs.getTimestamp("receive_time")));
        return e;
    }

    private LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
