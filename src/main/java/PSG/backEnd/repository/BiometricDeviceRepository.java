package PSG.backEnd.repository;

import PSG.backEnd.model.entity.BiometricDevice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface BiometricDeviceRepository extends JpaRepository<BiometricDevice, Long> {

    Optional<BiometricDevice> findByTenantIdAndMacAddress(Long tenantId, String macAddress);

    List<BiometricDevice> findByTenantIdOrderByNameAsc(Long tenantId);

    Optional<BiometricDevice> findByIdAndTenantId(Long id, Long tenantId);

    @Modifying(flushAutomatically = true)
    @Query(value = "INSERT INTO biometric_devices (tenant_id, mac_address, name, created_at) " +
            "VALUES (:tenantId, :mac, :name, NOW()) ON CONFLICT (tenant_id, mac_address) DO NOTHING",
            nativeQuery = true)
    int insertIfAbsent(@Param("tenantId") Long tenantId, @Param("mac") String mac, @Param("name") String name);
}
