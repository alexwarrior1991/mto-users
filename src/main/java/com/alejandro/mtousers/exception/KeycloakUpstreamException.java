package com.alejandro.mtousers.exception;

/** Keycloak respondió, pero con un error que no tiene traducción de negocio (502). */
public class KeycloakUpstreamException extends UsersException {

    public static final String CODE = "KC-502";

    private final boolean unavailable;

    public KeycloakUpstreamException(String message, Throwable cause) {
        this(message, cause, false);
    }

    /**
     * @param unavailable si lo que llegó fue un 502, un 503 o un 504: Keycloak (o el proxy que
     *                    tiene delante) diciendo que no está. Es lo que el circuito {@code keycloak}
     *                    cuenta como fallo; cualquier otro estado, también un 500, es la respuesta
     *                    de Keycloak a esa petición
     */
    public KeycloakUpstreamException(String message, Throwable cause, boolean unavailable) {
        super(CODE, message, cause);
        this.unavailable = unavailable;
    }

    public boolean isUnavailable() {
        return unavailable;
    }
}
