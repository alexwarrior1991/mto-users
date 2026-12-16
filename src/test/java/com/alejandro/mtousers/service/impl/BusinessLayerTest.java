package com.alejandro.mtousers.service.impl;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alejandro.mtousers.configuration.keycloak.KeycloakAdminProperties;
import com.alejandro.mtousers.configuration.profiles.ProfileProperties;
import com.alejandro.mtousers.configuration.security.CurrentUserService;
import com.alejandro.mtousers.dto.ClientRoleAssignment;
import com.alejandro.mtousers.dto.CreateUserRequest;
import com.alejandro.mtousers.dto.ExecuteActionsEmailRequest;
import com.alejandro.mtousers.dto.PageResponse;
import com.alejandro.mtousers.dto.ProfileResponse;
import com.alejandro.mtousers.dto.ProfileSummaryResponse;
import com.alejandro.mtousers.dto.RequiredAction;
import com.alejandro.mtousers.dto.ResetPasswordRequest;
import com.alejandro.mtousers.dto.RoleNamesRequest;
import com.alejandro.mtousers.dto.UpdateUserRequest;
import com.alejandro.mtousers.dto.UserCredentialResponse;
import com.alejandro.mtousers.dto.UserResponse;
import com.alejandro.mtousers.dto.UserRolesResponse;
import com.alejandro.mtousers.dto.UserSearchCriteria;
import com.alejandro.mtousers.dto.UserSessionResponse;
import com.alejandro.mtousers.exception.CredentialNotFoundException;
import com.alejandro.mtousers.exception.InvalidSearchException;
import com.alejandro.mtousers.exception.KeycloakUnavailableException;
import com.alejandro.mtousers.exception.ProfileNotFoundException;
import com.alejandro.mtousers.exception.ProtectedClientException;
import com.alejandro.mtousers.exception.RoleNotFoundException;
import com.alejandro.mtousers.exception.SelfAdministrationException;
import com.alejandro.mtousers.exception.ServiceAccountProtectedException;
import com.alejandro.mtousers.exception.SessionNotFoundException;
import com.alejandro.mtousers.keycloak.KeycloakAdminGateway;
import com.alejandro.mtousers.keycloak.ServiceAccounts;
import com.alejandro.mtousers.mapper.ProfileMapper;
import com.alejandro.mtousers.mapper.RoleMapper;
import com.alejandro.mtousers.mapper.UserMapper;
import com.alejandro.mtousers.messaging.SensitiveKeys;
import com.alejandro.mtousers.messaging.UsersEventPublisher;
import com.alejandro.mtousers.service.AdminAuditLog;
import com.alejandro.mtousers.service.AdminAuditLog.AdminAction;
import com.alejandro.mtousers.service.ProfileService;
import com.alejandro.mtousers.service.RoleService;
import com.alejandro.mtousers.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.ClientMappingsRepresentation;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.MappingsRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.keycloak.representations.idm.UserSessionRepresentation;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Los tres servicios con la puerta a Keycloak sustituida por un doble y los mappers reales. La
 * auditoría se comprueba leyendo lo que el logger de auditoría escribió, y el evento hacia
 * {@code mto-notification} recogiendo lo que el publicador recibió: una línea y un evento por
 * acción, con la misma información, y nunca una contraseña en ninguno de los dos.
 */
class BusinessLayerTest {

    private static final String USER_ID = "2f1c9d1e-0000-4000-8000-000000000001";
    private static final String ACTOR_ID = "7a000000-0000-4000-8000-0000000000aa";
    private static final String SERVICE_ACCOUNT_ID = "5e000000-0000-4000-8000-0000000000cc";

    private final KeycloakAdminGateway keycloak = mock(KeycloakAdminGateway.class);
    private final RecordingPublisher events = new RecordingPublisher();
    private final AdminAuditLog audit = new AdminAuditLog(new CurrentUserService(), events);
    private final TargetUserPolicy policy = new TargetUserPolicy(keycloak, new CurrentUserService());
    private final ListAppender<ILoggingEvent> auditLines = new ListAppender<>();

    private final UserServiceImpl userService = new UserServiceImpl(keycloak, Mappers.getMapper(UserMapper.class), audit, policy);
    private final RoleServiceImpl roleService = new RoleServiceImpl(keycloak, keycloakProperties(),
            Mappers.getMapper(RoleMapper.class), Mappers.getMapper(UserMapper.class), audit, policy);
    private final ProfileServiceImpl profileService = new ProfileServiceImpl(keycloak,
            new ProfileProperties("mto-", List.of("mto-internal")), Mappers.getMapper(ProfileMapper.class),
            Mappers.getMapper(UserMapper.class), audit, policy);

    @BeforeEach
    void captureAuditLog() {
        auditLines.start();
        ((Logger) LoggerFactory.getLogger("com.alejandro.mtousers.audit")).addAppender(auditLines);
    }

    @AfterEach
    void releaseAuditLog() {
        ((Logger) LoggerFactory.getLogger("com.alejandro.mtousers.audit")).detachAppender(auditLines);
        SecurityContextHolder.clearContext();
    }

    // --- Usuarios ---------------------------------------------------------------------------------

    @Test
    void searchReturnsThePageWithTheTotalFromCount() {
        UserSearchCriteria criteria = new UserSearchCriteria("ana", null, null, true, null, null, 0, 20);
        when(keycloak.searchUsers(criteria)).thenReturn(List.of(user("ana.uno"), user("ana.dos")));
        when(keycloak.countUsers(criteria)).thenReturn(42);

        PageResponse<UserResponse> page = userService.search(criteria);

        assertEquals(2, page.content().size());
        assertEquals("ana.uno", page.content().getFirst().username());
        assertEquals(42, page.total());
        assertEquals(20, page.max());
    }

    /**
     * Keycloak descarta 'q' cuando llega con 'search', asi que la combinacion devolveria usuarios
     * que no tienen el atributo pedido. Se corta antes de preguntar.
     */
    @Test
    void searchingByTextAndByAttributeAtOnceIsRejectedInsteadOfAnsweringSomethingElse() {
        UserSearchCriteria both = new UserSearchCriteria("ana", null, null, null, null, List.of("departamento:ops"), 0, 20);

        InvalidSearchException rejected = assertThrows(InvalidSearchException.class, () -> userService.search(both));
        assertTrue(rejected.getMessage().contains("cannot be combined"));
        verify(keycloak, never()).searchUsers(any());

        // Un 'search' en blanco no cuenta como busqueda: el formulario que manda el parametro vacio
        // no puede quedarse sin el filtro por atributo.
        UserSearchCriteria blankSearch = new UserSearchCriteria("   ", null, null, null, null, List.of("departamento:ops"), 0, 20);
        assertFalse(blankSearch.hasSearch());
        when(keycloak.searchUsers(blankSearch)).thenReturn(List.of(user("ops.uno")));
        when(keycloak.countUsers(blankSearch)).thenReturn(1);
        assertEquals(1, userService.search(blankSearch).total());

        // Cada uno por su lado si vale, y el filtro por atributo tambien con username o enabled.
        UserSearchCriteria byAttribute = new UserSearchCriteria(null, null, null, true, null, List.of("departamento:ops"), 0, 20);
        when(keycloak.searchUsers(byAttribute)).thenReturn(List.of(user("ops.uno")));
        when(keycloak.countUsers(byAttribute)).thenReturn(1);
        assertEquals("ops.uno", userService.search(byAttribute).content().getFirst().username());
        assertEquals("departamento:ops", byAttribute.attributeQuery());

        // Y dos claves distintas si se combinan: Keycloak las une con Y.
        UserSearchCriteria twoKeys = new UserSearchCriteria(null, null, null, null, null,
                List.of("departamento:ops", "turno:noche"), 0, 20);
        assertEquals("departamento:ops turno:noche", twoKeys.attributeQuery());
        assertEquals(List.of(), twoKeys.repeatedAttributeKeys());
    }

