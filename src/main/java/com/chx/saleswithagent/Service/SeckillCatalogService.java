package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.VO.SeckillActivityVO;

import java.util.List;

/** 用户端秒杀活动展示 */
public interface SeckillCatalogService {

    List<SeckillActivityVO> listOpenActivities();
}
