# Webhook biométrico resiliente y renovación automática de certificado

Complementa `FEATURE-9-ATTENDANCE-TRACKING.md` (sección 10). Documenta el incidente de septiembre–diciembre 2026, el cambio de código que lo resuelve y la renovación automática del certificado TLS.

---

## 1. Incidente: el reloj dejó de registrar movimientos (08/09/2026 – 29/12/2026)

### 1.1 Síntoma
La tabla de asistencia no tenía movimientos posteriores al 08/09/2026, aunque el reloj Hikvision seguía en uso.

### 1.2 Causa raíz
No fue red, TLS ni certificado. El reloj sí llegaba al backend. El fallo estaba en el procesamiento:

1. El Hikvision reenvía un evento hasta recibir HTTP 200. Mientras no lo recibe, **no envía los eventos siguientes** (la cola queda bloqueada en el primer evento).
2. El evento bloqueado era del 08/09/2026 07:02:22 (`serialNo 79159`). Al procesarlo se violaba la restricción única `uk_attendance_record`.
3. `BiometricWebhookService.process()` es `@Transactional`. `attendanceRecordRepository.save()` lanzaba `DataIntegrityViolationException`, que marca la transacción como *rollback-only*. El `catch` la tragaba, pero al hacer commit Spring lanzaba `UnexpectedRollbackException`, devuelto como HTTP 500.
4. El reloj interpretaba el 500 como fallo y reintentaba cada ~1,3 s, indefinidamente.
5. El tipo de movimiento se resuelve por alternancia (ENTRADA/SALIDA). Con cada reintento el tipo alternaba, y a partir del tercer intento siempre colisionaba con un registro ya guardado.

Qué hizo fallar el primer intento del 08/09 no se pudo determinar. Una vez bloqueada, la cola no se destraba sola.

### 1.3 Resolución
Commit `3618d0a` (rama `dev`). Tras el despliegue el reloj vació la cola completa (todos los eventos desde el 08/09).

---

## 2. Diseño actual del flujo de webhook

```
Reloj ──POST──> gateway (nginx) ──> BiometricWebhookController ──> BiometricWebhookService.process()
                                          │                                │
                                          │ siempre HTTP 200               ├─ token inválido / marca no soportada / payload inválido → orphan
                                          │                                ├─ evento de sistema (sin employeeNoString) → se ignora
                                          │                                ├─ empleado no encontrado → orphan
                                          │                                ├─ ya existe (empleado, fecha, hora) → se ignora
                                          │                                └─ crea AttendanceRecord (ENTRADA/SALIDA por alternancia)
                                          │
                                          └─ si process() lanza excepción → log ERROR
                                             + recordFailure() → orphan (transacción independiente)
```

### 2.1 Reglas que evitan el bloqueo de cola

| Regla | Implementación |
|---|---|
| Un evento duplicado nunca falla | `existsByEmployeeIdAndDateAndTime` se consulta **antes** de insertar. Si existe, se ignora y se responde 200. Ignora el tipo de movimiento a propósito: un reintento no debe generar un registro del tipo opuesto. |
| El controller siempre responde 200 | `try/catch` alrededor de `process()` en `BiometricWebhookController`. |
| Un error inesperado no se pierde | El controller llama `IBiometricWebhookService.recordFailure()`, `@Transactional(REQUIRES_NEW)`. Corre en una transacción independiente, así que el huérfano sobrevive al rollback de la transacción fallida. |
| No hay captura silenciosa de violaciones de integridad | Se eliminó el `catch (DataIntegrityViolationException)` del servicio, que dejaba la transacción en rollback-only. |

Un reloj solo se bloquea si el servidor devuelve no-200. El endpoint ya no puede hacerlo.

### 2.2 Archivos modificados

| Archivo | Cambio |
|---|---|
| `controller/BiometricWebhookController.java` | `try/catch`, llamada a `recordFailure` |
| `service/port/IBiometricWebhookService.java` | Nuevo método `recordFailure` |
| `service/implementation/BiometricWebhookService.java` | Verificación previa de duplicado, `recordFailure` con `REQUIRES_NEW`, se quita el `catch` |
| `repository/AttendanceRecordRepository.java` | `existsByEmployeeIdAndDateAndTime` |
| `config/SecurityConfig.java` | `/actuator/health` y `/actuator/health/**` públicos |

### 2.3 Healthcheck del contenedor
El `HEALTHCHECK` del `Dockerfile` consulta `/actuator/health`, que devolvía 401 por estar protegido. El contenedor figuraba `unhealthy` desde hace meses (`FailingStreak` > 80000), lo que anulaba cualquier alerta basada en ese estado. Ahora es público. Solo expone `health`, sin detalles (`management.endpoint.health.show-details=never`).

---

## 3. Operación y diagnóstico

