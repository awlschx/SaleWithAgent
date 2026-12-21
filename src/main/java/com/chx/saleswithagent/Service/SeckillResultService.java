package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.VO.SeckillSubmitVO;

/**
 * 秒杀资格结果查询：提交受理后前端轮询/用户手动复查使用。
 */
public interface SeckillResultService {

    SeckillSubmitVO queryResult(long activityId,
                                long productId,
                                String qualificationId,
                                Long userId);
}
