package com.alejandro.mtousers.configuration.security;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Las piezas de seguridad que no necesitan cadena de filtros: la traducción de claims a
 * autoridades, la validación de audiencia, la lectura del usuario actual y las invariantes de
 * configuración. Las reglas por ruta y verbo se prueban en {@link ApiAuthorizationRulesTest}.
 */
class SecurityLayerTest {

    private static final String CLIENT_ID = "mto-users-api";

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void clientRolesBecomeRolePrefixedAuthoritiesNormalizedToUpperCase() {
        AbstractAuthenticationToken authentication = convert(jwt(Map.of(
                JwtClaimNames.RESOURCE_ACCESS, Map.of(CLIENT_ID, Map.of(JwtClaimNames.ROLES, List.of("users-read", "users roles write")))
        )));

        assertTrue(authorities(authentication).containsAll(Set.of(
                "ROLE_USERS_READ", "ROLE_CLIENT_USERS_READ",
                "ROLE_USERS_ROLES_WRITE", "ROLE_CLIENT_USERS_ROLES_WRITE"
        )));
    }

    /**
     * Este servicio es precisamente el que permite crear asignaciones en el realm: si los roles de
     * realm se emitieran también como {@code ROLE_}, un perfil de realm llamado {@code users-delete}
     * concedería el permiso de borrar usuarios.
     */
    @Test
    void realmRolesNeverProduceThePlainRolePrefixReservedForClientRoles() {
        AbstractAuthenticationToken authentication = convert(jwt(Map.of(
                JwtClaimNames.REALM_ACCESS, Map.of(JwtClaimNames.ROLES, List.of("users-delete", "mto-users-admin"))
        )));

        Set<String> authorities = authorities(authentication);
        assertTrue(authorities.contains("ROLE_REALM_USERS_DELETE"));
        assertTrue(authorities.contains("ROLE_REALM_MTO_USERS_ADMIN"));
        assertFalse(authorities.contains("ROLE_USERS_DELETE"));
    }

    @Test
    void clientRolesOfOtherClientsAreIgnored() {
        AbstractAuthenticationToken authentication = convert(jwt(Map.of(
                JwtClaimNames.RESOURCE_ACCESS, Map.of("mto-stock-api", Map.of(JwtClaimNames.ROLES, List.of("users-write")))
        )));

        assertTrue(authorities(authentication).isEmpty());
    }

    @Test
    void scopesBecomeScopePrefixedAuthorities() {
        AbstractAuthenticationToken authentication = convert(jwt(Map.of(JwtClaimNames.SCOPE, "openid profile")));

        assertTrue(authorities(authentication).containsAll(Set.of("SCOPE_openid", "SCOPE_profile")));
    }

    @Test
    void principalNameFallsBackToSubjectWhenTheConfiguredClaimIsMissing() {
        assertEquals("usuarios.gestor", convert(jwt(Map.of(JwtClaimNames.PREFERRED_USERNAME, "usuarios.gestor"))).getName());
        assertEquals("subject-1", convert(jwt(Map.of())).getName());
    }

    @Test
    void audienceValidatorRejectsTokensIssuedForAnotherApplication() {
        JwtAudienceValidator audienceValidator = new JwtAudienceValidator(CLIENT_ID);

        assertFalse(audienceValidator.validate(jwt(Map.of(JwtClaimNames.AUDIENCE, List.of(CLIENT_ID)))).hasErrors());

        OAuth2TokenValidatorResult rejected = audienceValidator.validate(jwt(Map.of(JwtClaimNames.AUDIENCE, List.of("mto-stock-api"))));
        assertTrue(rejected.hasErrors());
    }

    @Test
    void audienceValidatorRefusesToBeBuiltWithoutAnAudience() {
        assertThrows(IllegalArgumentException.class, () -> new JwtAudienceValidator(" "));
    }