### 3.1 Cómo detectar un bloqueo de cola
```bash
docker logs psg-api --since 15m 2>&1 | grep -c "Biometric webhook received"
```
Un número alto con el mismo `dateTime` y `serialNo` repetido indica que el reloj está reintentando el mismo evento. Con el código actual esto no debería pasar.

### 3.2 Eventos fallidos
```sql
SELECT received_at, clock_brand, left(error_message, 150) AS error
FROM orphan_biometric_logs
ORDER BY received_at DESC LIMIT 20;
```
Mensajes esperables y su significado:
- `No active employee with DNI …`: empleado dado de baja o DNI mal cargado en el reloj.
- `Invalid webhook token …`: URL mal configurada en el reloj.
- `Unexpected error: …`: error de código o de BD. Revisar el log del backend.

### 3.3 Verificar que no faltan días
```sql
SELECT date, count(*) AS movs, count(DISTINCT employee_id) AS empleados
FROM attendance_records
WHERE date >= '2026-09-07'
GROUP BY date ORDER BY date;
```
El reloj numera sus eventos con `serialNo` consecutivo. Un salto grande en la numeración indica eventos perdidos por desborde del buffer del reloj. Esos se recuperan con la importación por Excel.

---

## 4. Renovación automática del certificado TLS

### 4.1 Arquitectura
- El HTTPS lo termina el contenedor `pcc-gateway` (`nginx:alpine`), con config en `/home/lordgoia/pcc-gateway/nginx/conf.d`.
- Los certificados viven en `/home/lordgoia/pcc-gateway/certbot/conf`, con challenges en `/home/lordgoia/pcc-gateway/certbot/www`.
- El gateway sirve `/.well-known/acme-challenge/` por HTTP (puerto 80) sin redirigir. Eso permite el método `webroot`, que **no necesita liberar el puerto 80** como `standalone`.
- El certbot instalado en el host (`/etc/letsencrypt`) **no es el que se usa**. Su cert está vencido y su timer falla a diario con `port 80 in use`. Es ruido.

### 4.2 Problema detectado
El contenedor `pcc-certbot` era de una sola ejecución: renovaba y salía. Nada lo volvía a ejecutar, y el cert vencía el 30/01/2027, lo que habría tirado el sitio y el reloj.

### 4.3 Solución
**Script** `/usr/local/bin/renew-pcc-cert.sh`:
```sh
#!/bin/sh
set -e
BASE=/home/lordgoia/pcc-gateway/certbot
docker run --rm \
  -v $BASE/conf:/etc/letsencrypt \
  -v $BASE/www:/var/www/certbot \
  certbot/certbot renew --quiet --authenticator webroot --webroot-path /var/www/certbot
docker exec pcc-gateway nginx -s reload
echo "$(date -Is) renew OK"
```

**Cron** `/etc/cron.d/renew-pcc-cert`, lunes y jueves a las 04:17, como root:
```
17 4 * * 1,4 root /usr/local/bin/renew-pcc-cert.sh >> /var/log/renew-pcc-cert.log 2>&1
```

Certbot solo renueva cuando faltan menos de 30 días para el vencimiento. Correrlo dos veces por semana no cuesta nada y da varios intentos antes del vencimiento. El primer intento efectivo será a partir del 31/12/2026.

### 4.4 Verificación
```bash
tail -5 /var/log/renew-pcc-cert.log
echo | openssl s_client -connect projectcivilcontrol.com:443 -servername projectcivilcontrol.com 2>/dev/null | openssl x509 -noout -dates
```
Tras la primera renovación, `notAfter` debe pasar a marzo de 2027.

Prueba sin efectos (simula la renovación):
```bash
sudo docker run --rm \
  -v /home/lordgoia/pcc-gateway/certbot/conf:/etc/letsencrypt \
  -v /home/lordgoia/pcc-gateway/certbot/www:/var/www/certbot \
  certbot/certbot renew --dry-run --authenticator webroot --webroot-path /var/www/certbot
```

### 4.5 Si la renovación falla
1. Mirar `/var/log/renew-pcc-cert.log`. El error de certbot aparece ahí.
2. Confirmar que `curl -I http://projectcivilcontrol.com/.well-known/acme-challenge/x` devuelve 404 y no 301. Si redirige, hay que excluir esa ruta del redireccionamiento en `conf.d`.
3. Ejecutar el script a mano con `sudo /usr/local/bin/renew-pcc-cert.sh`.

---

## 5. Contenedores y reinicio automático

Hallazgo: el contenedor del frontend (`psg-frontend`) se detuvo durante un deploy y no volvió a arrancar, porque no tenía política de reinicio. El resultado fue un 502 en `/` mientras la API funcionaba.

