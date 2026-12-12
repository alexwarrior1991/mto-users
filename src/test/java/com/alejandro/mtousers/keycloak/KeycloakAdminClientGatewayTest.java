package com.alejandro.mtousers.keycloak;

import com.alejandro.mtousers.configuration.keycloak.KeycloakAdminProperties;
import com.alejandro.mtousers.dto.UserSearchCriteria;
import com.alejandro.mtousers.exception.ClientNotFoundException;
import com.alejandro.mtousers.exception.CredentialNotFoundException;
import com.alejandro.mtousers.exception.KeycloakAccessException;
import com.alejandro.mtousers.exception.KeycloakRequestException;
import com.alejandro.mtousers.exception.KeycloakUnavailableException;
import com.alejandro.mtousers.exception.KeycloakUpstreamException;
import com.alejandro.mtousers.exception.ProfileNotFoundException;
import com.alejandro.mtousers.exception.RoleNotFoundException;
import com.alejandro.mtousers.exception.SessionNotFoundException;
import com.alejandro.mtousers.exception.UserAlreadyExistsException;
import com.alejandro.mtousers.exception.UserNotFoundException;
import com.alejandro.mtousers.configuration.keycloak.KeycloakAdminClientConfiguration;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotAuthorizedException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.ServerErrorException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.apache.http.conn.ConnectionPoolTimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.ClientResource;
import org.keycloak.admin.client.resource.ClientsResource;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.admin.client.resource.RoleMappingResource;
import org.keycloak.admin.client.resource.RoleResource;
import org.keycloak.admin.client.resource.RoleScopeResource;
import org.keycloak.admin.client.resource.RolesResource;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.admin.client.resource.UsersResource;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.keycloak.representations.idm.UserSessionRepresentation;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * La traducción de lo que el admin client devuelve o lanza a las excepciones de negocio, con la
 * cadena de recursos sustituida por dobles. Lo que se ve contra un Keycloak de verdad está en
 * {@code KeycloakUsersIT}.
 */
class KeycloakAdminClientGatewayTest {

    private static final String USER_ID = "2f1c9d1e-0000-4000-8000-000000000001";

    private final Keycloak keycloak = mock(Keycloak.class);
    private final RealmResource realm = mock(RealmResource.class);
    private final UsersQueryResource usersQuery = mock(UsersQueryResource.class);
    private final UsersResource users = mock(UsersResource.class);
    private final UserResource user = mock(UserResource.class);
    private final ClientsResource clients = mock(ClientsResource.class);
    private final RolesResource realmRoles = mock(RolesResource.class);

    private KeycloakAdminClientGateway gateway;
    /** El circuito tal como lo arma la configuracion real, con sus umbrales por defecto (5 llamadas, 50 %). */
    private CircuitBreaker circuitBreaker;

    @BeforeEach
    void setUp() {
        when(keycloak.realm("mto")).thenReturn(realm);
        when(keycloak.proxy(eq(UsersQueryResource.class), any(URI.class))).thenReturn(usersQuery);
        when(realm.users()).thenReturn(users);
        when(realm.clients()).thenReturn(clients);
        when(realm.roles()).thenReturn(realmRoles);
        when(users.get(USER_ID)).thenReturn(user);
        circuitBreaker = new KeycloakAdminClientConfiguration().keycloakCircuitBreakerRegistry(properties())
                .circuitBreaker(KeycloakAdminClientConfiguration.KEYCLOAK_CIRCUIT_BREAKER);
        gateway = new KeycloakAdminClientGateway(keycloak, properties(), circuitBreaker);
    }

    @Test
    void theUsersQueryProxyPointsAtTheUsersEndpointOfTheRealm() {
        verify(keycloak).proxy(UsersQueryResource.class, URI.create("http://kc:8080/admin/realms/mto/users"));
    }

    @Test
    void searchPassesEveryFilterAndTurnsBlanksIntoNulls() {
        when(usersQuery.search("garcia", null, null, false, null, null, 20, 10, false)).thenReturn(List.of(new UserRepresentation()));
        when(usersQuery.count("garcia", null, null, false, null, null)).thenReturn(null);

        UserSearchCriteria criteria = new UserSearchCriteria("garcia", " ", "", false, null, null, 20, 10);

        assertEquals(1, gateway.searchUsers(criteria).size());
        assertEquals(0, gateway.countUsers(criteria), "Un count sin cuerpo cuenta como cero, no como error");
    }

