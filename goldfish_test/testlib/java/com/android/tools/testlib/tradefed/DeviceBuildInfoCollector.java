/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.tools.testlib.tradefed;

import com.android.compatibility.common.util.DevicePropertyInfo;
import com.android.tradefed.build.IBuildInfo;
import com.android.tradefed.config.OptionClass;
import com.android.tradefed.device.DeviceNotAvailableException;
import com.android.tradefed.device.ITestDevice;
import com.android.tradefed.device.StubDevice;
import com.android.tradefed.invoker.TestInformation;
import com.android.tradefed.targetprep.BaseTargetPreparer;
import com.android.tradefed.targetprep.BuildError;
import com.android.tradefed.targetprep.TargetSetupError;

import java.util.Map;

/**
 * Target preparer that collects standard device build properties and attaches them as {@code
 * cts:build_*} build attributes so {@link XtsXmlFormattedGeneratorReporter} (via {@code
 * CertificationResultXml}) writes them to the {@code <Build>} element in {@code test_result.xml}.
 *
 * <p>Unlike {@code com.android.compatibility.common.tradefed.targetprep.DeviceInfoCollector}, this
 * preparer only queries device system properties via ADB and does not install or instrument {@code
 * CtsDeviceInfo.apk}.
 */
@OptionClass(alias = "device-build-info-collector")
public class DeviceBuildInfoCollector extends BaseTargetPreparer {

    private static final String PREFIX_TAG = "cts:build_";

    private static final String ABI = "ro.product.cpu.abi";
    private static final String ABI2 = "ro.product.cpu.abi2";
    private static final String ABIS = "ro.product.cpu.abilist";
    private static final String ABIS_32 = "ro.product.cpu.abilist32";
    private static final String ABIS_64 = "ro.product.cpu.abilist64";
    private static final String BOARD = "ro.product.board";
    private static final String BRAND = "ro.product.brand";
    private static final String DEVICE = "ro.product.device";
    private static final String FINGERPRINT = "ro.build.fingerprint";
    private static final String VENDOR_FINGERPRINT = "ro.vendor.build.fingerprint";
    private static final String BOOTIMAGE_FINGERPRINT = "ro.bootimage.build.fingerprint";
    private static final String ID = "ro.build.id";
    private static final String MANUFACTURER = "ro.product.manufacturer";
    private static final String MODEL = "ro.product.model";
    private static final String PRODUCT = "ro.product.name";
    private static final String REFERENCE_FINGERPRINT = "ro.build.reference.fingerprint";
    private static final String SERIAL = "ro.serialno";
    private static final String TAGS = "ro.build.tags";
    private static final String TYPE = "ro.build.type";
    private static final String VERSION_BASE_OS = "ro.build.version.base_os";
    private static final String VERSION_RELEASE = "ro.build.version.release";
    private static final String VERSION_SDK = "ro.build.version.sdk";
    private static final String VERSION_SECURITY_PATCH = "ro.build.version.security_patch";
    private static final String VERSION_INCREMENTAL = "ro.build.version.incremental";
    private static final String VERSION_SDK_FULL = "ro.build.version.sdk_full";

    @Override
    public void setUp(TestInformation testInfo)
            throws TargetSetupError, BuildError, DeviceNotAvailableException {
        ITestDevice device = testInfo.getDevice();
        IBuildInfo buildInfo = testInfo.getBuildInfo();
        if (device == null || buildInfo == null || device.getIDevice() instanceof StubDevice) {
            return;
        }

        String sdkFullProperty = VERSION_SDK;
        if (device.getApiLevel() >= 36) {
            String sdkFull = device.getProperty(VERSION_SDK_FULL);
            if (sdkFull != null && !sdkFull.isEmpty()) {
                sdkFullProperty = VERSION_SDK_FULL;
            }
        }

        DevicePropertyInfo devicePropertyInfo =
                DevicePropertyInfo.newBuilder()
                        .abi(ABI)
                        .abi2(ABI2)
                        .abis(ABIS)
                        .abis32(ABIS_32)
                        .abis64(ABIS_64)
                        .board(BOARD)
                        .brand(BRAND)
                        .device(DEVICE)
                        .fingerprint(FINGERPRINT)
                        .vendorFingerprint(VENDOR_FINGERPRINT)
                        .bootimageFingerprint(BOOTIMAGE_FINGERPRINT)
                        .id(ID)
                        .manufacturer(MANUFACTURER)
                        .model(MODEL)
                        .product(PRODUCT)
                        .referenceFingerprint(REFERENCE_FINGERPRINT)
                        .serial(SERIAL)
                        .tags(TAGS)
                        .type(TYPE)
                        .versionBaseOs(VERSION_BASE_OS)
                        .versionRelease(VERSION_RELEASE)
                        .versionSdk(VERSION_SDK)
                        .versionSecurityPatch(VERSION_SECURITY_PATCH)
                        .versionIncremental(VERSION_INCREMENTAL)
                        .versionSdkFull(sdkFullProperty)
                        .build();

        for (Map.Entry<String, String> entry :
                devicePropertyInfo.getPropertytMapWithPrefix(PREFIX_TAG).entrySet()) {
            buildInfo.addBuildAttribute(
                    entry.getKey(), nullToEmpty(device.getProperty(entry.getValue())));
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
