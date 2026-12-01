/*
   Copyright (c) 2015, The Linux Foundation. All rights reserved.
                 2016 The CyanogenMod Project.
                 2019-2020 The LineageOS Project.
                 2021 The Android Open Source Project.
                 2022-2024 The LineageOS Project.

   SPDX-License-Identifier: Apache-2.0

 */

#include <string.h>

#define _REALLY_INCLUDE_SYS__SYSTEM_PROPERTIES_H_
#include <sys/_system_properties.h>
#include <android-base/properties.h>

#include "property_service.h"
#include "vendor_init.h"

using android::base::GetProperty;
using std::string;

// List of partitions to override props
static const string source_partitions[] = {
    "", "bootimage.", "odm.", "product.", "system.",
    "system_dlkm.", "system_ext.", "vendor.", "vendor_dlkm."
};

void property_override(char const prop[], char const value[]) {
    auto pi = (prop_info*) __system_property_find(prop);

    if (pi != nullptr)
        __system_property_update(pi, value, strlen(value));
    else
        __system_property_add(prop, strlen(prop), value, strlen(value));
}

void set_build_prop(const string &prop, const string &value) {
    property_override(prop.c_str(), value.c_str());
}

void set_ro_build_prop(const string &prop, const string &value) {
    string prop_name;
    for (const string &source : source_partitions) {
        prop_name = "ro.product." + source + prop;
        property_override(prop_name.c_str(), value.c_str());
    }
}

void vendor_load_properties() {
    const string region = GetProperty("ro.boot.hwc", "");

    set_build_prop("ro.build.product", "zorn");
    set_ro_build_prop("device", "zorn");

    if (region == "CN") { // Redmi K80
        set_ro_build_prop("brand", "Redmi");
        set_ro_build_prop("model", "24117RK2CC");
        set_ro_build_prop("name", "zorn");
        set_build_prop("ro.product.marketname", "Redmi K80");
        set_build_prop("ro.product.mod_device", "zorn");
        set_build_prop("ro.miui.build.region", "cn");
    } else { // POCO F7 Pro
        set_ro_build_prop("model", "24117RK2CG");
        set_ro_build_prop("name", "zorn_global");
        set_build_prop("ro.product.marketname", "POCO F7 Pro");
        set_build_prop("ro.product.mod_device", "zorn_global");
        set_build_prop("ro.miui.build.region", "global");
    }

    set_build_prop("ro.boot.hardware.revision", "zorn");
}