    /** Los atributos viajan en el parametro 'q' de Keycloak, separados por espacios. */
    @Test
    void attributesTravelAsKeycloaksQueryParameter() {
        when(usersQuery.search(null, null, null, true, null, "departamento:operaciones turno:noche", 0, 20, false))
                .thenReturn(List.of(new UserRepresentation()));
        when(usersQuery.count(null, null, null, true, null, "departamento:operaciones turno:noche")).thenReturn(1);

        UserSearchCriteria criteria = new UserSearchCriteria(null, null, null, true, null,
                List.of("departamento:operaciones", "turno:noche"), 0, 20);

        assertEquals(1, gateway.searchUsers(criteria).size());
        assertEquals(1, gateway.countUsers(criteria));
    }

    @Test
    void aMissingUserIs404WhereverItIsLookedFor() {
        when(user.toRepresentation()).thenThrow(new NotFoundException());
        doThrow(new NotFoundException()).when(user).remove();
        doThrow(new NotFoundException()).when(user).update(any());
        doThrow(new NotFoundException()).when(user).resetPassword(any());

        assertThrows(UserNotFoundException.class, () -> gateway.findUser(USER_ID));
        assertThrows(UserNotFoundException.class, () -> gateway.deleteUser(USER_ID));
        assertThrows(UserNotFoundException.class, () -> gateway.updateUser(USER_ID, new UserRepresentation()));
        assertThrows(UserNotFoundException.class, () -> gateway.resetPassword(USER_ID, "Secreta.123", true));
    }

    @Test
    void creationReturnsTheIdFromTheLocationHeaderAndClosesTheResponse() {
        Response created = spy(Response.created(URI.create("http://kc:8080/admin/realms/mto/users/" + USER_ID)).build());
        when(users.create(any())).thenReturn(created);

        assertEquals(USER_ID, gateway.createUser(new UserRepresentation()));
        verify(created).close();
    }

    @Test
    void aDuplicateUserIs409WithKeycloaksOwnMessage() {
        when(users.create(any())).thenReturn(json(409, Map.of("errorMessage", "User exists with same username")));

        UserAlreadyExistsException conflict = assertThrows(UserAlreadyExistsException.class, () -> gateway.createUser(new UserRepresentation()));
        assertEquals("User exists with same username", conflict.getMessage());
    }

    @Test
    void anInvalidRepresentationIs400WithKeycloaksOwnMessage() {
        when(users.create(any())).thenReturn(json(400, Map.of("errorMessage", "error-user-attribute-required")));

        assertEquals("error-user-attribute-required",
                assertThrows(KeycloakRequestException.class, () -> gateway.createUser(new UserRepresentation())).getMessage());
    }

    /** La política de contraseñas responde con el formato OAuth ({@code error_description}) y sigue siendo un 400 del cliente. */
    @Test
    void aPasswordPolicyViolationIs400WithTheDescription() {
        doThrow(new BadRequestException(json(400, Map.of("error", "invalidPasswordMinLengthMessage",
                "error_description", "Invalid password: minimum length 8.")))).when(user).resetPassword(any());

        KeycloakRequestException rejected = assertThrows(KeycloakRequestException.class,
                () -> gateway.resetPassword(USER_ID, "corta", true));
        assertEquals("Invalid password: minimum length 8.", rejected.getMessage());
    }

    @Test
    void aRejectedServiceAccountIs502AndNamesTheClientToFix() {
        when(user.toRepresentation()).thenThrow(new NotAuthorizedException(json(401, Map.of(
                "error", "unauthorized_client", "error_description", "Invalid client or Invalid client credentials"))));

        KeycloakAccessException rejected = assertThrows(KeycloakAccessException.class, () -> gateway.findUser(USER_ID));
        assertTrue(rejected.getMessage().contains("mto-users-svc"));
        assertTrue(rejected.getMessage().contains("Invalid client or Invalid client credentials"));
    }

    @Test
    void aTokenEndpointErrorReportedAs400IsStillTheServiceAccount() {
        when(user.toRepresentation()).thenThrow(new BadRequestException(json(400, Map.of("error", "invalid_client"))));

        assertThrows(KeycloakAccessException.class, () -> gateway.findUser(USER_ID));
    }

