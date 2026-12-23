package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.FeedbackDTO;
import com.chx.saleswithagent.VO.FeedbackVO;

public interface FeedbackService {
    FeedbackVO submitFeedback(long userId, FeedbackDTO dto);
}
