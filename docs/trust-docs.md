<!-- Canonical trust documentation for Phone Diary.
     Edit this file and run `node tools/gen-trust-docs.mjs` to regenerate:
       - portal/src/lib/trust-docs-generated.js (portal /privacy and /security pages)
       - android/app/src/main/res/raw/trust_notice.txt (offline English Android notice)
       - android/app/src/main/res/raw-es/trust_notice.txt (offline Spanish Android notice)
       - PRIVACY.md (repository privacy notice)
-->

<!-- section: en/privacy -->
# Privacy notice

Phone Diary is parental-control software: it runs on a child's phone and keeps a diary of what that phone did. This notice explains in plain language what is recorded, what is never recorded, who can read it, and how it is deleted.

**The short version.** The diary lives on your family's own server, not ours. There is no analytics SDK, no advertising library, no crash reporter, no Google Play Services, and no Firebase in the app — the licence audit refuses them by coordinate. The phone shows what it is doing: the Accessibility service appears in Android's settings, every limit produces a block screen that says why, and the child can read the policy, read this notice, and export their own diary. Notification text, screen text, message and call detail, and location beyond a coarse grid each require a consent record the **server** enforces: without it the field is stripped before it is stored, whatever the app says.

## 1. Who is the controller

The app has no service of its own. It talks to a Supabase backend and a parent portal that someone runs — usually the parent, on a host they choose, which is what "self-hosted" means here. **That operator is the data controller**, not the author of this repository: they decide who is invited to the family, how long they keep backups of their own server, and who can read the database at the filesystem level. The published APK points at the author's instance so a family can try the product without running a server, and the same rules apply there.

## 2. What the phone records

Collection follows the signed policy exactly: the phone generates an event only for a category the active policy lists. It never records first and suppresses afterwards, and it keeps no count of what it withheld.

| What | Detail | Default |
| --- | --- | --- |
| App installs, updates, removals | package name, time | on |
| App opens, screen on/off, unlocks, restarts | package name, timestamps — no content | on |
| App usage | foreground seconds per app, from Android's own usage store | on |
| Notification **metadata** | app, time, count | on |
| Notification **text** | title and body as posted | consent |
| Screen **text** | the visible text of the foreground app | consent |
| Location | one sample per interval that the policy sets | consent, and coarse by default |
| Calls and messages | **metadata only**: kind, direction, duration, and the peer as a family-salted hash | policy + consent + permission |
| File details | **metadata only**: name, path, size, MIME type, modified time and a short hash of the first 64 KiB of each file. Contents are never read past that sample and never sent | policy + consent + permission |
| Capture requests | a photo, screenshot, or up to 30 seconds of audio or video, **only** when a parent asks and the child answers | per request, off by default |
| Device facts | model, Android version, capabilities, fold posture, whether it is Device Owner | on |

Four of those deserve their own sentence.

- **Coarse grid, not an address.** A location sample is rounded to two decimal places (about 1.1 km) on the *phone*, before upload, unless the family has consented to exact coordinates. The server rounds again, so a coarse sample and a coarsened one are indistinguishable in the database. Background location needs Android's "Allow all the time" setting; until it is granted, the phone reports background location as denied and the portal names that one setting instead of showing a silent gap.
- **Communication metadata is not communication content.** No message body, no attachment, no raw phone number, and no contact name is written. The peer is hashed with a per-family salt, and the salt label is stored beside the hash so the same peer is recognisable within one family and meaningless outside it.
- **Screen layout is structural, not an image.** With the child's consent, screen text may also store a monochrome structural box layout of the visible screen. It contains no pixel screenshot, password fields, blocked apps, or keyboard internals. The layout is retained for up to 72 hours and never for more than 7 days; both the parent and the child can see it, and every parent read is logged in the audit trail.
- **A capture is visible and bounded.** The child sees the request and answers it; silence never counts as consent, an unanswered request lapses after five minutes, and an expired request is recorded as expired rather than accepted late. Android's own camera and microphone indicators are never suppressed. Artifacts are capped at 30 seconds, stored in a private bucket under a server-chosen path, and deleted after 72 hours.

## 3. What is never recorded

