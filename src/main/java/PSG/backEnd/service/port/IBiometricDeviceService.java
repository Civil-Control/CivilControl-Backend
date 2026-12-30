package PSG.backEnd.service.port;

import PSG.backEnd.model.dto.biometric.BiometricDeviceDTO;
import PSG.backEnd.model.dto.biometric.BiometricDeviceResponseDTO;

import java.util.List;

public interface IBiometricDeviceService {

    List<BiometricDeviceResponseDTO> getAll();

    BiometricDeviceResponseDTO update(Long id, BiometricDeviceDTO dto);
}
