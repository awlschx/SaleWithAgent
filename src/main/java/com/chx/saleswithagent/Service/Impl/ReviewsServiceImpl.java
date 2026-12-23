package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.DTO.ReviewDTO;
import com.chx.saleswithagent.DTO.ReviewQueryDTO;
import com.chx.saleswithagent.Outbox.ProfileEventPublisher;
import com.chx.saleswithagent.Repository.ReviewsRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.ReviewsService;
import com.chx.saleswithagent.VO.ReviewSummaryVO;
import com.chx.saleswithagent.VO.ReviewUsefulVO;
import com.chx.saleswithagent.VO.ReviewVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
public class ReviewsServiceImpl implements ReviewsService {
    @Resource
    private ReviewsRepository reviewsRepository;
    @Resource
    private ProfileEventPublisher profileEventPublisher;

    @Override
    @Transactional(readOnly = true)
    public PageResult<ReviewVO> getProductReviews(long productId, ReviewQueryDTO reviewQueryDTO) {
        return reviewsRepository.getProductReviews(productId, reviewQueryDTO);
    }

    @Override
    @Transactional(readOnly = true)
    public ReviewSummaryVO getReviewSummary(long productId) {
        return reviewsRepository.getReviewSummary(productId);
    }

    @Override
    @Transactional
    public ReviewVO reviewOrders(String orderNo, ReviewDTO reviewDTO, long userId) {
        log.info("提交评价");
        ReviewVO saved = reviewsRepository.reviewOrders(orderNo, reviewDTO, userId);
        if (saved != null) {
            long productId = saved.getProductId() != 0 ? saved.getProductId() :
                    (reviewDTO.getProductId() == null ? 0L : reviewDTO.getProductId());
            profileEventPublisher.reviewCreated(userId, productId, saved.getId());
        }
        return saved;
    }

    @Override
    @Transactional
    public ReviewUsefulVO toggleUseful(long reviewId, long userId) {
        log.info("评价有用");
        return reviewsRepository.toggleUseful(reviewId, userId);
    }

    @Override
    @Transactional
    public ReviewUsefulVO setUseful(long reviewId, long userId, boolean useful) {
        return reviewsRepository.setUseful(reviewId, userId, useful);
    }
}