    @Test
    void aServerErrorIs502WithTheDetail() {
        doThrow(new InternalServerErrorException(json(500, Map.of("errorMessage", "Failed to send execute actions email"))))
                .when(user).executeActionsEmail(any(), any(), any(), anyList());

        KeycloakUpstreamException failure = assertThrows(KeycloakUpstreamException.class,
                () -> gateway.executeActionsEmail(USER_ID, List.of("UPDATE_PASSWORD"), null, null, null));
        assertTrue(failure.getMessage().contains("HTTP 500"));
        assertTrue(failure.getMessage().contains("Failed to send execute actions email"));
    }

    /**
     * El cuerpo de error tiene dos formas —{@code errorMessage} de la Admin API y
     * {@code error}/{@code error_description} del endpoint de token— y ninguna puede hacer fallar
     * la traduccion: lo que no se pueda leer deja el detalle vacio y la respuesta se cierra igual.
     * Sin esto, un Keycloak detras de un proxy que devuelva HTML acabaria en un 500 propio.
     */
    @Test
    void theErrorBodyIsReadInItsTwoShapesAndNeverThrows() {
        assertNull(KeycloakAdminClientGateway.readError(null));

        Response noEntity = mock(Response.class);
        when(noEntity.hasEntity()).thenReturn(false);
        assertNull(KeycloakAdminClientGateway.readError(noEntity));
        verify(noEntity).close();

        Response unreadable = mock(Response.class);
        when(unreadable.hasEntity()).thenReturn(true);
        when(unreadable.readEntity(Map.class)).thenThrow(new ProcessingException("no es JSON"));
        assertNull(KeycloakAdminClientGateway.readError(unreadable));
        verify(unreadable).close();

        Response empty = mock(Response.class);
        when(empty.hasEntity()).thenReturn(true);
        when(empty.readEntity(Map.class)).thenReturn(null);
        assertNull(KeycloakAdminClientGateway.readError(empty));

        assertEquals("User exists with same username",
                KeycloakAdminClientGateway.readError(json(409, Map.of("errorMessage", "User exists with same username"))).detail());

        KeycloakAdminClientGateway.KeycloakError oauth = KeycloakAdminClientGateway.readError(
                json(400, Map.of("error", "invalid_client", "error_description", "Invalid client credentials")));
        assertTrue(oauth.isOAuthClientError());
        assertEquals("Invalid client credentials", oauth.detail(), "El detalle sale de error_description cuando no hay errorMessage");

        KeycloakAdminClientGateway.KeycloakError other = new KeycloakAdminClientGateway.KeycloakError(null, "unknown_thing", null);
        assertFalse(other.isOAuthClientError(), "Un 'error' que no es de cliente OAuth no acusa a la cuenta de servicio");
        assertEquals("unknown_thing", other.detail(), "Y sin descripcion el detalle es el propio codigo");
    }

    @Test
    void noAnswerIs503() {
        when(user.toRepresentation()).thenThrow(new ProcessingException(new ConnectException("Connection refused")));

        KeycloakUnavailableException unavailable = assertThrows(KeycloakUnavailableException.class, () -> gateway.findUser(USER_ID));
        assertTrue(unavailable.getMessage().contains("Connection refused"));

        // La causa de verdad puede estar dos niveles mas abajo y no traer mensaje: entonces vale su
        // nombre, que sigue diciendo que paso, en vez de un "null" en el 503.
        // Re-estubar con when(...) invocaria el metodo ya estubado, que lanzaria: doThrow no.
        doThrow(new ProcessingException(new IOException(new SocketTimeoutException()))).when(user).toRepresentation();
        assertTrue(assertThrows(KeycloakUnavailableException.class, () -> gateway.findUser(USER_ID))
                .getMessage().contains("SocketTimeoutException"));
    }

