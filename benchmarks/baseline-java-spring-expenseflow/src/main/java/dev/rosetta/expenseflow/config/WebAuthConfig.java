package dev.rosetta.expenseflow.config;

import dev.rosetta.expenseflow.exception.DomainException;
import dev.rosetta.expenseflow.security.JwtPasswordService;
import dev.rosetta.expenseflow.security.JwtPasswordService.AuthenticatedOperator;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebAuthConfig implements WebMvcConfigurer {

    public static final String ATTR_ACTOR = "expenseflow.actor";

    private final JwtPasswordService jwtPasswordService;

    public WebAuthConfig(JwtPasswordService jwtPasswordService) {
        this.jwtPasswordService = jwtPasswordService;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
                    @Override
                    public boolean preHandle(
                            HttpServletRequest request,
                            HttpServletResponse response,
                            Object handler
                    ) {
                        AuthenticatedOperator actor = jwtPasswordService
                                .authenticateHeader(request.getHeader("Authorization"));
                        request.setAttribute(ATTR_ACTOR, actor);
                        return true;
                    }
                })
                .addPathPatterns("/api/cost-centers", "/api/cost-centers/**", "/api/claims", "/api/claims/**");
    }

    public static AuthenticatedOperator requireActor(HttpServletRequest request) {
        Object attr = request.getAttribute(ATTR_ACTOR);
        if (attr instanceof AuthenticatedOperator actor) {
            return actor;
        }
        throw new DomainException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "SECURITY",
                "Authentication required or token invalid");
    }
}
