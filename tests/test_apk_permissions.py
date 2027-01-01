#!/usr/bin/env python3
"""Exercise the exact merged manifest permission checker and its fail-closed parser."""
import importlib.util
import pathlib
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("check_apk_permissions", ROOT / ".github/scripts/check-apk-permissions.py")
assert spec and spec.loader
policy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(policy)
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


def fixture(package=policy.APP_ID):
    requested, declared = policy.permission_policy(package)
    lines = [f"package: {package}"]
    for name, max_sdk in requested.items():
        suffix = f" maxSdkVersion='{max_sdk}'" if max_sdk is not None else ""
        lines.append(f"uses-permission: name='{name}'{suffix}")
    lines.extend(f"permission: {name}" for name in sorted(declared))
    return "\n".join(lines) + "\n"


def xml_fixture(package=policy.APP_ID):
    requested, declared = policy.permission_policy(package)
    lines = ["  E: manifest (line=2)"]
    for name, max_sdk in requested.items():
        lines.extend([
            "      E: uses-permission (line=3)",
            f'        A: http://schemas.android.com/apk/res/android:name(0x01010003)="{name}" (Raw: "{name}")',
        ])
        if max_sdk is not None:
            lines.append(f"        A: http://schemas.android.com/apk/res/android:maxSdkVersion(0x01010271)={max_sdk}")
    for name in sorted(declared):
        lines.extend([
            "      E: permission (line=5)",
            f'        A: http://schemas.android.com/apk/res/android:name(0x01010003)="{name}" (Raw: "{name}")',
            "        A: http://schemas.android.com/apk/res/android:protectionLevel(0x01010009)=0x00000002",
        ])
    lines.append("      E: application (line=6)")
    return "\n".join(lines) + "\n"


class ApkPermissionsTests(unittest.TestCase):
    def test_actual_source_permission_requests_match_policy(self):
        root = ET.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot()
        requests = {}
        for element in root.findall("uses-permission"):
            name = element.attrib[ANDROID_NS + "name"]
            self.assertNotIn(name, requests)
            requests[name] = (
                int(element.attrib[ANDROID_NS + "maxSdkVersion"])
                if ANDROID_NS + "maxSdkVersion" in element.attrib
                else None
            )
        expected = dict(policy.REQUESTED_PERMISSIONS)
        del expected["moe.shizuku.manager.permission.API_V23"]  # SDK contributes this permission.
        self.assertEqual(requests, expected)

    def test_exact_policy_for_all_application_ids(self):
        for package in policy.APP_VARIANTS.values():
            with self.subTest(package=package):
                policy.check_permissions(fixture(package), package)
                policy.check_permission_attributes(xml_fixture(package), package)

    def test_worker_must_be_private_isolated_and_enabled_in_live_apks(self):
        prefix = "        A: http://schemas.android.com/apk/res/android:"
        service = "\n".join([
            "      E: service (line=7)",
            prefix + f'name(0x01010003)="{policy.APP_ID}.data.isolation.IsolatedZipInspectionService"',
            prefix + "enabled(0x0101000e)=true",
            prefix + "exported(0x01010010)=false",
            prefix + "isolatedProcess(0x010103a9)=true",
        ]) + "\n"
        policy.check_archive_worker(service, enabled=True)
        disabled = service.replace("enabled(0x0101000e)=true", "enabled(0x0101000e)=false")
        policy.check_archive_worker(disabled, enabled=False)
        for manifest in (
            "", disabled, service + service, service.replace("=false", "=true"),
            service.replace("isolatedProcess(0x010103a9)=true", "isolatedProcess(0x010103a9)=false"),
            service.replace(prefix + "isolatedProcess", "      E: service (line=8)\n" + prefix + "isolatedProcess"),
        ):
            with self.assertRaises(ValueError):
                policy.check_archive_worker(manifest, enabled=True)

    def test_added_or_missing_permission_rejected(self):
        original = fixture()
        for changed in (
            original + "uses-permission: name='android.permission.INTERNET'\n",
            original.replace("uses-permission: name='android.permission.VIBRATE'\n", ""),
        ):
            with self.assertRaisesRegex(ValueError, "Permission drift"):
                policy.check_permissions(changed, policy.APP_ID)

    def test_legacy_storage_sdk_caps_cannot_be_widened(self):
        original = fixture()
        for changed in (original.replace(" maxSdkVersion='32'", ""),
                        original.replace("maxSdkVersion='28'", "maxSdkVersion='32'")):
            with self.assertRaisesRegex(ValueError, "maxSdk changes"):
                policy.check_permissions(changed, policy.APP_ID)

    def test_unknown_duplicate_and_wrong_variant_rejected(self):
        for changed in (
            fixture() + "permission-group: extra\n",
            fixture() + "uses-permission: name='android.permission.VIBRATE'\n",
            fixture().replace("package: " + policy.APP_ID, "package: com.example.other"),
            fixture().replace("package: " + policy.APP_ID, ""),
            fixture().replace("uses-permission:", "uses-permission-sdk-23:", 1),
            fixture() + "permission: " + policy.APP_ID + ".OTHER\n",
        ):
            with self.assertRaises(ValueError):
                policy.check_permissions(changed, policy.APP_ID)
        with self.assertRaises(ValueError):
            policy.check_permissions(fixture(policy.APP_VARIANTS["testmode"]), policy.APP_ID)

    def test_weakened_signature_declaration_and_sdk_tag_rejected(self):
        original = xml_fixture()
        for changed in (
            original.replace("protectionLevel(0x01010009)=0x00000002",
                             "protectionLevel(0x01010009)=0x00000000"),
            original.replace("E: uses-permission", "E: uses-permission-sdk-23", 1),
            original.replace("E: uses-permission (line=3)",
                             "E: uses-permission (line=3)\n"
                             "        A: http://schemas.android.com/apk/res/android:usesPermissionFlags(0x01010644)=0x00010000",
                             1),
        ):
            with self.assertRaises(ValueError):
                policy.check_permission_attributes(changed, policy.APP_ID)

    def test_manifest_permission_parser_does_not_accept_empty_output(self):
        with self.assertRaises(ValueError):
            policy.check_permissions("", policy.APP_ID)
        with self.assertRaises(ValueError):
            policy.check_permission_attributes("", policy.APP_ID)


if __name__ == "__main__":
    unittest.main()
