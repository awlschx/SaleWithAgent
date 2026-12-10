package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.OrdersDTO;
import com.chx.saleswithagent.DTO.OrdersItemsDTO;
import com.chx.saleswithagent.Entity.AddressEntity;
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
 * 2. 订单状态只能按 待发货 → 待收货 → 已完成 / 已取消 迁移；
 * 3. 下单幂等（user_id + idempotency_key 唯一索引），重放返回同一张订单；
 * 4. 预结算与下单共用同一份计价逻辑，避免两处算钱不一致。
 */
@Repository
@Slf4j
public class OrdersRepository {

    private static final String STATUS_PENDING_SHIP = "待发货";
    private static final String STATUS_SHIPPED = "待收货";
    private static final String STATUS_DONE = "已完成";
    private static final String STATUS_CANCELED = "已取消";

    private static final DateTimeFormatter ORDER_NO_TIME =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");
    private static final int ORDER_NO_MAX_RETRY = 3;
    private static final int IDEMPOTENCY_KEY_MAX_LENGTH = 64;

    private static final String ORDER_COLUMNS =
            "id, order_no, user_id, status, item_amount, ship_fee, discount, pay_amount, " +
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
            String placeholders = String.join(",", Collections.nCopies(orderIds.size(), "?"));
            String sql = "SELECT oi.order_id, oi.product_id, oi.product_name, oi.spec, oi.price, oi.quantity, " +
                    "EXISTS (SELECT 1 FROM reviews r " +
                    "        WHERE r.order_id = oi.order_id " +
                    "          AND r.product_id = oi.product_id " +
                    "          AND r.status = 1 " +
                    "          AND COALESCE(TRIM(r.spec),'') = COALESCE(TRIM(oi.spec),'')) AS reviewed " +
                    "FROM order_items oi WHERE oi.order_id IN (" + placeholders + ") ORDER BY oi.id";
            jdbc.query(sql, rs -> {
                OrdersItemsEntity item = new OrdersItemsEntity();
                item.setProductId(rs.getLong("product_id"));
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

        // 3) 计入销量：当前系统没有支付环节，订单创建即视为支付成功，
        //    按商品件数累加 products.sales；取消订单时按同一口径回退。
        //    接入支付后，这一步应移到 payment.succeeded 的消费者里，由 sales_counted 防止重复。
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
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        Map<Long, ProductRow> products = new HashMap<>();
        jdbc.query(
                "SELECT id, name, spec, price, stock FROM products WHERE id IN (" + placeholders + ")",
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
        return vo;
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
        OrdersEntity order = lockOrder(orderNo, userId);
        if (order == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (!STATUS_PENDING_SHIP.equals(order.getStatus())) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID,
                    "当前状态为「" + order.getStatus() + "」，不能取消");
        }

        List<OrderLine> lines = loadOrderLines(order.getId());
        releaseStock(order, lines);
        decreaseSales(order, lines);
        if (order.getUserCouponId() != null) {
            int couponRows = couponsRepository.releaseCoupon(orderNo);
            log.info("取消订单退回优惠券 orderNo={} rows={}", orderNo, couponRows);
        }

        int rows = jdbc.update(
                "UPDATE orders SET status = ? WHERE id = ? AND status = ?",
                STATUS_CANCELED, order.getId(), STATUS_PENDING_SHIP);
        if (rows != 1) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "订单状态已变化，请刷新后重试");
        }

        // 取消事件同样走 Outbox：通知、索引、AI 上下文由消费者异步更新
        appendOrderEvent(OutboxEventTypes.ORDER_CANCELED, orderNo, order.getUserId(), lines, List.of());
        return getTrueOrdersVO(orderNo);
    }

    /*
     *模拟发货（仅 待发货 可发货）：正式环境应放在内部/管理端接口并加角色校验
     */
    @Transactional
    public OrdersVO shipOrders(String orderNo) {
        OrdersEntity order = lockOrder(orderNo, null);
        if (order == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (!STATUS_PENDING_SHIP.equals(order.getStatus())) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID,
                    "当前状态为「" + order.getStatus() + "」，不能发货");
        }
        int rows = jdbc.update(
                "UPDATE orders SET status = ?, ship_time = NOW() WHERE id = ? AND status = ?",
                STATUS_SHIPPED, order.getId(), STATUS_PENDING_SHIP);
        if (rows != 1) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "订单状态已变化，请刷新后重试");
        }
        return getTrueOrdersVO(orderNo);
    }

    /*
     *确认收货（仅 待收货 → 已完成）
     */
    @Transactional
    public OrdersVO receiveOrders(String orderNo, Long userId) {
        OrdersEntity order = lockOrder(orderNo, userId);
        if (order == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (!STATUS_SHIPPED.equals(order.getStatus())) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID,
                    "当前状态为「" + order.getStatus() + "」，不能确认收货");
        }
        int rows = jdbc.update(
                "UPDATE orders SET status = ?, receive_time = NOW() WHERE id = ? AND status = ?",
                STATUS_DONE, order.getId(), STATUS_SHIPPED);
        if (rows != 1) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "订单状态已变化，请刷新后重试");
        }
        return getTrueOrdersVO(orderNo);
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
    private OrdersEntity lockOrder(String orderNo, Long userId) {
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
                "SELECT product_id, quantity FROM order_items WHERE order_id = ?",
                (rs, i) -> new OrderLine(rs.getLong("product_id"), null, null, null, rs.getInt("quantity")),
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
     *下单计入销量：按商品件数累加 products.sales。
     *当前系统没有支付环节，“待发货”即视为支付成功；接入支付后，
     *这一步应移到 payment.succeeded 的消费者里，靠 orders.sales_counted 防止重复。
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

    private OrdersEntity mapOrder(ResultSet rs) throws SQLException {
        OrdersEntity e = new OrdersEntity();
        e.setId(rs.getLong("id"));
        e.setOrderNo(rs.getString("order_no"));
        e.setUserId(rs.getLong("user_id"));
        e.setStatus(rs.getString("status"));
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
