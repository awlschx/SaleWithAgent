package com.chx.saleswithagent.Config;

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


    public WebMvcConfig(JwtAuthenticationInterceptor jwtAuthenticationInterceptor, PythonAgentInterceptor pythonAgentInterceptor) {
        this.jwtAuthenticationInterceptor = jwtAuthenticationInterceptor;
        this.pythonAgentInterceptor = pythonAgentInterceptor;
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
