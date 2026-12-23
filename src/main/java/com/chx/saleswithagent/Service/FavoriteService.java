package com.chx.saleswithagent.Service;


import com.chx.saleswithagent.VO.ProductsVO;
import com.chx.saleswithagent.VO.ToggleFavoriteVO;

import java.util.List;

public interface FavoriteService {
    List<ProductsVO> getFavorite(Long userId);

    List<ProductsVO> getFavoriteProducts(Long userId);

    ToggleFavoriteVO toggleFavorite(Long userId, Long productId);

    /**
     * 幂等设置收藏（true=收藏，false=取消收藏），供 Agent 写桥接使用。
     */
    ToggleFavoriteVO setFavorite(Long userId, Long productId, boolean favorite);
}