- Keystrokes typed into password fields. Screen text skips them, and skips any app on the parent's block list.
- The content of messages, emails, or calls. Only the metadata row above.
- Contact lists, photo libraries, calendars, or browsing history.
- Audio or video other than a capture request the child answered. There is no always-on microphone or camera path in this app, and no hidden indicator.
- Advertising identifiers, and anything at all sent to a third-party analytics, crash, or attribution service. The server functions may not import a third-party CDN or external module, and the licence audit refuses tracking and advertising SDKs by coordinate.
- Anything belonging to another family. Every table is isolated per family in the database and every change re-checks family membership on the server.

## 4. Who can read it

Members of the family, according to their role (owner, adult, or child), through the portal. Database access is isolated to your own family, and co-parents see the same family, not each other's other families. A child with a paired device can export their own diary: exports are available to both the parent and the child.

Reading diary content is itself recorded. Any path that returns diary entries, screen text, location, media, or a backup first appends a sensitive-read entry to the audit log — that ordering is enforced on the server, not by the caller — and the portal's audit page shows the result. The audit log is append-only: the database refuses edits and deletions except during a family deletion purge.

## 5. How long it is kept

- **Live events:** 72 hours, or the newest 2,000 rows per device, whichever comes first. Expiry moves older rows to the archive table rather than deleting them, and every read path combines both so older history stays readable.
- **Daily summaries:** one daily summary row per device per day (usage seconds and up to three package names, no labels) for 90 days. A day that never arrived is recorded as *unknown*, never as zero.
- **Media captures:** 72 hours after the artifact is written, then both the record and the stored file are removed.
- **Portal sessions:** 30 minutes of idle time, 12 hours at most, revocable from [Sessions](/account/sessions).
- **The phone:** the device is the system of record for its own history. Unpairing stops the sync, not the local diary.
- **Deletion:** a family deletion request is carried out by a purge job 72 hours after it is requested, giving a grace period for a change of mind. The purge removes the events, the archive, the media, the enrollment and provisioning material, and the family record in one transaction, and returns a signed receipt.

## 6. What the child can see and do

- Read the policy that is being enforced, and the block list.
- See why a limit fired; the block screen names the rule.
- Ask for more time from the block screen; a parent answers in the portal.
- Export their own diary.
- Read this notice offline in the app's **Privacy & Security** card beside the **Licences and attribution** card in the About tab.

A child who reflashes the phone, or hands it to someone who does, leaves the threat model: after a factory reset the phone is a different phone, and the portal shows it silent. That is a limitation of the design, not a claim that it cannot happen.

<!-- section: en/privacy_repo_extras -->
## 7. Android permissions and why

Every one of these is declared in `android/app/src/main/AndroidManifest.xml` with the reason beside it. Declaring a permission grants nothing; Android asks the user separately, and the app reports what it actually holds.

| Permission | Why it is there |
| --- | --- |
| `INTERNET`, `ACCESS_NETWORK_STATE` | talk to the family's server; no other network use |
| `CAMERA`, `RECORD_AUDIO` | a photo, a video, or up to 30 seconds of audio — only for a capture request the child accepted, while the capture notification is on screen; Android asks for each sensor at the moment of use, and nothing records between requests |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CAMERA`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION` | declaring a service type grants nothing by itself: it is what makes the visible capture notification legal on Android 14+, so a capture cannot run without something on screen saying it is running. A screenshot additionally needs Android's own screen-capture consent dialog, every time |
| `POST_NOTIFICATIONS` | the watchdog says on the phone itself when limits are switched off |
| `PACKAGE_USAGE_STATS` | app opens and foreground time, which is the diary's core |
| `QUERY_ALL_PACKAGES` | Device Owner offboarding must find and restore stripped system packages; the manifest comment explains why the narrower `<queries>` scope does not cover it |
| `RECEIVE_BOOT_COMPLETED` | one `BOOT` event, which is what explains a gap in the diary |
| `SCHEDULE_EXACT_ALARM` | bedtime and Focus Mode boundaries; falls back to an idle alarm |
| `READ_CALL_LOG`, `READ_SMS` | the metadata row in §2 — never bodies, never raw peers |
| `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO` (Android 13+), `READ_EXTERNAL_STORAGE` (Android 12 and below only, `maxSdkVersion="32"`), `MANAGE_EXTERNAL_STORAGE` (all-files access, Android 11+) | the `file_system` category: a file's name, path, size, MIME type and modification time, for the files in shared storage, Downloads, Documents and the media collections. File contents are never read and never sent. All-files access is granted only from Android's own "All files access" switch, and it is what makes the whole storage tree visible instead of only the media folders. Opt-in per category, off by default |
| `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION`, `ACCESS_BACKGROUND_LOCATION` | location samples, coarsened unless exact coordinates are consented to |
| `REQUEST_INSTALL_PACKAGES` | the self-updater; ordinary installs use the visible confirmation flow |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | the per-app dialog the battery guidance opens; it exempts nothing by itself |
| `SYSTEM_ALERT_WINDOW` | draws the block screen and the visible guard overlay above other apps; the user grants "display over other apps" separately, and the overlay reads no screen content |
| `HIDE_OVERLAY_WINDOWS` | a normal permission that lets the block screen, the provisioning hand-off and the consent screen refuse a touch-stealing overlay |