    /**
     * Keycloak parsea {@code q} a un mapa, asi que una clave repetida pierde todos los pares menos
     * el ultimo. Igual que con {@code search}, se rechaza en vez de contestar otra cosa.
     */
    @Test
    void repeatingAnAttributeKeyIsRejectedBecauseKeycloakWouldKeepOnlyTheLastOne() {
        UserSearchCriteria repeated = new UserSearchCriteria(null, null, null, null, null,
                List.of("departamento:taller", "turno:noche", "departamento:obra"), 0, 20);
        assertEquals(List.of("departamento"), repeated.repeatedAttributeKeys());

        InvalidSearchException rejected = assertThrows(InvalidSearchException.class, () -> userService.search(repeated));
        assertTrue(rejected.getMessage().contains("departamento"), rejected.getMessage());
        assertTrue(rejected.getMessage().contains("cannot repeat a key"));
        verify(keycloak, never()).searchUsers(any());
        verify(keycloak, never()).countUsers(any());

        // Sin ':' el termino entero es la clave. El controlador no deja pasar uno asi, pero el
        // servicio no depende de esa validacion para no repetir filtros.
        assertEquals(List.of("solo-clave"), new UserSearchCriteria(null, null, null, null, null,
                List.of("solo-clave", "solo-clave"), 0, 20).repeatedAttributeKeys());
    }

    @Test
    void sessionsAreListedMappedAndClosed() {
        UserSessionRepresentation session = session("session-1", "10.0.0.9", Map.of("uuid-b", "mto-frontend", "uuid-a", "mto-users-api"));
        when(keycloak.listUserSessions(USER_ID)).thenReturn(List.of(session));

        var sessions = userService.listSessions(USER_ID);

        assertEquals(1, sessions.size());
        assertEquals("session-1", sessions.getFirst().id());
        assertEquals("10.0.0.9", sessions.getFirst().ipAddress());
        assertEquals(Instant.ofEpochMilli(1_700_000_000_000L), sessions.getFirst().startedAt());
        assertEquals(List.of("mto-frontend", "mto-users-api"), sessions.getFirst().clients(), "Por nombre de cliente y ordenados");

        userService.revokeSession(USER_ID, "session-1");
        verify(keycloak).deleteSession("session-1", false);
        assertTrue(onlyAuditLine().contains("action=SESSION_REVOKED"));
        assertTrue(onlyAuditLine().contains("session=session-1"));
        assertEquals(AdminAction.SESSION_REVOKED, onlyEvent().action());
        assertEquals(USER_ID, onlyEvent().targetUserId());
        assertEquals("session-1", onlyEvent().detail().get("session"));
    }

    /**
     * El endpoint de Keycloak que cierra una sesion es del realm: con el id de la sesion de otra
     * persona cerraria la suya. Por eso se comprueba antes de quien es.
     */
    @Test
    void aSessionOfAnotherUserIsNotClosedThroughThisUser() {
        when(keycloak.listUserSessions(USER_ID)).thenReturn(List.of(session("session-1", "10.0.0.9", Map.of())));

        assertThrows(SessionNotFoundException.class, () -> userService.revokeSession(USER_ID, "session-de-otro"));
        verify(keycloak, never()).deleteSession(anyString(), org.mockito.ArgumentMatchers.anyBoolean());
        assertEquals(0, auditLines.list.size(), "Lo que no se hizo no se audita");
        assertEquals(0, events.published.size(), "Ni se publica");
    }

    @Test
    void closingEverySessionIsIdempotentAndAudited() {
        userService.revokeAllSessions(USER_ID);

        verify(keycloak).logoutUser(USER_ID);
        assertTrue(onlyAuditLine().contains("action=ALL_SESSIONS_REVOKED"));
        assertEquals(AdminAction.ALL_SESSIONS_REVOKED, onlyEvent().action());
        assertEquals(Map.of(), onlyEvent().detail());
    }

    /**
     * Las sesiones offline no salen en /sessions ni las cierra el logout (que solo deja sin
     * refresco los tokens emitidos en un segundo anterior): hay que buscarlas cliente
     * a cliente, y los clientes salen de los consentimientos.
     */
    @Test
    void offlineSessionsAreGatheredClientByClientListedAndClosed() {
        when(keycloak.findClientsWithOfflineTokens(USER_ID)).thenReturn(List.of("uuid-frontend", "uuid-movil"));
        when(keycloak.listOfflineSessions(USER_ID, "uuid-frontend"))
                .thenReturn(List.of(session("offline-1", "10.0.0.9", Map.of("uuid-frontend", "mto-frontend"))));
        when(keycloak.listOfflineSessions(USER_ID, "uuid-movil"))
                .thenReturn(List.of(session("offline-2", "10.0.0.10", Map.of("uuid-movil", "mto-movil"))));

        var sessions = userService.listOfflineSessions(USER_ID);

        assertEquals(List.of("offline-1", "offline-2"), sessions.stream().map(UserSessionResponse::id).toList());
        assertEquals(List.of("mto-frontend"), sessions.getFirst().clients());
        verify(keycloak, never()).listUserSessions(USER_ID);

        userService.revokeOfflineSession(USER_ID, "offline-2");
        verify(keycloak).deleteSession("offline-2", true);
        assertTrue(onlyAuditLine().contains("action=OFFLINE_SESSION_REVOKED"));
        assertEquals(AdminAction.OFFLINE_SESSION_REVOKED, onlyEvent().action());
        assertEquals("offline-2", onlyEvent().detail().get("session"));
    }

    @Test
    void anOfflineSessionOfAnotherUserIsNotClosedThroughThisUserEither() {
        when(keycloak.findClientsWithOfflineTokens(USER_ID)).thenReturn(List.of("uuid-frontend"));
        when(keycloak.listOfflineSessions(USER_ID, "uuid-frontend"))
                .thenReturn(List.of(session("offline-1", "10.0.0.9", Map.of())));

        assertThrows(SessionNotFoundException.class, () -> userService.revokeOfflineSession(USER_ID, "offline-de-otro"));
        verify(keycloak, never()).deleteSession(anyString(), org.mockito.ArgumentMatchers.anyBoolean());
        assertEquals(0, auditLines.list.size());
    }

