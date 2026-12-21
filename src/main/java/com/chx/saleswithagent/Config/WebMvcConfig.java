package com.chx.saleswithagent.Config;

import com.chx.saleswithagent.Interceptor.AdminAuthenticationInterceptor;
import com.chx.saleswithagent.Interceptor.JwtAuthenticationInterceptor;
import com.chx.saleswithagent.Interceptor.PythonAgentInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final JwtAuthenticationInterceptor jwtAuthenticationInterceptor;
    private final PythonAgentInterceptor pythonAgentInterceptor;
    private final AdminAuthenticationInterceptor adminAuthenticationInterceptor;


    public WebMvcConfig(JwtAuthenticationInterceptor jwtAuthenticationInterceptor,
                        PythonAgentInterceptor pythonAgentInterceptor,
                        AdminAuthenticationInterceptor adminAuthenticationInterceptor) {
        this.jwtAuthenticationInterceptor = jwtAuthenticationInterceptor;
        this.pythonAgentInterceptor = pythonAgentInterceptor;
        this.adminAuthenticationInterceptor = adminAuthenticationInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry){
        registry.addInterceptor(jwtAuthenticationInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns(
                        "/api/auth/login",
                        "/api/auth/register",
                        "/api/auth/refresh",
                        // 管理员独立登录入口（校验 admin_user，不走用户 JWT）
                        "/api/auth/admin/login",
                        // 管理接口由 AdminAuthenticationInterceptor 单独校验管理员 JWT，避免用户/管理员 token 混用
                        "/api/admin/**",
                        "/api/products",
                        "/api/products/**",
                        "/api/coupons/available",
                        //"/api/support/**",
                        "/api/categories",
                        // 秒杀支付回调由支付渠道调用，不走用户 JWT；由 SeckillPaymentController 校验 X-Payment-Token
                        "/api/payments/seckill/callback"
                        );


        // 管理接口（秒杀管理、售后审核等 /api/admin/**）：独立管理员账号 JWT（typ=ADMIN）鉴权
        registry.addInterceptor(adminAuthenticationInterceptor)
                .addPathPatterns("/api/admin/**");

        //agent拦截
        registry.addInterceptor(pythonAgentInterceptor)
                .addPathPatterns("/internal/**")
                .excludePathPatterns();

    }

    @Override
    public void configureAsyncSupport(AsyncSupportConfigurer configurer) {
        // SSE 单轮上限 300s（Python 侧），这里留余量；不设会落到容器默认 30s 把流掐断
        configurer.setDefaultTimeout(330_000L);
    }
}
