package PSG.backEnd.model.dto.biometric;

import jakarta.validation.constraints.Size;

public record BiometricDeviceDTO(
    @Size(min = 1, max = 100) String name,
    Long buildingId,
    Boolean clearBuilding
) {}
