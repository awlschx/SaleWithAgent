package com.chx.saleswithagent.Service.Impl;


import com.chx.saleswithagent.Outbox.ProfileEventPublisher;
import com.chx.saleswithagent.Repository.FavouriteRepository;
import com.chx.saleswithagent.Service.FavoriteService;
import com.chx.saleswithagent.VO.ProductsVO;
import com.chx.saleswithagent.VO.ToggleFavoriteVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@Slf4j
public class FavoriteServiceImpl implements FavoriteService {
    @Resource
    private FavouriteRepository favouriteRepository;
    @Resource
    private ProfileEventPublisher profileEventPublisher;
    @Override
    public List<ProductsVO> getFavorite(Long userId) {
        return favouriteRepository.getFavorite(userId);
    }

    @Override
    public List<ProductsVO> getFavoriteProducts(Long userId) {
        return favouriteRepository.getFavoriteProducts(userId);
    }

    @Override
    @Transactional
    public ToggleFavoriteVO toggleFavorite(Long userId, Long productId) {
        log.info("toggleFavourite");
        boolean before = favouriteRepository.isFavorite(userId, productId);
        ToggleFavoriteVO result = new ToggleFavoriteVO();
        result.setFavorite(favouriteRepository.toggleFavorite(userId, productId));
        if (before != Boolean.TRUE.equals(result.getFavorite())) {
            profileEventPublisher.favoriteChanged(userId, productId, Boolean.TRUE.equals(result.getFavorite()));
        }
        return result;
    }

    @Override
    @Transactional
    public ToggleFavoriteVO setFavorite(Long userId, Long productId, boolean favorite) {
        boolean before = favouriteRepository.isFavorite(userId, productId);
        ToggleFavoriteVO result = new ToggleFavoriteVO();
        result.setFavorite(favouriteRepository.setFavorite(userId, productId, favorite));
        if (before != favorite) {
            profileEventPublisher.favoriteChanged(userId, productId, favorite);
        }
        return result;
    }
}
