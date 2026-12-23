package com.chx.saleswithagent.Agent.AgentService;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.AfterSaleReturnShipmentDTO;
import com.chx.saleswithagent.DTO.CartItemUpdateDTO;
import com.chx.saleswithagent.Entity.CartItemEntity;
import com.chx.saleswithagent.Repository.AddressRepository;
import com.chx.saleswithagent.Repository.AgentWriteRepository;
import com.chx.saleswithagent.Outbox.ProfileEventPublisher;
import com.chx.saleswithagent.Repository.CartRepository;
import com.chx.saleswithagent.Service.AddressService;
import com.chx.saleswithagent.Service.AfterSaleService;
import com.chx.saleswithagent.Service.CartService;
import com.chx.saleswithagent.Service.CouponsService;
import com.chx.saleswithagent.Service.FavoriteService;
import com.chx.saleswithagent.Service.OrdersService;
import com.chx.saleswithagent.Service.ProductsService;
import com.chx.saleswithagent.Service.ReviewsService;
import com.chx.saleswithagent.VO.AfterSaleTicketVO;
import com.chx.saleswithagent.VO.CartVO;
import com.chx.saleswithagent.VO.OrdersVO;
import com.chx.saleswithagent.VO.ProductsVO;
import com.chx.saleswithagent.VO.ReviewUsefulVO;
import com.chx.saleswithagent.VO.ToggleFavoriteVO;
import com.chx.saleswithagent.VO.UserCouponsVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Agent 写桥接（Tier A 直写 + Tier B 二次确认后写）。
 *
 * 安全边界：
 * - 只接受注册的 action 白名单；写业务全部复用现有 Service/Repository 的校验；
 * - 用户身份来自 PythonAgentInterceptor 写入的 UserContext，不接受请求体中的 userId；
 * - 每次写必须带 Idempotency-Key；幂等记录与业务动作在同一事务内，
 *   成功结果缓存后重放直接返回，失败整体回滚允许重试；
 * - Tier C 高风险动作（支付、下单、确认收货、秒杀）不在此实现。
 */
@Service
@Slf4j
public class InternalWriteService {

    @Resource
    private AgentWriteRepository agentWriteRepository;
    @Resource
    private ObjectMapper objectMapper;
    @Resource
    private FavoriteService favoriteService;
    @Resource
    private CouponsService couponsService;
    @Resource
    private CartService cartService;
    @Resource
    private CartRepository cartRepository;
    @Resource
    private ReviewsService reviewsService;
    @Resource
    private OrdersService ordersService;
    @Resource
    private AfterSaleService afterSaleService;
    @Resource
    private AddressService addressService;
    @Resource
    private AddressRepository addressRepository;
    @Resource
    private ProductsService productsService;
    @Resource
    private ProfileEventPublisher profileEventPublisher;

