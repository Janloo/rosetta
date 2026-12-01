package dev.rosetta.bench01.config;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.servers.Server;
import org.springframework.context.annotation.Configuration;

@OpenAPIDefinition(
        info = @Info(
                title = "Rosetta Bench-01 API",
                version = "0.1.0",
                description = "Implementation-agnostic black-box HTTP contract for Rosetta Bench-01 (6-endpoint 3-tier enterprise benchmark). All payloads are strictly typed (Zero-any)."
        ),
        servers = @Server(url = "http://localhost:8080", description = "Local benchmark server")
)
@Configuration
public class OpenApiConfig {}