Two more are not permissions but are disclosed because they are unusual: the app uses an **Accessibility service** (to enforce limits and, with consent, read screen text) and may be a **Device Owner** (to suspend new apps and apply device restrictions). Both are visible in Android's settings, and neither can be granted silently.

## 8. F-Droid AntiFeatures

No AntiFeature applies, and the reasoning is worth stating because a reviewer will look for each one:

- **No `Tracking`** — no analytics, telemetry, crash reporting, or advertising SDK is present; the licence audit refuses Google Play Services, Firebase, Crashlytics, Play Core and advertising libraries by coordinate, and the Edge Functions may not import a CDN.
- **No `Ads`** — there is no ad library and no ad network.
- **No `NonFreeNet`** — the app talks to a Supabase instance the family runs, over HTTPS; no service is required by the app's licence or by a proprietary API.
- **No `NonFreeAssets`/`NonFreeAdd`** — every shipped component is under an allowed licence and named in [NOTICE](NOTICE); the licence audit fails the build otherwise.
- **No `UpstreamNonFree`** — the source in this repository is the source of the build.

The unusual permissions above (`QUERY_ALL_PACKAGES`, the Accessibility service, Device Owner) are disclosed here and in the store description; none of them is an AntiFeature.

## 9. What this notice does not promise

- Backups of the operator's own server. If the family's host loses a disk, that is their backup policy, not this app's.
- Anything about a phone whose owner has root, the signing key, and no interest in the child's privacy. The threat model is a child who does not control the key.
- The retention of a *self-hosted* deployment, if its operator changes the defaults. The numbers above are what the migrations implement.

## 10. Changes and contact

This file is generated from `docs/trust-docs.md` and changes with the product; the changelog entry for a release says when it did. The design documents remain the engineering authority — [docs/01](docs/01-product-and-scope.md) §1–§3 for scope, [docs/06](docs/06-security-and-integrity.md) §17 for the security model, and [docs/15](docs/15-threat-model.md) §25 for threat boundaries. Report a privacy or security problem privately through [SECURITY.md](SECURITY.md) — never in a public issue, because a bypass described in public has already told every child who reads the repository how to use it.

<!-- section: es/privacy -->
# Aviso de privacidad

Phone Diary es un programa de control parental: funciona en el teléfono del menor y lleva un diario de lo que hizo ese teléfono. Este aviso explica en lenguaje sencillo qué se registra, qué nunca se registra, quién puede leerlo y cómo se elimina.

**La versión corta.** El diario vive en el propio servidor de tu familia, no en el nuestro. No hay SDK de analítica, biblioteca de publicidad, servicio de informes de fallos, Google Play Services ni Firebase en la aplicación: la auditoría de licencias los rechaza por identificador. El teléfono muestra lo que hace: el servicio de Accesibilidad aparece en los ajustes de Android, cada límite muestra una pantalla de bloqueo que explica el motivo, y el menor puede leer la política, leer este aviso y exportar su propio diario. El texto de notificaciones, el texto en pantalla, los detalles de llamadas y mensajes y la ubicación más allá de una cuadrícula aproximada requieren un registro de consentimiento que el **servidor** exige: sin él, el campo se elimina antes de guardarse, diga lo que diga la aplicación.

## 1. Quién es el responsable de los datos

