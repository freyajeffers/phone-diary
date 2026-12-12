// @ts-check
// Spanish (es) catalog. Written to the same keys as en.js: the completeness gate fails
// when a key is missing, extra, or has a different set of placeholders.

/** @type {Record<string, string | Record<string, string>>} */
export default {
  "shell.brand": "Phone Diary",
  "shell.skip": "Ir al contenido principal",
  "shell.menu": "Menú",
  "shell.nav.family": "Navegación de la familia",
  "shell.nav.account": "Navegación de la cuenta",
  "shell.nav.home": "Inicio",
  "shell.nav.requests": "Solicitudes",
  "shell.nav.household": "Hogar",
  "shell.nav.reports": "Informes",
  "shell.nav.accountPage": "Cuenta",
  "shell.nav.phone": "Navegación del teléfono",
  "shell.nav.deviceStatus": "Estado del dispositivo",
  "shell.nav.limits": "Límites",
  "shell.nav.stats": "Estadísticas",
  "shell.nav.advanced": "Recogida avanzada",
  "shell.nav.calendar": "Calendario escolar",
  "shell.nav.diary": "Diario",
  "shell.nav.demo": "Secciones de la demo",
  "shell.nav.thisPhone": "Este teléfono",
  "shell.nav.lastSeven": "Últimos 7 días",
  "shell.nav.commands": "Comandos recientes",
  "shell.nav.accountSections": "Navegación de la cuenta",
  "shell.nav.passkeys": "Claves de acceso",
  "shell.nav.sessions": "Sesiones",
  "shell.pending": { one: "{count} pendiente", other: "{count} pendientes" },
  "shell.signOut": "Cerrar sesión",
  "shell.signOutHeading": "¿Cerrar la sesión de Phone Diary?",
  "shell.signOutEmail": "Esto cierra la sesión de {email} solo en este navegador.",
  "shell.signOutThisBrowser": "Esto cierra la sesión solo en este navegador.",
  "shell.signOutMeta":
    "El teléfono sigue registrando y cualquier otro navegador sigue con la sesión abierta. Para cerrarlas todas, abre {sessions}.",
  "shell.sessionsLink": "Sesiones",
  "shell.staySignedIn": "Seguir con la sesión abierta",
  "shell.themeGroup": "Tema de color",
  "shell.theme.light": "Claro",
  "shell.theme.dark": "Oscuro",
  "shell.theme.oled": "Negro",
  "shell.theme.auto": "Automático",
  "shell.theme.hcLight": "Contraste claro",
  "shell.theme.hcDark": "Contraste oscuro",
  "shell.footer": "Supervisión transparente y limitada por permisos. El menor puede ver lo que se registra.",
  "shell.description": "Phone Diary: consulta lo que se registra en el teléfono del menor y pon límites.",
  "shell.languageGroup": "Idioma",
  "shell.languageLabel": "Idioma",
  "shell.languageChange": "Cambiar idioma",
  "shell.language.en": "English",
  "shell.language.es": "Español",

  "badge.namedByPhone": "nombre puesto en el teléfono",
  "badge.namedByPhoneNote": "El niño o la niña cambió el nombre de este teléfono. Es el nombre que eligió, no uno que hayas puesto tú.",

  "notice.family-created": "Tu familia está lista. El siguiente paso es el teléfono de tu hijo o hija.",
  "notice.family-exists": "Ya tenías una familia, así que aquí está: no se duplicó nada.",
  "notice.joined": "Te has unido a esta familia. Puedes ver lo que registra, y el menor también.",
  "notice.device-removed": "Ese teléfono ya no está en tu lista. Su historial permanece en el diario.",
  "notice.home-set": "El hogar está definido. Cada teléfono indica ahora si está allí.",
  "notice.home-cleared": "El hogar se ha olvidado. No se deduce nada en su lugar.",
  "notice.home-no-location": "Ningún teléfono ha informado una ubicación todavía, así que no hay un lugar que usar.",
  "notice.home-failed": "No se guardó. Inténtalo de nuevo.",
  "notice.home-expired": "Ese formulario caducó. Inténtalo de nuevo.",
  "notice.form-expired": "Ese formulario caducó. Inténtalo de nuevo.",
  "notice.invite-failed": "No se pudo crear una invitación ahora mismo. Inténtalo de nuevo.",
  "notice.command-sent": "Comando en cola. El dispositivo lo aplica en su próxima conexión.",
  "notice.session-ended": "Ese navegador ha cerrado la sesión. Se detendrá en su próximo clic.",
  "notice.sessions-ended": "Los otros navegadores han cerrado la sesión. Se detendrán en su próximo clic.",
  "notice.sessions-none": "No quedaba nada que cerrar. Este navegador es el único con sesión abierta.",
  "notice.time-request-approved": "Tiempo concedido. El teléfono añade los minutos en su próxima conexión.",
  "notice.time-request-denied": "No se añadió tiempo. El teléfono mantiene el límite de hoy para esa aplicación.",
  "notice.capture-saved": "Ajustes de recogida guardados. El teléfono los aplica en su próxima conexión.",
  "notice.bundle-imported": "El paquete se importó. Sus entradas siguen las mismas reglas que una subida normal.",
  "notice.deletion-requested":
    "La eliminación está programada. La familia sigue funcionando hasta que caduque el aviso, y puedes cancelarla antes. La dirección del recibo está abajo.",
  "notice.deletion-cancelled": "La eliminación está cancelada. La familia y sus teléfonos están exactamente como estaban.",
  "notice.deletion-approved":
    "Tu acuerdo está registrado. La eliminación se ejecuta cuando caduca el aviso, salvo que el propietario la cancele.",
  "notice.alert-acknowledged":
    "Alerta confirmada. Nada cambió en el teléfono: esto registra que la has visto.",
  "notice.member-role-saved": "El rol de esa persona ha cambiado. La base de datos lo aplica desde ahora, no esta página.",
  "notice.member-removed": "Ese adulto ya no forma parte del hogar. El diario sigue diciendo quién podía leerlo.",
  "notice.child-created": "Menor añadido. Asigna teléfonos a este menor para compartir un presupuesto.",
  "notice.child-updated": "Guardado. La próxima conexión usa los nuevos ajustes.",
  "notice.device-assigned": "Esa pantalla ahora informa al presupuesto de este menor.",
  "notice.pause-started":
    "Todos los teléfonos administrados están en pausa. Cada uno la termina según su propio reloj, así que un teléfono sin red queda libre cuando se acaba el tiempo.",
  "notice.pause-ended": "La pausa terminó. Los teléfonos reanudan su actividad en la próxima conexión.",
  "notice.media-requested":
    "La solicitud está en cola. El teléfono se la muestra al menor y caduca en cinco minutos si nadie responde.",
  "notice.trust-recorded":
    "Ese nivel está registrado. El menor puede verlo, al igual que cualquier lector posterior del historial.",

  "error.session": "Ese formulario caducó, así que no se cambió nada. Inténtalo de nuevo.",
  "error.csrf": "Ese formulario caducó, así que no se cambió nada. Inténtalo de nuevo.",
  "error.confirm-name": "Ese no es el nombre de este teléfono, así que no se cambió nada.",
  "error.confirm-reset": "Ese no es el nombre de este teléfono, así que el teléfono no se restableció.",
  "error.confirm-family": "Ese no es el nombre de esta familia, así que no se eliminó nada.",
  "error.delete-forbidden": "Solo el propietario puede eliminar una familia, así que no se eliminó nada.",
  "error.delete-no-key":
    "El servidor no tiene configurada una clave de eliminación, así que no se eliminó nada. Quien administra este portal debe configurarla primero.",
  "error.delete-failed": "La eliminación no pudo iniciarse ahora mismo. No se cambió nada; inténtalo de nuevo.",
  "error.delete-not-pending": "Esa eliminación ya no está pendiente, así que no se cambió nada.",
  "error.delete-too-late":
    "El aviso ya caducó y la eliminación ha comenzado, así que no se puede cancelar.",
  "error.approve-forbidden": "Solo un adulto de esta familia puede aceptar una eliminación.",
  "error.approve-already": "Ya has aceptado esta eliminación.",
  "error.approve-failed": "Ese acuerdo no pudo registrarse ahora mismo. No se cambió nada; inténtalo de nuevo.",
  "error.already": "Ese teléfono ya está retirado.",
  "error.missing": "Ese teléfono ya no está en esta familia.",
  "error.failed": "Ese teléfono no pudo retirarse ahora mismo. Inténtalo de nuevo.",
  "error.role-last-owner":
    "Una familia siempre conserva un propietario, así que ese cambio fue rechazado. Da antes el rol de propietario a otra persona.",
  "error.role-forbidden":
    "Solo un propietario puede cambiar el rol de un adulto o retirarlo, así que no se cambió nada.",
  "error.child-invalid":
    "Ese menor o ajuste de límite fue rechazado: hace falta un nombre, la zona horaria debe ser real y el margen sin conexión va de 0 a 900 segundos.",
  "error.child-failed": "No se guardó, así que no se cambió nada. Inténtalo de nuevo.",
  "error.sync-request-expired": "Ese formulario de sincronización caducó. Recarga la página e inténtalo de nuevo.",
  "error.sync-request-failed": "La solicitud de sincronización no pudo encolarse. El teléfono no cambió; inténtalo de nuevo.",
  "error.day-override-unknown":
    "Eso no es un día de nieve ni un día de enfermedad, así que no se envió nada. Usa uno de los dos botones.",
  "error.day-override-no-policy":
    "Este teléfono aún no tiene controles de dispositivo gestionado, así que no hay un día escolar que sustituir. Activa primero los controles de dispositivo gestionado.",
  "error.lost-needs-managed": "El modo perdido necesita un teléfono totalmente gestionado, así que no se envió nada.",
  "error.override-invalid":
    "No se pudo leer esa aplicación o duración, así que no se envió nada. Elige una aplicación de la lista y entre 5 y 1.440 minutos.",
  "error.capture-failed": "Ese ajuste de recogida no se guardó. No cambió nada; inténtalo de nuevo.",
  "error.breakglass-not-set-up":
    "Ese teléfono aún no ha configurado un código sin conexión, así que no hay nada que derivar. Inténtalo de nuevo cuando se conecte.",
  "error.breakglass-unavailable": "El servidor no tiene configurada una clave de emergencia, así que no puede crear un código.",
  "error.breakglass-forbidden": "Ese código es para el propietario de la familia, así que no se emitió nada.",
  "error.breakglass-rate-limited":
    "Se pidieron demasiados códigos en los últimos cinco minutos. Espera un momento e inténtalo de nuevo.",
  "error.breakglass-failed": "El código no pudo crearse ahora mismo. Nada cambió en el teléfono; inténtalo de nuevo.",
  "error.bundle-passphrase":
    "Esa contraseña es demasiado corta. Usa al menos 12 caracteres, los mismos que escribes en el teléfono.",
  "error.bundle-no-policy": "Este teléfono no tiene una política publicada que llevar, así que aún no hay nada que descargar.",
  "error.bundle-not-bundle": "Ese archivo no pudo abrirse como un paquete de Phone Diary. Revisa el archivo y la contraseña.",
  "error.bundle-wrong-device": "Ese paquete pertenece a otro teléfono, así que no se importó nada.",
  "error.bundle-import-failed":
    "El paquete se leyó pero no pudo importarse ahora mismo. No se perdió nada; inténtalo de nuevo.",
  "error.session-missing": "Ese navegador ya no tiene la sesión abierta. La lista de abajo es lo que queda.",
  "error.session-failed": "Ese navegador no pudo cerrar la sesión ahora mismo. No cambió nada; inténtalo de nuevo.",
  "error.session-others-failed":
    "Los otros navegadores no pudieron cerrar la sesión ahora mismo. No cambió nada; inténtalo de nuevo.",
  "error.alert-expired": "Ese formulario caducó, así que la alerta no se confirmó. Inténtalo de nuevo.",
  "error.alert-failed": "Esa alerta no pudo confirmarse ahora mismo. No cambió nada; inténtalo de nuevo.",

  "pageError.generic": "Algo salió mal.",
  "pageError.notFoundHeading": "No encontrado",
  "pageError.returnHome": "Volver al inicio",
  "pageError.tryAgain": "Intentar de nuevo",
  "pageError.notFoundTitle": "Página no encontrada",
  "pageError.notFoundMessage":
    "Esa página no está aquí. Puede ser un enlace a un teléfono o una familia que se retiró, o puede que la dirección esté mal escrita.",
  "pageError.goToFamilies": "Ir a tus familias",
  "pageError.signIn": "Iniciar sesión",
  "pageError.account": "Tu cuenta",
  "pageError.portalHome": "Inicio del portal",
  "pageError.serverHeading": "Algo salió mal",
  "pageError.serverMessage": "El portal tuvo un error inesperado.",
  "pageError.serverMessageRef": "El portal tuvo un error inesperado. Referencia {requestId}.",
  "pageError.reload": "Recargar esta página",
  "pageError.signInAgain": "Iniciar sesión de nuevo",

  "ack.accepted": "Este teléfono aceptó la revisión {revision} {when}.",
  "ack.refusedHeading": "Este teléfono rechazó la revisión {revision}",
  "ack.refusedSuffix": "{when}: {reason}. Los límites de abajo no están en vigor hasta que se corrija.",
  "family.pendingDeletion":
    "Esta familia está programada para eliminarse. No se registra nada nuevo en ella y los registros se borran cuando caduca el aviso; el propietario aún puede cancelarlo.",
  "family.deleted": "Esta familia se ha eliminado. Lo que queda aquí es de solo lectura.",

  "rejection.hash_mismatch": "la política que llegó no coincidía con su propio hash; publícala de nuevo",
  "rejection.signature_invalid":
    "la firma no se verificó con la clave que este teléfono fijó; publícala de nuevo y vuelve a emparejar el teléfono si se rotó la clave de firma de la familia",
  "rejection.signature_not_base64": "la firma no pudo leerse; publícala de nuevo",
  "rejection.key_changed":
    "se firmó con una clave distinta de la que este teléfono confía; vuelve a emparejar el teléfono para que acepte la nueva clave",
  "rejection.incomplete_envelope": "llegó sin una firma que comprobar; publícala de nuevo",
  "rejection.hardening_failed":
    "el teléfono no pudo activar todas las reglas de gestión que la acompañaban",
  "rejection.invalid_policy": "el teléfono rechazó la política por no ser válida",
  "rejection.unknown": "el teléfono rechazó esta política por un motivo no especificado",
};
