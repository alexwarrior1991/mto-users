package com.alejandro.mtousers;

import com.alejandro.mtousers.keycloak.KeycloakAdminGateway;
import com.alejandro.mtousers.messaging.NoOpUsersEventPublisher;
import com.alejandro.mtousers.messaging.UsersEventPublisher;
import com.alejandro.mtousers.service.ProfileService;
import com.alejandro.mtousers.service.RoleService;
import com.alejandro.mtousers.service.UserService;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * El contexto entero, sin Keycloak escuchando: ni el JWK Set del resource server ni el token de la
 * cuenta de servicio se piden al arrancar, así que un Keycloak caído no puede impedir el arranque.
 */
@SpringBootTest
@ActiveProfiles("test")
class MtoUsersApplicationTests {

    @Autowired
    private ApplicationContext context;

    @Test
    void contextLoadsWithoutKeycloakListening() {
        assertNotNull(context.getBean(Keycloak.class));
        assertNotNull(context.getBean(KeycloakAdminGateway.class));
        assertNotNull(context.getBean(UserService.class));
        assertNotNull(context.getBean(RoleService.class));
        assertNotNull(context.getBean(ProfileService.class));
    }

    /**
     * El circuito {@code keycloak} existe con el gateway, cerrado, y su estado sale por las metricas
     * ({@code resilience4j_circuitbreaker_state} en Prometheus).
     */
    @Test
    void theKeycloakCircuitIsRegisteredClosedAndItsStateIsAMetric() {
        CircuitBreaker circuit = context.getBean(CircuitBreakerRegistry.class).getAllCircuitBreakers().stream()
                .filter(candidate -> candidate.getName().equals("keycloak"))
                .findFirst().orElseThrow();

        assertEquals(CircuitBreaker.State.CLOSED, circuit.getState());
        assertEquals(1.0, context.getBean(MeterRegistry.class).get("resilience4j.circuitbreaker.state")
                .tag("name", "keycloak").tag("state", "closed").gauge().value());
        assertNotNull(context.getBean(MeterRegistry.class).get("resilience4j.circuitbreaker.not.permitted.calls")
                .tag("name", "keycloak").counter());
        assertNotNull(context.getBean(MeterRegistry.class).get("resilience4j.circuitbreaker.calls")
                .tag("name", "keycloak").tag("kind", "ignored").timer());
    }

    @Test
    void exactlyOneSecurityFilterChainIsRegistered() {
        assertEquals(1, context.getBeansOfType(SecurityFilterChain.class).size());
    }

    /**
     * El perfil de test apaga el broker ({@code app.rabbitmq.enabled=false}): el publicador es el
     * NoOp, nada se declara y nada intenta conectar. Con el interruptor encendido el cableado real se
     * prueba en {@code MessagingLayerTest} con un {@code ApplicationContextRunner}.
     */
    @Test
    void withoutABrokerTheEventsPublisherIsTheNoOpOne() {
        assertEquals(1, context.getBeansOfType(UsersEventPublisher.class).size());
        assertTrue(context.getBean(UsersEventPublisher.class) instanceof NoOpUsersEventPublisher);
        assertEquals(0, context.getBeansOfType(org.springframework.amqp.core.TopicExchange.class).size());
    }

    /**
     * El admin client arrastra Jackson 2 para su uso interno. El JSON de la API tiene que seguir
     * saliendo por Jackson 3, que es el de Spring MVC en Boot 4: si Boot registrara el conversor
     * JSON de Jackson 2, el {@code ProblemDetail} y los records se serializarían con otras reglas.
     * (El conversor YAML de Jackson 2 que aparece en la lista lo trae springdoc para
     * {@code /v3/api-docs.yaml}, igual que en el resto de servicios; no sirve JSON.)
     */
    @Test
    void theApiJsonIsSerializedWithJackson3AndNotWithTheJackson2ThatKeycloakBrings() {
        List<HttpMessageConverter<?>> converters = context.getBean(RequestMappingHandlerAdapter.class).getMessageConverters();

        assertTrue(converters.stream().anyMatch(JacksonJsonHttpMessageConverter.class::isInstance));
        assertFalse(converters.stream().anyMatch(converter -> converter.getClass().getSimpleName().equals("MappingJackson2HttpMessageConverter")),
                "Ningún conversor JSON de Jackson 2 para la API: " + converters);
    }

    /**
     * The deadline of {@code spring.rabbitmq.connection-timeout} reaches the factory the broker is
     * connected with: without it the RabbitMQ client waits 60 s for a host that does not route. No
     * broker is needed: the factory does not connect until somebody uses it.
     */
    @Test
    void aConnectionToTheBrokerIsNotWaitedForWithoutADeadline() {
        CachingConnectionFactory factory = context.getBean(CachingConnectionFactory.class);

        assertEquals(5000, factory.getRabbitConnectionFactory().getConnectionTimeout());
    }

}