    @Test
    void closingEveryOfflineSessionClosesThemOneByOneAndCountsThemInTheAuditLine() {
        when(keycloak.findClientsWithOfflineTokens(USER_ID)).thenReturn(List.of("uuid-frontend"));
        when(keycloak.listOfflineSessions(USER_ID, "uuid-frontend")).thenReturn(List.of(
                session("offline-1", "10.0.0.9", Map.of()), session("offline-2", "10.0.0.9", Map.of())));

        userService.revokeAllOfflineSessions(USER_ID);

        verify(keycloak).deleteSession("offline-1", true);
        verify(keycloak).deleteSession("offline-2", true);
        assertTrue(onlyAuditLine().contains("action=ALL_OFFLINE_SESSIONS_REVOKED"));
        assertTrue(onlyAuditLine().contains("sessions=2"));
        assertEquals(2, onlyEvent().detail().get("sessions"));

        // Sin tokens offline no hay nada que cerrar y tampoco es un error.
        auditLines.list.clear();
        events.published.clear();
        when(keycloak.findClientsWithOfflineTokens(USER_ID)).thenReturn(List.of());
        userService.revokeAllOfflineSessions(USER_ID);
        assertTrue(onlyAuditLine().contains("sessions=0"));
        assertEquals(0, onlyEvent().detail().get("sessions"));
    }

    /**
     * Una sesión offline por la que han pasado dos clientes sale bajo los dos. Antes se cerraba dos
     * veces, la segunda era un 404 y el barrido se cortaba ahí: las siguientes seguían vivas y de
     * las ya cerradas no quedaba ni línea de auditoría ni evento.
     */
    @Test
    void closingEveryOfflineSessionClosesEachOnceAndDoesNotStopAtOneThatIsAlreadyGone() {
        when(keycloak.findClientsWithOfflineTokens(USER_ID)).thenReturn(List.of("uuid-frontend", "uuid-movil"));
        when(keycloak.listOfflineSessions(USER_ID, "uuid-frontend")).thenReturn(List.of(
                session("offline-1", "10.0.0.9", Map.of("uuid-frontend", "mto-frontend")),
                session("offline-2", "10.0.0.9", Map.of("uuid-frontend", "mto-frontend"))));
        when(keycloak.listOfflineSessions(USER_ID, "uuid-movil")).thenReturn(List.of(
                session("offline-1", "10.0.0.9", Map.of("uuid-movil", "mto-movil")),
                session("offline-3", "10.0.0.10", Map.of("uuid-movil", "mto-movil"))));

        // Listada una sola vez, con los clientes de sus dos apariciones.
        var listed = userService.listOfflineSessions(USER_ID);
        assertEquals(List.of("offline-1", "offline-2", "offline-3"), listed.stream().map(UserSessionResponse::id).toList());
        assertEquals(List.of("mto-frontend", "mto-movil"), listed.getFirst().clients());

        // offline-2 caduca entre el listado y su cierre: no corta el barrido.
        doThrow(new SessionNotFoundException("offline-2")).when(keycloak).deleteSession("offline-2", true);

        userService.revokeAllOfflineSessions(USER_ID);

        verify(keycloak, times(1)).deleteSession("offline-1", true);
        verify(keycloak).deleteSession("offline-2", true);
        verify(keycloak).deleteSession("offline-3", true);
        assertTrue(onlyAuditLine().contains("action=ALL_OFFLINE_SESSIONS_REVOKED"));
        assertTrue(onlyAuditLine().contains("sessions=2"), "Cuenta las que cerró, no la que ya no estaba");
        assertEquals(2, onlyEvent().detail().get("sessions"));
    }

    /** Lo que no es «ya no existe» sí corta: con Keycloak caído no se da el barrido por hecho. */
    @Test
    void closingEveryOfflineSessionStillFailsWhenKeycloakDoes() {
        when(keycloak.findClientsWithOfflineTokens(USER_ID)).thenReturn(List.of("uuid-frontend"));
        when(keycloak.listOfflineSessions(USER_ID, "uuid-frontend"))
                .thenReturn(List.of(session("offline-1", "10.0.0.9", Map.of())));
        doThrow(new KeycloakUnavailableException("down", null))
                .when(keycloak).deleteSession("offline-1", true);

        assertThrows(KeycloakUnavailableException.class,
                () -> userService.revokeAllOfflineSessions(USER_ID));
        assertEquals(0, auditLines.list.size());
        assertTrue(events.published.isEmpty());
    }

    /**
     * Quitar una credencial se audita con su tipo, que es lo que distingue quitarle a alguien el
     * segundo factor de quitarle una contrasena vieja. Por eso se busca antes entre las suyas.
     */
    @Test
    void credentialsAreListedWithoutSecretsAndRemovedByIdWithTheirTypeAudited() {
        when(keycloak.listCredentials(USER_ID)).thenReturn(List.of(
                credential("cred-1", "password", null, 1_700_000_000_000L),
                credential("cred-2", "otp", "Movil de guardia", 1_700_000_060_000L)));

        var credentials = userService.listCredentials(USER_ID);

        assertEquals(List.of("password", "otp"), credentials.stream().map(UserCredentialResponse::type).toList());
        assertEquals("Movil de guardia", credentials.getLast().userLabel());
        assertEquals(Instant.ofEpochMilli(1_700_000_000_000L), credentials.getFirst().createdAt());

        userService.deleteCredential(USER_ID, "cred-2");

        verify(keycloak).deleteCredential(USER_ID, "cred-2");
        assertTrue(onlyAuditLine().contains("action=CREDENTIAL_DELETED"));
        assertTrue(onlyAuditLine().contains("type=otp"), onlyAuditLine());
        assertEquals(AdminAction.CREDENTIAL_DELETED, onlyEvent().action());
        assertEquals("cred-2", onlyEvent().detail().get("credential"));
        assertEquals("otp", onlyEvent().detail().get("type"));
    }

    @Test
    void aCredentialThatIsNotHisIsNotRemovedThroughHim() {
        when(keycloak.listCredentials(USER_ID)).thenReturn(List.of(credential("cred-1", "password", null, 1L)));

        assertThrows(CredentialNotFoundException.class, () -> userService.deleteCredential(USER_ID, "cred-de-otro"));
        verify(keycloak, never()).deleteCredential(anyString(), anyString());
        assertEquals(0, auditLines.list.size());
        assertEquals(0, events.published.size());
    }

