package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.AdminLoginDTO;
import com.chx.saleswithagent.VO.AdminLoginVO;

/** 独立管理员认证：账号/密码登录、当前身份、登出黑名单 */
public interface AdminAuthService {

    AdminLoginVO login(AdminLoginDTO dto);

    AdminLoginVO currentAdmin(long adminId);

    void logout(String token);
}