    @Test
    void currentUserServiceReadsTheAuthenticatedUserAndIgnoresAnonymousAuthentication() {
        CurrentUserService currentUserService = new CurrentUserService();

        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(
                jwt(Map.of(JwtClaimNames.PREFERRED_USERNAME, "usuarios.gestor", JwtClaimNames.EMAIL, "gestor@mto.local")),
                List.of(new SimpleGrantedAuthority("ROLE_USERS_READ")),
                "usuarios.gestor"
        ));

        assertEquals("usuarios.gestor", currentUserService.getUsername().orElseThrow());
        assertEquals("subject-1", currentUserService.getUserId().orElseThrow());
        assertEquals("gestor@mto.local", currentUserService.getEmail().orElseThrow());
        assertTrue(currentUserService.hasRole("USERS_READ"));
        assertTrue(currentUserService.hasRole("ROLE_USERS_READ"));
        assertFalse(currentUserService.hasRole("USERS_WRITE"));

        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));

        assertTrue(currentUserService.getUsername().isEmpty());
        assertTrue(currentUserService.getAuthorities().isEmpty());
    }

    @Test
    void securityPropertiesRefuseAudienceValidationWithoutAnAudience() {
        assertTrue(validator.validate(properties(true, CLIENT_ID)).isEmpty());
        assertTrue(validator.validate(properties(true, " ")).stream()
                .anyMatch(violation -> violation.getMessage().contains("required-audience")));
        assertTrue(validator.validate(properties(false, null)).isEmpty());
    }

    /**
     * Un Keycloak que acepta la conexion y no sirve el JWK Set: el decodificador por defecto esperaba
     * 30 s de lectura, el doble de lo que espera el gateway por la peticion entera. Con {@code
     * app.keycloak.http.jwk-set-read-timeout} el token se rechaza dentro de ese plazo.
     */
    @Test
    void aJwkSetThatNeverAnswersRejectsTheTokenWithinItsTimeoutInsteadOfWaitingThirtySeconds() throws Exception {
        try (ServerSocket mute = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            OAuth2ResourceServerProperties resourceServer = new OAuth2ResourceServerProperties();
            resourceServer.getJwt().setIssuerUri("http://127.0.0.1:" + mute.getLocalPort() + "/realms/mto");
            Duration timeout = Duration.ofMillis(300);
            JwtDecoder decoder = new SecurityConfiguration(properties(false, null), null, null)
                    .jwtDecoder(resourceServer, new KeycloakHttpProperties(timeout, timeout));
            Base64.Encoder base64 = Base64.getUrlEncoder().withoutPadding();
            String token = base64.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"key-1\"}".getBytes(StandardCharsets.UTF_8))
                    + "." + base64.encodeToString("{\"sub\":\"subject-1\",\"exp\":4102444800}".getBytes(StandardCharsets.UTF_8))
                    + "." + base64.encodeToString(new byte[256]);

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(JwtException.class, () -> decoder.decode(token)),
                    "The JWK Set download still waits with the default timeouts");
        }
    }

    @Test
    void aKeycloakTimeoutThatIsNoneStopsTheStartup() {
        assertThrows(IllegalArgumentException.class, () -> new KeycloakHttpProperties(Duration.ofSeconds(2), Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new KeycloakHttpProperties(null, Duration.ofSeconds(3)));
    }

    private static SecurityProperties properties(boolean audienceValidationEnabled, String requiredAudience) {
        return new SecurityProperties(
                CLIENT_ID,
                JwtClaimNames.PREFERRED_USERNAME,
                audienceValidationEnabled,
                requiredAudience,
                false
        );
    }

    private static AbstractAuthenticationToken convert(Jwt jwt) {
        return new KeycloakJwtAuthenticationConverter(properties(false, null)).convert(jwt);
    }

    private static Set<String> authorities(AbstractAuthenticationToken authentication) {
        return authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
    }

    private static Jwt jwt(Map<String, Object> claims) {
        Jwt.Builder builder = Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .subject("subject-1")
                .issuedAt(Instant.EPOCH)
                .expiresAt(Instant.EPOCH.plusSeconds(300));
        claims.forEach(builder::claim);
        return builder.build();
    }
}