    @Test
    void createDefaultsToEnabledCarriesTheTemporaryPasswordAsCredentialAndAuditsWithoutIt() {
        when(keycloak.createUser(any())).thenReturn(USER_ID);
        when(keycloak.findUser(USER_ID)).thenReturn(user("ana.nueva"));

        UserResponse created = userService.create(new CreateUserRequest("ana.nueva", "Ana", "Nueva", "ana@mto.local",
                null, null, Map.of("dept", List.of("ops")), List.of(RequiredAction.UPDATE_PASSWORD), "Secreta.123"));

        ArgumentCaptor<UserRepresentation> sent = ArgumentCaptor.forClass(UserRepresentation.class);
        verify(keycloak).createUser(sent.capture());
        assertEquals(Boolean.TRUE, sent.getValue().isEnabled(), "Keycloak crea deshabilitado por defecto; un alta se quiere activa");
        assertEquals("ana.nueva", sent.getValue().getUsername());
        assertEquals(List.of("UPDATE_PASSWORD"), sent.getValue().getRequiredActions());
        assertEquals("Secreta.123", sent.getValue().getCredentials().getFirst().getValue());
        assertEquals(Boolean.TRUE, sent.getValue().getCredentials().getFirst().isTemporary());
        assertEquals("ana.nueva", created.username());

        String line = onlyAuditLine();
        assertTrue(line.contains("action=USER_CREATED"));
        assertTrue(line.contains("targetUserId=" + USER_ID));
        assertTrue(line.contains("targetUsername=ana.nueva"));
        assertTrue(line.contains("temporaryCredential=true"));
        assertFalse(line.contains("Secreta.123"), "La contraseña no puede aparecer en la auditoría");

        // Y el evento cuenta lo mismo, con el nombre y sin la contraseña: es lo que mto-notification
        // enseña a quien administra usuarios.
        Published event = onlyEvent();
        assertEquals(AdminAction.USER_CREATED, event.action());
        assertEquals(USER_ID, event.targetUserId());
        assertEquals("ana.nueva", event.targetUsername());
        assertEquals(Boolean.TRUE, event.detail().get("enabled"));
        assertEquals(Boolean.TRUE, event.detail().get("temporaryCredential"));
        assertEquals(List.of(RequiredAction.UPDATE_PASSWORD), event.detail().get("requiredActions"));
        assertFalse(event.detail().toString().contains("Secreta.123"), "La contraseña no puede viajar en el evento");
    }

    @Test
    void createRespectsAnExplicitDisabledFlag() {
        when(keycloak.createUser(any())).thenReturn(USER_ID);
        when(keycloak.findUser(USER_ID)).thenReturn(user("ana.nueva"));

        userService.create(new CreateUserRequest("ana.nueva", null, null, null, null, false, null, null, null));

        ArgumentCaptor<UserRepresentation> sent = ArgumentCaptor.forClass(UserRepresentation.class);
        verify(keycloak).createUser(sent.capture());
        assertEquals(Boolean.FALSE, sent.getValue().isEnabled());
        assertEquals(null, sent.getValue().getCredentials());
    }

    @Test
    void updateReadsMergesAndWritesTheWholeRepresentation() {
        UserRepresentation existing = user("ana.uno");
        existing.setFirstName("Ana");
        existing.setLastName("Uno");
        existing.setEmail("ana@mto.local");
        existing.setAttributes(Map.of("dept", List.of("ops")));
        when(keycloak.findUser(USER_ID)).thenReturn(existing);

        userService.update(USER_ID, new UpdateUserRequest(null, "Dos", null, true, null));

        ArgumentCaptor<UserRepresentation> sent = ArgumentCaptor.forClass(UserRepresentation.class);
        verify(keycloak).updateUser(org.mockito.ArgumentMatchers.eq(USER_ID), sent.capture());
        assertEquals("Ana", sent.getValue().getFirstName(), "Lo que no viene se conserva");
        assertEquals("Dos", sent.getValue().getLastName());
        assertEquals("ana@mto.local", sent.getValue().getEmail());
        assertEquals(Boolean.TRUE, sent.getValue().isEmailVerified());
        assertEquals(List.of("ops"), sent.getValue().getAttributes().get("dept"));
        assertTrue(onlyAuditLine().contains("targetUsername=ana.uno"));
        assertTrue(onlyAuditLine().contains("fields=[lastName, emailVerified]"));
        assertEquals(AdminAction.USER_UPDATED, onlyEvent().action());
        assertEquals("ana.uno", onlyEvent().targetUsername());
        assertEquals(List.of("lastName", "emailVerified"), onlyEvent().detail().get("fields"));
    }

    /** La linea de auditoria enumera lo que venia en la peticion, no lo que de verdad cambio. */
    @Test
    void theAuditLineOfAnUpdateNamesEveryFieldThatCame() {
        when(keycloak.findUser(USER_ID)).thenReturn(user("ana.uno"));

        userService.update(USER_ID, new UpdateUserRequest("Ana", "Uno", "ana@mto.local", true,
                Map.of("dept", List.of("ops"))));

        assertTrue(onlyAuditLine().contains("fields=[firstName, lastName, email, emailVerified, attributes]"), onlyAuditLine());
    }

    @Test
    void enablingAndDisablingOnlyTouchTheFlag() {
        UserRepresentation existing = user("ana.uno");
        existing.setEnabled(true);
        when(keycloak.findUser(USER_ID)).thenReturn(existing);

        userService.setEnabled(USER_ID, false);

        ArgumentCaptor<UserRepresentation> sent = ArgumentCaptor.forClass(UserRepresentation.class);
        verify(keycloak).updateUser(org.mockito.ArgumentMatchers.eq(USER_ID), sent.capture());
        assertEquals(Boolean.FALSE, sent.getValue().isEnabled());
        assertTrue(onlyAuditLine().contains("action=USER_DISABLED"));
        assertEquals(AdminAction.USER_DISABLED, onlyEvent().action());
        assertEquals("ana.uno", onlyEvent().targetUsername());

        userService.setEnabled(USER_ID, true);
        verify(keycloak, times(2)).updateUser(org.mockito.ArgumentMatchers.eq(USER_ID), sent.capture());
        assertEquals(Boolean.TRUE, sent.getValue().isEnabled());
        assertTrue(auditLines.list.getLast().getFormattedMessage().contains("action=USER_ENABLED"),
                "Cada sentido deja su propia accion");
        assertEquals(AdminAction.USER_ENABLED, events.published.getLast().action(), "Y su propio evento");
    }

    @Test
    void resetPasswordIsTemporaryByDefaultAndNeverLogged() {
        userService.resetPassword(USER_ID, new ResetPasswordRequest("Secreta.123", null));

        verify(keycloak).resetPassword(USER_ID, "Secreta.123", true);
        String line = onlyAuditLine();
        assertTrue(line.contains("action=PASSWORD_RESET"));
        assertTrue(line.contains("temporary=true"));
        assertFalse(line.contains("Secreta.123"));
        assertEquals(AdminAction.PASSWORD_RESET, onlyEvent().action());
        assertEquals(Boolean.TRUE, onlyEvent().detail().get("temporary"));
        assertFalse(onlyEvent().detail().toString().contains("Secreta.123"), "Ni en el evento");
        assertNull(onlyEvent().targetUsername(), "Solo se conoce el id: no se pide el usuario para eso");
    }

    @Test
    void actionsEmailSendsTheActionNames() {
        userService.executeActionsEmail(USER_ID, new ExecuteActionsEmailRequest(
                List.of(RequiredAction.UPDATE_PASSWORD, RequiredAction.VERIFY_EMAIL), 600, "mto-frontend", "http://localhost:4200"));

        verify(keycloak).executeActionsEmail(USER_ID, List.of("UPDATE_PASSWORD", "VERIFY_EMAIL"), 600, "mto-frontend", "http://localhost:4200");
        assertTrue(onlyAuditLine().contains("actions=[UPDATE_PASSWORD, VERIFY_EMAIL]"));
        assertEquals(AdminAction.ACTIONS_EMAIL_SENT, onlyEvent().action());
        assertEquals(List.of("UPDATE_PASSWORD", "VERIFY_EMAIL"), onlyEvent().detail().get("actions"));
        assertEquals("mto-frontend", onlyEvent().detail().get("clientId"));
    }

