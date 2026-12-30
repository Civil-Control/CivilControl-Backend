CREATE TABLE IF NOT EXISTS biometric_devices (
    id            BIGSERIAL    PRIMARY KEY,
    tenant_id     BIGINT       NOT NULL,
    mac_address   VARCHAR(50)  NOT NULL,
    name          VARCHAR(100) NOT NULL,
    building_id   BIGINT       NULL,
    created_at    TIMESTAMP    NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_biometric_device_building FOREIGN KEY (building_id) REFERENCES buildings(id),
    CONSTRAINT uk_biometric_device_mac UNIQUE (tenant_id, mac_address)
);

CREATE INDEX IF NOT EXISTS idx_biometric_devices_tenant ON biometric_devices(tenant_id);
