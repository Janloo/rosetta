package dev.rosetta.expenseflow.config;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "app")
@OpenAPIDefinition(
        info = @Info(title = "ExpenseFlow API", version = "v1", description = "Bench-02 ExpenseFlow Baseline API"),
        security = @SecurityRequirement(name = "bearerAuth")
)
@SecurityScheme(name = "bearerAuth", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
public record AppProperties(
        @NotNull @Valid Export export,
        @NotNull @Valid Jwt jwt
) {
    public record Export(@NotBlank String dir) {}

    public record Jwt(
            @NotBlank @Size(min = 32) String secret,
            @Min(60) long expirationSeconds
    ) {
        @Override
        public String toString() {
            return "Jwt[secret=REDACTED, expirationSeconds=" + expirationSeconds + "]";
        }
    }
}
