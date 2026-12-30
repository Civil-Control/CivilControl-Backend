package PSG.backEnd.service.implementation;

import PSG.backEnd.model.dto.biometric.BiometricDeviceDTO;
import PSG.backEnd.model.dto.biometric.BiometricDeviceResponseDTO;
import PSG.backEnd.model.entity.BiometricDevice;
import PSG.backEnd.model.entity.Building;
import PSG.backEnd.repository.BiometricDeviceRepository;
import PSG.backEnd.repository.BuildingRepository;
import PSG.backEnd.service.port.IBiometricDeviceService;
import PSG.backEnd.service.util.TenantContext;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;


@Service
@RequiredArgsConstructor
public class BiometricDeviceService implements IBiometricDeviceService {

    private final BiometricDeviceRepository deviceRepository;
    private final BuildingRepository buildingRepository;

    @Override
    @Transactional(readOnly = true)
    public List<BiometricDeviceResponseDTO> getAll() {
        return deviceRepository.findByTenantIdOrderByNameAsc(TenantContext.getCurrentTenant())
                .stream()
                .map(this::toResponse)
                .toList();
    }

    @Override
    @Transactional
    public BiometricDeviceResponseDTO update(Long id, BiometricDeviceDTO dto) {
        BiometricDevice device = deviceRepository.findByIdAndTenantId(id, TenantContext.getCurrentTenant())
                .orElseThrow(() -> new EntityNotFoundException("Biometric device not found: " + id));

        if (dto.name() != null && !dto.name().isBlank()) {
            device.setName(dto.name().trim());
        }
        if (Boolean.TRUE.equals(dto.clearBuilding())) {
            device.setBuilding(null);
        } else if (dto.buildingId() != null) {
            Building building = buildingRepository.findByIdAndDeletedFalse(dto.buildingId())
                    .orElseThrow(() -> new EntityNotFoundException("Building not found: " + dto.buildingId()));
            device.setBuilding(building);
        }
        return toResponse(deviceRepository.save(device));
    }

    private BiometricDeviceResponseDTO toResponse(BiometricDevice device) {
        Building building = device.getBuilding();
        return new BiometricDeviceResponseDTO(
                device.getId(),
                device.getMacAddress(),
                device.getName(),
                building != null ? building.getId() : null,
                building != null ? building.getName() : null);
    }
}
