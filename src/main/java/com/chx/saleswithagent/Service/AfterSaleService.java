package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.AfterSaleApplyDTO;
import com.chx.saleswithagent.DTO.AfterSaleReturnShipmentDTO;
import com.chx.saleswithagent.DTO.AfterSaleReviewDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.AfterSaleTicketVO;

/**
 * 售后服务：Python Agent 只做资格预检/解释，真正售后单的创建、审核、退货、模拟退款全部由 Java 完成。
 */
public interface AfterSaleService {

    AfterSaleTicketVO apply(AfterSaleApplyDTO dto, Long userId, String idempotencyKey);

    PageResult<AfterSaleTicketVO> listMine(Long userId, String status, String orderNo, Integer page, Integer size);

    AfterSaleTicketVO detailMine(Long userId, String ticketNo);

    AfterSaleTicketVO cancelMine(Long userId, String ticketNo);

    AfterSaleTicketVO submitReturnShipment(Long userId, String ticketNo, AfterSaleReturnShipmentDTO dto);

    PageResult<AfterSaleTicketVO> adminList(String status, String orderNo, Integer page, Integer size);

    AfterSaleTicketVO adminDetail(String ticketNo);

    AfterSaleTicketVO approve(String ticketNo, AfterSaleReviewDTO dto, Long operatorId);

    AfterSaleTicketVO reject(String ticketNo, AfterSaleReviewDTO dto, Long operatorId);

    AfterSaleTicketVO confirmReturn(String ticketNo, AfterSaleReviewDTO dto, Long operatorId);
}