    @Transactional
    public Map<String, Object> execute(long userId, String action, Map<String, Object> params,
                                       String idempotencyKey) {
        String idemKey = normalizeIdempotencyKey(idempotencyKey);
        String safeAction = action == null ? "" : action.trim();
        if (safeAction.isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "缺少 Agent 写动作");
        }
        Map<String, Object> body = params == null ? Map.of() : params;
        String requestHash = sha256(safeAction + "|" + canonicalJson(body));
        try {
            agentWriteRepository.insertInProgress(userId, idemKey, safeAction, requestHash);
        } catch (DuplicateKeyException dup) {
            AgentWriteRepository.AgentWriteRecord existing =
                    agentWriteRepository.findForUpdate(userId, idemKey);
            if (existing == null) {
                throw new BizException(ErrorCode.COMMON_ERROR, "相同操作正在处理，请稍后重试");
            }
            if (!existing.action().equals(safeAction) || !existing.requestHash().equals(requestHash)) {
                throw new BizException(ErrorCode.COMMON_ERROR, "幂等键已被其他操作使用，请重新发起");
            }
            if ("SUCCEEDED".equals(existing.status()) && existing.responseJson() != null) {
                try {
                    Object parsed = objectMapper.readValue(existing.responseJson(), Map.class);
                    if (parsed instanceof Map<?, ?> map) {
                        Map<String, Object> replay = new LinkedHashMap<>();
                        map.forEach((k, v) -> replay.put(String.valueOf(k), v));
                        return replay;
                    }
                } catch (Exception e) {
                    log.error("读取 Agent 写幂等缓存失败 action={} key={}", safeAction, idemKey, e);
                }
                throw new BizException(ErrorCode.COMMON_ERROR, "操作结果缓存异常，请稍后重试");
            }
            throw new BizException(ErrorCode.COMMON_ERROR, "相同操作正在处理，请稍后重试");
        }
        Map<String, Object> result = dispatch(userId, safeAction, body);
        try {
            agentWriteRepository.markSucceeded(userId, idemKey, objectMapper.writeValueAsString(result));
        } catch (Exception e) {
            // 缓存写失败让事务回滚，避免业务已成功但幂等记录缺失导致重放重复执行
            throw new RuntimeException("保存 Agent 写结果失败", e);
        }
        log.info("agent_write action={} userId={} key={} ok=true", safeAction, userId, idemKey);
        return result;
    }

    private Map<String, Object> dispatch(long userId, String action, Map<String, Object> params) {
        return switch (action) {
            case "favorite_add" -> favorite(userId, params, true);
            case "favorite_remove" -> favorite(userId, params, false);
            case "coupon_claim" -> claimCoupon(userId, params);
            case "cart_add" -> cartAdd(userId, params);
            case "cart_update_quantity" -> cartUpdateQuantity(userId, params);
            case "cart_set_selected" -> cartSetSelected(userId, params);
            case "cart_select_all" -> cartSelectAll(userId, params);
            case "review_useful" -> reviewUseful(userId, params);
            case "order_cancel" -> orderCancel(userId, params);
            case "order_reorder" -> orderReorder(userId, params);
            case "after_sale_cancel" -> afterSaleCancel(userId, params);
            case "after_sale_return" -> afterSaleReturn(userId, params);
            case "address_delete" -> addressDelete(userId, params);
            case "address_set_default" -> addressSetDefault(userId, params);
            case "cart_remove" -> cartRemove(userId, params);
            case "cart_delete_selected" -> cartDeleteSelected(userId, params);
            default -> throw new BizException(ErrorCode.COMMON_ERROR, "不支持的 Agent 写操作: " + action);
        };
    }

    private Map<String, Object> favorite(long userId, Map<String, Object> params, boolean favorite) {
        long productId = requiredLong(params, "productId");
        ToggleFavoriteVO vo = favoriteService.setFavorite(userId, productId, favorite);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("productId", productId);
        result.put("favorite", vo.getFavorite());
        return result;
    }

    private Map<String, Object> claimCoupon(long userId, Map<String, Object> params) {
        long templateId = requiredLong(params, "couponTemplateId");
        // 同一用户同一模板只能领一张：已存在时幂等返回已有券，避免 Agent 重复请求报错
        List<UserCouponsVO> mine = couponsService.mineCoupons(userId, "all");
        for (UserCouponsVO c : mine) {
            if (c.getTemplateId() != null && c.getTemplateId() == templateId) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("coupon", c);
                result.put("alreadyOwned", true);
                return result;
            }
        }
        UserCouponsVO coupon = couponsService.clickCoupons(userId, templateId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("coupon", coupon);
        result.put("alreadyOwned", false);
        return result;
    }

    private Map<String, Object> cartAdd(long userId, Map<String, Object> params) {
        long productId = requiredLong(params, "productId");
        int quantity = requiredInt(params, "quantity");
        if (quantity < 1 || quantity > 99) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品数量需在 1-99 之间");
        }
        ProductsVO product = productsService.getProduct(productId);
        if (product == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品不存在");
        }
        String spec = optionalString(params, "spec");
        if (spec == null || spec.isBlank()) {
            List<String> specs = product.getSpecs();
            spec = (specs != null && !specs.isEmpty()) ? specs.get(0) : "默认";
        }
        spec = spec.trim();
        validateSpec(product, spec);
        int currentQty = 0;
        CartVO cart = cartService.buildCart(userId);
        if (cart.getItems() != null) {
            for (var item : cart.getItems()) {
                if (item.getProductId() != null && item.getProductId() == productId
                        && spec.equals(item.getSpec())) {
                    currentQty += item.getQuantity() == null ? 0 : item.getQuantity();
                }
            }
        }
        if (currentQty + quantity > 99) {
            throw new BizException(ErrorCode.COMMON_ERROR, "购物车中该商品数量不能超过 99");
        }
        if (product.getStock() != null && currentQty + quantity > product.getStock()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品库存不足");
        }
        cartService.addItem(userId, cartItemDto(productId, spec, quantity, true));
        return cartResult(userId);
    }

    private Map<String, Object> cartUpdateQuantity(long userId, Map<String, Object> params) {
        long cartItemId = requiredLong(params, "cartItemId");
        int quantity = requiredInt(params, "quantity");
        if (quantity < 1 || quantity > 99) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品数量需在 1-99 之间");
        }
        CartItemEntity item = cartRepository.findItemByIdAndUserId(cartItemId, userId);
        if (item == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "购物车商品不存在或已变化，请刷新后重试");
        }
        ProductsVO product = productsService.getProduct(item.getProductId());
        if (product != null && product.getStock() != null && quantity > product.getStock()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品库存不足");
        }
        CartItemUpdateDTO dto = new CartItemUpdateDTO();
        dto.setQuantity(quantity);
        dto.setSelected(item.getSelected());
        if (!Boolean.TRUE.equals(cartService.updateItem(userId, cartItemId, dto))) {
            throw new BizException(ErrorCode.COMMON_ERROR, "购物车商品不存在或已变化，请刷新后重试");
        }
        return cartResult(userId);
    }

    private Map<String, Object> cartSetSelected(long userId, Map<String, Object> params) {
        long cartItemId = requiredLong(params, "cartItemId");
        boolean selected = requiredBoolean(params, "selected");
        CartItemEntity item = cartRepository.findItemByIdAndUserId(cartItemId, userId);
        if (item == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "购物车商品不存在或已变化，请刷新后重试");
        }
        CartItemUpdateDTO dto = new CartItemUpdateDTO();
        dto.setQuantity(item.getQuantity());
        dto.setSelected(selected);
        if (!Boolean.TRUE.equals(cartService.updateItem(userId, cartItemId, dto))) {
            throw new BizException(ErrorCode.COMMON_ERROR, "购物车商品不存在或已变化，请刷新后重试");
        }
        return cartResult(userId);
    }

    private Map<String, Object> cartSelectAll(long userId, Map<String, Object> params) {
        boolean selected = requiredBoolean(params, "selected");
        CartVO cart = cartService.buildCart(userId);
        if (cart.getItems() == null || cart.getItems().isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "购物车为空");
        }
        com.chx.saleswithagent.DTO.AllSelectedDTO dto = new com.chx.saleswithagent.DTO.AllSelectedDTO();
        dto.setSelected(selected);
        cartService.allSelected(userId, dto);
        return cartResult(userId);
    }

    private Map<String, Object> reviewUseful(long userId, Map<String, Object> params) {
        long reviewId = requiredLong(params, "reviewId");
        ReviewUsefulVO vo = reviewsService.setUseful(reviewId, userId, true);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("reviewId", reviewId);
        result.put("useful", vo.isUseful());
        result.put("usefulCount", vo.getUsefulCount());
        return result;
    }

    private Map<String, Object> orderCancel(long userId, Map<String, Object> params) {
        String orderNo = requiredString(params, "orderNo");
        OrdersVO order = ordersService.cancelOrders(orderNo, userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("orderNo", order.getOrderNo());
        result.put("status", order.getStatus());
        return result;
    }

    private Map<String, Object> orderReorder(long userId, Map<String, Object> params) {
        String orderNo = requiredString(params, "orderNo");
        OrdersVO order = ordersService.getOrderDetail(orderNo, userId);
        String status = order == null ? "" : String.valueOf(order.getStatus());
        if (!"已完成".equals(status) && !"已取消".equals(status)) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID);
        }
        CartVO cart = cartService.reorder(orderNo, userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cart", cart);
        return result;
    }

    private Map<String, Object> afterSaleCancel(long userId, Map<String, Object> params) {
        String ticketNo = requiredString(params, "ticketNo");
        AfterSaleTicketVO ticket = afterSaleService.cancelMine(userId, ticketNo);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ticket", ticket);
        return result;
    }

    private Map<String, Object> afterSaleReturn(long userId, Map<String, Object> params) {
        String ticketNo = requiredString(params, "ticketNo");
        String company = requiredString(params, "returnCompany");
        String trackingNo = requiredString(params, "returnTrackingNo");
        AfterSaleReturnShipmentDTO dto = new AfterSaleReturnShipmentDTO();
        dto.setReturnCompany(company);
        dto.setReturnTrackingNo(trackingNo);
        AfterSaleTicketVO ticket = afterSaleService.submitReturnShipment(userId, ticketNo, dto);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ticket", ticket);
        return result;
    }

    private Map<String, Object> addressDelete(long userId, Map<String, Object> params) {
        long addressId = requiredLong(params, "addressId");
        var address = addressRepository.getAddressByIdAndUserId(addressId, userId);
        if (address == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "收货地址不存在或无权操作");
        }
        int rows = addressRepository.deleteAddressByIdAndUserId(addressId, userId);
        if (rows != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "收货地址已变化，请刷新后重试");
        }
        profileEventPublisher.addressChanged(userId, "deleted");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("addressId", addressId);
        result.put("deleted", true);
        return result;
    }

    private Map<String, Object> addressSetDefault(long userId, Map<String, Object> params) {
        long addressId = requiredLong(params, "addressId");
        var address = addressRepository.getAddressByIdAndUserId(addressId, userId);
        if (address == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "收货地址不存在或无权操作");
        }
        addressService.setDefault(addressId, userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("addressId", addressId);
        result.put("default", true);
        return result;
    }

    private Map<String, Object> cartRemove(long userId, Map<String, Object> params) {
        long cartItemId = requiredLong(params, "cartItemId");
        CartItemEntity item = cartRepository.findItemByIdAndUserId(cartItemId, userId);
        if (item == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "购物车商品不存在或已变化，请刷新后重试");
        }
        if (!Boolean.TRUE.equals(cartService.deleteItem(userId, cartItemId))) {
            throw new BizException(ErrorCode.COMMON_ERROR, "购物车商品不存在或已变化，请刷新后重试");
        }
        return cartResult(userId);
    }

    private Map<String, Object> cartDeleteSelected(long userId, Map<String, Object> params) {
        List<Long> ids = requiredLongList(params, "cartItemIds");
        if (ids.isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "没有指定要删除的购物车商品");
        }
        List<CartItemEntity> items = new ArrayList<>();
        for (Long id : ids) {
            CartItemEntity item = cartRepository.findItemByIdAndUserId(id, userId);
            if (item == null) {
                throw new BizException(ErrorCode.COMMON_ERROR, "购物车商品已变化，请刷新后重新确认");
            }
            items.add(item);
        }
        for (CartItemEntity item : items) {
            cartService.deleteItem(userId, item.getId());
        }
        return cartResult(userId);
    }

    private Map<String, Object> cartResult(long userId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cart", cartService.buildCart(userId));
        return result;
    }

    private com.chx.saleswithagent.DTO.CartItemDTO cartItemDto(long productId, String spec,
                                                              int quantity, boolean selected) {
        com.chx.saleswithagent.DTO.CartItemDTO dto = new com.chx.saleswithagent.DTO.CartItemDTO();
        dto.setProductId(productId);
        dto.setSpec(spec);
        dto.setQuantity(quantity);
        dto.setSelected(selected);
        return dto;
    }

    private String normalizeSpec(String spec) {
        return (spec == null || spec.isBlank()) ? "默认" : spec.trim();
    }

    private void validateSpec(ProductsVO product, String spec) {
        List<String> specs = product.getSpecs();
        if (specs != null && !specs.isEmpty() && !specs.contains(spec)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品规格不存在");
        }
    }

    private String normalizeIdempotencyKey(String raw) {
        String key = raw == null ? "" : raw.trim();
        if (key.isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "缺少 Idempotency-Key");
        }
        if (key.length() > 128) {
            throw new BizException(ErrorCode.COMMON_ERROR, "Idempotency-Key 过长");
        }
        return key;
    }

    private String canonicalJson(Object value) {
        try {
            return objectMapper.writeValueAsString(canonicalize(value));
        } catch (Exception e) {
            throw new BizException(ErrorCode.COMMON_ERROR, "请求参数无法归一化");
        }
    }

    private Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((k, v) -> sorted.put(String.valueOf(k), canonicalize(v)));
            return sorted;
        }
        if (value instanceof Iterable<?> iterable) {
            List<Object> list = new ArrayList<>();
            for (Object item : iterable) {
                list.add(canonicalize(item));
            }
            return list;
        }
        return value;
    }

    private String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private long requiredLong(Map<String, Object> params, String key) {
        Object v = params == null ? null : params.get(key);
        if (v == null || String.valueOf(v).isBlank()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "缺少参数 " + key);
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new BizException(ErrorCode.COMMON_ERROR, "参数格式不合法: " + key);
        }
    }

    private int requiredInt(Map<String, Object> params, String key) {
        long n = requiredLong(params, key);
        if (n < Integer.MIN_VALUE || n > Integer.MAX_VALUE) {
            throw new BizException(ErrorCode.COMMON_ERROR, "参数超出范围: " + key);
        }
        return (int) n;
    }

    private String requiredString(Map<String, Object> params, String key) {
        Object v = params == null ? null : params.get(key);
        String s = v == null ? "" : String.valueOf(v).trim();
        if (s.isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "缺少参数 " + key);
        }
        return s;
    }

    private String optionalString(Map<String, Object> params, String key) {
        Object v = params == null ? null : params.get(key);
        return v == null ? null : String.valueOf(v).trim();
    }

    private boolean requiredBoolean(Map<String, Object> params, String key) {
        Object v = params == null ? null : params.get(key);
        if (v == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "缺少参数 " + key);
        }
        if (v instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(v).trim().toLowerCase();
        if (s.equals("true") || s.equals("1")) {
            return true;
        }
        if (s.equals("false") || s.equals("0")) {
            return false;
        }
        throw new BizException(ErrorCode.COMMON_ERROR, "参数格式不合法: " + key);
    }

    private List<Long> requiredLongList(Map<String, Object> params, String key) {
        Object v = params == null ? null : params.get(key);
        if (!(v instanceof List<?> list) || list.isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "缺少参数 " + key);
        }
        List<Long> out = new ArrayList<>();
        for (Object item : list) {
            if (item == null) {
                throw new BizException(ErrorCode.COMMON_ERROR, "参数格式不合法: " + key);
            }
            try {
                out.add(Long.parseLong(String.valueOf(item).trim()));
            } catch (NumberFormatException e) {
                throw new BizException(ErrorCode.COMMON_ERROR, "参数格式不合法: " + key);
            }
        }
        return out;
    }
}
