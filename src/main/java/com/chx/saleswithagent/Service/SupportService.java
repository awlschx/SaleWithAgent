package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.SupportVO;

import java.util.List;

public interface SupportService {
    PageResult<SupportVO> getConversations(int page, int size);
}
