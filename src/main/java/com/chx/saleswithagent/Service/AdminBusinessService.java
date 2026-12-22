package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.VO.AdminBusinessOverviewVO;

/** 业务经营看板 */
public interface AdminBusinessService {

    AdminBusinessOverviewVO overview(int days);
}