    /**
     * Con Keycloak caido, tras los umbrales el circuito abre y la llamada siguiente es el mismo
     * 503 KC-503 sin tocar a Keycloak: ni un hilo ni una conexion del pool esperando su plazo.
     */
    @Test
    void aKeycloakThatDoesNotAnswerOpensTheCircuitAndTheNextCallIs503WithoutCallingIt() {
        when(user.toRepresentation()).thenThrow(new ProcessingException(new SocketTimeoutException("Read timed out")));

        for (int call = 0; call < 5; call++) {
            assertThrows(KeycloakUnavailableException.class, () -> gateway.findUser(USER_ID));
        }
        assertEquals(CircuitBreaker.State.OPEN, circuitBreaker.getState());

        KeycloakUnavailableException open = assertThrows(KeycloakUnavailableException.class, () -> gateway.findUser(USER_ID));

        assertEquals("KC-503", open.getErrorCode());
        assertInstanceOf(CallNotPermittedException.class, open.getCause());
        verify(user, times(5)).toRepresentation();
        // Una mutacion tampoco sale: no se intenta nada contra un Keycloak que no contesta.
        assertThrows(KeycloakUnavailableException.class, () -> gateway.deleteUser(USER_ID));
        verify(user, never()).remove();
    }

    /**
     * Un 502, un 503 o un 504 son Keycloak (o su proxy) diciendo que no esta: abren el circuito
     * como la falta de respuesta. Un 500 no: es la respuesta a una peticion concreta. El correo de
     * acciones en un realm sin SMTP es siempre un 500 (502 {@code KC-502} hacia fuera), y contado
     * como caida, el tercero dejaba toda la administracion en 503 {@code KC-503} durante 30 s.
     */
    @Test
    void a500OfOneRequestLeavesTheCircuitClosedAndARepeated503OpensIt() {
        UserRepresentation ana = user("ana");
        when(user.toRepresentation()).thenReturn(ana);
        doThrow(new InternalServerErrorException(json(500, Map.of("errorMessage", "Failed to send execute actions email"))))
                .when(user).executeActionsEmail(any(), any(), any(), anyList());

        for (int attempt = 0; attempt < 3; attempt++) {
            assertSame(ana, gateway.findUser(USER_ID));
            KeycloakUpstreamException failure = assertThrows(KeycloakUpstreamException.class,
                    () -> gateway.executeActionsEmail(USER_ID, List.of("UPDATE_PASSWORD"), null, null, null));
            assertFalse(KeycloakAdminClientGateway.isOutage(failure), "Un 500 es una respuesta, no una caida");
        }

        assertEquals(CircuitBreaker.State.CLOSED, circuitBreaker.getState());
        assertEquals(0, circuitBreaker.getMetrics().getNumberOfFailedCalls(), "El 500: ni fallo ni exito");
        assertEquals(3, circuitBreaker.getMetrics().getNumberOfSuccessfulCalls());
        assertSame(ana, gateway.findUser(USER_ID));

        circuitBreaker.reset();
        int[] gatewayStatuses = {503, 502, 504, 503, 503};
        when(user.toRepresentation()).thenAnswer(invocation -> {
            throw new ServerErrorException(json(gatewayStatuses[(int) circuitBreaker.getMetrics().getNumberOfFailedCalls()],
                    Map.of()));
        });
        for (int call = 0; call < gatewayStatuses.length; call++) {
            assertThrows(KeycloakUpstreamException.class, () -> gateway.findUser(USER_ID));
        }

        assertEquals(CircuitBreaker.State.OPEN, circuitBreaker.getState());
        KeycloakUnavailableException open = assertThrows(KeycloakUnavailableException.class, () -> gateway.findUser(USER_ID));
        assertInstanceOf(CallNotPermittedException.class, open.getCause());
    }

