package com.alejandro.mtousers.service;

import com.alejandro.mtousers.dto.CreateUserRequest;
import com.alejandro.mtousers.dto.ExecuteActionsEmailRequest;
import com.alejandro.mtousers.dto.PageResponse;
import com.alejandro.mtousers.dto.ResetPasswordRequest;
import com.alejandro.mtousers.dto.UpdateUserRequest;
import com.alejandro.mtousers.dto.UserCredentialResponse;
import com.alejandro.mtousers.dto.UserResponse;
import com.alejandro.mtousers.dto.UserSearchCriteria;
import com.alejandro.mtousers.dto.UserSessionResponse;

import java.util.List;

/** Administración de usuarios del realm. */
public interface UserService {

    PageResponse<UserResponse> search(UserSearchCriteria criteria);

    UserResponse get(String userId);

    UserResponse create(CreateUserRequest request);

    UserResponse update(String userId, UpdateUserRequest request);

    UserResponse setEnabled(String userId, boolean enabled);

    void delete(String userId);

    void resetPassword(String userId, ResetPasswordRequest request);

    void executeActionsEmail(String userId, ExecuteActionsEmailRequest request);

    List<UserSessionResponse> listSessions(String userId);

    /**
     * Cierra todas las sesiones normales del usuario. Idempotente. No cierra las offline, aunque
     * los tokens (también los offline) emitidos en un segundo anterior dejan de refrescarse: el
     * logout de Keycloak fija el {@code notBefore} del usuario.
     */
    void revokeAllSessions(String userId);

    /** Cierra una sesión concreta, comprobando antes que es de ese usuario. */
    void revokeSession(String userId, String sessionId);

    /**
     * Las sesiones offline del usuario, las de los tokens con {@code offline_access}: cerrar las
     * sesiones normales no las cierra.
     */
    List<UserSessionResponse> listOfflineSessions(String userId);

    /** Cierra todas las sesiones offline del usuario. Idempotente. */
    void revokeAllOfflineSessions(String userId);

    /** Cierra una sesión offline del usuario. */
    void revokeOfflineSession(String userId, String sessionId);

    /** Las credenciales del usuario, sin secretos. */
    List<UserCredentialResponse> listCredentials(String userId);

    /** Quita una credencial del usuario: un segundo factor perdido, una contraseña vieja. */
    void deleteCredential(String userId, String credentialId);
}
