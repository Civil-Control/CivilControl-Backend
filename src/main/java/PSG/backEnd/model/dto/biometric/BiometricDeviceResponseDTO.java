package PSG.backEnd.model.dto.biometric;

public record BiometricDeviceResponseDTO(
    Long id,
    String macAddress,
    String name,
    Long buildingId,
    String buildingName
) {}