Para evitarlo, los contenedores deben tener `restart: unless-stopped`:
```bash
docker update --restart unless-stopped <frontend> pcc-gateway
```
`psg-api` y `postgres-db` ya lo tienen (`docker-compose.yml`).

---

## 6. Riesgos conocidos y pendientes

| Tema | Detalle |
|---|---|
| Alternancia ENTRADA/SALIDA | El tipo se determina por orden de llegada. Si faltan eventos o llegan desordenados, el resto del día queda invertido. El campo `attendanceStatus` del payload no es confiable en este reloj (informó `checkOut` a las 07:02). |
| Eventos perdidos | Si el reloj estuvo desconectado mucho tiempo, puede haber sobrescrito eventos de su buffer. Recuperar por importación Excel. |
| Log de payload | `BiometricWebhookController` registra el payload completo en INFO (nombres y DNI). Está marcado como temporal. Conviene bajarlo a DEBUG. |
| Monitoreo | No hay alerta propia si el reloj deja de llegar. Opciones: monitor externo sobre `/actuator/health`, o consulta periódica de `max(date)` en `attendance_records`. |
| Timer de certbot del host | `certbot.timer` de Debian falla a diario. Se puede desactivar con `sudo systemctl disable --now certbot.timer` una vez confirmada la renovación del cert real. |

---

## 7. Relojes múltiples y asociación a edificio

### 7.1 Funcionamiento
- Varios relojes pueden usar la **misma URL de webhook** (el token identifica a la empresa, no al dispositivo).
- Cada evento Hikvision trae el `macAddress` del reloj. El parser lo normaliza a minúsculas y lo pasa al servicio.
- Si la MAC no existe para la empresa, se crea un dispositivo automáticamente (`Reloj <mac>`, sin edificio) con `INSERT … ON CONFLICT DO NOTHING`. Esto es seguro ante eventos simultáneos y no deja la transacción en rollback-only.
- Al crear el `AttendanceRecord`, el edificio del dispositivo se copia al registro. Si el dispositivo no tiene edificio, o el edificio fue eliminado, el registro queda sin edificio.
- Si el payload no trae MAC, el registro se crea igual, sin edificio.
- Cambiar el edificio de un reloj afecta solo a los registros **futuros**.

### 7.2 Componentes
| Capa | Elemento |
|---|---|
| BD | Migración `V108__create_biometric_devices.sql`, tabla `biometric_devices` (única por `tenant_id, mac_address`) |
| Backend | `BiometricDevice`, `BiometricDeviceRepository`, `BiometricDeviceService`, `BiometricDeviceController` |
| API | `GET /api/v1/biometric-devices` (permiso `ATTENDANCE_RECORD_READ`), `PATCH /api/v1/biometric-devices/{id}` (`ATTENDANCE_RECORD_WRITE`) con `name`, `buildingId`, `clearBuilding` |
| Frontend | Sección "Relojes detectados" en Configuración de empresa, bajo la URL del webhook |

### 7.3 Alta de un reloj nuevo
1. En la página local del reloj, configurar la URL del webhook (la misma de Configuración de empresa), la hora/zona horaria correctas (UTC-3) y enrolar los empleados con `employeeNo` igual al DNI.
2. Hacer una fichada de prueba. El reloj aparece solo en Configuración de empresa, sección "Relojes detectados".
3. Asignarle nombre y edificio, y guardar.

### 7.4 Backfill de registros históricos (script único)
Los registros automáticos anteriores al deploy no tienen edificio. Se asocian con una sola ejecución, no con una función del sistema. Reemplazar `<ID_EDIFICIO>` y la fecha de corte (día previo a conectar el segundo reloj):

```sql
-- 1) Vista previa
SELECT count(*), min(date), max(date)
FROM attendance_records
WHERE building_id IS NULL
  AND observation LIKE 'Registro automático%'
  AND date < '<FECHA_CORTE>';

-- 2) Aplicar (dentro de una transacción)
BEGIN;
UPDATE attendance_records
SET building_id = <ID_EDIFICIO>
WHERE building_id IS NULL
  AND observation LIKE 'Registro automático%'
  AND date < '<FECHA_CORTE>';
-- verificar el conteo y luego COMMIT; (o ROLLBACK;)
```
Solo toca registros creados por el webhook (por el texto de `observation`) que aún no tienen edificio, así que no modifica los cargados a mano ni los importados por Excel.

### 7.5 Limitaciones
- La MAC identifica al dispositivo. Si se reemplaza el hardware, el reloj nuevo aparece como un dispositivo nuevo y hay que asignarle el edificio.
- Los dispositivos no se eliminan desde el sistema.
- Verificado en una base de prueba: reintentos del mismo evento producen un único registro, la MAC se normaliza, el edificio se copia solo a eventos posteriores a la asignación, y un edificio o dispositivo inexistente devuelve 404.