    /**
     * Se lee el usuario antes de borrarlo: despues nadie puede resolver el id, y un aviso «se ha
     * borrado 2f1c9d1e-...» no le dice nada a quien lo lee.
     */
    @Test
    void deleteReadsTheUsernameFirstAndAuditsWithIt() {
        when(keycloak.findUser(USER_ID)).thenReturn(user("ana.baja"));

        userService.delete(USER_ID);

        var order = inOrder(keycloak);
        order.verify(keycloak).findUser(USER_ID);
        order.verify(keycloak).deleteUser(USER_ID);
        assertTrue(onlyAuditLine().contains("action=USER_DELETED actor=unknown"));
        assertTrue(onlyAuditLine().contains("targetUsername=ana.baja"));
        assertEquals(AdminAction.USER_DELETED, onlyEvent().action());
        assertEquals("ana.baja", onlyEvent().targetUsername());
    }

    // --- Roles ------------------------------------------------------------------------------------

    @Test
    void protectedClientsAreNeitherListedNorReadable() {
        when(keycloak.listClients()).thenReturn(List.of(client("u2", "mto-stock-api"), client("u1", "realm-management"), client("u3", "mto-configuration-api")));

        assertEquals(List.of("mto-configuration-api", "mto-stock-api"),
                roleService.listClients().stream().map(client -> client.clientId()).toList());
        assertThrows(ProtectedClientException.class, () -> roleService.listClientRoles("realm-management"));
        assertThrows(ProtectedClientException.class,
                () -> roleService.addClientRoles(USER_ID, "realm-management", new RoleNamesRequest(List.of("realm-admin"))));
        verify(keycloak, never()).addClientRoles(anyString(), anyString(), anyList());
    }

    @Test
    void addingRolesResolvesTheirIdsAndRejectsUnknownNamesAsAWhole() {
        when(keycloak.findClient("mto-stock-api")).thenReturn(client("uuid-stock", "mto-stock-api"));
        when(keycloak.listClientRoles("uuid-stock")).thenReturn(List.of(role("r1", "stock-read"), role("r2", "stock-write")));

        RoleNotFoundException missing = assertThrows(RoleNotFoundException.class,
                () -> roleService.addClientRoles(USER_ID, "mto-stock-api", new RoleNamesRequest(List.of("stock-read", "stock-fly", "stock-swim"))));
        assertTrue(missing.getMessage().contains("stock-fly, stock-swim"));
        verify(keycloak, never()).addClientRoles(anyString(), anyString(), anyList());

        MappingsRepresentation after = new MappingsRepresentation();
        after.setClientMappings(Map.of("mto-stock-api", clientMappings("mto-stock-api", "stock-write", "stock-read")));
        when(keycloak.getUserRoleMappings(USER_ID)).thenReturn(after);

        UserRolesResponse response = roleService.addClientRoles(USER_ID, "mto-stock-api", new RoleNamesRequest(List.of("stock-write", "stock-write")));

        ArgumentCaptor<List<RoleRepresentation>> sent = ArgumentCaptor.captor();
        verify(keycloak).addClientRoles(org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.eq("uuid-stock"), sent.capture());
        assertEquals(List.of("r2"), sent.getValue().stream().map(RoleRepresentation::getId).toList(), "Sin duplicados y con el id que Keycloak necesita");
        assertEquals(List.of(new ClientRoleAssignment("mto-stock-api", List.of("stock-read", "stock-write"))), response.clientRoles());
        assertTrue(onlyAuditLine().contains("action=CLIENT_ROLES_ADDED"));
        assertTrue(onlyAuditLine().contains("client=mto-stock-api roles=[stock-write]"));
        assertEquals(AdminAction.CLIENT_ROLES_ADDED, onlyEvent().action());
        assertEquals("mto-stock-api", onlyEvent().detail().get("client"));
        assertEquals(List.of("stock-write"), onlyEvent().detail().get("roles"));
    }

    @Test
    void removingRolesResolvesTheSameWayAndLeavesItsOwnAuditLine() {
        when(keycloak.findClient("mto-stock-api")).thenReturn(client("uuid-stock", "mto-stock-api"));
        when(keycloak.listClientRoles("uuid-stock")).thenReturn(List.of(role("r1", "stock-read"), role("r2", "stock-write")));

        // Quitar pasa por las mismas puertas que anadir: cliente protegido y nombre inexistente.
        assertThrows(ProtectedClientException.class,
                () -> roleService.removeClientRoles(USER_ID, "realm-management", new RoleNamesRequest(List.of("realm-admin"))));
        assertThrows(RoleNotFoundException.class,
                () -> roleService.removeClientRoles(USER_ID, "mto-stock-api", new RoleNamesRequest(List.of("stock-fly"))));
        verify(keycloak, never()).removeClientRoles(anyString(), anyString(), anyList());

        MappingsRepresentation after = new MappingsRepresentation();
        after.setClientMappings(Map.of("mto-stock-api", clientMappings("mto-stock-api", "stock-read")));
        when(keycloak.getUserRoleMappings(USER_ID)).thenReturn(after);

        UserRolesResponse response = roleService.removeClientRoles(USER_ID, "mto-stock-api", new RoleNamesRequest(List.of("stock-write")));

        ArgumentCaptor<List<RoleRepresentation>> sent = ArgumentCaptor.captor();
        verify(keycloak).removeClientRoles(org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.eq("uuid-stock"), sent.capture());
        assertEquals(List.of("r2"), sent.getValue().stream().map(RoleRepresentation::getId).toList());
        assertEquals(List.of(new ClientRoleAssignment("mto-stock-api", List.of("stock-read"))), response.clientRoles());
        assertTrue(onlyAuditLine().contains("action=CLIENT_ROLES_REMOVED"));
        assertTrue(onlyAuditLine().contains("client=mto-stock-api roles=[stock-write]"));
        assertEquals(AdminAction.CLIENT_ROLES_REMOVED, onlyEvent().action());
        assertEquals(List.of("stock-write"), onlyEvent().detail().get("roles"));
    }

    @Test
    void userRolesHideProtectedClientsAndKeepRealmRoles() {
        MappingsRepresentation mappings = new MappingsRepresentation();
        mappings.setRealmMappings(List.of(role("p1", "mto-users-viewer"), role("p0", "default-roles-mto")));
        mappings.setClientMappings(Map.of(
                "realm-management", clientMappings("realm-management", "view-users"),
                "mto-users-api", clientMappings("mto-users-api", "users-write", "users-read")));
        when(keycloak.getUserRoleMappings(USER_ID)).thenReturn(mappings);

        UserRolesResponse roles = roleService.getUserRoles(USER_ID);

        assertEquals(List.of("default-roles-mto", "mto-users-viewer"), roles.realmRoles());
        assertEquals(List.of(new ClientRoleAssignment("mto-users-api", List.of("users-read", "users-write"))), roles.clientRoles());
    }

