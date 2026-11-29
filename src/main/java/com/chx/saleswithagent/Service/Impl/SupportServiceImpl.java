package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Repository.SupportRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.Service.SupportService;
import com.chx.saleswithagent.VO.MessageVO;
import com.chx.saleswithagent.VO.SupportVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;


@Service
@Slf4j
public class SupportServiceImpl implements SupportService {

    @Resource
    private SupportRepository supportRepository;


    @Override
    public PageResult<SupportVO> getConversations(int page, int size) {
        return supportRepository.getConversations(page,size);
    }

    @Override
    public SliceResult<MessageVO> getMessages(int conversationId, int limit, Long cursor) {
        return supportRepository.getMessages(conversationId,limit,cursor);
    }
}
