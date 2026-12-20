package com.chx.saleswithagent.Config;

import com.chx.saleswithagent.Interceptor.JwtAuthenticationInterceptor;
import com.chx.saleswithagent.Interceptor.PythonAgentInterceptor;
import com.chx.saleswithagent.Interceptor.SeckillAdminInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final JwtAuthenticationInterceptor jwtAuthenticationInterceptor;
    private final PythonAgentInterceptor pythonAgentInterceptor;
    private final SeckillAdminInterceptor seckillAdminInterceptor;


    public WebMvcConfig(JwtAuthenticationInterceptor jwtAuthenticationInterceptor,
                        PythonAgentInterceptor pythonAgentInterceptor,
                        SeckillAdminInterceptor seckillAdminInterceptor) {
        this.jwtAuthenticationInterceptor = jwtAuthenticationInterceptor;
        this.pythonAgentInterceptor = pythonAgentInterceptor;
        this.seckillAdminInterceptor = seckillAdminInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry){
        registry.addInterceptor(jwtAuthenticationInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns(
                        "/api/auth/login",
                        "/api/auth/register",
                        "/api/auth/refresh",
                        "/api/products",
                        "/api/products/**",
                        "/api/coupons/available",
                        //"/api/support/**",
                        "/api/categories",
                        // 秒杀支付回调由支付渠道调用，不走用户 JWT；由 SeckillPaymentController 校验 X-Payment-Token
                        "/api/payments/seckill/callback"
                        );


        // 管理接口（秒杀管理、售后审核等 /api/admin/**）：JWT 先识别操作人，再由 X-Admin-Token 做管理权限校验
        registry.addInterceptor(seckillAdminInterceptor)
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