La aplicación no tiene un servicio propio. Se comunica con un servidor Supabase y un portal para padres que gestiona alguien — normalmente el padre o la madre en un servidor de su elección, que es lo que significa "autoalojado" aquí. **Esa persona operadora es responsable de los datos**, no el autor de este repositorio: decide a quién se invita a la familia, cuánto tiempo conserva copias de seguridad de su propio servidor y quién puede leer la base de datos en el sistema de archivos. El APK publicado apunta a la instancia del autor para que una familia pueda probar el producto sin operar un servidor, y allí se aplican las mismas reglas.

## 2. Qué registra el teléfono

La recogida sigue exactamente la política firmada: el teléfono genera un evento solo para las categorías que figuran en la política activa. Nunca graba primero para ocultar después, y no lleva recuento de lo que omitió.

| Qué | Detalle | Valor inicial |
| --- | --- | --- |
| Instalaciones, actualizaciones y desinstalaciones de apps | nombre del paquete y hora | activado |
| Aperturas de apps, encendido/apagado de pantalla, desbloqueos y reinicios | nombre del paquete y marcas de tiempo, sin contenido | activado |
| Uso de aplicaciones | segundos en primer plano por app, desde el registro de uso de Android | activado |
| **Metadatos** de notificaciones | aplicación, hora y cantidad | activado |
| **Texto** de notificaciones | título y cuerpo tal como se publicaron | con consentimiento |
| **Texto** en pantalla | el texto visible de la aplicación en primer plano | con consentimiento |
| Ubicación | una muestra por intervalo fijado en la política | con consentimiento, y aproximada por defecto |
| Llamadas y mensajes | **solo metadatos**: tipo, dirección, duración y el contacto como huella salada por familia | política + consentimiento + permiso |
| Detalles de archivos | **solo metadatos**: nombre, ruta, tamaño, tipo MIME, fecha de modificación y una huella breve de los primeros 64 KiB de cada archivo. El contenido nunca se lee más allá ni se envía | política + consentimiento + permiso |
| Solicitudes de captura | una foto, captura de pantalla o hasta 30 segundos de audio o vídeo, **solo** cuando un adulto pregunta y el menor responde | por solicitud, desactivado por defecto |
| Datos del dispositivo | modelo, versión de Android, capacidades, estado de pantalla plegable y si es propietario del dispositivo | activado |

Cuatro de esos puntos merecen una explicación propia.

- **Cuadrícula aproximada, no una dirección.** Una muestra de ubicación se redondea a dos decimales (alrededor de 1,1 km) en el *teléfono* antes de enviarla, salvo que la familia haya dado consentimiento para coordenadas exactas. El servidor vuelve a redondearla, de modo que una muestra aproximada y una redondeada son indistinguibles en la base de datos. La ubicación en segundo plano requiere el ajuste "Permitir siempre" de Android; hasta que se concede, el teléfono informa que está denegada y el portal señala ese ajuste concreto en lugar de mostrar un hueco silencioso.
- **Los metadatos de comunicación no son contenido.** No se guarda ningún cuerpo de mensaje, archivo adjunto, número de teléfono en claro ni nombre de contacto. La otra persona se convierte en una huella con una sal propia de la familia para reconocer al mismo contacto dentro de la familia sin que tenga sentido fuera de ella.
- **El esquema de pantalla es estructural, no una imagen.** Con consentimiento del menor, el texto en pantalla también puede guardar un esquema monocromo de cajas estructurales de la pantalla visible. No contiene capturas de píxeles, campos de contraseña, aplicaciones bloqueadas ni el teclado. El esquema se conserva hasta 72 horas y nunca más de 7 días; tanto adultos como el menor pueden verlo, y cada lectura de un adulto queda registrada en el historial de auditoría.
- **Cada captura es visible y acotada.** El menor ve la solicitud y responde; el silencio nunca cuenta como consentimiento, una solicitud sin respuesta caduca tras cinco minutos y se registra como caducada en lugar de aceptarse tarde. Los indicadores de cámara y micrófono de Android nunca se ocultan. Los archivos tienen un tope de 30 segundos, se guardan en un espacio privado con una ruta elegida por el servidor y se eliminan tras 72 horas.

## 3. Qué nunca se registra