    @Test
    void clientRoleMembersGoThroughTheClientAndRefuseProtectedClients() {
        when(keycloak.findClient("mto-stock-api")).thenReturn(client("uuid-stock", "mto-stock-api"));
        when(keycloak.listClientRoleMembers("uuid-stock", "stock-read", 0, 20)).thenReturn(List.of(user("almacen.lector")));

        assertEquals(List.of("almacen.lector"),
                roleService.listClientRoleMembers("mto-stock-api", "stock-read", 0, 20).stream().map(UserResponse::username).toList());
        assertThrows(ProtectedClientException.class, () -> roleService.listClientRoleMembers("realm-management", "realm-admin", 0, 20));
    }

    // --- Perfiles ---------------------------------------------------------------------------------

    @Test
    void profilesAreTheRealmRolesWithThePrefixMinusTheExcludedOnes() {
        when(keycloak.listRealmRoles()).thenReturn(List.of(role("a", "mto-warehouse-admin"), role("b", "default-roles-mto"),
                role("c", "mto-internal"), role("d", "mto-admin"), role("e", "offline_access")));

        assertEquals(List.of("mto-admin", "mto-warehouse-admin"),
                profileService.listProfiles().stream().map(ProfileSummaryResponse::name).toList());
    }

    @Test
    void aProfileShowsItsClientRolesGroupedByClientIdAndItsNestedRealmRoles() {
        RoleRepresentation profile = role("p", "mto-ops");
        profile.setDescription("Explotacion");
        when(keycloak.findRealmRole("mto-ops")).thenReturn(profile);
        when(keycloak.getRealmRoleComposites("mto-ops")).thenReturn(Set.of(
                clientRole("uuid-stock", "stock-read"), clientRole("uuid-stock", "ops-metrics"),
                clientRole("uuid-users", "ops-metrics"), role("n", "mto-viewer")));
        when(keycloak.listClients()).thenReturn(List.of(client("uuid-stock", "mto-stock-api"), client("uuid-users", "mto-users-api")));

        ProfileResponse response = profileService.getProfile("mto-ops");

        assertEquals("Explotacion", response.description());
        assertEquals(List.of(
                new ClientRoleAssignment("mto-stock-api", List.of("ops-metrics", "stock-read")),
                new ClientRoleAssignment("mto-users-api", List.of("ops-metrics"))), response.clientRoles());
        assertEquals(List.of("mto-viewer"), response.realmRoles());
    }

    @Test
    void aRealmRoleThatIsNotAProfileDoesNotExistForThisApi() {
        assertThrows(ProfileNotFoundException.class, () -> profileService.getProfile("default-roles-mto"));
        assertThrows(ProfileNotFoundException.class, () -> profileService.assignProfile(USER_ID, "offline_access"));
        assertThrows(ProfileNotFoundException.class, () -> profileService.assignProfile(USER_ID, "mto-internal"));
        verify(keycloak, never()).findRealmRole(anyString());
        verify(keycloak, never()).addRealmRoles(anyString(), anyList());
    }

    @Test
    void assigningAndRemovingAProfileMapsExactlyThatRealmRole() {
        RoleRepresentation profile = role("p1", "mto-users-viewer");
        when(keycloak.findRealmRole("mto-users-viewer")).thenReturn(profile);
        when(keycloak.getUserRealmRoles(USER_ID)).thenReturn(List.of(profile, role("x", "default-roles-mto")));

        List<ProfileSummaryResponse> afterAssign = profileService.assignProfile(USER_ID, "mto-users-viewer");
        List<ProfileSummaryResponse> afterRemove = profileService.removeProfile(USER_ID, "mto-users-viewer");

        verify(keycloak).addRealmRoles(USER_ID, List.of(profile));
        verify(keycloak).removeRealmRoles(USER_ID, List.of(profile));
        assertEquals(List.of("mto-users-viewer"), afterAssign.stream().map(ProfileSummaryResponse::name).toList());
        assertEquals(afterAssign, afterRemove, "Lo que devuelve es lo que Keycloak tenga, sin cálculo local");
        assertEquals(2, auditLines.list.size());
        assertTrue(auditLines.list.get(0).getFormattedMessage().contains("action=PROFILE_ASSIGNED"));
        assertTrue(auditLines.list.get(1).getFormattedMessage().contains("action=PROFILE_REMOVED"));
        assertEquals(List.of(AdminAction.PROFILE_ASSIGNED, AdminAction.PROFILE_REMOVED),
                events.published.stream().map(Published::action).toList());
        assertEquals("mto-users-viewer", events.published.getFirst().detail().get("profile"));
    }

    @Test
    void profileMembersAreTheHoldersOfThatRealmRoleAndOnlyOfAProfile() {
        when(keycloak.findRealmRole("mto-users-viewer")).thenReturn(role("p1", "mto-users-viewer"));
        when(keycloak.listRealmRoleMembers("mto-users-viewer", 0, 20)).thenReturn(List.of(user("usuarios.lector")));

        assertEquals(List.of("usuarios.lector"),
                profileService.listProfileMembers("mto-users-viewer", 0, 20).stream().map(UserResponse::username).toList());

        assertThrows(ProfileNotFoundException.class, () -> profileService.listProfileMembers("default-roles-mto", 0, 20));
        verify(keycloak, never()).listRealmRoleMembers(org.mockito.ArgumentMatchers.eq("default-roles-mto"), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt());
    }

    // --- Sobre quién no se actúa: cuentas de servicio y uno mismo ------------------------------------

    /**
     * Una cuenta de servicio se lee como cualquier usuario, pero nada la cambia: deshabilitar o
     * quitarle roles a la de este servicio lo deja sin Keycloak, y a la de un hermano lo rompe en
     * silencio. El rechazo llega antes de escribir nada, sin línea de auditoría y sin evento.
     */
    @Test
    void everyMutationOfAServiceAccountIsRefusedBeforeAnythingIsWritten() {
        authenticateAs(ACTOR_ID, "usuarios.responsable");

        for (Mutation mutation : mutationsOf(SERVICE_ACCOUNT_ID)) {
            reset(keycloak);
            when(keycloak.findUser(SERVICE_ACCOUNT_ID)).thenReturn(serviceAccount("service-account-mto-maintenance-svc"));

            ServiceAccountProtectedException refused = assertThrows(ServiceAccountProtectedException.class,
                    mutation.call()::run, mutation.method());

            assertEquals("USR-SVC-403", refused.getErrorCode());
            assertTrue(refused.getMessage().contains("service-account-mto-maintenance-svc"), refused.getMessage());
            verify(keycloak).findUser(SERVICE_ACCOUNT_ID);
            verifyNoMoreInteractions(keycloak);
        }
        assertEquals(0, auditLines.list.size(), "Lo que se rechaza no se audita como hecho");
        assertEquals(0, events.published.size(), "Ni se publica");
    }

