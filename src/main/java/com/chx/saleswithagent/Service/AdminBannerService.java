package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.AdminBannerDTO;
import com.chx.saleswithagent.VO.AdminBannerVO;

import java.util.List;

/** 商城后台轮播图管理 */
public interface AdminBannerService {

    List<AdminBannerVO> list();

    AdminBannerVO get(long id);

    AdminBannerVO create(AdminBannerDTO dto, Long operatorId);

    AdminBannerVO update(long id, AdminBannerDTO dto, Long operatorId);

    void delete(long id, Long operatorId);
}
