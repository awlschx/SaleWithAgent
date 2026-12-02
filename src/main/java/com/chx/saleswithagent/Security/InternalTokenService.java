package com.chx.saleswithagent.Security;

import com.chx.saleswithagent.Common.UserContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;


@Slf4j
@Component
public class InternalTokenService {


    private  final String trueInternalToken ;

    public InternalTokenService( @Value("${app.internal.token}") String trueInternalToken) {
        this.trueInternalToken = trueInternalToken;
    }

    public boolean identify(long userId, String internalToken) {
        long trueUserId = UserContext.getUserId();
        if(trueUserId != userId){
            return false;
        }
        if(!internalToken.equals(trueInternalToken)){
            return false;
        }
        return true;
    }
}
