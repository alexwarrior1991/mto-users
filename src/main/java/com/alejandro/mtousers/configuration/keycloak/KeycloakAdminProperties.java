package com.alejandro.mtousers.configuration.keycloak;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.List;

/**
 * Acceso a la Admin API de Keycloak ({@code app.keycloak.*}).
 *
 * @param authServerUrl     raíz de Keycloak, sin realm ({@code http://auth.mto.local:8082})
 * @param realm             realm que se administra y en el que vive la cuenta de servicio
 * @param adminClientId     cliente confidencial con cuenta de servicio ({@code mto-users-svc})
 * @param adminClientSecret su secreto; vacío deja arrancar (el token se pide en la primera llamada)
 *                          y hace fallar esa llamada con un 502 que dice por qué
 * @param connectTimeout    tiempo máximo para abrir la conexión
 * @param readTimeout       tiempo máximo de cada lectura del socket (no de la respuesta entera): el
 *                          de un Keycloak que acepta la conexión y no contesta. Con los otros dos
 *                          plazos, una llamada sin respuesta acaba antes de los 15 s que el gateway
 *                          espera por la petición
 * @param connectionCheckoutTimeout tiempo máximo esperando una conexión libre del pool. El cliente
 *                          no tiene ninguno por defecto: con las {@code poolSize} conexiones ocupadas
 *                          por un Keycloak lento, cada petición nueva esperaba sin límite
 * @param poolSize          conexiones simultáneas hacia Keycloak
 * @param circuitBreaker    umbrales del circuito {@code keycloak}
 * @param protectedClients  clientes cuyos roles esta API se niega a listar y a asignar. La cuenta
 *                          de servicio tiene {@code manage-users}, que en Keycloak permite mapear
 *                          cualquier rol; esta lista es lo que impide que un {@code users-roles-write}
 *                          se convierta en administrador del realm concediéndose
 *                          {@code realm-management/realm-admin}
 */
@Validated
@ConfigurationProperties(prefix = "app.keycloak")
public record KeycloakAdminProperties(
        @NotBlank String authServerUrl,
        @NotBlank String realm,
        @NotBlank String adminClientId,
        String adminClientSecret,
        @DefaultValue("2s") @NotNull Duration connectTimeout,
        @DefaultValue("8s") @NotNull Duration readTimeout,
        @DefaultValue("2s") @NotNull Duration connectionCheckoutTimeout,
        @DefaultValue("10") @Min(1) int poolSize,
        @DefaultValue @NotNull @Valid CircuitBreaker circuitBreaker,
        @DefaultValue({"realm-management", "broker", "account", "account-console", "admin-cli", "security-admin-console"})
        List<String> protectedClients
) {

    public KeycloakAdminProperties {
        authServerUrl = authServerUrl == null ? null : stripTrailingSlash(authServerUrl);
        requirePositive(connectTimeout, "app.keycloak.connect-timeout");
        requirePositive(readTimeout, "app.keycloak.read-timeout");
        requirePositive(connectionCheckoutTimeout, "app.keycloak.connection-checkout-timeout");
        protectedClients = protectedClients == null ? List.of() : List.copyOf(protectedClients);
    }

    /** Raíz de los recursos de administración del realm. */
    public String adminRealmUrl() {
        return authServerUrl + "/admin/realms/" + realm;
    }

    public boolean isProtectedClient(String clientId) {
        return clientId != null && protectedClients.contains(clientId);
    }

    /**
     * Un plazo a cero o negativo es, para el cliente HTTP, no tener plazo: mejor no arrancar. Un
     * {@code null} lo rechaza la validación, con su mensaje.
     */
    private static void requirePositive(Duration value, String property) {
        if (value != null && (value.isZero() || value.isNegative())) {
            throw new IllegalArgumentException(property + " must be a positive duration");
        }
    }

    /**
     * Umbrales del circuito {@code keycloak} ({@code app.keycloak.circuit-breaker.*}), con los mismos
     * nombres que el circuito {@code stock} de {@code mto-maintenance}. No hay {@code timeout}: el
     * circuito no corta una llamada en curso (ver {@code KeycloakAdminClientGateway}).
     *
     * @param slidingWindowSize       llamadas que se miran para decidir
     * @param minimumNumberOfCalls    llamadas mínimas antes de poder abrir
     * @param failureRateThreshold    porcentaje de fallos que abre el circuito
     * @param waitDurationInOpenState lo que pasa abierto antes de dejar probar otra vez
     */
    public record CircuitBreaker(
            @DefaultValue("10") @Min(1) int slidingWindowSize,
            @DefaultValue("5") @Min(1) int minimumNumberOfCalls,
            @DefaultValue("50") @Min(1) @Max(100) int failureRateThreshold,
            @DefaultValue("30s") @NotNull Duration waitDurationInOpenState
    ) {

        public CircuitBreaker {
            requirePositive(waitDurationInOpenState, "app.keycloak.circuit-breaker.wait-duration-in-open-state");
        }
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
