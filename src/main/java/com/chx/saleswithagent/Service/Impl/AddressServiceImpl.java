package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.AddressDTO;
import com.chx.saleswithagent.Entity.AddressEntity;
import com.chx.saleswithagent.Outbox.ProfileEventPublisher;
import com.chx.saleswithagent.Repository.AddressRepository;
import com.chx.saleswithagent.Service.AddressService;
import com.chx.saleswithagent.VO.AddressVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
public class AddressServiceImpl implements AddressService {
    private final AddressRepository addressRepository;
    @jakarta.annotation.Resource
    private ProfileEventPublisher profileEventPublisher;

    public AddressServiceImpl(AddressRepository addressRepository) {
        this.addressRepository = addressRepository;
    }

    @Override
    @Transactional
    public AddressVO addAddress(AddressDTO addressDTO) {
            Long res = addressRepository.addAddress(addressDTO);
            if( res > 0){
                AddressEntity e = addressRepository.getAddressById(res);
                AddressVO vo1 = new AddressVO();
                vo1.setId(e.getId());
                vo1.setName(e.getName());
                vo1.setDetail(e.getDetail());
                vo1.setPhone(e.getPhone());
                vo1.setIsDefault(e.getIsDefault());
                vo1.setRegion(e.getRegion());
                Long userId = addressDTO.getUserId() != null ? addressDTO.getUserId() : UserContext.getUserId();
                if (userId != null) {
                    profileEventPublisher.addressChanged(userId, "created");
                }
                return vo1;
            }
        return null;
    }

    @Override
    @Transactional
    public List<AddressVO> getAddress(Long userId) {
        List<AddressVO> vo = new ArrayList<>();
        List<AddressEntity> e = new ArrayList<>();
        e = addressRepository.getAddressByUserId(userId);
        for (AddressEntity a:e){
            AddressVO vo1 = new AddressVO();
            vo1.setId(a.getId());
            vo1.setName(a.getName());
            vo1.setDetail(a.getDetail());
            vo1.setPhone(a.getPhone());
            vo1.setIsDefault(a.getIsDefault());
            vo1.setRegion(a.getRegion());
            vo.add(vo1);
        }
        return vo;
    }

    @Override
    @Transactional
    public AddressVO updateAddress(Long id, AddressDTO addressDTO) {
        AddressEntity e = addressRepository.updateAddress(id, addressDTO);
        AddressVO v = new AddressVO();
        v.setId(e.getId());
        v.setName(e.getName());
        v.setDetail(e.getDetail());
        v.setPhone(e.getPhone());
        v.setIsDefault(e.getIsDefault());
        v.setRegion(e.getRegion());
        Long userId = UserContext.getUserId();
        if (userId == null && addressDTO != null) {
            userId = addressDTO.getUserId();
        }
        if (userId != null) {
            profileEventPublisher.addressChanged(userId, "updated");
        }
        return v;
    }

    @Override
    @Transactional
    public Boolean deleteAddressById(Long id) {
        AddressEntity before = addressRepository.getAddressById(id);
        boolean deleted = addressRepository.deleteAddressById(id) > 0;
        if (deleted) {
            Long userId = UserContext.getUserId();
            if (userId == null && before != null) {
                userId = before.getUserId();
            }
            if (userId != null) {
                profileEventPublisher.addressChanged(userId, "deleted");
            }
        }
        return deleted;
    }

    @Override
    @Transactional
    public List<AddressVO> setDefault(Long id, Long userId) {
        addressRepository.setDefault(id,userId);
        if (userId != null) {
            profileEventPublisher.addressChanged(userId, "set_default");
        }
        /*前端拿到列表直接覆盖本地状态，省一次查询*/
        return getAddress(userId);
    }
}
