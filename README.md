# mto-users

Servicio de administración de **usuarios, roles y perfiles** del dominio `MTO`, construido con
Spring Boot 4 y Java 25 sobre la **Admin API de Keycloak**. Keycloak es la única fuente de verdad:
`mto-users` no tiene base de datos, no persiste nada y no emite tokens. Lo que hace es exponer, con
el mismo contrato de seguridad y de errores que el resto de servicios, lo que hasta ahora solo se
podía hacer desde la consola de Keycloak:

- **usuarios**: buscar con filtros y paginación, crear, modificar datos básicos, habilitar y
  deshabilitar, borrar, fijar una contraseña temporal y enviar acciones requeridas por correo
  (`UPDATE_PASSWORD`, `VERIFY_EMAIL`...);
- **roles**: listar los clientes del realm y sus roles, ver los roles de un usuario, asignar y
  quitar roles de cliente;
- **perfiles**: listar los perfiles de la plataforma, ver qué concede cada uno, y asignarlos y
  quitarlos a un usuario.

Cada cambio que hace lo cuenta, con la persona que lo hizo, en un evento hacia
`mto-notification` por el broker de la plataforma ([Eventos hacia `mto-notification`](#eventos-hacia-mto-notification)).

Es un servicio hermano de `mto-configuration`, `mto-stock`, `mto-maintenance`, `mto-notification` y
`mto-gateway`, con la misma estructura y las mismas convenciones. Se publica detrás del gateway en
`/api/users/**`.

---

## Decisiones de diseño

### Perfiles = roles compuestos de realm

La plataforma ya define sus perfiles como **roles compuestos de realm**: `mto-viewer`, `mto-admin`,
`mto-warehouse-admin`, `mto-maintenance-manager`, `mto-ops`... Cada servicio declara los suyos en su
`keycloak/<servicio>-partial-import.json` y Keycloak los expande en `resource_access` al emitir el
token. `mto-users` no inventa una segunda definición: un **perfil es un rol de realm cuyo nombre
empieza por `mto-`** (`app.profiles.prefix`), y

- **asignar un perfil** es asignar ese rol de realm al usuario (`POST .../role-mappings/realm`);
- **quitar un perfil** es quitar ese rol, que quita exactamente lo que dio: no toca los roles de
  cliente asignados directamente ni los que aporten otros perfiles, así que no hay aritmética de
  solapamientos;
- **los perfiles de un usuario** son sus roles de realm con el prefijo.

Los perfiles son, por tanto, **persistidos en Keycloak y calculados en ninguna parte**. Frente a
las alternativas: definirlos en YAML duplicaría lo que ya vive en los partial imports y obligaría a
calcular qué roles quitar cuando dos perfiles se solapan; los grupos de Keycloak añadirían un
concepto nuevo al realm para modelar lo que los compuestos ya modelan. `mto-users` aporta tres
perfiles propios: `mto-users-viewer`, `mto-users-manager` y `mto-users-admin`.

### Keycloak Admin Client, detrás de un puerto propio

Se usa el cliente oficial (`org.keycloak:keycloak-admin-client` 26.0.x, con versión desacoplada del
servidor y compatible con el Keycloak 26.1 de `mto-platform`): la superficie que hace falta viene
tipada (`RealmResource`, `UsersResource`, `RolesResource`...) y la biblioteca gestiona sola el token
de la cuenta de servicio, renovación incluida. A cambio arrastra RESTEasy y Jackson 2 para su uso
interno; Spring Boot 4 gestiona Jackson 2 junto a Jackson 3, y la API se serializa con Jackson 3
(`MtoUsersApplicationTests` lo comprueba).

Ninguna clase de la biblioteca sale de `keycloak/` y `mapper/`: los servicios hablan con la interfaz
`KeycloakAdminGateway`, cuya única implementación traduce las excepciones JAX-RS del cliente a las
de negocio. Los timeouts se fijan construyendo el cliente HTTP con `ResteasyClientBuilderImpl`
(`app.keycloak.connect-timeout`, `read-timeout`, `connection-checkout-timeout`, `pool-size`). Crear
el bean no toca la red: el token se pide en la primera llamada, así que la aplicación arranca aunque
Keycloak no esté listo.

### Cuando Keycloak no contesta

Una petición a esta API nunca espera a Keycloak sin plazo, y con Keycloak caído deja de intentarlo:

- **Tres plazos en el cliente HTTP**, que valen también para la petición de token de la cuenta de
  servicio (el `TokenManager` de la biblioteca la hace con el mismo cliente): conectar
  (`connect-timeout`, 2 s), cada lectura del socket (`read-timeout`, 8 s) y esperar una conexión libre
  del pool (`connection-checkout-timeout`, 2 s). Este último no tiene valor por defecto en RESTEasy
  (`connectionCheckoutTimeoutMs = -1`, que deja sin plazo el `connectionRequestTimeout` de Apache
  HttpClient): con las `pool-size` conexiones ocupadas por un Keycloak lento, cada petición nueva
  esperaba una conexión sin límite. Los tres suman 12 s, por debajo de los 15 s que `mto-gateway`
  espera por la petición. `read-timeout` es por lectura, no de la respuesta entera, y una operación
  que hace varias llamadas a Keycloak no tiene un plazo total: cada llamada tiene el suyo. Un plazo
  a cero o negativo impide arrancar (sería no tener plazo).
- **El circuito `keycloak`** (Resilience4j) alrededor de toda llamada de `KeycloakAdminClientGateway`:
  cuando de las últimas 10 llamadas (con 5 como mínimo) la mitad falla, abre 30 s y las llamadas
  fallan al instante con el mismo 503 `KC-503`, sin ocupar un hilo ni una conexión hasta su plazo;
  después deja pasar unas pocas de prueba (`app.keycloak.circuit-breaker.*`). Cuenta como fallo que
  Keycloak no responda (`KC-503`) o que llegue un 502, un 503 o un 504 (Keycloak, o el proxy que tiene
  delante, diciendo que no está); un 404, un 409, un 400, la cuenta de servicio rechazada y cualquier
  otro estado, **también un 500**, son Keycloak respondiendo a esa petición y **no cuentan**, ni como
  fallo ni como éxito. Un 500 es de una petición concreta (el correo de acciones en un realm sin SMTP
  lo es siempre, `KC-502`): si contara, tres correos seguidos dejarían toda la administración en 503
  durante 30 s. **No hay `TimeLimiter`**: el circuito decide si se llama, pero no corta una llamada en
  curso, porque las mutaciones no son idempotentes y de una cortada no se sabría si Keycloak la
  aplicó. Por eso es Resilience4j tal cual y no Spring Cloud CircuitBreaker, que envuelve cada
  llamada en uno. Su estado sale en `/actuator/prometheus` (`resilience4j_circuitbreaker_state{name="keycloak"}`).
- **El JWK Set** con el que se validan los tokens se descarga con 2 s de conexión y 3 s por lectura
  (`app.keycloak.http.jwk-set-*`), no con los 30 s y 30 s del decodificador por defecto. Si Keycloak
  no lo sirve y la clave del token no está ya en la caché del decodificador, el token se rechaza
  (401); no se sirve un JWK Set caducado: Spring Security 7.1 no ofrece una forma limpia de hacerlo.

### Cuenta de servicio con permisos mínimos

`mto-users` administra el realm con el cliente confidencial **`mto-users-svc`** (`client_credentials`)
del **propio realm `mto`**, nunca con una credencial del realm `master`. Su cuenta de servicio
necesita estos roles del cliente `realm-management`:

| Rol | Para qué |
|---|---|
| `view-users`, `query-users` | Buscar, contar y leer usuarios, sus role-mappings, sus sesiones, sus consentimientos, sus credenciales y quién tiene un rol |
| `manage-users` | Crear, modificar, habilitar, borrar, fijar contraseñas, enviar acciones por correo, cerrar sesiones (normales y offline), quitar credenciales y **cambiar los role-mappings** de un usuario (realm y cliente) |
| `view-clients`, `query-clients` | Listar clientes y los roles de cada uno, resolver `clientId` → UUID |
| `view-realm` | Leer los roles de realm (los perfiles) y sus compuestos |

`manage-users` permite en Keycloak mapear **cualquier** rol, `realm-management/realm-admin` incluido.
Por eso el servicio se niega a listar y a asignar roles de los clientes de
`app.keycloak.protected-clients` (`realm-management`, `broker`, `account`, `account-console`,
`admin-cli`, `security-admin-console`): sin esa lista, `users-roles-write` bastaría para hacerse
administrador del realm.

Una importación parcial no asigna roles a cuentas de servicio; en local los concede
`mto-platform/keycloak/apply-partials.sh` por la Admin API, y en un entorno desplegado se hace en la
consola (Clients → `mto-users-svc` → Service accounts roles). Ver [`keycloak/README.md`](keycloak/README.md).

### Errores como `ProblemDetail`

Todo error sale como `application/problem+json` (RFC 9457), el mismo formato que devuelve el gateway,
con `errorCode` (estable), `correlationId`, `timestamp` y, en los 400 de validación, `validationErrors`.

| Situación | Estado | `errorCode` |
|---|---|---|
| Validación de la petición | 400 | `REQ-VALIDATION`, `REQ-400` |
| Filtros que Keycloak no aplicaría como se pide (`search` + `attribute`, una clave de atributo repetida) | 400 | `SEARCH-400` |
| Keycloak rechaza la petición (política de contraseñas, atributo obligatorio...) | 400 | `KC-400` |
| Roles de un cliente protegido | 400 | `ROL-PROTECTED-CLIENT` |
| Sin token / sin permiso | 401 / 403 | `AUTH-401` / `AUTH-403` |
| El objetivo es una cuenta de servicio (`service-account-*`), o un alta con ese prefijo | 403 | `USR-SVC-403` |
| Cambiarse a uno mismo los roles o los perfiles, deshabilitarse o borrarse | 403 | `USR-SELF-403` |
| Usuario, cliente, rol o perfil inexistente | 404 | `USR-404`, `CLI-404`, `ROL-404`, `PRF-404` |
| Sesión inexistente, ya cerrada o de otro usuario | 404 | `SES-404` |
| Credencial inexistente o de otro usuario | 404 | `CRED-404` |
| Usuario duplicado (username o email) | 409 | `USR-409` |
| Keycloak rechaza la cuenta de servicio (secreto o roles de `realm-management`) | 502 | `KC-ACCESS` |
| Keycloak responde con un error inesperado (500 sin SMTP, por ejemplo) | 502 | `KC-502` |
| Keycloak no responde (conexión, timeout, pool de conexiones sin una libre) o el circuito `keycloak` está abierto; lleva `Retry-After` | 503 | `KC-503` |
| Cualquier otra cosa, sin detalles | 500 | `APP-500` |

### Auditoría y correlación

Cada operación que modifica algo deja una línea en el logger `com.alejandro.mtousers.audit`:
`action=USER_CREATED actor=usuarios.responsable actorId=<sub> targetUserId=<id> detail=...`. Cerrar
sesiones también deja la suya (`SESSION_REVOKED`, `ALL_SESSIONS_REVOKED`,
`OFFLINE_SESSION_REVOKED`, `ALL_OFFLINE_SESSIONS_REVOKED`) y quitar una credencial deja
`CREDENTIAL_DELETED` **con el tipo** —quitar un OTP no es lo mismo que quitar una contraseña
vieja—; las consultas no. El
detalle son nombres de roles, perfiles o acciones; **nunca una contraseña ni un token** (los DTOs
que llevan contraseña la ocultan en `toString()`). El identificador de correlación viaja en
`X-Correlation-Id` —lo genera el gateway o, si falta, este servicio—, va en cada línea de log a
través del MDC y vuelve en la respuesta y en cada `ProblemDetail`.

La misma línea es la que sale como evento: `AdminAuditLog.record(...)` es el único gancho de las
dieciséis acciones, y tras escribir el log entrega el evento al publicador. Lo que dice el log y lo
que dice el evento no pueden discrepar porque son el mismo detalle.

### Un evento por acción, publicado después de Keycloak y sin outbox

Los servicios con base de datos publican con un outbox: el evento se escribe en la misma
transacción que el cambio y un relé lo entrega después, así que nunca hay cambio sin evento. Aquí
no hay transacción ni tabla en la que apoyarse, y meter una base de datos solo para eso sería
convertir un cliente de Keycloak en algo que persiste. La publicación es, por tanto, **de mejor
esfuerzo y explícita sobre lo que pierde**:

- el sobre se construye en el hilo de la petición, **después** de que Keycloak haya respondido (un
  cambio que Keycloak rechazó no se cuenta), y con lo que solo existe en ese hilo: la persona del
  token y el `X-Correlation-Id` del MDC;
- la respuesta HTTP no espera al broker: el evento entra en una cola en memoria acotada
  (`app.rabbitmq.publisher.queue-capacity`, 1000) y un hilo propio lo publica con
  *publisher confirms* y *returns* activados: solo cuenta como publicado con el `ack` del broker y
  sin que vuelva como no enrutable;
- si el broker no confirma, se reintenta con las esperas de `retry-delays` (1 s, 5 s, 30 s) y
  después se **pierde en voz alta**: una línea `WARN` con el id y el tipo del evento y el contador
  `users_events_lost_total{reason=send-failed}`. Con la cola llena, el más nuevo se pierde
  (`reason=queue-full`); al parar, la aplicación espera `drain-timeout` a que la cola se vacíe y lo
  que quede se cuenta como `reason=shutdown`;
- la aplicación arranca sin broker y **no lo mete en el health** (`MANAGEMENT_HEALTH_RABBIT_ENABLED`
  es `false` por defecto): un broker caído no debe dejar sin administrar el realm. Sin *publisher
  confirms* (`spring.rabbitmq.publisher-confirm-type: correlated`) el publicador **no arranca**,
  porque cada evento esperaría el timeout y se perdería.

Lo perdido no es un agujero ciego: Keycloak registra su propio evento de administración de cada
cambio, y `mto-notification` lo lee por la Admin API con la cuenta de servicio `mto-users-svc` como
actor. Lo que este evento añade es **la persona**; si falta, queda el de Keycloak. Con
`APP_RABBITMQ_ENABLED=false` no se declara ni se publica nada (es como corren los tests).

---

## Seguridad

Resource server de Keycloak, igual que los demás: valida firma, emisor, vigencia y —activada por
defecto— audiencia (`aud ⊇ {mto-users-api}`). Los roles de cliente de `mto-users-api` llegan como
`ROLE_<ROL>` (y `ROLE_CLIENT_<ROL>`); los de realm solo como `ROLE_REALM_<ROL>`, para que un rol de
realm llamado como un permiso nunca lo conceda.

| Operación | Permiso (`mto-users-api`) |
|---|---|
| `GET`/`HEAD /api/v1/users/**` (usuarios, roles, perfiles, catálogos) | `users-read` |
| `POST /api/v1/users`, `PUT /{id}`, `PATCH /{id}/enabled` | `users-write` |
| `POST /{id}/execute-actions-email` | `users-write`; con `UPDATE_PASSWORD` o `CONFIGURE_TOTP` entre las acciones, **además** `users-password-reset` |
| `DELETE /api/v1/users/{id}` | `users-delete` |
| `PUT`/`DELETE /{id}/roles/clients/{clientId}` | `users-roles-write` |
| `POST /{id}/reset-password` | `users-password-reset` |
| `PUT`/`DELETE /{id}/profiles/{profileName}` | `users-profiles-write` |
| `DELETE /{id}/sessions`, `DELETE /{id}/sessions/{sessionId}` | `users-sessions-write` |
| `DELETE /{id}/offline-sessions`, `DELETE /{id}/offline-sessions/{sessionId}` | `users-sessions-write` |
| `DELETE /{id}/credentials/{credentialId}` | `users-credentials-write` |
| `/actuator/health`, `/actuator/info` | abiertos |
| resto de `/actuator/**` (lectura) | `ops-metrics` |
| `POST`/`DELETE /actuator/**` | `ops-write` |

Ningún permiso implica otro: `ApiAuthorizationRulesTest` lo comprueba verbo a verbo. Los perfiles
de la plataforma que los agrupan: `mto-users-viewer` (`users-read`), `mto-users-manager` (todo menos
borrar) y `mto-users-admin` (todo). `mto-ops` añade `users-read`, `ops-metrics` y `ops-write`. Los
tres llevan además la bandeja de `mto-notification` (`notification-inbox`), y `mto-users-admin`, el
registro de actividad y los accesos (`notification-activity-read`, `notification-access-read`): a
quien administra las cuentas le toca ver quién entra y quién falla al entrar.

Cerrar sesiones tiene permiso propio, `users-sessions-write`, y no lo dan ni `users-write` ni
`users-delete`: echar a todo el mundo de la aplicación no se parece a editar una ficha, y quien
administra datos no tiene por qué poder hacerlo. Las sesiones cuelgan de dos segmentos
(`/{id}/sessions/{sessionId}`), así que la regla de `DELETE` del usuario —que cubre uno— no las
alcanzaba: llevan sus dos `requestMatchers` explícitos, por delante de ella. Las offline son
sesiones igual y las cubre el mismo permiso.

Quitar una credencial tiene el suyo, `users-credentials-write`, separado de `users-password-reset`:
fijar una contraseña temporal deja entrar a su dueño con lo que el administrador ha puesto, pero
quitar una credencial puede ser quitarle el **segundo factor**, que es precisamente lo que protege
la cuenta. Ninguno de los dos implica al otro.

El correo de acciones es la única ruta cuyo permiso depende del cuerpo. Un enlace con
`UPDATE_PASSWORD` o `CONFIGURE_TOTP` deja a quien lo abra fijar la contraseña o el segundo factor: es
restablecer una credencial por correo, y `users-write` solo —que con `PUT` también cambia el email—
bastaría para quedarse con una cuenta. Por eso esas acciones (`RequiredAction.touchesCredentials()`)
piden `users-write` **y** `users-password-reset`; sin el segundo, `403 AUTH-403`, y
`users-password-reset` solo sigue sin abrir la ruta. No es que un permiso implique otro: hacen falta
los dos. `VERIFY_EMAIL`, `UPDATE_PROFILE` y `TERMS_AND_CONDITIONS` siguen pidiendo solo `users-write`.
Lo comprueba el `@PreAuthorize` de `UserController.executeActionsEmail`, con el cuerpo ya validado
(un cuerpo que no vale es un 400 antes que un 403), porque la cadena de filtros no lee cuerpos. Las
`requiredActions` del alta no mandan ningún correo —la persona las completa al entrar con la
contraseña que ya tiene— y siguen siendo de `users-write`.

### Sobre quién no se actúa: cuentas de servicio y uno mismo

Tener el permiso no basta: hay dos objetivos que la API no admite, y lo decide la capa de servicio
(`TargetUserPolicy`) antes de escribir nada en Keycloak. Un rechazo es un `403` con código propio,
distinto de `AUTH-403` porque a quien llama no le falta ningún permiso; no deja línea de auditoría
ni evento, solo el aviso del log.

**Las cuentas de servicio solo se leen** (`403 USR-SVC-403`). Keycloak guarda la cuenta de servicio
de cada cliente como un usuario más, `service-account-<clientId>`, y `manage-users` deja hacerle lo
que a cualquiera. Deshabilitar o quitarle roles a `service-account-mto-users-svc` deja a este mismo
servicio sin acceso a Keycloak; hacérselo a la de `mto-maintenance-svc`, `mto-field-svc`,
`mto-notification-svc`, `mto-resources-svc` o `mto-telematics-svc` rompe a ese servicio en silencio.
Así que se listan y se leen (datos, roles, perfiles, sesiones, credenciales), y **toda** escritura
sobre una se rechaza, también cerrar sus sesiones: una regla sin excepciones es más fácil de
mantener, y sus tokens `client_credentials` no dependen de una sesión que haga falta cerrar desde
aquí. Sus roles se administran con el realm (`keycloak/` y `apply-partials.sh`).

Se reconoce por el nombre: la Admin API **no devuelve** `serviceAccountClientId` al leer o buscar
un usuario (comprobado contra Keycloak 26.1; solo sale en la exportación del realm), así que decide
el prefijo `service-account-`, sin distinguir mayúsculas; el campo se mira también por si una
versión posterior lo trae (`ServiceAccounts`). Para que el nombre sea fiable, el prefijo queda
reservado: un alta con él se rechaza con el mismo código, y esta API nunca cambia un `username`.
La respuesta de usuario lleva `serviceAccount: true|false` para que una pantalla lo sepa sin
adivinarlo.

**Nadie cambia sus propios permisos ni se saca a sí mismo** (`403 USR-SELF-403`). Con
`users-roles-write` o `users-profiles-write` una persona podría darse cualquier rol de cliente o
cualquier perfil del dominio. Cuando el `{userId}` es el `sub` del token se rechazan: añadir y
quitar roles, asignar y quitar perfiles, deshabilitar (`enabled=false`) y borrar. Lo hace otra
persona. Sobre uno mismo sí se puede lo que no toca permisos ni deja a nadie fuera por accidente:
modificar los datos básicos, fijarse una contraseña y mandarse el correo de acciones (con sus
permisos), cerrar las propias sesiones, quitar una credencial propia y volver a habilitarse.

| Acción | Sobre una cuenta de servicio | Sobre uno mismo |
|---|---|---|
| `GET` de cualquier cosa | sí | sí |
| `PUT /{id}` | `USR-SVC-403` | sí |
| `PATCH /{id}/enabled` con `false` | `USR-SVC-403` | `USR-SELF-403` |
| `PATCH /{id}/enabled` con `true` | `USR-SVC-403` | sí |
| `DELETE /{id}` | `USR-SVC-403` | `USR-SELF-403` |
| `POST /{id}/reset-password` | `USR-SVC-403` | sí |
| `POST /{id}/execute-actions-email` | `USR-SVC-403` | sí |
| `PUT`/`DELETE /{id}/roles/clients/{clientId}` | `USR-SVC-403` | `USR-SELF-403` |
| `PUT`/`DELETE /{id}/profiles/{profileName}` | `USR-SVC-403` | `USR-SELF-403` |
| `DELETE /{id}/sessions`, `/{id}/sessions/{sessionId}` | `USR-SVC-403` | sí |
| `DELETE /{id}/offline-sessions`, `/{id}/offline-sessions/{sessionId}` | `USR-SVC-403` | sí |
| `DELETE /{id}/credentials/{credentialId}` | `USR-SVC-403` | sí |
| `POST /api/v1/users` con `username` `service-account-*` | `USR-SVC-403` | — |

Los permisos van primero: sin el rol de la ruta la respuesta sigue siendo `AUTH-403`. Un usuario que
no existe es su `USR-404`. `BusinessLayerTest` recorre las dieciséis acciones y los métodos de los
tres servicios, y falla si una mutación nueva no pasa por la regla.

**Para los clientes web** (`mto-frontend`, `mto-backoffice`): con `serviceAccount: true` en la fila
o en la ficha, no ofrecer modificar, activar o desactivar, borrar, contraseña, correo de acciones,
«sacar a la persona», asignar o quitar roles y perfiles, cerrar sesiones ni quitar credenciales
(todo sería `USR-SVC-403`); la ficha y sus pestañas se siguen leyendo. Cuando el usuario de la ficha
es el de la sesión (`id` = `sub` del token), no ofrecer asignar ni quitar roles o perfiles,
desactivar, borrar ni «sacar a la persona» (su primer paso es desactivar: `USR-SELF-403`). Los dos
códigos se dicen distinto de «no tienes permiso», y ninguno se arregla recargando. En el alta, un
nombre que empiece por `service-account-` es `USR-SVC-403`.

**Sin CORS propio.** Todo navegador llega por `mto-gateway`, que resuelve el CORS y quita `Origin`
antes de llamar a este servicio. Aquí no hay `.cors()` ni `OPTIONS` abierto: un *preflight* que
llegara directamente pide token como cualquier otra petición, y nada contesta con
`Access-Control-Allow-Origin` (`ApiAuthorizationRulesTest` lo fija).

---

## API

Raíz interna `/api/v1/users`; pública, a través del gateway, `/api/users`. OpenAPI en
`/v3/api-docs` y Swagger UI en `/swagger-ui.html` (abiertos con `APP_SECURITY_EXPOSE_API_DOCS=true`,
que es el valor del perfil `dev`).

### Usuarios

| Método y ruta | Qué hace |
|---|---|
| `GET /api/v1/users?search&username&email&enabled&emailVerified&attribute&first=0&max=20` | Búsqueda paginada por desplazamiento (`max` ≤ 200). `search` mira username, email, nombre y apellidos; `enabled` y `emailVerified` se combinan con cualquiera; `attribute` se repite para filtrar por atributos (`?attribute=departamento:taller`). Respuesta: `{content, first, max, total}` |
| `POST /api/v1/users` | Alta. `201` + `Location`. Opcionales `temporaryPassword` (Keycloak obliga a cambiarla al entrar) y `requiredActions`. Habilitado salvo `enabled=false`. Un `username` que empiece por `service-account-` es `403 USR-SVC-403` |
| `GET /api/v1/users/{userId}` | Detalle: `{id, username, firstName, lastName, email, emailVerified, enabled, createdAt, attributes, requiredActions, serviceAccount}` |
| `PUT /api/v1/users/{userId}` | Datos básicos (`firstName`, `lastName`, `email`, `emailVerified`, `attributes`). Lo que no viene se conserva |
| `PATCH /api/v1/users/{userId}/enabled` | `{"enabled": true\|false}` |
| `DELETE /api/v1/users/{userId}` | `204` |
| `POST /api/v1/users/{userId}/reset-password` | `{"password", "temporary"}` (temporal por defecto). `204` |
| `POST /api/v1/users/{userId}/execute-actions-email` | `{"actions": [...], "lifespanSeconds"?, "clientId"?, "redirectUri"?}`. `202`. Necesita SMTP en el realm. Con `UPDATE_PASSWORD` o `CONFIGURE_TOTP` pide además `users-password-reset` (`403 AUTH-403` sin él) |
| `GET /api/v1/users/{userId}/sessions` | Sesiones abiertas: `[{id, username, ipAddress, startedAt, lastAccessAt, clients}]` |
| `DELETE /api/v1/users/{userId}/sessions` | Cierra todas. `204`, idempotente |
| `DELETE /api/v1/users/{userId}/sessions/{sessionId}` | Cierra una. `204`; `404 SES-404` si esa sesión no es de ese usuario |
| `GET /api/v1/users/{userId}/offline-sessions` | Sesiones offline (tokens con `offline_access`), mismo cuerpo que las normales. Cada sesión sale una vez, con todos sus clientes |
| `DELETE /api/v1/users/{userId}/offline-sessions` | Cierra todas las offline, cada una una vez; una que ya no exista al llegarle el turno no corta el barrido. `204`, idempotente |
| `DELETE /api/v1/users/{userId}/offline-sessions/{sessionId}` | Cierra una offline. `204`; `404 SES-404` si no es de ese usuario |
| `GET /api/v1/users/{userId}/credentials` | `[{id, type, userLabel, createdAt}]`. Sin secretos y sin metadatos de cifrado |
| `DELETE /api/v1/users/{userId}/credentials/{credentialId}` | Quita una credencial. `204`; `404 CRED-404` si no es de ese usuario |

Toda escritura de esta tabla y de las dos siguientes responde `403 USR-SVC-403` si `{userId}` es una
cuenta de servicio, y `403 USR-SELF-403` si es quien llama y la acción es deshabilitarse, borrarse o
cambiarse roles o perfiles: ver [Sobre quién no se actúa](#sobre-quién-no-se-actúa-cuentas-de-servicio-y-uno-mismo).

### Roles

| Método y ruta | Qué hace |
|---|---|
| `GET /api/v1/users/roles/clients` | Clientes cuyos roles se pueden asignar (los protegidos no aparecen) |
| `GET /api/v1/users/roles/clients/{clientId}` | Roles de un cliente |
| `GET /api/v1/users/roles/clients/{clientId}/{roleName}/users?first=0&max=20` | Quién tiene ese rol de cliente, **asignado directamente** |
| `GET /api/v1/users/{userId}/roles` | Roles asignados **directamente**: `{realmRoles, clientRoles: [{clientId, roles}]}` |
| `PUT /api/v1/users/{userId}/roles/clients/{clientId}` | `{"roles": [...]}`. Añade; devuelve las asignaciones actualizadas |
| `DELETE /api/v1/users/{userId}/roles/clients/{clientId}` | `{"roles": [...]}` en el cuerpo. Quita; devuelve las asignaciones actualizadas |

### Perfiles

| Método y ruta | Qué hace |
|---|---|
| `GET /api/v1/users/profiles` | Perfiles de la plataforma (roles de realm `mto-*`) |
| `GET /api/v1/users/profiles/{profileName}` | Qué concede: `{name, description, clientRoles: [{clientId, roles}], realmRoles}` |
| `GET /api/v1/users/profiles/{profileName}/users?first=0&max=20` | Quién tiene ese perfil |
| `GET /api/v1/users/{userId}/profiles` | Perfiles del usuario |
| `PUT /api/v1/users/{userId}/profiles/{profileName}` | Asigna (idempotente); devuelve los perfiles del usuario |
| `DELETE /api/v1/users/{userId}/profiles/{profileName}` | Quita; devuelve los perfiles del usuario |

`roles` y `profiles` son segmentos literales y Spring MVC los resuelve antes que `{userId}`; los
ids de usuario se validan (`[A-Za-z0-9:._-]{1,255}`) antes de llamar a Keycloak.

### Atributos y el perfil de usuario del realm

Los `attributes` de un usuario solo se guardan si el **perfil de usuario declarativo** del realm
admite atributos no gestionados. Keycloak 26 los **descarta en silencio** por defecto: la llamada
responde 200 y el atributo no existe. El realm de `mto-platform` lo activa con
`unmanagedAttributePolicy: ADMIN_EDIT` (visibles y editables por administración, no por el propio
usuario), y el realm de `KeycloakUsersIT` lleva la misma configuración, que es lo que prueba que el
ida y vuelta funciona. En un realm que no la tenga, este campo no hace nada: se quita la política y
se quitan los atributos.

### Búsqueda por atributo

`?attribute=clave:valor`, repetible. Viaja al parámetro `q` de la Admin API, que compara el valor
exacto (no hay `contains` ni comodines) y combina con **Y** las claves distintas: `?attribute=
departamento:taller&attribute=turno:noche` devuelve a quien cumpla las dos. El `total` de la página
se cuenta con el mismo filtro, no sobre el realm entero.

Dos combinaciones se rechazan con `400 SEARCH-400` en vez de pasarlas al servidor, porque allí el
filtro desaparece sin dejar rastro y la respuesta parece correcta:

- **`search` + `attribute`**: con los dos presentes Keycloak aplica `search` y descarta `q` entero,
  de modo que la búsqueda devolvería usuarios que no tienen ese atributo. Para acotar además por
  identidad están `username` y `email`, que sí se combinan.
- **la misma clave repetida** (`?attribute=departamento:taller&attribute=departamento:obra`):
  Keycloak parsea `q` a un mapa, así que solo sobrevive el último par y el otro filtro se pierde.

Como el filtro es por atributos, hace falta que el realm los guarde: ver el apartado anterior.

### Búsqueda inversa: quién tiene un perfil o un rol

`GET /profiles/{profileName}/users` y `GET /roles/clients/{clientId}/{roleName}/users` responden la
pregunta contraria a la de siempre. Las dos devuelven una lista plana de usuarios —el mismo
`UserResponse` de la búsqueda— paginada con `first`/`max`.

Keycloak devuelve **solo asignaciones directas y no expande los compuestos**, y eso se nota justo
donde el modelo de perfiles lo usa: quien tiene `stock-read` porque le asignaron el perfil
`mto-warehouse-viewer` aparece en la lista del perfil, no en la del rol. La lista de un rol de
cliente dice quién lo tiene *suelto*; para «quién puede leer el almacén» hay que mirar los perfiles
que lo conceden. Los clientes protegidos tampoco se listan aquí (`400 ROLE-PROTECTED-CLIENT`).

### Sesiones

`GET /{userId}/sessions` lista lo que Keycloak tiene abierto ahora mismo para ese usuario, con la
hora de inicio, la del último acceso, la IP y los clientes por los que ha pasado (el `clientId`, no
el UUID interno). `DELETE /{userId}/sessions` las cierra todas y es idempotente; `DELETE
/{userId}/sessions/{sessionId}` cierra una.

Deshabilitar a alguien **no cierra lo que ya tenía abierto**: su token sigue siendo válido hasta que
caduque. Dar de baja de verdad son las dos cosas, `PATCH /enabled` y `DELETE /sessions`.

Cerrar una sesión suelta comprueba antes que sea de ese usuario y responde `404 SES-404` si no lo
es. No es una comprobación de cortesía: el endpoint de Keycloak que borra una sesión cuelga del
realm y no del usuario, así que sin ella un id ajeno —de otra persona— se cerraría igual.

### Sesiones offline: lo que no cierra «cerrar todas»

Un token emitido con el scope `offline_access` está hecho para sobrevivir al cierre de sesión:
**no abre sesión normal** (no sale en `GET /sessions`) y `DELETE /sessions` **no cierra su sesión**,
que sigue listada. Por eso tiene su propio recurso, con la misma forma que el anterior:

```
GET    /api/v1/users/{userId}/offline-sessions
DELETE /api/v1/users/{userId}/offline-sessions
DELETE /api/v1/users/{userId}/offline-sessions/{sessionId}
```

**`DELETE /sessions` deja sin refresco los tokens offline anteriores, pero no todos, y no cierra
nada de ellos.** Detrás está el logout de usuario de Keycloak, que además de cerrar las sesiones
normales fija el `notBefore` del usuario al segundo en curso, y al refrescar Keycloak rechaza
(`400 invalid_grant`, `Stale token`) todo token cuyo `iat` sea **menor** que ese segundo. Un token
offline emitido en un segundo anterior deja, pues, de refrescarse; uno emitido en el mismo segundo
que el cierre, o después, sigue valiendo. En los dos casos la sesión offline sigue abierta y listada.
Cerrar una sesión suelta (`DELETE /sessions/{sessionId}`) no fija ningún `notBefore`.

**Deshabilitar a alguien no revoca nada.** Mientras está deshabilitado, Keycloak bloquea el
refresco; al volver a habilitarlo, el token offline que siguiera valiendo vuelve a funcionar. Lo
único que lo mata con seguridad, sea cuando sea que se emitió, es cerrar su sesión offline. Así que
dar de baja de verdad siguen siendo tres llamadas, y en este orden (la tercera cierra lo que la
segunda deja listado y lo que se emitió en su mismo segundo):

```
PATCH  /api/v1/users/{id}/enabled        {"enabled": false}
DELETE /api/v1/users/{id}/sessions
DELETE /api/v1/users/{id}/offline-sessions
```

Keycloak no ofrece «las sesiones offline de este usuario»: se consultan cliente a cliente. El
servicio no recorre todos los clientes del realm, sino que mira primero los **consentimientos** del
usuario, donde cada token offline deja una concesión `Offline Token` con el cliente al que
pertenece; con eso pregunta solo por esos. Si nadie usa `offline_access` en el realm, estas llamadas
responden una lista vacía y no cuestan nada.

### Credenciales

```
GET    /api/v1/users/{userId}/credentials
DELETE /api/v1/users/{userId}/credentials/{credentialId}
```

El caso para el que existe es un **segundo factor perdido**: quitar la credencial `otp` deja que la
persona vuelva a enrolar el suyo. `type` es el nombre de Keycloak para la clase de credencial
(`password`, `otp`, `webauthn`, `webauthn-passwordless`) y `userLabel` el nombre que le puso su
dueño al enrolarla.

La respuesta **no lleva secretos ni nada de cómo están guardados**. `secretData` —el hash y su
sal— Keycloak no lo devuelve nunca, pero sí devuelve `credentialData`, que para una contraseña trae
el algoritmo y sus parámetros (`argon2`, iteraciones, memoria); eso se queda fuera de la API, que
no es información que necesite quien administra usuarios.

Quitar la contraseña deja a esa persona sin poder entrar con contraseña hasta que se le fije otra
con `reset-password`; es una operación legítima y el servicio no la bloquea, pero conviene saberlo.
Un id de credencial que no sea de ese usuario es `404 CRED-404`, y la auditoría registra el **tipo**
de lo que se quitó.

### Ejemplos con curl

Con `mto-platform` levantado y el realm ensamblado con usuarios de desarrollo
(`usuarios.responsable` / `local` tiene el perfil `mto-users-admin`):

```bash
TOKEN=$(curl -s -X POST http://auth.mto.local:8082/realms/mto/protocol/openid-connect/token \
  -d grant_type=password -d client_id=mto-frontend \
  -d username=usuarios.responsable -d password=local | jq -r .access_token)

# Directo al servicio (8084) o a través del gateway (8090, prefijo /api/users)
BASE=http://localhost:8084/api/v1/users
# BASE=http://localhost:8090/api/users

# Buscar
curl -s -H "Authorization: Bearer $TOKEN" "$BASE?search=almacen&enabled=true&max=10" | jq

# Crear con contraseña temporal
USER_ID=$(curl -s -X POST "$BASE" -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -H "X-Correlation-Id: alta-ana-001" \
  -d '{"username":"ana.nueva","firstName":"Ana","lastName":"Nueva","email":"ana.nueva@mto.local",
       "temporaryPassword":"Cambiame.123","requiredActions":["UPDATE_PASSWORD"]}' | jq -r .id)

# Modificar datos básicos (lo que no viene se conserva)
curl -s -X PUT "$BASE/$USER_ID" -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"lastName":"Nueva Probada","attributes":{"departamento":["operaciones"]}}' | jq

# Deshabilitar
curl -s -X PATCH "$BASE/$USER_ID/enabled" -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"enabled":false}' | jq .enabled

# Contraseña temporal
curl -s -o /dev/null -w "%{http_code}\n" -X POST "$BASE/$USER_ID/reset-password" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"password":"Otra.Temporal.456","temporary":true}'

# Correo con acciones requeridas (sin SMTP en el realm responde 502 KC-502)
# Con UPDATE_PASSWORD o CONFIGURE_TOTP el token necesita users-write y users-password-reset
curl -s -X POST "$BASE/$USER_ID/execute-actions-email" -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"actions":["UPDATE_PASSWORD","VERIFY_EMAIL"],"lifespanSeconds":3600}'

# Roles: catálogo, asignar y quitar
curl -s -H "Authorization: Bearer $TOKEN" "$BASE/roles/clients" | jq
curl -s -H "Authorization: Bearer $TOKEN" "$BASE/roles/clients/mto-stock-api" | jq
curl -s -X PUT "$BASE/$USER_ID/roles/clients/mto-stock-api" -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"roles":["stock-read","stock-write"]}' | jq
curl -s -X DELETE "$BASE/$USER_ID/roles/clients/mto-stock-api" -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"roles":["stock-write"]}' | jq
curl -s -H "Authorization: Bearer $TOKEN" "$BASE/$USER_ID/roles" | jq

# Perfiles: catálogo, detalle, asignar y quitar
curl -s -H "Authorization: Bearer $TOKEN" "$BASE/profiles" | jq
curl -s -H "Authorization: Bearer $TOKEN" "$BASE/profiles/mto-maintenance-manager" | jq
curl -s -X PUT "$BASE/$USER_ID/profiles/mto-warehouse-viewer" -H "Authorization: Bearer $TOKEN" | jq
curl -s -X DELETE "$BASE/$USER_ID/profiles/mto-warehouse-viewer" -H "Authorization: Bearer $TOKEN" | jq

# Búsqueda por atributo (repetible; 400 si se mezcla con search o si se repite la clave)
curl -s -H "Authorization: Bearer $TOKEN" \
  "$BASE?attribute=departamento:operaciones&attribute=turno:noche&max=50" | jq '.content[].username'

# Búsqueda inversa: quién tiene el perfil y quién tiene el rol suelto
curl -s -H "Authorization: Bearer $TOKEN" "$BASE/profiles/mto-warehouse-viewer/users" | jq '.[].username'
curl -s -H "Authorization: Bearer $TOKEN" "$BASE/roles/clients/mto-stock-api/stock-read/users?max=50" | jq '.[].username'

# Sesiones: ver, cerrar una y cerrar todas
curl -s -H "Authorization: Bearer $TOKEN" "$BASE/$USER_ID/sessions" | jq
SESSION_ID=$(curl -s -H "Authorization: Bearer $TOKEN" "$BASE/$USER_ID/sessions" | jq -r '.[0].id')
curl -s -o /dev/null -w "%{http_code}\n" -X DELETE "$BASE/$USER_ID/sessions/$SESSION_ID" -H "Authorization: Bearer $TOKEN"
curl -s -o /dev/null -w "%{http_code}\n" -X DELETE "$BASE/$USER_ID/sessions" -H "Authorization: Bearer $TOKEN"

# Sesiones offline: ver y cerrar (lo que 'DELETE /sessions' no cierra)
curl -s -H "Authorization: Bearer $TOKEN" "$BASE/$USER_ID/offline-sessions" | jq
curl -s -o /dev/null -w "%{http_code}\n" -X DELETE "$BASE/$USER_ID/offline-sessions" -H "Authorization: Bearer $TOKEN"

# Credenciales: ver y quitar el segundo factor de quien ha perdido el movil
curl -s -H "Authorization: Bearer $TOKEN" "$BASE/$USER_ID/credentials" | jq
OTP_ID=$(curl -s -H "Authorization: Bearer $TOKEN" "$BASE/$USER_ID/credentials" | jq -r '.[] | select(.type=="otp") | .id')
curl -s -o /dev/null -w "%{http_code}\n" -X DELETE "$BASE/$USER_ID/credentials/$OTP_ID" -H "Authorization: Bearer $TOKEN"

# Borrar
curl -s -o /dev/null -w "%{http_code}\n" -X DELETE "$BASE/$USER_ID" -H "Authorization: Bearer $TOKEN"

# Un error: usuario inexistente → 404 application/problem+json
curl -s -i -H "Authorization: Bearer $TOKEN" "$BASE/00000000-0000-0000-0000-000000000000"
```

La misma colección, para el cliente HTTP del IDE, está en [`http/mto-users-api.http`](http/mto-users-api.http).

---

## Eventos hacia `mto-notification`

Un evento por acción administrativa, en el exchange *topic* durable **`mto.users.exchange`** del
broker de `mto-platform` (el mismo en el que publica `mto-configuration`). Este servicio **solo
publica**: no declara ninguna cola. La cola es de quien consume (`mto-notification` declara
`mto.notification.users.queue` y la enlaza a `mto.users.#`), igual que en los datos maestros.
`mto-resources` consume además tres de ellos en su propia cola, `mto.resources.users.queue`:
`mto.users.user.deleted`, `mto.users.user.disabled` y `mto.users.user.enabled` (para saber si el
usuario de una ficha de personal sigue existiendo y activo).

### El sobre

El mismo `AsynchronousMessage` de `mto-configuration`, con `data` en su forma de evento propio
(`DomainEvent`), la persona y la correlación:

| Clave | Qué es |
|---|---|
| `operationId` | UUID del evento; viaja también como `message_id` AMQP y es la clave de idempotencia del consumidor |
| `referenceId` | `user-<id del usuario objetivo>` |
| `origin` | `mto-users` |
| `creationDate` | Instante ISO-8601 (UTC) en que se construyó, en el hilo de la petición |
| `eventType` | `USERS_<ENTIDAD>_<EVENTO>` (`USERS_USER_CREATED`, `USERS_CLIENT_ROLES_ADDED`...) |
| `data` | `{entityName, entityId, eventName, values}`: `entityId` es **siempre el usuario objetivo** —es el agregado de todo lo que hace este servicio— y `values` empieza por `targetUserId` y `targetUsername` (`null` cuando el servicio no lo conoce) y sigue con el detalle de la acción |
| `messageHash` | SHA-256 del JSON de las siete claves anteriores, como en todo el dominio; el actor y la correlación no entran |
| `actor` | `{id, username, kind}`: el `sub` y el `preferred_username` del token; `kind` es `PERSON`, `SERVICE` (un `preferred_username` que empieza por `service-account-`) o `SYSTEM` (sin autenticación) |
| `correlationId` | El `X-Correlation-Id` de la petición, o ausente |

Cabeceras AMQP: `eventType`, `aggregateType` (la entidad), `aggregateId` (el usuario objetivo),
`messageSignature` y `messageSignatureAlgorithm` (`HMAC-SHA256` sobre los bytes que viajan con
`MESSAGING_SIGNATURE_SECRET`, el mismo secreto que en los demás servicios; sin él, `SHA-256`),
`content_type: application/json`, entrega persistente. No hay `sequenceNumber`: lo asigna un outbox,
y aquí no lo hay.

### Los eventos

| Acción | Clave de enrutado | `values` además de `targetUserId` y `targetUsername` |
|---|---|---|
| Alta | `mto.users.user.created` | `enabled`, `temporaryCredential` (si se creó con contraseña temporal; nunca la contraseña), `requiredActions` |
| Modificación de datos básicos | `mto.users.user.updated` | `fields`: los campos que venían en la petición |
| Habilitar / deshabilitar | `mto.users.user.enabled` / `mto.users.user.disabled` | — |
| Baja | `mto.users.user.deleted` | — (el nombre de usuario se lee antes de borrar) |
| Contraseña temporal | `mto.users.user.password-reset` | `temporary` |
| Correo de acciones | `mto.users.user.actions-email-sent` | `actions`, `clientId` |
| Roles de cliente | `mto.users.client-roles.added` / `.removed` | `client`, `roles` |
| Perfiles | `mto.users.profile.assigned` / `.removed` | `profile` |
| Una sesión / todas | `mto.users.session.revoked` / `.all-revoked` | `session` / — |
| Una sesión offline / todas | `mto.users.offline-session.revoked` / `.all-revoked` | `session` / `sessions` (cuántas) |
| Credencial quitada | `mto.users.credential.deleted` | `credential`, `type` |

**Nunca una contraseña, un token ni un secreto**: los servicios no los ponen en el detalle y, por
si acaso, el sobre rechaza cualquier clave que huela a credencial (`password`, `secret`, `token`,
`otp`...), lo que haría fallar la petición antes que dejarlo salir. El contrato solo **añade**
claves: renombrar o quitar una, o una clave de enrutado, rompe a sus dos consumidores,
`mto-notification` y `mto-resources`.

Hay un ejemplo real por forma de evento en [`docs/messaging/examples/`](docs/messaging/examples/)
(`user-created.json`, `profile-assigned.json`, y los tres que lee `mto-resources`:
`user-deleted.json`, `user-disabled.json` y `user-enabled.json`), construido por `MessagingLayerTest` con la factoría
real y comparado con el fichero: una clave nueva cambia el ejemplo en el mismo commit, y cada
consumidor lo copia como *fixture*.

### Métricas

| Métrica | Qué cuenta |
|---|---|
| `users_events_published_total` | Eventos confirmados por el broker |
| `users_events_lost_total{reason}` | Eventos perdidos: `send-failed` (agotados los reintentos), `queue-full`, `shutdown` |
| `users_events_queue_size` | Eventos esperando a salir |
| `resilience4j_circuitbreaker_state{name="keycloak",state}` | El circuito hacia Keycloak: 1 en el estado en que está (`closed`, `open`, `half_open`) |
| `resilience4j_circuitbreaker_calls_seconds_count{name="keycloak",kind}` | Llamadas a Keycloak por resultado (`successful`, `failed`, `ignored`) |
| `resilience4j_circuitbreaker_not_permitted_calls_total{name="keycloak"}` | Llamadas que no salieron porque el circuito estaba abierto |

---

## Configuración

Todo se lee del entorno; [`.env.example`](.env.example) lo lista completo.

| Variable | Por defecto | Qué es |
|---|---|---|
| `KEYCLOAK_ISSUER_URI` | `http://auth.mto.local:8082/realms/mto` | Emisor de los tokens que acepta la API |
| `KEYCLOAK_USERS_CLIENT_ID` | `mto-users-api` | Cliente cuyos roles son los permisos de esta API |
| `KEYCLOAK_AUDIENCE_VALIDATION_ENABLED` | `true` | Exigir la audiencia |
| `KEYCLOAK_AUDIENCE` | `mto-users-api` | Audiencia exigida |
| `KEYCLOAK_AUTH_SERVER_URL` | `http://auth.mto.local:8082` | Raíz de Keycloak, **sin realm**, para la Admin API |
| `KEYCLOAK_REALM` | `mto` | Realm que se administra |
| `KEYCLOAK_ADMIN_CLIENT_ID` | `mto-users-svc` | Cliente confidencial con cuenta de servicio |
| `KEYCLOAK_ADMIN_CLIENT_SECRET` | *(vacío; `mto-users-svc-secret` en `dev`)* | Su secreto. Vacío deja arrancar y hace fallar la primera llamada con un 502 que dice por qué |
| `KEYCLOAK_CONNECT_TIMEOUT` / `KEYCLOAK_READ_TIMEOUT` / `KEYCLOAK_POOL_SIZE` | `2s` / `8s` / `10` | Cliente HTTP hacia Keycloak: conectar, cada lectura del socket y conexiones simultáneas |
| `KEYCLOAK_CONNECTION_CHECKOUT_TIMEOUT` | `2s` | Esperar una conexión libre de ese pool; pasado, 503 `KC-503` |
| `APP_KEYCLOAK_CB_SLIDING_WINDOW_SIZE` / `APP_KEYCLOAK_CB_MINIMUM_NUMBER_OF_CALLS` / `APP_KEYCLOAK_CB_FAILURE_RATE_THRESHOLD` / `APP_KEYCLOAK_CB_WAIT_DURATION_IN_OPEN_STATE` | `10` / `5` / `50` / `30s` | Umbrales del circuito `keycloak` |
| `KEYCLOAK_JWK_SET_CONNECT_TIMEOUT` / `KEYCLOAK_JWK_SET_READ_TIMEOUT` | `2s` / `3s` | Descarga del JWK Set con el que se validan los tokens |
| `APP_PROFILES_PREFIX` / `APP_PROFILES_EXCLUDED` | `mto-` / *(vacío)* | Qué roles de realm son perfiles |
| `APP_SECURITY_EXPOSE_API_DOCS` | `false` (`true` en `dev`) | Swagger sin token |
| `SPRING_RABBITMQ_HOST` / `_PORT` / `_USERNAME` / `_PASSWORD` / `_VIRTUAL_HOST` | `localhost` / `5672` / `guest` / `guest` / `/` (en `prod`, usuario y contraseña sin valor por defecto) | El broker de `mto-platform` |
| `SPRING_RABBITMQ_CONNECTION_TIMEOUT` | `5s` | Plazo para abrir la conexión con el broker (el cliente de RabbitMQ espera 60 s por defecto). Lo espera el hilo del publicador, nunca la respuesta HTTP |
| `APP_RABBITMQ_ENABLED` | `true` (`false` en `test`) | Con `false` no se declara ni se publica nada y la aplicación arranca sin broker |
| `APP_RABBITMQ_USERS_EXCHANGE` | `mto.users.exchange` | Exchange de los eventos |
| `APP_RABBITMQ_PUBLISHER_QUEUE_CAPACITY` / `_CONFIRM_TIMEOUT` / `_RETRY_DELAYS` / `_DRAIN_TIMEOUT` | `1000` / `10s` / `1s,5s,30s` / `10s` | La cola en memoria, la espera del `ack`, las esperas entre reintentos (tantos reintentos como esperas) y lo que la parada espera a vaciarla |
| `MESSAGING_SIGNATURE_SECRET` | *(vacío)* | Secreto de la firma HMAC de los mensajes; el mismo en todos los servicios. Vacío, la firma es un SHA-256 sin secreto |
| `MANAGEMENT_HEALTH_RABBIT_ENABLED` | `false` | Si el broker entra en el health. Por defecto no: sin él se reintenta y lo perdido se cuenta |
| `SERVER_PORT` | `8084` en `dev`, `8080` en `prod` | Puerto |
| `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` | `http://localhost:4318/v1/traces` | Colector de trazas de `mto-platform` |

Perfiles de Spring: `dev` (por defecto), `test`, `prod`. En `prod` ninguna variable de Keycloak tiene
valor por defecto: un despliegue que administre el realm equivocado no debe arrancar.

---

## Arranque

### Local, desde el IDE o con Maven

1. Infraestructura y realm, desde `mto-platform` (los repositorios tienen que estar como hermanos):

   ```bash
   cd ../mto-platform
   cp .env.example .env
   docker compose up -d                       # Keycloak, colector de trazas... (sin aplicaciones)
   ./keycloak/apply-partials.sh               # clientes, roles, perfiles, usuarios de desarrollo y
                                              # los roles de realm-management de mto-users-svc
   ```

   Hace falta `127.0.0.1 auth.mto.local otel.mto.local` en el fichero de hosts: el `iss` de los
   tokens es esa URL.

2. La aplicación, con el perfil `dev` (puerto 8084, Swagger abierto, secreto de desarrollo):

   ```bash
   ./mvnw spring-boot:run
   curl -s http://localhost:8084/actuator/health
   ```

   Los usuarios de desarrollo `usuarios.lector`, `usuarios.gestor` y `usuarios.responsable`
   (contraseña `local`) llevan los perfiles `mto-users-viewer`, `mto-users-manager` y `mto-users-admin`.

### Con Docker

La imagen publicada la levanta `mto-platform`:

```bash
cd ../mto-platform
docker compose --profile users up -d               # solo mto-users (+ infraestructura)
docker compose --profile users --profile gateway up -d   # y el gateway, que publica /api/users
```

Para probar una construcción local contra esa misma infraestructura, el `compose.yaml` de este
repositorio trae solo la aplicación:

```bash
cp .env.example .env    # KEYCLOAK_ISSUER_URI y KEYCLOAK_ADMIN_CLIENT_SECRET son obligatorias
docker compose up -d --build
curl -s http://localhost:8084/actuator/health
```

Y a mano, con la imagen ya construida:

```bash
docker build -t mto-users:local .
docker run --rm -p 8084:8080 \
  --add-host auth.mto.local:host-gateway --add-host otel.mto.local:host-gateway \
  -e KEYCLOAK_ISSUER_URI=http://auth.mto.local:8082/realms/mto \
  -e KEYCLOAK_USERS_CLIENT_ID=mto-users-api -e KEYCLOAK_AUDIENCE=mto-users-api \
  -e KEYCLOAK_AUTH_SERVER_URL=http://auth.mto.local:8082 -e KEYCLOAK_REALM=mto \
  -e KEYCLOAK_ADMIN_CLIENT_ID=mto-users-svc -e KEYCLOAK_ADMIN_CLIENT_SECRET=mto-users-svc-secret \
  -e SPRING_RABBITMQ_HOST=host.docker.internal -e SPRING_RABBITMQ_USERNAME=mto -e SPRING_RABBITMQ_PASSWORD=mto \
  mto-users:local
```

(`--add-host host.docker.internal:host-gateway` si el broker de `mto-platform` está en el host; con
`-e APP_RABBITMQ_ENABLED=false` arranca sin él y no publica nada.)

---

## Build y tests

```bash
./mvnw compile
./mvnw test                                   # unitarios y slices; sin Docker ni broker (app.rabbitmq.enabled=false en el perfil test)
./mvnw verify                                 # ademas KeycloakUsersIT: Keycloak 26.1 real en Testcontainers (se salta sin Docker)
./mvnw test -Dtest=ApiAuthorizationRulesTest  # una clase
```

Una clase por capa: `SecurityLayerTest` (conversor de claims, audiencia, properties),
`ApiAuthorizationRulesTest` (cada verbo pide su permiso y ninguno implica otro),
`CorrelationIdFilterTest`, `KeycloakAdminClientGatewayTest` (traducción de errores con la cadena de
recursos simulada), `BusinessLayerTest` (servicios y auditoría: una línea y un evento por acción),
`MessagingLayerTest` (los nombres del contrato, el sobre con su actor, su correlación y su hash,
la firma, un envío con su confirm contra un `RabbitTemplate` simulado, la cola con sus reintentos y
sus pérdidas, el cableado con `ApplicationContextRunner` —sin *publisher confirms* no arranca— y
los ejemplos de `docs/messaging/examples/`), `MapperLayerTest`,
`RestControllerLayerTest` (contrato JSON y `problem+json`), `GlobalExceptionHandlerTest`,
`DtoValidationTest`, `MtoUsersApplicationTests` (el contexto entero sin Keycloak escuchando y sin
broker: el publicador es el NoOp) y
`KeycloakUsersIT` (contra un Keycloak real: el ciclo de vida completo, que los seis roles de
`realm-management` bastan, que un perfil llega expandido en el token, que el filtro por atributo
combina con Y las claves distintas, que la lista de miembros de un rol no expande los compuestos,
que un login abre una sesión que la API cierra, que el cierre de sesión deja sin refresco el token
offline emitido en un segundo anterior sin cerrar su sesión, que el emitido después solo muere al
cerrar la suya, y que una credencial se quita por su id).

---

## Estructura

```
src/main/java/com/alejandro/mtousers/
├── MtoUsersApplication.java
├── configuration/
│   ├── keycloak/     KeycloakAdminProperties, KeycloakAdminClientConfiguration (bean Keycloak + gateway)
│   ├── messaging/    UsersMessagingProperties, MessageSignatureProperties, MessagingConfiguration (publicador real o NoOp)
│   ├── profiles/     ProfileProperties (prefijo y exclusiones)
│   ├── security/     SecurityConfiguration, SecurityRoles, KeycloakJwtAuthenticationConverter, ...
│   └── web/          CorrelationIdFilter, OpenApiDocumentationConfiguration
├── controller/       UserController, RoleController, ProfileController
├── service/          UserService, RoleService, ProfileService, AdminAuditLog (+ impl/, con TargetUserPolicy: sobre quién no se actúa)
├── keycloak/         KeycloakAdminGateway (puerto), KeycloakAdminClientGateway (admin client) y ServiceAccounts
├── messaging/        el sobre (AsynchronousMessage, DomainEvent, MessageActor), UsersEventNames (el contrato),
│                     UsersEventEnvelopeFactory, SensitiveKeys, MessagePayloadSignature, UsersEventSender,
│                     UsersEventDispatcher (la cola y su hilo), RabbitUsersEventPublisher y NoOpUsersEventPublisher
├── dto/              records de la API
├── mapper/           MapStruct: UserMapper, RoleMapper, ProfileMapper
└── exception/        excepciones de negocio y GlobalExceptionHandler (ProblemDetail)
keycloak/             mto-users-partial-import.json, mto-users-dev.json, README.md
docs/messaging/       examples/: un JSON real por forma de evento, comprobado por MessagingLayerTest
http/                 mto-users-api.http
```
