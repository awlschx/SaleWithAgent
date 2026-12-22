package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.AdminProductDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.AdminProductVO;

/** 商城后台商品管理 */
public interface AdminProductService {

    PageResult<AdminProductVO> list(int page, int size, String keyword, String category);

    AdminProductVO get(long id);

    AdminProductVO create(AdminProductDTO dto, Long operatorId);

    AdminProductVO update(long id, AdminProductDTO dto, Long operatorId);

    void delete(long id, Long operatorId);
}
