package com.alejandro.mtousers.configuration.keycloak;

import com.alejandro.mtousers.keycloak.KeycloakAdminClientGateway;
import com.alejandro.mtousers.keycloak.KeycloakAdminGateway;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.binder.MeterBinder;
import jakarta.ws.rs.client.Client;
import org.keycloak.OAuth2Constants;
import org.keycloak.admin.client.JacksonProvider;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.KeycloakBuilder;
import org.keycloak.admin.client.spi.ResteasyClientClassicProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

/**
 * El cliente de la Admin API de Keycloak, con la cuenta de servicio de este servicio.
 *
 * <p>Se usa el cliente oficial ({@code keycloak-admin-client}) y no un {@code RestClient} propio: la
 * superficie que hace falta —usuarios, credenciales, clientes, roles, role-mappings y compuestos—
 * ya viene tipada y la biblioteca gestiona sola el token de {@code client_credentials}, incluida
 * su renovación. Ninguna clase suya sale de {@code keycloak/} y {@code mapper/}: el resto de la
 * aplicación habla con {@link KeycloakAdminGateway}.</p>
 *
 * <p>Crear el bean no toca la red: el token se pide en la primera llamada, así que la aplicación
 * arranca aunque Keycloak no esté listo, igual que el resource server con su JWK Set.</p>
 *
 * <p>El cliente HTTP se construye aquí para fijar los timeouts, que el builder de la biblioteca no
 * expone: conectar, cada lectura del socket y esperar una conexión libre del pool. Este último no
 * tiene valor por defecto en RESTEasy ({@code connectionCheckoutTimeoutMs = -1}, que deja el
 * {@code connectionRequestTimeout} de Apache HttpClient sin plazo): con el pool ocupado por un
 * Keycloak lento, cada petición nueva esperaba sin límite. El token de la cuenta de servicio lo
 * pide el {@code TokenManager} de la biblioteca con este mismo cliente, así que queda bajo los
 * mismos tres plazos. Se parte de su propio builder ({@code createClientBuilder()}) y se registra su
 * {@code JacksonProvider}, que es el que tolera campos desconocidos: un Keycloak más nuevo que la
 * biblioteca añade campos a las representaciones, y sin ese proveedor cada respuesta sería un
 * error de deserialización.</p>
 */
@Configuration
@EnableConfigurationProperties(KeycloakAdminProperties.class)
public class KeycloakAdminClientConfiguration {

    private static final Logger LOGGER = LoggerFactory.getLogger(KeycloakAdminClientConfiguration.class);

    public static final String KEYCLOAK_CIRCUIT_BREAKER = "keycloak";

    @Bean(destroyMethod = "close")
    public Keycloak keycloakAdminClient(KeycloakAdminProperties properties) {
        if (properties.adminClientSecret() == null || properties.adminClientSecret().isBlank()) {
            LOGGER.warn("app.keycloak.admin-client-secret is empty: every call to the Keycloak Admin API will fail "
                    + "until the secret of client '{}' is configured", properties.adminClientId());
        }

        Client client = ResteasyClientClassicProvider.createClientBuilder()
                .register(JacksonProvider.class, 100)
                .connectTimeout(properties.connectTimeout().toMillis(), TimeUnit.MILLISECONDS)
                .readTimeout(properties.readTimeout().toMillis(), TimeUnit.MILLISECONDS)
                .connectionCheckoutTimeout(properties.connectionCheckoutTimeout().toMillis(), TimeUnit.MILLISECONDS)
                .connectionPoolSize(properties.poolSize())
                .build();

        return KeycloakBuilder.builder()
                .serverUrl(properties.authServerUrl())
                .realm(properties.realm())
                .grantType(OAuth2Constants.CLIENT_CREDENTIALS)
                .clientId(properties.adminClientId())
                .clientSecret(properties.adminClientSecret())
                .resteasyClient(client)
                .build();
    }

    /**
     * El circuito {@code keycloak}, con los umbrales de {@code app.keycloak.circuit-breaker}. Es el
     * de Resilience4j tal cual, no el de Spring Cloud CircuitBreaker que usan {@code mto-maintenance}
     * y {@code mto-notification}: aquel corre cada llamada en otro hilo bajo un {@code TimeLimiter}
     * y la abandona al vencer, y aquí una mutación abandonada no se sabe si Keycloak la aplicó.
     *
     * <p>Solo cuenta como fallo lo que dice que Keycloak no está ({@link
     * KeycloakAdminClientGateway#isOutage}); una respuesta de negocio (404, 409, 400), la cuenta de
     * servicio rechazada o un 500 de una petición concreta se ignoran, ni fallo ni éxito.</p>
     */
    @Bean
    public CircuitBreakerRegistry keycloakCircuitBreakerRegistry(KeycloakAdminProperties properties) {
        KeycloakAdminProperties.CircuitBreaker settings = properties.circuitBreaker();
        return CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(settings.slidingWindowSize())
                .minimumNumberOfCalls(settings.minimumNumberOfCalls())
                .failureRateThreshold(settings.failureRateThreshold())
                .waitDurationInOpenState(settings.waitDurationInOpenState())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .ignoreException(failure -> !KeycloakAdminClientGateway.isOutage(failure))
                .build());
    }

    /** El estado y los recuentos del circuito en {@code /actuator/prometheus} ({@code resilience4j_circuitbreaker_*}). */
    @Bean
    public MeterBinder keycloakCircuitBreakerMetrics(CircuitBreakerRegistry keycloakCircuitBreakerRegistry) {
        return TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(keycloakCircuitBreakerRegistry);
    }

    @Bean
    public KeycloakAdminGateway keycloakAdminGateway(Keycloak keycloakAdminClient, KeycloakAdminProperties properties,
                                                     CircuitBreakerRegistry keycloakCircuitBreakerRegistry) {
        return new KeycloakAdminClientGateway(keycloakAdminClient, properties,
                keycloakCircuitBreakerRegistry.circuitBreaker(KEYCLOAK_CIRCUIT_BREAKER));
    }
}
