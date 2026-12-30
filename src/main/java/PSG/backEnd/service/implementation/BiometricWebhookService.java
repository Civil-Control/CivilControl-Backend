package PSG.backEnd.service.implementation;

import PSG.backEnd.model.entity.OrphanBiometricLog;
import PSG.backEnd.model.entity.Tenant;
import PSG.backEnd.model.entity.employee.AttendanceRecord;
import PSG.backEnd.model.entity.employee.Employee;
import PSG.backEnd.model.enums.employee.MovementType;
import PSG.backEnd.model.entity.BiometricDevice;
import PSG.backEnd.model.entity.Building;
import PSG.backEnd.repository.AttendanceRecordRepository;
import PSG.backEnd.repository.BiometricDeviceRepository;
import PSG.backEnd.repository.EmployeeRepository;
import PSG.backEnd.repository.OrphanBiometricLogRepository;
import PSG.backEnd.repository.TenantRepository;
import PSG.backEnd.service.port.IBiometricWebhookService;
import PSG.backEnd.service.util.TenantContext;
import PSG.backEnd.service.webhook.BiometricParseException;
import PSG.backEnd.service.webhook.BiometricParsedEvent;
import PSG.backEnd.service.webhook.BiometricPayloadParser;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

/**
 * Orchestrates the processing of raw biometric webhook payloads.
 *
 * <p>Flow:</p>
 * <ol>
 *   <li>Resolve the brand-specific {@link BiometricPayloadParser}</li>
 *   <li>Parse the raw JSON → extract employee DNI and timestamp</li>
 *   <li>Set TenantContext from the URL-provided tenantId → look up employee within that tenant</li>
 *   <li>Determine movement type → persist {@link AttendanceRecord}</li>
 *   <li>On parse failure or missing employee → route to {@link OrphanBiometricLog} dead-letter queue</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BiometricWebhookService implements IBiometricWebhookService {

    private final List<BiometricPayloadParser> parsers;
    private final AttendanceRecordRepository attendanceRecordRepository;
    private final EmployeeRepository employeeRepository;
    private final OrphanBiometricLogRepository orphanBiometricLogRepository;
    private final TenantRepository tenantRepository;
    private final BiometricDeviceRepository biometricDeviceRepository;
    private final EntityManager entityManager;

    @Override
    @Transactional
    public void process(String webhookToken, String brand, String rawPayload) {
        String normalizedBrand = brand.toLowerCase().trim();

        // 0. Resolve tenant by webhook token
        Optional<Tenant> tenantOpt = tenantRepository.findByWebhookTokenAndDeletedFalse(webhookToken);
        if (tenantOpt.isEmpty()) {
            log.warn("Invalid webhook token: {}", webhookToken);
            saveOrphan(normalizedBrand, rawPayload, "Invalid webhook token: " + webhookToken);
            return;
        }
        Long tenantId = tenantOpt.get().getId();

        // 1. Resolve parser
        BiometricPayloadParser parser = parsers.stream()
                .filter(p -> p.supports(normalizedBrand))
                .findFirst()
                .orElse(null);

        if (parser == null) {
            saveOrphan(normalizedBrand, rawPayload, "Unsupported clock brand: " + normalizedBrand);
            return;
        }

        // 2. Parse payload
        BiometricParsedEvent event;
        try {
            event = parser.parse(rawPayload);
        } catch (BiometricParseException e) {
            log.warn("Failed to parse {} payload: {}", normalizedBrand, e.getMessage());
            saveOrphan(normalizedBrand, rawPayload, e.getMessage());
            return;
        }

        // 3. Null means system/non-person event — silently skip (not an error)
        if (event == null) {
            log.debug("System event from {} — no employee data, skipping", normalizedBrand);
            return;
        }

        // 4. Validate extracted data
        if (event.employeeDni() == null || event.employeeDni().isBlank()) {
            saveOrphan(normalizedBrand, rawPayload, "Parsed employee DNI is null or blank");
            return;
        }
        if (event.timestamp() == null) {
            saveOrphan(normalizedBrand, rawPayload, "Parsed timestamp is null");
            return;
        }

        // 5. Set tenant context from the URL-provided tenantId
        Long previousTenant = TenantContext.getCurrentTenant();
        try {
            TenantContext.setCurrentTenant(tenantId);

            // 6. Look up employee by DNI within this tenant
            Optional<Employee> employeeOpt = findEmployeeByDni(event.employeeDni());
            if (employeeOpt.isEmpty()) {
                log.warn("No active employee with DNI {} in tenant {} — routing to orphan queue",
                        event.employeeDni(), tenantId);
                saveOrphan(normalizedBrand, rawPayload,
                        "No active employee with DNI " + event.employeeDni() + " in tenant " + tenantId);
                return;
            }

            Employee employee = employeeOpt.get();
            LocalDate date = event.timestamp().toLocalDate();
            LocalTime time = event.timestamp().toLocalTime();

            if (attendanceRecordRepository.existsByEmployeeIdAndDateAndTime(employee.getId(), date, time)) {
                log.debug("Duplicate attendance event ignored: tenant={}, employeeId={}, date={}, time={}",
                        tenantId, employee.getId(), date, time);
                return;
            }

            // 7. Determine movement type (toggle: first of day = ENTRADA, then alternate)
            MovementType movementType = resolveMovementType(employee.getId(), date);

            // 8. Build and persist AttendanceRecord (idempotent via UNIQUE constraint)
            AttendanceRecord record = AttendanceRecord.builder()
                    .employee(employee)
                    .date(date)
                    .time(time)
                    .movementType(movementType)
                    .building(resolveBuilding(tenantId, event.deviceMac()))
                    .observation("Registro automático — reloj " + normalizedBrand)
                    .build();
            record.setTenantId(tenantId);

            attendanceRecordRepository.save(record);
            log.info("AttendanceRecord created: tenant={}, employeeId={}, date={}, time={}, type={}, brand={}",
                    tenantId, employee.getId(), date, time, movementType, normalizedBrand);
        } finally {
            TenantContext.setCurrentTenant(previousTenant);
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(String brand, String rawPayload, String errorMessage) {
        saveOrphan(brand == null ? "unknown" : brand.toLowerCase().trim(), rawPayload, errorMessage);
    }

    private Building resolveBuilding(Long tenantId, String mac) {
        if (mac == null) {
            return null;
        }
        Optional<BiometricDevice> existing = biometricDeviceRepository.findByTenantIdAndMacAddress(tenantId, mac);
        if (existing.isEmpty()) {
            biometricDeviceRepository.insertIfAbsent(tenantId, mac, "Reloj " + mac);
            existing = biometricDeviceRepository.findByTenantIdAndMacAddress(tenantId, mac);
        }
        return existing
                .map(device -> device.getBuilding())
                .filter(building -> !Boolean.TRUE.equals(building.getDeleted()))
                .orElse(null);
    }

    /**
     * Looks up an active employee by DNI within the current tenant.
     * Uses a native query to search by DNI (the Hibernate tenant filter
     * applied via TenantContext scopes the result to the correct tenant).
     */
    @SuppressWarnings("unchecked")
    private Optional<Employee> findEmployeeByDni(String dni) {
        List<Employee> results = entityManager
                .createQuery("SELECT e FROM Employee e WHERE e.dni = :dni AND e.deleted = false", Employee.class)
                .setParameter("dni", dni)
                .setMaxResults(1)
                .getResultList();
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    /**
     * Determines the movement type for the next record using a toggle pattern:
     * If there are no records for the day, or the last record was SALIDA → ENTRADA.
     * If the last record was ENTRADA → SALIDA.
     */
    private MovementType resolveMovementType(Long employeeId, LocalDate date) {
        List<AttendanceRecord> dayRecords =
                attendanceRecordRepository.findByEmployeeIdAndDateOrderByTimeAsc(employeeId, date);

        if (dayRecords.isEmpty()) {
            return MovementType.ENTRADA;
        }

        AttendanceRecord lastRecord = dayRecords.get(dayRecords.size() - 1);
        return lastRecord.getMovementType() == MovementType.ENTRADA
                ? MovementType.SALIDA
                : MovementType.ENTRADA;
    }

    private void saveOrphan(String brand, String rawPayload, String errorMessage) {
        try {
            OrphanBiometricLog orphan = OrphanBiometricLog.builder()
                    .clockBrand(brand)
                    .rawPayload(rawPayload)
                    .errorMessage(errorMessage)
                    .receivedAt(LocalDateTime.now())
                    .build();
            orphanBiometricLogRepository.save(orphan);
            log.info("Orphan biometric payload saved: brand={}, error={}", brand, errorMessage);
        } catch (Exception e) {
            log.error("CRITICAL — Failed to save orphan biometric payload: {}", e.getMessage(), e);
        }
    }
}
