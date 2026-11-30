package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.ReviewDTO;
import com.chx.saleswithagent.DTO.ReviewQueryDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.ReviewSummaryVO;
import com.chx.saleswithagent.VO.ReviewUsefulVO;
import com.chx.saleswithagent.VO.ReviewVO;

public interface ReviewsService {
    PageResult<ReviewVO> getProductReviews(long productId, ReviewQueryDTO reviewQueryDTO);

    ReviewSummaryVO getReviewSummary(long productId);

    ReviewVO reviewOrders(String orderNo, ReviewDTO reviewDTO, long userId);

    ReviewUsefulVO toggleUseful(long reviewId, long userId);
}
