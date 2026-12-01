#
# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
#

# API
PRODUCT_SHIPPING_API_LEVEL := 35

# Camera
$(call inherit-product-if-exists, device/xiaomi/zorn-miuicamera/device.mk)

# Display
PRODUCT_COPY_FILES += \
    $(LOCAL_PATH)/configs/displayconfig/display_id_4630946540531149187.xml:$(TARGET_COPY_OUT_VENDOR)/etc/displayconfig/display_id_4630946540531149187.xml

# HIDL
PRODUCT_HIDL_ENABLED := true

PRODUCT_PACKAGES += \
    android.hidl.allocator@1.0-service \
    hwservicemanager

# Init
PRODUCT_PACKAGES += \
    init.zorn.rc

# Keymint
PRODUCT_COPY_FILES += \
    $(LOCAL_PATH)/configs/hal_uuid_map.xml:$(TARGET_COPY_OUT_VENDOR)/etc/hal_uuid_map_zorn.xml

# Overlays
PRODUCT_PACKAGES += \
    ApertureOverlayZorn \
    FrameworkOverlayZorn \
    NfcOverlayZorn \
    SettingsOverlayZorn \
    SettingsProviderOverlayZornPOCO \
    SettingsProviderOverlayZornRedmi \
    SystemUIOverlayZorn \
    WifiOverlayZorn \
    WifiOverlayZornPOCO \
    WifiOverlayZornRedmi

# SKU
PRODUCT_COPY_FILES += \
    $(LOCAL_PATH)/properties/odm_CN.prop:$(TARGET_COPY_OUT_ODM)/etc/odm_CN.prop \
    $(LOCAL_PATH)/properties/odm_GL.prop:$(TARGET_COPY_OUT_ODM)/etc/odm_GL.prop

# Soong namespaces
PRODUCT_SOONG_NAMESPACES += \
    $(LOCAL_PATH)

# Pineapple platform configuration
$(call inherit-product, device/xiaomi/zorn/pineapple.mk)

# Touchscreen gestures
PRODUCT_PACKAGES += \
    vendor.lineage.touch-service.zorn

# Vibrator
PRODUCT_COPY_FILES += \
    vendor/qcom/opensource/vibrator/excluded-input-devices.xml:$(TARGET_COPY_OUT_VENDOR)/etc/excluded-input-devices.xml

$(call soong_config_set,qti_vibrator,effect_lib,libqtivibratoreffect.xiaomi)
$(call soong_config_set_bool,qti_vibrator,use_effect_stream,true)

# Inherit from the proprietary files makefile.
$(call inherit-product, vendor/xiaomi/zorn/zorn-vendor.mk)