    /** Leerla sí: sus datos, sus roles, sus perfiles y sus sesiones, con la marca que la distingue. */
    @Test
    void aServiceAccountIsStillReadAndSaysWhatItIs() {
        when(keycloak.findUser(SERVICE_ACCOUNT_ID)).thenReturn(serviceAccount("service-account-mto-users-svc"));
        when(keycloak.getUserRoleMappings(SERVICE_ACCOUNT_ID)).thenReturn(new MappingsRepresentation());
        when(keycloak.getUserRealmRoles(SERVICE_ACCOUNT_ID)).thenReturn(List.of(role("p1", "mto-users-viewer")));
        when(keycloak.listUserSessions(SERVICE_ACCOUNT_ID)).thenReturn(List.of());
        when(keycloak.listCredentials(SERVICE_ACCOUNT_ID)).thenReturn(List.of());
        when(keycloak.findUser(USER_ID)).thenReturn(user("ana.uno"));

        assertTrue(userService.get(SERVICE_ACCOUNT_ID).serviceAccount());
        assertFalse(userService.get(USER_ID).serviceAccount());
        assertNotNull(roleService.getUserRoles(SERVICE_ACCOUNT_ID));
        assertEquals(1, profileService.getUserProfiles(SERVICE_ACCOUNT_ID).size());
        assertEquals(List.of(), userService.listSessions(SERVICE_ACCOUNT_ID));
        assertEquals(List.of(), userService.listCredentials(SERVICE_ACCOUNT_ID));

        // La Admin API no devuelve serviceAccountClientId al leer un usuario: decide el nombre. Si
        // algun dia lo trae, tambien vale por si solo.
        UserRepresentation flagged = user("renombrada");
        flagged.setServiceAccountClientId("mto-stock-svc");
        assertTrue(ServiceAccounts.isServiceAccount(flagged));
        assertTrue(ServiceAccounts.isServiceAccount(user("Service-Account-mto-field-svc")));
        assertFalse(ServiceAccounts.isServiceAccount(user("servicio.cuentas")));
        assertFalse(ServiceAccounts.isServiceAccount(new UserRepresentation()));
    }

    /** El prefijo es lo que distingue a una cuenta de servicio, así que un alta no puede usarlo. */
    @Test
    void aNewUserCannotTakeTheNameOfAServiceAccount() {
        ServiceAccountProtectedException refused = assertThrows(ServiceAccountProtectedException.class,
                () -> userService.create(new CreateUserRequest("Service-Account-falsa", null, null, null, null, null, null, null, null)));

        assertEquals("USR-SVC-403", refused.getErrorCode());
        verifyNoInteractions(keycloak);
        assertEquals(0, auditLines.list.size());
        assertEquals(0, events.published.size());
    }

    /**
     * Con users-roles-write o users-profiles-write alguien podría darse cualquier permiso; y quien se
     * deshabilita o se borra se queda fuera sin que nadie lo haya decidido. Eso lo hace otra persona.
     * Se rechaza con el sub del token, sin preguntar siquiera a Keycloak.
     */
    @Test
    void nobodyChangesTheirOwnPermissionsNorTakesThemselvesOut() {
        authenticateAs(USER_ID, "ana.uno");
        Set<String> refusedOnOneself = Set.of("addClientRoles", "removeClientRoles", "assignProfile", "removeProfile",
                "setEnabled(false)", "delete");

        for (Mutation mutation : mutationsOf(USER_ID)) {
            if (!refusedOnOneself.contains(mutation.method())) {
                continue;
            }
            SelfAdministrationException refused = assertThrows(SelfAdministrationException.class,
                    mutation.call()::run, mutation.method());
            assertEquals("USR-SELF-403", refused.getErrorCode());
        }

        verifyNoInteractions(keycloak);
        assertEquals(0, auditLines.list.size());
        assertEquals(0, events.published.size());
    }

    /**
     * Lo demás sobre uno mismo sí: sus datos, su contraseña, sus sesiones, sus credenciales, y volver
     * a habilitarse. Y todo, sobre otra persona: la regla mira el objetivo, no quita ningún permiso.
     */
    @Test
    void theRestIsAllowedOnOneselfAndEverythingOnSomebodyElse() {
        Set<String> refusedOnOneself = Set.of("addClientRoles", "removeClientRoles", "assignProfile", "removeProfile",
                "setEnabled(false)", "delete");

        authenticateAs(USER_ID, "ana.uno");
        List<AdminAction> onOneself = new ArrayList<>();
        for (Mutation mutation : mutationsOf(USER_ID)) {
            if (refusedOnOneself.contains(mutation.method())) {
                continue;
            }
            stubAnAdministrableUser();
            mutation.call().run();
            onOneself.add(mutation.action());
        }
        assertEquals(onOneself, events.published.stream().map(Published::action).toList());
        assertEquals(9, onOneself.size());

        events.published.clear();
        authenticateAs(ACTOR_ID, "usuarios.responsable");
        for (Mutation mutation : mutationsOf(USER_ID)) {
            stubAnAdministrableUser();
            mutation.call().run();
        }
        assertEquals(mutationsOf(USER_ID).stream().map(Mutation::action).toList(),
                events.published.stream().map(Published::action).toList());
    }

    /**
     * El guardián: toda acción que deja rastro, salvo el alta (que no tiene objetivo), y todo método
     * de los tres servicios que no sea de lectura están en {@link #mutationsOf(String)}, que es lo
     * que los tests de arriba recorren. Una mutación nueva que no se añada ahí falla aquí; añadida
     * sin pasar por {@code TargetUserPolicy}, falla en el de las cuentas de servicio.
     */
    @Test
    void everyMutationOfTheThreeServicesIsCoveredByTheTargetPolicyTests() {
        List<Mutation> mutations = mutationsOf(USER_ID);

        Set<AdminAction> expectedActions = EnumSet.allOf(AdminAction.class);
        expectedActions.remove(AdminAction.USER_CREATED);
        assertEquals(expectedActions, mutations.stream().map(Mutation::action).collect(Collectors.toSet()));
        assertEquals(expectedActions.size(), mutations.size(), "Una entrada por accion");

        Set<String> writingMethods = Stream.of(UserService.class, RoleService.class, ProfileService.class)
                .flatMap(service -> Arrays.stream(service.getDeclaredMethods()))
                .map(Method::getName)
                .filter(name -> !name.startsWith("get") && !name.startsWith("list") && !name.startsWith("search"))
                .filter(name -> !name.equals("create"))
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> covered = mutations.stream()
                .map(mutation -> mutation.method().replaceAll("\\(.*", ""))
                .collect(Collectors.toCollection(TreeSet::new));
        assertEquals(writingMethods, covered);
    }

