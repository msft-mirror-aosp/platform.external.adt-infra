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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.android.ddmlib.IDevice;
import com.android.tradefed.build.BuildInfo;
import com.android.tradefed.build.IBuildInfo;
import com.android.tradefed.device.ITestDevice;
import com.android.tradefed.device.NullDevice;
import com.android.tradefed.invoker.InvocationContext;
import com.android.tradefed.invoker.TestInformation;
import com.android.tradefed.result.suite.SuiteResultHolder;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import javax.xml.parsers.DocumentBuilderFactory;

public class DeviceBuildInfoCollectorTest {

    @Rule public TemporaryFolder tempFolder = new TemporaryFolder();

    private static ITestDevice createFakeDevice(
            IDevice idevice, int apiLevel, Map<String, String> properties) {
        return (ITestDevice)
                Proxy.newProxyInstance(
                        ITestDevice.class.getClassLoader(),
                        new Class<?>[] {ITestDevice.class},
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "getIDevice":
                                    return idevice;
                                case "getSerialNumber":
                                    return "emulator-5554";
                                case "getApiLevel":
                                    return apiLevel;
                                case "getProperty":
                                    return properties.get(args[0]);
                                case "toString":
                                    return "FakeTestDevice(emulator-5554)";
                                case "equals":
                                    return proxy == args[0];
                                case "hashCode":
                                    return System.identityHashCode(proxy);
                                default:
                                    throw new UnsupportedOperationException(
                                            "Unexpected call: " + method.getName());
                            }
                        });
    }

    private static IDevice createFakeRealIDevice() {
        return (IDevice)
                Proxy.newProxyInstance(
                        IDevice.class.getClassLoader(),
                        new Class<?>[] {IDevice.class},
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "getSerialNumber":
                                    return "emulator-5554";
                                case "toString":
                                    return "FakeIDevice(emulator-5554)";
                                default:
                                    throw new UnsupportedOperationException(
                                            "Unexpected IDevice call: " + method.getName());
                            }
                        });
    }

    private static TestInformation createTestInfo(ITestDevice device, IBuildInfo buildInfo) {
        InvocationContext context = new InvocationContext();
        if (device != null) {
            context.addAllocatedDevice("default", device);
        }
        if (buildInfo != null) {
            context.addDeviceBuildInfo("default", buildInfo);
        }
        return TestInformation.newBuilder().setInvocationContext(context).build();
    }

    @Test
    public void setUp_populatesBuildAttributesAndWritesToXml() throws Exception {
        Map<String, String> props = new HashMap<>();
        props.put("ro.product.cpu.abi", "x86_64");
        props.put("ro.product.cpu.abi2", "");
        props.put("ro.product.cpu.abilist", "x86_64");
        props.put("ro.product.cpu.abilist32", "");
        props.put("ro.product.cpu.abilist64", "x86_64");
        props.put("ro.product.board", "goldfish_x86_64");
        props.put("ro.product.brand", "google");
        props.put("ro.product.device", "emu64xa");
        props.put(
                "ro.build.fingerprint",
                "google/sdk_gphone16k_x86_64/emu64xa:17/ZP1A.260101.001/16571990:userdebug/dev-keys");
        props.put(
                "ro.vendor.build.fingerprint",
                "google/sdk_gphone16k_x86_64/emu64xa:17/ZP1A.260101.001/16571990:userdebug/dev-keys");
        props.put(
                "ro.bootimage.build.fingerprint",
                "google/sdk_gphone16k_x86_64/emu64xa:17/ZP1A.260101.001/16571990:userdebug/dev-keys");
        props.put("ro.build.id", "ZP1A.260101.001");
        props.put("ro.product.manufacturer", "Google");
        props.put("ro.product.model", "sdk_gphone16k_x86_64");
        props.put("ro.product.name", "sdk_gphone16k_x86_64");
        props.put("ro.build.reference.fingerprint", null);
        props.put("ro.serialno", "EMULATOR35X0X0X0");
        props.put("ro.build.tags", "dev-keys");
        props.put("ro.build.type", "userdebug");
        props.put("ro.build.version.base_os", "");
        props.put("ro.build.version.release", "17");
        props.put("ro.build.version.sdk", "37");
        props.put("ro.build.version.sdk_full", "37.0");
        props.put("ro.build.version.security_patch", "2026-06-05");
        props.put("ro.build.version.incremental", "16571990");

        ITestDevice device = createFakeDevice(createFakeRealIDevice(), 37, props);
        BuildInfo buildInfo = new BuildInfo();
        TestInformation testInfo = createTestInfo(device, buildInfo);

        DeviceBuildInfoCollector collector = new DeviceBuildInfoCollector();
        collector.setUp(testInfo);

        Map<String, String> attrs = buildInfo.getBuildAttributes();
        assertEquals("sdk_gphone16k_x86_64", attrs.get("cts:build_product"));
        assertEquals("16571990", attrs.get("cts:build_version_incremental"));
        assertEquals(
                "google/sdk_gphone16k_x86_64/emu64xa:17/ZP1A.260101.001/16571990:userdebug/dev-keys",
                attrs.get("cts:build_vendor_fingerprint"));
        assertEquals("userdebug", attrs.get("cts:build_type"));
        assertEquals("17", attrs.get("cts:build_version_release"));
        assertEquals("37", attrs.get("cts:build_version_sdk"));
        assertEquals("37.0", attrs.get("cts:build_version_sdk_full"));
        assertEquals("", attrs.get("cts:build_reference_fingerprint"));

        // Verify XtsXmlFormattedGeneratorReporter serializes these attributes onto <Build>.
        SuiteResultHolder holder = new SuiteResultHolder();
        holder.context = testInfo.getContext();
        holder.runResults = Collections.emptyList();
        holder.modulesAbi = Collections.emptyMap();
        holder.startTime = 1000L;
        holder.endTime = 2000L;

        XtsXmlFormattedGeneratorReporter reporter = new XtsXmlFormattedGeneratorReporter();
        File resultXml = reporter.createFormatter().writeResults(holder, tempFolder.getRoot());

        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(resultXml);
        NodeList buildNodes = doc.getElementsByTagName("Build");
        assertEquals(1, buildNodes.getLength());
        Element buildElem = (Element) buildNodes.item(0);
        assertNotNull(buildElem);
        assertEquals("sdk_gphone16k_x86_64", buildElem.getAttribute("build_product"));
        assertEquals("16571990", buildElem.getAttribute("build_version_incremental"));
        assertEquals(
                "google/sdk_gphone16k_x86_64/emu64xa:17/ZP1A.260101.001/16571990:userdebug/dev-keys",
                buildElem.getAttribute("build_vendor_fingerprint"));
        assertEquals(
                "google/sdk_gphone16k_x86_64/emu64xa:17/ZP1A.260101.001/16571990:userdebug/dev-keys",
                buildElem.getAttribute("build_fingerprint"));
        assertEquals("userdebug", buildElem.getAttribute("build_type"));
        assertEquals("17", buildElem.getAttribute("build_version_release"));
        assertEquals("37", buildElem.getAttribute("build_version_sdk"));
        assertEquals("37.0", buildElem.getAttribute("build_version_sdk_full"));
        assertEquals("x86_64", buildElem.getAttribute("build_abi"));
        assertEquals("ZP1A.260101.001", buildElem.getAttribute("build_id"));
        assertEquals("google", buildElem.getAttribute("build_brand"));
        assertEquals("emu64xa", buildElem.getAttribute("build_device"));
        assertEquals("Google", buildElem.getAttribute("build_manufacturer"));
        assertEquals("sdk_gphone16k_x86_64", buildElem.getAttribute("build_model"));
        assertEquals("2026-06-05", buildElem.getAttribute("build_version_security_patch"));
        assertEquals("", buildElem.getAttribute("build_reference_fingerprint"));
    }

    @Test
    public void setUp_apiBelow36_usesVersionSdkForSdkFull() throws Exception {
        Map<String, String> props = new HashMap<>();
        props.put("ro.build.version.sdk", "35");
        props.put("ro.build.version.sdk_full", "should-not-be-used");

        ITestDevice device = createFakeDevice(createFakeRealIDevice(), 35, props);
        BuildInfo buildInfo = new BuildInfo();

        new DeviceBuildInfoCollector().setUp(createTestInfo(device, buildInfo));

        assertEquals("35", buildInfo.getBuildAttributes().get("cts:build_version_sdk"));
        assertEquals("35", buildInfo.getBuildAttributes().get("cts:build_version_sdk_full"));
    }

    @Test
    public void setUp_api36WithMissingSdkFull_fallsBackToVersionSdk() throws Exception {
        Map<String, String> props = new HashMap<>();
        props.put("ro.build.version.sdk", "36");

        ITestDevice device = createFakeDevice(createFakeRealIDevice(), 36, props);
        BuildInfo buildInfo = new BuildInfo();

        new DeviceBuildInfoCollector().setUp(createTestInfo(device, buildInfo));

        assertEquals("36", buildInfo.getBuildAttributes().get("cts:build_version_sdk"));
        assertEquals("36", buildInfo.getBuildAttributes().get("cts:build_version_sdk_full"));
    }

    @Test
    public void setUp_nullDevice_skipsPropertyCollection() throws Exception {
        ITestDevice nullDevice =
                createFakeDevice(new NullDevice("null-device-0"), 0, Collections.emptyMap());
        BuildInfo buildInfo = new BuildInfo();

        new DeviceBuildInfoCollector().setUp(createTestInfo(nullDevice, buildInfo));

        assertTrue(buildInfo.getBuildAttributes().isEmpty());
    }
}