- Pulsaciones en campos de contraseña. El texto en pantalla las omite, y omite cualquier aplicación de la lista de bloqueo.
- El contenido de mensajes, correos electrónicos o llamadas. Solo la fila de metadatos anterior.
- Listas de contactos, galerías de fotos, calendarios o historial de navegación.
- Audio o vídeo distinto de una solicitud de captura aceptada por el menor. No existe micrófono ni cámara siempre activos en esta aplicación, ni indicadores ocultos.
- Identificadores publicitarios ni datos enviados a servicios externos de analítica, informes de fallos o atribución. Las funciones del servidor no pueden importar módulos externos y la auditoría de licencias rechaza SDKs de seguimiento y publicidad.
- Nada perteneciente a otra familia. Cada tabla está aislada por familia en la base de datos y cada cambio vuelve a comprobar la pertenencia en el servidor.

## 4. Quién puede leerlo

Los miembros de la familia, según su rol (propietario, adulto o menor), a través del portal. El acceso a la base de datos está aislado a tu propia familia, y los adultos de la familia ven la misma familia, nunca otras familias. El menor con un dispositivo vinculado puede exportar su propio diario: las exportaciones están disponibles tanto para los adultos como para el menor.

Leer el contenido del diario también queda registrado. Cualquier ruta que devuelve entradas del diario, texto en pantalla, ubicación, capturas o una copia de seguridad añade primero un registro de lectura sensible al historial de auditoría — ese orden lo impone el servidor — y la página de auditoría del portal muestra el resultado. El historial de auditoría es de solo adición: la base de datos rechaza ediciones y borrados salvo durante la purga por eliminación de la familia.

## 5. Cuánto tiempo se conserva

- **Eventos activos:** 72 horas o las 2.000 filas más recientes por dispositivo, lo que ocurra primero. Al caducar pasan a la tabla de archivo en lugar de borrarse, y cada lectura combina ambas para que el historial antiguo siga siendo legible.
- **Resúmenes diarios:** una fila diaria por dispositivo (segundos de uso y hasta tres nombres de paquetes, sin etiquetas) durante 90 días. Un día que nunca llegó se registra como *desconocido*, nunca como cero.
- **Capturas multimedia:** 72 horas después de escribirse el archivo; luego se eliminan tanto el registro como el archivo.
- **Sesiones del portal:** 30 minutos de inactividad, 12 horas como máximo, revocables desde [Sesiones](/account/sessions).
- **El teléfono:** el dispositivo es el registro de referencia de su propio historial. Desvincular detiene la sincronización, no el diario local.
- **Eliminación:** una solicitud de eliminación familiar se ejecuta mediante una purga 72 horas después de solicitarse, dejando un margen por si cambias de opinión. La purga elimina los eventos, el archivo, las capturas, el material de vinculación y la fila familiar en una sola transacción, y devuelve un recibo firmado.

## 6. Qué puede ver y hacer el menor

- Leer la política que se está aplicando y la lista de bloqueo.
- Ver por qué se activó un límite: la pantalla de bloqueo nombra la regla.
- Pedir más tiempo desde la pantalla de bloqueo; un adulto responde en el portal.
- Exportar su propio diario.
- Leer este aviso sin conexión en la tarjeta **Privacidad y seguridad** junto a **Licencias y atribución** en la pestaña Acerca de de la aplicación.

Si alguien reinstala el sistema del teléfono, ese dispositivo sale del modelo de seguridad: tras un restablecimiento de fábrica es un teléfono distinto y el portal lo muestra en silencio. Es un límite del diseño, no una afirmación de que no pueda ocurrir.

<!-- section: en/security -->
# Security and honest limits

Every family safety tool has two lists: what the software actively enforces, and what no software can prove or prevent on its own. This page states both in plain language so parents and children can inspect how Phone Diary protects records and where its limits are.

## 1. Who is protected against what

Phone Diary is built for one family: a child's phone, one or two parents, and a portal running on a server the family (or someone they trust) operates.

| Situation | Risk | What stops or exposes it |
| --- | --- | --- |
| A compromised or untrusted server | Reading the database, rewriting past records, or showing a misleading web page | Two-parent approval keys kept off the server; a hardware-backed signing key inside the phone's secure storage; independent hourly checkpoints; and offline verification with a saved reference pin |
| One parent acting without the other parent | Using a portal session to read or change settings secretly | Every sensitive read is written to the tamper-evident audit log that the child can also read; major changes require both parents' keys when two-parent custody is active |
| Trying to hide phone activity | Deleting local rows or hiding what was recorded | Every event carries a capture-time sequence number on the phone, and deleting local rows does not erase batches already accepted by the server or the signed overflow receipt for dropped records |

