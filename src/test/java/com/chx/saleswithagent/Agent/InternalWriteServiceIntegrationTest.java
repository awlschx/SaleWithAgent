package com.chx.saleswithagent.Agent;

import com.chx.saleswithagent.Agent.AgentService.InternalWriteService;
import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Service.CartService;
import com.chx.saleswithagent.VO.CartItemVO;
import com.chx.saleswithagent.VO.CartVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Agent 写桥接集成测试：白名单写动作、幂等重放/冲突、归属校验、幂等记录与业务动作同事务。
 * 所有数据在 @Transactional 测试事务内创建并回滚，不污染本地库。
 */
@SpringBootTest
@Transactional
class InternalWriteServiceIntegrationTest {

    private static final long USER_A = 900001L;
    private static final long USER_B = 900002L;

    @Resource
    private InternalWriteService service;
    @Resource
    private CartService cartService;
    @Resource
    private JdbcTemplate jdbc;

    private long insertProduct(String name, int stock) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO products (name, spec, category, price, sales, stock, hue) VALUES (?, '默认', '测试', ?, 0, ?, 0)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, name);
            ps.setBigDecimal(2, new BigDecimal("9.90"));
            ps.setInt(3, stock);
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }

    private long insertAddress(long userId, String name, boolean isDefault) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO addresses (user_id, name, phone, region, detail, is_default) VALUES (?, ?, '13800000000', '浙江省 杭州市', ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, userId);
            ps.setString(2, name);
            ps.setString(3, name + "测试地址");
            ps.setInt(4, isDefault ? 1 : 0);
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }

    private long insertCartItem(long userId, long productId, String spec, int qty, boolean selected) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO cart_items (user_id, product_id, spec, quantity, selected) VALUES (?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, userId);
            ps.setLong(2, productId);
            ps.setString(3, spec);
            ps.setInt(4, qty);
            ps.setInt(5, selected ? 1 : 0);
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }

    @Test
    void favoriteAddReplayUsesIdempotencyCacheAndDoesNotDuplicate() {
        long productId = insertProduct("Agent写测试-收藏", 50);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("productId", productId);

        Map<String, Object> first = service.execute(USER_A, "favorite_add", body, "fav-key-1");
        assertEquals(Boolean.TRUE, first.get("favorite"));
        assertEquals(productId, ((Number) first.get("productId")).longValue());

        Map<String, Object> replay = service.execute(USER_A, "favorite_add", body, "fav-key-1");
        assertEquals(Boolean.TRUE, replay.get("favorite"));
        assertEquals(productId, ((Number) replay.get("productId")).longValue());
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM favorites WHERE user_id = ? AND product_id = ?",
                Integer.class, USER_A, productId);
        assertEquals(1, count, "同幂等键重放不能重复插入收藏");
        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_write_requests WHERE user_id = ? AND idempotency_key = ? AND status = 'SUCCEEDED' AND response_json IS NOT NULL",
                Integer.class, USER_A, "fav-key-1");
        assertEquals(1, rows, "幂等记录应与业务动作同事务落库并缓存成功响应");

        Map<String, Object> conflictBody = new LinkedHashMap<>();
        conflictBody.put("productId", productId);
        conflictBody.put("favorite", false);
        BizException conflict = assertThrows(BizException.class,
                () -> service.execute(USER_A, "favorite_remove", conflictBody, "fav-key-1"));
        assertTrue(conflict.getMessage().contains("幂等键"), conflict.getMessage());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM favorites WHERE user_id = ? AND product_id = ?",
                Integer.class, USER_A, productId), "幂等键冲突不能改变业务状态");
    }

    @Test
    void favoriteRemoveUsesDesiredStateAndProductValidation() {
        long productId = insertProduct("Agent写测试-取消收藏", 50);
        service.execute(USER_A, "favorite_add", Map.of("productId", productId), "fav-key-2a");
        Map<String, Object> removed = service.execute(USER_A, "favorite_remove",
                Map.of("productId", productId), "fav-key-2b");
        assertEquals(Boolean.FALSE, removed.get("favorite"));
        // 再次 remove（新幂等键）仍应幂等为未收藏，而不是 toggle 回收藏
        Map<String, Object> removedAgain = service.execute(USER_A, "favorite_remove",
                Map.of("productId", productId), "fav-key-2c");
        assertEquals(Boolean.FALSE, removedAgain.get("favorite"));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM favorites WHERE user_id = ? AND product_id = ?",
                Integer.class, USER_A, productId));
        assertThrows(BizException.class, () -> service.execute(USER_A, "favorite_add",
                Map.of("productId", productId + 999999), "fav-key-2d"));
    }

    @Test
    void cartAddUpdateSelectAllRemoveDeleteSelected() {
        long productA = insertProduct("Agent写测试-购物车A", 20);
        long productB = insertProduct("Agent写测试-购物车B", 20);
        service.execute(USER_A, "cart_add", Map.of("productId", productA, "quantity", 2), "cart-key-1");
        Map<String, Object> addedB = service.execute(USER_A, "cart_add",
                Map.of("productId", productB, "quantity", 1, "spec", "默认"), "cart-key-2");
        assertNotNull(addedB.get("cart"));
        CartVO cart = cartService.buildCart(USER_A);
        assertEquals(2, cart.getItems().size());
        CartItemVO itemA = cart.getItems().stream()
                .filter(i -> i.getProductId() != null && i.getProductId() == productA)
                .findFirst().orElseThrow();
        assertEquals(2, itemA.getQuantity());

        service.execute(USER_A, "cart_update_quantity",
                Map.of("cartItemId", itemA.getId(), "quantity", 5), "cart-key-3");
        service.execute(USER_A, "cart_set_selected",
                Map.of("cartItemId", itemA.getId(), "selected", false), "cart-key-4");
        CartVO afterUpdate = cartService.buildCart(USER_A);
        CartItemVO updatedA = afterUpdate.getItems().stream()
                .filter(i -> i.getProductId() != null && i.getProductId() == productA)
                .findFirst().orElseThrow();
        assertEquals(5, updatedA.getQuantity());
        assertFalse(updatedA.isSelected());

        service.execute(USER_A, "cart_select_all", Map.of("selected", true), "cart-key-5");
        assertTrue(cartService.buildCart(USER_A).getItems().stream().allMatch(CartItemVO::isSelected));

        List<Long> ids = new ArrayList<>();
        for (CartItemVO item : cartService.buildCart(USER_A).getItems()) {
            ids.add(item.getId());
        }
        service.execute(USER_A, "cart_delete_selected", Map.of("cartItemIds", ids), "cart-key-6");
        assertTrue(cartService.buildCart(USER_A).getItems().isEmpty(), "删除选中快照应删除指定购物车行");
    }

    @Test
    void writeBridgeEnforcesOwnershipForCartAndAddress() {
        long productId = insertProduct("Agent写测试-归属", 20);
        long otherCartId = insertCartItem(USER_B, productId, "默认", 1, true);
        BizException cartErr = assertThrows(BizException.class,
                () -> service.execute(USER_A, "cart_remove", Map.of("cartItemId", otherCartId), "own-key-1"));
        assertTrue(cartErr.getMessage().contains("不存在") || cartErr.getMessage().contains("变化"), cartErr.getMessage());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM cart_items WHERE id = ?", Integer.class, otherCartId),
                "不能删除他人购物车行");

        long otherAddressId = insertAddress(USER_B, "他人地址", true);
        BizException addressErr = assertThrows(BizException.class,
                () -> service.execute(USER_A, "address_delete", Map.of("addressId", otherAddressId), "own-key-2"));
        assertTrue(addressErr.getMessage().contains("不存在") || addressErr.getMessage().contains("无权"), addressErr.getMessage());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM addresses WHERE id = ?", Integer.class, otherAddressId),
                "不能删除他人收货地址");
    }

    @Test
    void addressSetDefaultAndDeleteBehaveAndReplaySafely() {
        long ownDefault = insertAddress(USER_A, "默认地址", true);
        long ownOther = insertAddress(USER_A, "新默认候选", false);
        Map<String, Object> body = Map.of("addressId", ownOther);

        Map<String, Object> result = service.execute(USER_A, "address_set_default", body, "addr-key-1");
        assertEquals(Boolean.TRUE, result.get("default"));
        assertEquals(1, jdbc.queryForObject(
                "SELECT is_default FROM addresses WHERE id = ?", Integer.class, ownOther));
        assertEquals(0, jdbc.queryForObject(
                "SELECT is_default FROM addresses WHERE id = ?", Integer.class, ownDefault));

        Map<String, Object> replay = service.execute(USER_A, "address_set_default", body, "addr-key-1");
        assertEquals(Boolean.TRUE, replay.get("default"));
        assertEquals(1, jdbc.queryForObject(
                "SELECT is_default FROM addresses WHERE id = ?", Integer.class, ownOther));

        Map<String, Object> deleted = service.execute(USER_A, "address_delete",
                Map.of("addressId", ownOther), "addr-key-2");
        assertEquals(Boolean.TRUE, deleted.get("deleted"));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM addresses WHERE id = ?", Integer.class, ownOther));
    }

    @Test
    void rejectsUnknownActionAndMissingIdempotencyKey() {
        BizException unknown = assertThrows(BizException.class,
                () -> service.execute(USER_A, "order_pay", Map.of("orderNo", "SG1"), "unknown-key"));
        assertTrue(unknown.getMessage().contains("不支持"), unknown.getMessage());
        BizException noKey = assertThrows(BizException.class,
                () -> service.execute(USER_A, "favorite_add", Map.of("productId", 1), " "));
        assertTrue(noKey.getMessage().contains("Idempotency-Key"), noKey.getMessage());
    }
}
