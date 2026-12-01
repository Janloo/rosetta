package dev.rosetta.realworld.config;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.annotations.servers.Server;
import org.springframework.context.annotation.Configuration;

@OpenAPIDefinition(
        info = @Info(
                title = "Rosetta RealWorld Conduit API",
                version = "0.1.0",
                description = "Implementation-agnostic black-box HTTP contract for Rosetta Level 2 benchmark (RealWorld Conduit + Atomic File Export, 21 endpoints). Strictly typed (Zero-any)."
        ),
        servers = @Server(url = "http://localhost:8080", description = "Local benchmark server")
)
@SecurityScheme(
        name = "bearerAuth",
        type = SecuritySchemeType.HTTP,
        scheme = "bearer",
        bearerFormat = "JWT",
        description = "JWT authorization header using either 'Token <jwt>' or 'Bearer <jwt>'"
)
@Configuration
public class OpenApiConfig {}