    /** Cada mutación de los tres servicios sobre ese usuario, con la acción que deja en el rastro. */
    private List<Mutation> mutationsOf(String userId) {
        RoleNamesRequest roles = new RoleNamesRequest(List.of("stock-read"));
        return List.of(
                new Mutation("update", AdminAction.USER_UPDATED,
                        () -> userService.update(userId, new UpdateUserRequest("Ana", null, null, null, null))),
                new Mutation("setEnabled(true)", AdminAction.USER_ENABLED, () -> userService.setEnabled(userId, true)),
                new Mutation("setEnabled(false)", AdminAction.USER_DISABLED, () -> userService.setEnabled(userId, false)),
                new Mutation("delete", AdminAction.USER_DELETED, () -> userService.delete(userId)),
                new Mutation("resetPassword", AdminAction.PASSWORD_RESET,
                        () -> userService.resetPassword(userId, new ResetPasswordRequest("Secreta.123", null))),
                new Mutation("executeActionsEmail", AdminAction.ACTIONS_EMAIL_SENT,
                        () -> userService.executeActionsEmail(userId,
                                new ExecuteActionsEmailRequest(List.of(RequiredAction.VERIFY_EMAIL), null, null, null))),
                new Mutation("addClientRoles", AdminAction.CLIENT_ROLES_ADDED,
                        () -> roleService.addClientRoles(userId, "mto-stock-api", roles)),
                new Mutation("removeClientRoles", AdminAction.CLIENT_ROLES_REMOVED,
                        () -> roleService.removeClientRoles(userId, "mto-stock-api", roles)),
                new Mutation("assignProfile", AdminAction.PROFILE_ASSIGNED,
                        () -> profileService.assignProfile(userId, "mto-users-viewer")),
                new Mutation("removeProfile", AdminAction.PROFILE_REMOVED,
                        () -> profileService.removeProfile(userId, "mto-users-viewer")),
                new Mutation("revokeSession", AdminAction.SESSION_REVOKED, () -> userService.revokeSession(userId, "session-1")),
                new Mutation("revokeAllSessions", AdminAction.ALL_SESSIONS_REVOKED, () -> userService.revokeAllSessions(userId)),
                new Mutation("revokeOfflineSession", AdminAction.OFFLINE_SESSION_REVOKED,
                        () -> userService.revokeOfflineSession(userId, "offline-1")),
                new Mutation("revokeAllOfflineSessions", AdminAction.ALL_OFFLINE_SESSIONS_REVOKED,
                        () -> userService.revokeAllOfflineSessions(userId)),
                new Mutation("deleteCredential", AdminAction.CREDENTIAL_DELETED,
                        () -> userService.deleteCredential(userId, "cred-1")));
    }

    /** Lo que Keycloak tiene que contestar para que cualquiera de las mutaciones salga bien. */
    private void stubAnAdministrableUser() {
        reset(keycloak);
        when(keycloak.findUser(USER_ID)).thenReturn(user("ana.uno"));
        when(keycloak.findClient("mto-stock-api")).thenReturn(client("uuid-stock", "mto-stock-api"));
        when(keycloak.listClientRoles("uuid-stock")).thenReturn(List.of(role("r1", "stock-read")));
        when(keycloak.getUserRoleMappings(USER_ID)).thenReturn(new MappingsRepresentation());
        when(keycloak.findRealmRole("mto-users-viewer")).thenReturn(role("p1", "mto-users-viewer"));
        when(keycloak.listUserSessions(USER_ID)).thenReturn(List.of(session("session-1", "10.0.0.9", Map.of())));
        when(keycloak.findClientsWithOfflineTokens(USER_ID)).thenReturn(List.of("uuid-frontend"));
        when(keycloak.listOfflineSessions(USER_ID, "uuid-frontend")).thenReturn(List.of(session("offline-1", "10.0.0.9", Map.of())));
        when(keycloak.listCredentials(USER_ID)).thenReturn(List.of(credential("cred-1", "otp", "movil", 1L)));
    }

    private record Mutation(String method, AdminAction action, Runnable call) {
    }

    private static void authenticateAs(String userId, String username) {
        Jwt jwt = Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .subject(userId)
                .claim("preferred_username", username)
                .build();
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new JwtAuthenticationToken(jwt, AuthorityUtils.NO_AUTHORITIES, username));
        SecurityContextHolder.setContext(context);
    }

    private static UserRepresentation serviceAccount(String username) {
        UserRepresentation account = new UserRepresentation();
        account.setId(SERVICE_ACCOUNT_ID);
        account.setUsername(username);
        account.setEnabled(true);
        return account;
    }

    // --- helpers ----------------------------------------------------------------------------------

    private String onlyAuditLine() {
        assertEquals(1, auditLines.list.size(), "Exactamente una línea de auditoría");
        String line = auditLines.list.getFirst().getFormattedMessage();
        assertNotNull(line);
        return line;
    }

    private Published onlyEvent() {
        assertEquals(1, events.published.size(), "Exactamente un evento por acción");
        return events.published.getFirst();
    }

    /** Lo que AdminAuditLog le entrega al publicador, tal cual: el detalle es el mismo mapa que imprime la línea. */
    private record Published(AdminAction action, String targetUserId, String targetUsername, Map<String, Object> detail) {
    }

    /**
     * Records what each service tells, and applies the one check of the real envelope that depends
     * on what the services put in the detail: a key that smells like a credential would fail the
     * request in production, and only here does every action run with its real detail keys.
     */
    private static final class RecordingPublisher implements UsersEventPublisher {

        private final List<Published> published = new ArrayList<>();

        @Override
        public void publish(AdminAction action, String targetUserId, String targetUsername, Map<String, Object> detail) {
            SensitiveKeys.assertNone(detail);
            published.add(new Published(action, targetUserId, targetUsername, detail));
        }
    }

    private static KeycloakAdminProperties keycloakProperties() {
        return new KeycloakAdminProperties("http://kc:8080", "mto", "mto-users-svc", "secret",
                Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(2), 10,
                new KeycloakAdminProperties.CircuitBreaker(10, 5, 50, Duration.ofSeconds(30)), List.of("realm-management", "broker"));
    }

    private static CredentialRepresentation credential(String id, String type, String label, long createdDate) {
        CredentialRepresentation credential = new CredentialRepresentation();
        credential.setId(id);
        credential.setType(type);
        credential.setUserLabel(label);
        credential.setCreatedDate(createdDate);
        // Lo que Keycloak si devuelve de como esta guardado el secreto, y que no puede salir por la API.
        credential.setCredentialData("{\"algorithm\":\"argon2\",\"hashIterations\":5}");
        return credential;
    }

    private static UserSessionRepresentation session(String id, String ip, Map<String, String> clients) {
        UserSessionRepresentation session = new UserSessionRepresentation();
        session.setId(id);
        session.setUsername("ana.uno");
        session.setIpAddress(ip);
        session.setStart(1_700_000_000_000L);
        session.setLastAccess(1_700_000_060_000L);
        session.setClients(clients);
        return session;
    }

    private static UserRepresentation user(String username) {
        UserRepresentation user = new UserRepresentation();
        user.setId(USER_ID);
        user.setUsername(username);
        return user;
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

    private static RoleRepresentation clientRole(String clientUuid, String name) {
        RoleRepresentation role = role(clientUuid + ":" + name, name);
        role.setClientRole(true);
        role.setContainerId(clientUuid);
        return role;
    }

    private static ClientMappingsRepresentation clientMappings(String clientId, String... roleNames) {
        ClientMappingsRepresentation mappings = new ClientMappingsRepresentation();
        mappings.setClient(clientId);
        mappings.setMappings(java.util.Arrays.stream(roleNames).map(name -> role("id-" + name, name)).toList());
        return mappings;
    }
}
