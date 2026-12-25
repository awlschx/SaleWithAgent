package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.VO.SeckillSubmitVO;

/**
 * 秒杀受理服务：执行 Lua 预扣，返回受理/重复/已有成功/失败结果。
 */
public interface SeckillAdmissionService {

    boolean isAdmissionEnabled();

    SeckillSubmitVO submit(long activityId, long productId, long userId, Long addressId);
}
