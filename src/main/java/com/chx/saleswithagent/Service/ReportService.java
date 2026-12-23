package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.ReportDTO;
import com.chx.saleswithagent.VO.ReportVO;

public interface ReportService {
    ReportVO submitReport(long userId, ReportDTO dto);
}