## 2. Keys and two-parent approval

- **Phone signing key:** Newly paired phones create a non-exportable hardware signing key inside Android's secure keystore. The server stores only the public key, and each upload batch is signed by the phone. Older paired phones remain supported during key refresh with their signing method recorded clearly.
- **Policy signing key:** Policy revisions are signed by the server's policy key, and the phone checks every update against its built-in public key before applying it.
- **Parent approval keys:** Each parent can register a personal approval key using a browser passkey or an offline signing card. The private key never leaves the parent's device.
- **Two-parent approval (2-of-2):** When two parents have active approval keys in a household, five high-impact actions require both parents to sign the exact same request: publishing a policy change, removing Device Owner management, resetting the phone, deleting the family (which also waits 72 hours), and rotating the phone's offline break-glass seed.
- **Six-word confirmation code:** Every two-parent approval page displays six words derived directly from the exact request being signed. Both parents compare those six words on separate screens before approving; if any word differs, do not sign. Destructive actions also require typing the household name or phone nickname first.

## 3. Emergency controls, backups, and deletion

- **Offline parent codes:** Four offline emergency codes allow extra time, a short pause, or releasing one app when there is no network. Once two-parent custody is active, the server disables single-parent emergency unenrollment so the server cannot bypass both parents.
- **Emergency stop and safety floor:** An emergency stop halts collection immediately and blocks scheduled wipes for 72 hours. Emergency numbers (such as 911, 988, and ICE) and the lock-screen dialer stay reachable regardless of policy.
- **Encrypted backups:** Nightly database backups are encrypted to the parent's public backup key before leaving the server. The backup script refuses to run if a private decryption key is present on the server, and restore drills re-verify the file hash before accepting a restore.
- **72-hour deletion cooling-off:** Scheduling family deletion writes an immediate audit entry visible to every member, including the child. Cancelling within 72 hours leaves the household unchanged.

## 4. Checking the record offline

Parents and children can export the family verification bundle from the portal's Proof & integrity page or from the phone, and verify it offline with no network access. The verifier checks six links:

1. The family's audit log chain from its starting entry to its latest entry.
2. Each phone's event chain across both active and archived records.
3. Each upload batch digest, event count, sequence window, and phone signature when present (batches without a phone signature are reported clearly, never silently passed).
4. Each policy revision's server signature, plus the second parent's co-signature when two-parent custody is active.
5. The external checkpoint chain.
6. Software parity: comparing the app build hash reported by each phone against the approved release hashes pinned in the latest signed policy.

## 5. Honest limits: what verification proves and cannot prove

Every security tool has boundaries. If a claim elsewhere promises more than this list, treat it as marketing rather than a guarantee.

- **A signature proves origin, not truth.** A signed event proves that a phone's key signed those bytes; it cannot prove the phone was free of malware.
- **A standalone export cannot defeat a server that rewrote every hash.** Exporting and saving an out-of-band reference pin outside the server, together with independent checkpoints stored in a parent-controlled append-only bucket, is what exposes a full server rewrite. If a server never sends checkpoints or release reports, the verifier flags them as missing or stale rather than verified.
- **Verification covers only the exported window.** Export bundles cover a fixed recent window (by default the newest 5,000 events per phone, 20,000 audit entries, and 10,000 checkpoints); truncated windows are labelled rather than silently passed.
- **A web page can lie on screen.** That is why two-parent approvals use six confirmation words checked on a second screen, and why offline verifiers exist. Signing without comparing the words skips the protection.
- **Unlocked phones and factory resets.** Anyone holding an unlocked phone can read what the app can read, or uninstall or factory-reset it. Previously uploaded signed batches remain, and the portal shows the phone silent, but local enforcement cannot survive a factory reset.
- **Device manufacturer differences.** Device Owner behavior varies across Android manufacturers and versions; on-device testing covers only the tested handsets and Android versions documented in the test logs.
- **Lost recovery keys under two-parent custody.** When two-parent custody disables server-issued unenrollment codes, losing both parents' recovery keys and passkeys means there is no remote server bypass to remove management.
- **Screen layout snapshots are not pixel screenshots.** Consented screen layouts are monochrome structural boxes only. Custom canvas views, DRM-protected video, and cross-origin web views appear as hatched placeholders, and the layout makes no claim about colors or who is speaking.
- **Public transparency log links.** A public log anchor is shown only when the exported bundle actually includes one; otherwise the verifier states plainly that none is attached.

