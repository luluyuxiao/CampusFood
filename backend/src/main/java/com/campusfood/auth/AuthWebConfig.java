package com.campusfood.auth;

import com.campusfood.auth.model.Principal;
import com.campusfood.auth.model.Role;
import com.campusfood.auth.service.AuthService;
import com.campusfood.common.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class AuthWebConfig implements WebMvcConfigurer {
    private final AuthService auth;

    public AuthWebConfig(AuthService auth) {
        this.auth = auth;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new JwtInterceptor(auth))
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/auth/register", "/api/auth/login", "/api/catalog/**", "/api/coupons/activities");
    }

    private record JwtInterceptor(AuthService auth) implements AsyncHandlerInterceptor {
        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            String authorization = request.getHeader("Authorization");
            if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 4096) {
                throw DomainException.unauthorized("请先登录");
            }
            Principal principal = auth.authenticate(authorization.substring(7));
            if (request.getServletPath().startsWith("/api/admin/") && principal.role() == Role.USER) {
                throw DomainException.forbidden();
            }
            RequestUser.bind(principal);
            return true;
        }

        @Override
        public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception error) {
            RequestUser.clear();
        }

        @Override
        public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
            // Servlet 线程即将归还线程池。后续异步逻辑必须显式携带身份。
            RequestUser.clear();
        }
    }
}
