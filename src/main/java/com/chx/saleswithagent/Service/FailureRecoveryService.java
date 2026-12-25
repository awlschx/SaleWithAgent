package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.Repository.FailureEventRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.FailureEventVO;

import java.util.List;

/** 失败事件（Outbox FAILED / Kafka DLT）查询、重放与一致性校验 */
public interface FailureRecoveryService {

    PageResult<FailureEventVO> list(String status, String sourceType, int page, int size);

    FailureEventVO replay(long failureId, long operatorId, String requestId);

    FailureEventVO consistency(long failureId);

    List<FailureEventRepository.ReplayAudit> audits(long failureId);
}
