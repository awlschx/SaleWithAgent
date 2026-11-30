package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Repository.MeRepository;
import com.chx.saleswithagent.Service.MeService;
import com.chx.saleswithagent.VO.MeSummaryVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
public class MeServiceImpl implements MeService {
    @Resource
    private MeRepository meRepository;

    @Override
    @Transactional(readOnly = true)
    public MeSummaryVO summary(Long userId) {
        return meRepository.summary(userId);
    }
}
