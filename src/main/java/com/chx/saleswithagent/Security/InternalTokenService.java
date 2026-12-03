package com.chx.saleswithagent.Security;

import com.chx.saleswithagent.Common.UserContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;


@Slf4j
@Service
public class InternalTokenService {


    private  final String trueInternalToken ;

    public InternalTokenService( @Value("${app.internal.token}") String trueInternalToken) {
        this.trueInternalToken = trueInternalToken;
    }

    public boolean identify(long userId, String internalToken) {


        if(!internalToken.equals(trueInternalToken)){
            return false;
        }
        return true;
    }
}
