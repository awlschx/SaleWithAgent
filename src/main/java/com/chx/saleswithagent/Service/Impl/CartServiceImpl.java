package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.DTO.AllSelectedDTO;
import com.chx.saleswithagent.DTO.CartItemDTO;
import com.chx.saleswithagent.DTO.CartItemUpdateDTO;
import com.chx.saleswithagent.Entity.CartItemEntity;
import com.chx.saleswithagent.Outbox.ProfileEventPublisher;
import com.chx.saleswithagent.Repository.CartRepository;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Service.CartService;
import com.chx.saleswithagent.VO.CartItemVO;
import com.chx.saleswithagent.VO.CartVO;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

@Service
public class CartServiceImpl implements CartService {

    private final CartRepository cartRepository;

    @Resource
    private ProfileEventPublisher profileEventPublisher;

    public CartServiceImpl(CartRepository cartRepository) {
        this.cartRepository = cartRepository;
    }

    @Override
    public List<CartItemVO> list(Long userId) {

        return cartRepository.list(userId);
    }

    @Override
    @Transactional
    public Boolean addItem(Long userId,CartItemDTO cartItemDTO) {
       int res =  cartRepository.addOrMerge(userId, cartItemDTO.getProductId(), cartItemDTO.getSpec(), cartItemDTO.getQuantity(), cartItemDTO.getSelected());
        if (res > 0) {
            int qty = cartItemDTO.getQuantity() == null ? 1 : Math.max(1, cartItemDTO.getQuantity());
            profileEventPublisher.cartItemChanged(userId, cartItemDTO.getProductId(), qty, true);
        }
        return  res > 0 ;
    }

    @Override
    @Transactional
    public Boolean updateItem(Long userId,Long itemId, CartItemUpdateDTO dto) {
        CartItemEntity before = cartRepository.findItemByIdAndUserId(itemId, userId);
        int res = cartRepository.updateItem(userId, itemId, dto);
        if (res > 0 && before != null && before.getProductId() != null && dto != null && dto.getQuantity() != null) {
            int oldQty = before.getQuantity() == null ? 0 : before.getQuantity();
            int delta = dto.getQuantity() - oldQty;
            if (delta != 0) {
                profileEventPublisher.cartItemUpdated(userId, before.getProductId(), delta);
            }
        }
        return res > 0;
    }

    @Override
    @Transactional
    public Boolean deleteItem(Long userId,Long itemId) {
        CartItemEntity item = cartRepository.findItemByIdAndUserId(itemId, userId);
        int res = cartRepository.deleteItem(userId, itemId);
        if (res > 0 && item != null) {
            profileEventPublisher.cartItemChanged(userId, item.getProductId(),
                    item.getQuantity() == null ? 1 : item.getQuantity(), false);
        }
        return res > 0;
    }

    @Override
    public CartVO reorder(String orderNo,Long userId) {
        //后端按orderNo和userId查orderitems里面的商品，写入cartitems，返回给前端cartVO
        cartRepository.reorderOrders(orderNo,userId);
        return buildCart(userId);
    }

    @Override
    public int  count(Long userId) {

        return cartRepository.count(userId);
    }

    @Override
    public Boolean allSelected(Long userId, AllSelectedDTO allSelectedDTO) {
        return cartRepository.allSelected(userId,allSelectedDTO)>0;    }

    @Override
    @Transactional
    public Boolean deleteSelected(long id) {
        // 兼容旧实现：参数实际是 userId（Controller 传入当前用户）；删除前记录选中行用于行为事件
        List<CartItemVO> selected = cartRepository.list(id).stream()
                .filter(CartItemVO::isSelected).toList();
        int res = cartRepository.deleteSelected(id);
        if (res > 0) {
            for (CartItemVO item : selected) {
                if (item.getProductId() != null) {
                    profileEventPublisher.cartItemChanged(id, item.getProductId(),
                            item.getQuantity() == null ? 1 : item.getQuantity(), false);
                }
            }
        }
        return res > 0;
    }

    /* 统一构建购物车返回：条目 + 总件数 + 选中金额 */
    public CartVO buildCart(Long userId) {
        List<CartItemVO> items = list(userId);
        CartVO vo = new CartVO();
        vo.setItems(items);
        vo.setTotalQuantity(items.stream()
                .mapToInt(CartItemVO::getQuantity).sum());
        vo.setSelectedAmount(items.stream()
                .filter(CartItemVO::isSelected)
                .map(CartItemVO::getSubtotal)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        return vo;
    }
}
