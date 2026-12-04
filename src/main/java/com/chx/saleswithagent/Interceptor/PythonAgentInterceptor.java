package com.chx.saleswithagent.Interceptor;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.InternalTokenService;
import jakarta.annotation.Resource;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.User;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.ModelAndView;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;


@Data
@Slf4j
@Component
public class PythonAgentInterceptor implements HandlerInterceptor {


    @Resource
    private InternalTokenService internalTokenService;

    private final JdbcTemplate jdbc;

    private final ObjectMapper objectMapper;


    @Override
    public boolean preHandle(@NotNull HttpServletRequest request,
                             @NotNull HttpServletResponse response,
                             @NotNull Object handler) throws Exception {
//        Map<String,String> vars = (Map<String,String>)request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
//        long ConversationId = Long.parseLong(vars.get("id"));
//        String sql = "select user_id from agent_conversations where id = ? ";
//        Long trueUserId = jdbc.queryForObject(sql,Long.class,ConversationId);
        long userId = Long.parseLong(request.getHeader("X-User-Id"));
        UserContext.setUserId(userId);
//        if (!Objects.equals(userId, trueUserId)){
//            writeErrorResponse(response,"非当前用户会话");
//            return false;
//        }
        boolean identify = internalTokenService.identify(Long.parseLong(request.getHeader("X-User-Id")),
        request.getHeader("X-Internal-Token"));
        if(!identify){
            writeErrorResponse(response,"请求头错误");
            return false;
        }
        return true;
    }

    /*
     *写错误信息
     */
    private void writeErrorResponse(@NotNull HttpServletResponse response,String message){
        response.setCharacterEncoding("UTF-8");
        response.setStatus(ErrorCode.HEADER_ERROR.getCode());
        Result fail = Result.fail(401, message);

        try {
            response.getWriter().write(objectMapper.writeValueAsString(fail));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void postHandle(HttpServletRequest request, HttpServletResponse response, Object handler, @Nullable ModelAndView modelAndView) throws Exception {
        HandlerInterceptor.super.postHandle(request, response, handler, modelAndView);
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, @Nullable Exception ex) throws Exception {
        HandlerInterceptor.super.afterCompletion(request, response, handler, ex);
    }
}