    /**
     * Un 404, un 409, un 400, un estado sin traduccion que no es 502, 503 ni 504 o la cuenta de servicio
     * rechazada son Keycloak respondiendo: el circuito los ignora y no abre por muchos que lleguen.
     */
    @Test
    void theAnswersOfKeycloakThatAreNotAnOutageNeverOpenTheCircuit() {
        when(user.toRepresentation()).thenThrow(new NotFoundException());
        when(users.create(any())).thenReturn(json(409, Map.of("errorMessage", "User exists with same username")));
        doThrow(new BadRequestException(json(400, Map.of("error", "invalidPasswordMinLengthMessage"))))
                .when(user).resetPassword(any());
        doThrow(new ClientErrorException(json(405, Map.of()))).when(user).logout();
        doThrow(new NotAuthorizedException(json(401, Map.of("error", "invalid_client")))).when(user).remove();

        for (int call = 0; call < 20; call++) {
            assertThrows(UserNotFoundException.class, () -> gateway.findUser(USER_ID));
            assertThrows(UserAlreadyExistsException.class, () -> gateway.createUser(user("ana")));
            assertThrows(KeycloakRequestException.class, () -> gateway.resetPassword(USER_ID, "x", false));
            assertThrows(KeycloakUpstreamException.class, () -> gateway.logoutUser(USER_ID));
            assertThrows(KeycloakAccessException.class, () -> gateway.deleteUser(USER_ID));
        }

        assertEquals(CircuitBreaker.State.CLOSED, circuitBreaker.getState());
        assertEquals(0, circuitBreaker.getMetrics().getNumberOfFailedCalls());
        assertEquals(0, circuitBreaker.getMetrics().getNumberOfSuccessfulCalls(), "Ignoradas: ni fallo ni exito");
        verify(user, times(20)).toRepresentation();
    }