## 6. Reporting a privacy or security problem

If you find a privacy leak, a bypass, or a control that promises more than it enforces, report it privately through the repository's security advisory channel rather than in a public issue tracker.

<!-- section: es/security -->
# Seguridad y límites honestos

Toda herramienta de seguridad familiar tiene dos listas: lo que el programa impone de verdad y lo que ningún programa puede demostrar o impedir por sí solo. Esta página explica ambas en lenguaje sencillo para que adultos y menores sepan cómo protege Phone Diary los registros y dónde están sus límites.

## 1. Qué protege frente a cada riesgo

Phone Diary está pensado para una familia: el teléfono del menor, uno o dos adultos responsables y un portal ejecutándose en un servidor que opera la familia o alguien de su confianza.

| Situación | Riesgo | Qué lo detiene o lo deja al descubierto |
| --- | --- | --- |
| Un servidor comprometido o poco fiable | Leer la base de datos, reescribir registros pasados o mostrar una página web engañosa | Claves de aprobación de dos adultos guardadas fuera del servidor; clave de firma en el almacén seguro del teléfono; puntos de control independientes cada hora; y verificación sin conexión con un pin de referencia guardado |
| Un adulto actuando a espaldas del otro | Usar una sesión del portal para leer o cambiar ajustes en secreto | Cada lectura sensible se anota en el registro de auditoría verificable que el menor también puede leer; los cambios importantes exigen las claves de ambos adultos cuando la custodia compartida está activa |
| Intentar ocultar actividad del teléfono | Borrar filas locales u ocultar lo que se registró | Cada evento lleva un número de secuencia asignado en el teléfono, y borrar filas locales no borra los lotes ya aceptados por el servidor ni el recibo firmado por desbordamiento |

## 2. Claves y aprobación de dos adultos

- **Clave de firma del teléfono:** Los teléfonos vinculados recientemente crean una clave de firma no exportable dentro del almacén seguro de Android. El servidor solo guarda la clave pública, y el teléfono firma cada lote enviado. Los teléfonos vinculados antes siguen siendo compatibles durante la renovación con su método de firma indicado con claridad.
- **Clave de firma de políticas:** El servidor firma cada revisión de política y el teléfono verifica cada actualización con su clave pública integrada antes de aplicarla.
- **Claves de aprobación de los adultos:** Cada adulto puede registrar una clave personal mediante una clave de acceso del navegador o una tarjeta de firma sin conexión. La clave privada nunca sale del dispositivo del adulto.
- **Aprobación de dos adultos (2 de 2):** Cuando dos adultos tienen claves activas en un hogar, cinco acciones críticas requieren que ambos firmen exactamente la misma solicitud: publicar un cambio de política, retirar la administración de propietario del dispositivo, restablecer el teléfono, eliminar la familia (que además espera 72 horas) y rotar la semilla de emergencia sin conexión del teléfono.
- **Código de confirmación de seis palabras:** Cada página de firma conjunta muestra seis palabras calculadas directamente sobre los datos exactos que se firman. Ambos adultos comparan esas seis palabras en pantallas distintas antes de aprobar; si alguna palabra difiere, no firmes. Las acciones destructivas exigen además escribir primero el nombre del hogar o del teléfono.

## 3. Controles de emergencia, copias de seguridad y eliminación

- **Códigos sin conexión para adultos:** Cuatro códigos de emergencia permiten dar tiempo extra, pausar brevemente o liberar una aplicación cuando no hay red. Cuando la custodia compartida está activa, el servidor desactiva la desvinculación de emergencia por un solo adulto para que el servidor no pueda saltarse a ambos.
- **Parada de emergencia y suelo de seguridad:** Una parada de emergencia detiene la recogida de inmediato y bloquea borrados programados durante 72 horas. Los números de emergencia (como 911, 988 e ICE) y el marcador de la pantalla de bloqueo siguen disponibles con independencia de la política.
- **Copias de seguridad cifradas:** Las copias nocturnas se cifran con la clave pública de respaldo del adulto antes de salir del servidor. El script de respaldo se niega a ejecutarse si encuentra una clave privada de descifrado en el servidor, y las pruebas de restauración vuelven a comprobar la huella del archivo antes de aceptarlo.
- **Espera de 72 horas al eliminar:** Programar la eliminación familiar crea de inmediato una entrada de auditoría visible para todos los miembros, incluido el menor. Cancelar dentro de las 72 horas deja el hogar intacto.

