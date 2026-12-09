package com.alejandro.mtousers.exception;

/** Keycloak respondió, pero con un error que no tiene traducción de negocio (502). */
public class KeycloakUpstreamException extends UsersException {

    public static final String CODE = "KC-502";

    private final boolean serverError;

    public KeycloakUpstreamException(String message, Throwable cause) {
        this(message, cause, false);
    }

    /**
     * @param serverError si lo que respondió Keycloak fue un 5xx: es lo que el circuito
     *                    {@code keycloak} cuenta como fallo; cualquier otro estado es una respuesta
     */
    public KeycloakUpstreamException(String message, Throwable cause, boolean serverError) {
        super(CODE, message, cause);
        this.serverError = serverError;
    }

    public boolean isServerError() {
        return serverError;
    }
}
