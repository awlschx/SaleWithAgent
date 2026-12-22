package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.AdminUserCreateDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.AdminAccountVO;

/** 超级管理员对管理员账号的增/禁用/启用/重置密码 */
public interface AdminAccountService {

    PageResult<AdminAccountVO> list(int page, int size, String keyword, String role, Integer status);

    AdminAccountVO create(AdminUserCreateDTO dto, Long operatorId);

    AdminAccountVO updateStatus(long adminId, Integer status, Long operatorId);

    AdminAccountVO resetPassword(long adminId, String newPassword, Long operatorId);
}