## 4. Comprobar el registro sin conexión

Adultos y menores pueden exportar el paquete de verificación familiar desde la página de Prueba e integridad del portal o desde el teléfono, y comprobarlo sin conexión a internet. El verificador revisa seis enlaces:

1. La cadena de auditoría familiar desde su primera entrada hasta la última.
2. La cadena de eventos de cada teléfono entre registros activos y archivados.
3. La huella, el recuento de eventos, la ventana de secuencia y la firma del teléfono en cada lote subido (los lotes sin firma del teléfono se señalan con claridad y nunca se aprueban en silencio).
4. La firma del servidor en cada revisión de política y la firma del segundo adulto cuando la custodia compartida está activa.
5. La cadena externa de puntos de control.
6. Paridad del programa: comparar la huella de compilación que informa cada teléfono con las huellas aprobadas fijadas en la última política firmada.

## 5. Límites honestos: qué demuestra la verificación y qué no puede demostrar

Toda herramienta de seguridad tiene límites. Si una afirmación en otro lugar promete más que esta lista, trátala como publicidad y no como garantía.

- **Una firma demuestra origen, no verdad.** Un evento firmado prueba que la clave de ese teléfono firmó esos datos; no puede probar que el teléfono estuviera libre de software malicioso.
- **Una exportación aislada no vence a un servidor que reescribió todas las huellas.** Guardar un pin de referencia fuera del servidor, junto con puntos de control independientes en un almacenamiento de solo escritura controlado por los padres, es lo que delata una reescritura completa. Si un servidor nunca envía puntos de control o informes de versión, el verificador los marca como ausentes o caducados, nunca como verificados.
- **La verificación cubre solo la ventana exportada.** Los paquetes de exportación cubren una ventana reciente fija (por defecto los 5.000 eventos más recientes por teléfono, 20.000 entradas de auditoría y 10.000 puntos de control); las ventanas recortadas se etiquetan explícitamente.
- **Una página web puede mentir en pantalla.** Por eso las aprobaciones conjuntas usan seis palabras comprobadas en una segunda pantalla y por eso existen verificadores sin conexión. Firmar sin comparar las palabras anula la protección.
- **Teléfonos desbloqueados y restablecimientos de fábrica.** Quien tenga el teléfono desbloqueado puede leer lo que lee la app, desinstalarla o restablecer el teléfono de fábrica. Los lotes firmados ya enviados permanecen y el portal muestra el teléfono en silencio, pero el control local no sobrevive a un restablecimiento de fábrica.
- **Diferencias entre fabricantes.** El comportamiento de propietario del dispositivo varía según el fabricante y la versión de Android; las pruebas reales cubren solo los teléfonos y versiones documentados en los registros de pruebas.
- **Pérdida de claves de recuperación con custodia compartida.** Cuando la custodia compartida desactiva los códigos de desvinculación emitidos por el servidor, perder las claves de recuperación y de acceso de ambos adultos significa que no hay un atajo remoto del servidor para retirar la gestión.
- **Los esquemas de pantalla no son capturas de píxeles.** Los esquemas consentidos son solo cajas estructurales monocromas. Los lienzos personalizados, vídeos con DRM y vistas web de otro origen aparecen como marcadores rayados, y el esquema no afirma colores ni quién habla.
- **Enlaces al registro público de transparencia.** Un ancla en registro público solo se muestra cuando el paquete exportado incluye una; de lo contrario, el verificador indica claramente que no hay ninguna adjunta.

## 6. Informar de un problema de privacidad o seguridad

Si encuentras una fuga de privacidad, una forma de eludir los controles o una función que promete más de lo que aplica, infórmalo en privado mediante el canal de avisos de seguridad del repositorio y nunca en un problema público.
