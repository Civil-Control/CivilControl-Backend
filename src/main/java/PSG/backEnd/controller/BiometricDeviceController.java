package PSG.backEnd.controller;

import PSG.backEnd.model.constants.AppPermissions;
import PSG.backEnd.model.dto.biometric.BiometricDeviceDTO;
import PSG.backEnd.model.dto.biometric.BiometricDeviceResponseDTO;
import PSG.backEnd.service.port.IBiometricDeviceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/biometric-devices")
@RequiredArgsConstructor
@Tag(name = "Biometric Devices", description = "Biometric clocks detected by webhook and their building assignment.")
public class BiometricDeviceController {

    private final IBiometricDeviceService deviceService;

    @PreAuthorize("hasAuthority('" + AppPermissions.ATTENDANCE_RECORD_READ + "')")
    @GetMapping
    @Operation(summary = "List biometric devices of the current tenant")
    public ResponseEntity<List<BiometricDeviceResponseDTO>> getAll() {
        return ResponseEntity.ok(deviceService.getAll());
    }

    @PreAuthorize("hasAuthority('" + AppPermissions.ATTENDANCE_RECORD_WRITE + "')")
    @PatchMapping("/{id}")
    @Operation(summary = "Update device name and/or assigned building")
    public ResponseEntity<BiometricDeviceResponseDTO> update(
            @PathVariable Long id,
            @Validated @RequestBody BiometricDeviceDTO dto) {
        return ResponseEntity.ok(deviceService.update(id, dto));
    }
}