    /**
     * Con el pool de conexiones ocupado por un Keycloak que no contesta, la peticion siguiente
     * esperaba una conexion libre sin plazo (RESTEasy no pone ninguno por defecto). Con {@code
     * app.keycloak.connection-checkout-timeout} es 503 dentro de ese plazo, sin esperar a que la
     * primera agote el suyo.
     */
    @Test
    void aBusyConnectionPoolIs503WithinTheCheckoutTimeoutInsteadOfWaitingForAConnection() throws Exception {
        CountDownLatch firstCallArrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/realms/mto/protocol/openid-connect/token", exchange -> respond(exchange, 200,
                "{\"access_token\":\"the-token\",\"token_type\":\"Bearer\",\"expires_in\":300}"));
        server.createContext("/admin/realms/mto/users/", exchange -> {
            firstCallArrived.countDown();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.start();
        KeycloakAdminProperties properties = properties("http://127.0.0.1:" + server.getAddress().getPort(),
                Duration.ofSeconds(4), Duration.ofMillis(300), 1);
        Keycloak client = new KeycloakAdminClientConfiguration().keycloakAdminClient(properties);
        try {
            KeycloakAdminClientGateway wired = wiredGateway(client, properties);
            Thread first = Thread.ofVirtual().start(() -> assertThrows(KeycloakUnavailableException.class, () -> wired.findUser("first")));
            assertTrue(firstCallArrived.await(5, TimeUnit.SECONDS), "The first call never reached Keycloak");

            KeycloakUnavailableException busy = assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> assertThrows(KeycloakUnavailableException.class, () -> wired.findUser("second")),
                    "The call waits for a pooled connection without a timeout");

            assertEquals("KC-503", busy.getErrorCode());
            assertTrue(causedBy(busy, ConnectionPoolTimeoutException.class), "It is the pool that had no connection: " + busy);
            release.countDown();
            first.join(Duration.ofSeconds(10));
        } finally {
            release.countDown();
            client.close();
            server.stop(0);
        }
    }

    /**
     * El token de la cuenta de servicio lo pide el admin client con el mismo cliente HTTP: un
     * Keycloak que acepta la conexion y no contesta al pedirselo es 503 dentro de {@code
     * app.keycloak.read-timeout}, no una peticion colgada.
     */
    @Test
    void aKeycloakThatAcceptsTheTokenRequestAndNeverAnswersIs503WithinTheReadTimeout() throws Exception {
        try (ServerSocket mute = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            KeycloakAdminProperties properties = properties("http://127.0.0.1:" + mute.getLocalPort(),
                    Duration.ofMillis(300), Duration.ofMillis(300), 2);
            Keycloak client = new KeycloakAdminClientConfiguration().keycloakAdminClient(properties);
            try {
                KeycloakAdminClientGateway wired = wiredGateway(client, properties);

                KeycloakUnavailableException down = assertTimeoutPreemptively(Duration.ofSeconds(5),
                        () -> assertThrows(KeycloakUnavailableException.class, () -> wired.findUser(USER_ID)),
                        "The token request of the admin client has no timeout");

                assertTrue(causedBy(down, SocketTimeoutException.class), "It is the read that timed out: " + down);
            } finally {
                client.close();
            }
        }
    }

    /** Un plazo a cero o negativo es, para el cliente HTTP, no tener plazo: no se arranca con el. */
    @Test
    void aTimeoutOfTheAdminClientThatIsNoneStopsTheStartup() {
        assertThrows(IllegalArgumentException.class,
                () -> properties("http://kc:8080", Duration.ZERO, Duration.ofSeconds(2), 10));
        assertThrows(IllegalArgumentException.class,
                () -> properties("http://kc:8080", Duration.ofSeconds(8), Duration.ofSeconds(-1), 10));
    }

    @Test
    void resetPasswordBuildsAPasswordCredential() {
        gateway.resetPassword(USER_ID, "Secreta.123", false);

        ArgumentCaptor<CredentialRepresentation> credential = ArgumentCaptor.forClass(CredentialRepresentation.class);
        verify(user).resetPassword(credential.capture());
        assertEquals(CredentialRepresentation.PASSWORD, credential.getValue().getType());
        assertEquals("Secreta.123", credential.getValue().getValue());
        assertEquals(false, credential.getValue().isTemporary());
    }

    @Test
    void actionsEmailPassesClientRedirectAndLifespan() {
        gateway.executeActionsEmail(USER_ID, List.of("UPDATE_PASSWORD", "VERIFY_EMAIL"), 3600, "mto-frontend", "http://localhost:4200/");
        gateway.executeActionsEmail(USER_ID, List.of("VERIFY_EMAIL"), null, "", null);

        verify(user).executeActionsEmail("mto-frontend", "http://localhost:4200/", 3600, List.of("UPDATE_PASSWORD", "VERIFY_EMAIL"));
        verify(user).executeActionsEmail(null, null, null, List.of("VERIFY_EMAIL"));
    }

    @Test
    void clientsAreFoundByExactClientIdOr404() {
        ClientRepresentation stock = client("uuid-stock", "mto-stock-api");
        when(clients.findByClientId("mto-stock-api")).thenReturn(List.of(stock));
        when(clients.findByClientId("mto-nope")).thenReturn(List.of());

        assertSame(stock, gateway.findClient("mto-stock-api"));
        assertThrows(ClientNotFoundException.class, () -> gateway.findClient("mto-nope"));
    }

    @Test
    void clientRoleMappingsGoToTheClientLevelOfTheUser() {
        RoleMappingResource mappings = mock(RoleMappingResource.class);
        RoleScopeResource clientLevel = mock(RoleScopeResource.class);
        when(user.roles()).thenReturn(mappings);
        when(mappings.clientLevel("uuid-stock")).thenReturn(clientLevel);
        List<RoleRepresentation> roles = List.of(role("r1", "stock-read"));

        gateway.addClientRoles(USER_ID, "uuid-stock", roles);
        gateway.removeClientRoles(USER_ID, "uuid-stock", roles);

        verify(clientLevel).add(roles);
        verify(clientLevel).remove(roles);
    }

    @Test
    void realmRoleMappingsGoToTheRealmLevelOfTheUserAndAMissingUserIs404() {
        RoleMappingResource mappings = mock(RoleMappingResource.class);
        RoleScopeResource realmLevel = mock(RoleScopeResource.class);
        when(user.roles()).thenReturn(mappings);
        when(mappings.realmLevel()).thenReturn(realmLevel);
        List<RoleRepresentation> roles = List.of(role("p1", "mto-users-viewer"));
        doThrow(new NotFoundException()).when(realmLevel).remove(roles);

        gateway.addRealmRoles(USER_ID, roles);
        verify(realmLevel).add(roles);

        assertThrows(UserNotFoundException.class, () -> gateway.removeRealmRoles(USER_ID, roles));
    }

    @Test
    void aMissingRealmRoleIsAMissingProfile() {
        RoleResource roleResource = mock(RoleResource.class);
        when(realmRoles.get("mto-nope")).thenReturn(roleResource);
        when(roleResource.toRepresentation()).thenThrow(new NotFoundException());

        assertThrows(ProfileNotFoundException.class, () -> gateway.findRealmRole("mto-nope"));
    }

    @Test
    void clientRolesAreListedThroughTheClientResource() {
        ClientResource clientResource = mock(ClientResource.class);
        RolesResource clientRoles = mock(RolesResource.class);
        when(clients.get("uuid-stock")).thenReturn(clientResource);
        when(clientResource.roles()).thenReturn(clientRoles);
        when(clientRoles.list()).thenReturn(List.of(role("r1", "stock-read")));

        assertEquals("stock-read", gateway.listClientRoles("uuid-stock").getFirst().getName());
    }

    @Test
    void roleMembersAreAskedWithoutTheBriefRepresentationAndAMissingRoleIs404() {
        ClientResource clientResource = mock(ClientResource.class);
        RolesResource clientRoles = mock(RolesResource.class);
        RoleResource roleResource = mock(RoleResource.class);
        RoleResource missing = mock(RoleResource.class);
        when(clients.get("uuid-stock")).thenReturn(clientResource);
        when(clientResource.roles()).thenReturn(clientRoles);
        when(clientRoles.get("stock-read")).thenReturn(roleResource);
        when(clientRoles.get("stock-fly")).thenReturn(missing);
        when(roleResource.getUserMembers(false, 0, 20)).thenReturn(List.of(user("ana.uno")));
        when(missing.getUserMembers(false, 0, 20)).thenThrow(new NotFoundException());

        assertEquals("ana.uno", gateway.listClientRoleMembers("uuid-stock", "stock-read", 0, 20).getFirst().getUsername());
        assertThrows(RoleNotFoundException.class, () -> gateway.listClientRoleMembers("uuid-stock", "stock-fly", 0, 20));
    }

    @Test
    void realmRoleMembersUseTheSameEndpointAndAMissingRoleIsAMissingProfile() {
        RoleResource roleResource = mock(RoleResource.class);
        RoleResource missing = mock(RoleResource.class);
        when(realmRoles.get("mto-users-viewer")).thenReturn(roleResource);
        when(realmRoles.get("mto-nope")).thenReturn(missing);
        when(roleResource.getUserMembers(false, 5, 10)).thenReturn(List.of(user("ana.uno")));
        when(missing.getUserMembers(false, 0, 20)).thenThrow(new NotFoundException());

        assertEquals(1, gateway.listRealmRoleMembers("mto-users-viewer", 5, 10).size());
        assertThrows(ProfileNotFoundException.class, () -> gateway.listRealmRoleMembers("mto-nope", 0, 20));
    }

    @Test
    void sessionsAreReadFromTheUserAndClosedOneByOneOnTheRealm() {
        UserSessionRepresentation session = new UserSessionRepresentation();
        session.setId("session-1");
        when(user.getUserSessions()).thenReturn(List.of(session));

        assertEquals("session-1", gateway.listUserSessions(USER_ID).getFirst().getId());

        gateway.logoutUser(USER_ID);
        verify(user).logout();

        gateway.deleteSession("session-1", false);
        verify(realm).deleteSession("session-1", false);
    }

    /**
     * Keycloak no tiene «las sesiones offline de este usuario»: hay que preguntar cliente a
     * cliente, y el indice de que clientes preguntar son los consentimientos, donde cada token
     * offline deja una concesion con clave 'Offline Token'. Los mapas sin tipar que devuelve el
     * admin client se traducen aqui y no salen del paquete.
     */
    @Test
    void theClientsWithAnOfflineTokenComeFromTheConsentsAndTheRestIsIgnored() {
        when(user.getConsents()).thenReturn(List.of(
                Map.of("clientId", "mto-frontend", "additionalGrants", List.of(
                        Map.of("client", "uuid-frontend", "key", "Offline Token"),
                        Map.of("client", "uuid-frontend", "key", "Something Else"))),
                Map.of("clientId", "mto-otro", "additionalGrants", List.of(
                        Map.of("client", "uuid-otro", "key", "Offline Token"))),
                Map.of("clientId", "mto-sin-offline", "grantedClientScopes", List.of("profile")),
                Map.of("clientId", "mto-raro", "additionalGrants", "esto no es una lista")));

        assertEquals(List.of("uuid-frontend", "uuid-otro"), gateway.findClientsWithOfflineTokens(USER_ID));

        UserSessionRepresentation offline = new UserSessionRepresentation();
        offline.setId("offline-1");
        when(user.getOfflineSessions("uuid-frontend")).thenReturn(List.of(offline));
        assertEquals("offline-1", gateway.listOfflineSessions(USER_ID, "uuid-frontend").getFirst().getId());

        gateway.deleteSession("offline-1", true);
        verify(realm).deleteSession("offline-1", true);
    }

    @Test
    void credentialsAreReadAndRemovedThroughTheUser() {
        CredentialRepresentation password = new CredentialRepresentation();
        password.setId("cred-1");
        password.setType(CredentialRepresentation.PASSWORD);
        when(user.credentials()).thenReturn(List.of(password));

        assertEquals("cred-1", gateway.listCredentials(USER_ID).getFirst().getId());

        gateway.deleteCredential(USER_ID, "cred-1");
        verify(user).removeCredential("cred-1");
    }

    @Test
    void aCredentialThatIsNotThereIs404AndAMissingUserKeepsBeingAUserProblem() {
        doThrow(new NotFoundException()).when(user).removeCredential("gone");
        when(user.credentials()).thenThrow(new NotFoundException());
        when(user.getConsents()).thenThrow(new NotFoundException());
        when(user.getOfflineSessions("uuid-frontend")).thenThrow(new NotFoundException());

        assertThrows(CredentialNotFoundException.class, () -> gateway.deleteCredential(USER_ID, "gone"));
        assertThrows(UserNotFoundException.class, () -> gateway.listCredentials(USER_ID));
        assertThrows(UserNotFoundException.class, () -> gateway.findClientsWithOfflineTokens(USER_ID));
        assertThrows(UserNotFoundException.class, () -> gateway.listOfflineSessions(USER_ID, "uuid-frontend"));
    }

    @Test
    void aSessionThatIsNoLongerThereIs404AndAMissingUserKeepsBeingAUserProblem() {
        doThrow(new NotFoundException()).when(realm).deleteSession("gone", false);
        doThrow(new NotFoundException()).when(realm).deleteSession("gone", true);
        when(user.getUserSessions()).thenThrow(new NotFoundException());
        doThrow(new NotFoundException()).when(user).logout();

        assertThrows(SessionNotFoundException.class, () -> gateway.deleteSession("gone", false));
        assertThrows(SessionNotFoundException.class, () -> gateway.deleteSession("gone", true),
                "Una sesion offline que ya no esta es el mismo 404");
        assertThrows(UserNotFoundException.class, () -> gateway.listUserSessions(USER_ID));
        assertThrows(UserNotFoundException.class, () -> gateway.logoutUser(USER_ID));
    }

    private static UserRepresentation user(String username) {
        UserRepresentation user = new UserRepresentation();
        user.setUsername(username);
        return user;
    }

    private static KeycloakAdminProperties properties() {
        return properties("http://kc:8080/", Duration.ofSeconds(10), Duration.ofSeconds(2), 10);
    }

    private static KeycloakAdminProperties properties(String authServerUrl, Duration readTimeout, Duration checkoutTimeout, int poolSize) {
        return new KeycloakAdminProperties(authServerUrl, "mto", "mto-users-svc", "secret",
                Duration.ofSeconds(2), readTimeout, checkoutTimeout, poolSize,
                new KeycloakAdminProperties.CircuitBreaker(10, 5, 50, Duration.ofSeconds(30)), List.of("realm-management"));
    }

    /** El gateway como lo arma la configuracion real: su cliente HTTP con sus plazos y su circuito. */
    private static KeycloakAdminClientGateway wiredGateway(Keycloak client, KeycloakAdminProperties properties) {
        KeycloakAdminClientConfiguration configuration = new KeycloakAdminClientConfiguration();
        return (KeycloakAdminClientGateway) configuration.keycloakAdminGateway(client, properties,
                configuration.keycloakCircuitBreakerRegistry(properties));
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (exchange) {
            exchange.getResponseBody().write(body);
        }
    }

    private static boolean causedBy(Throwable failure, Class<? extends Throwable> type) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private static Response json(int status, Map<String, String> body) {
        return Response.status(status).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build();
    }

    private static ClientRepresentation client(String uuid, String clientId) {
        ClientRepresentation client = new ClientRepresentation();
        client.setId(uuid);
        client.setClientId(clientId);
        return client;
    }

    private static RoleRepresentation role(String id, String name) {
        RoleRepresentation role = new RoleRepresentation();
        role.setId(id);
        role.setName(name);
        return role;
    }
}
