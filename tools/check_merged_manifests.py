#!/usr/bin/env python3
"""Verify merged release AndroidManifest.xml allowlist and security invariants for the unified Relay SMS APK."""

from __future__ import annotations

import argparse
from pathlib import Path
import sys
import tempfile
import xml.etree.ElementTree as ET

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
EXPECTED_PACKAGE = "in.relaysms.v2"

ALLOWED_PERMISSIONS = {
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.USE_BIOMETRIC",
    "android.permission.CAMERA",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING",
    "android.permission.WAKE_LOCK",
    "android.permission.RECEIVE_BOOT_COMPLETED",
    "android.permission.READ_SMS",
    "android.permission.WRITE_SMS",
    "android.permission.SEND_SMS",
    "android.permission.RECEIVE_SMS",
    "android.permission.RECEIVE_MMS",
    "android.permission.RECEIVE_WAP_PUSH",
    "android.permission.READ_PHONE_STATE",
    "android.permission.READ_CONTACTS",
    "com.google.android.c2dm.permission.RECEIVE",
    "in.relaysms.v2.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
}

ALLOWED_ACTIVITIES = {
    "in.relaysms.v2.MainActivity",
    "in.relaysms.v2.sender.ComposeSmsActivity",
    "com.google.android.gms.common.api.GoogleApiActivity",
}

DISALLOWED_ACTIVITIES = {
    "in.relaysms.v2.RelayProbeActivity",
    "in.relaysms.v2.K1EnrollmentProbeActivity",
    "in.relaysms.v2.T2HostedProbeActivity",
}

ALLOWED_SERVICES = {
    "in.relaysms.v2.MessagingService",
    "in.relaysms.v2.receiver.WindowForegroundService",
    "in.relaysms.v2.sender.HeadlessSmsSendService",
    "com.android.mms.transaction.TransactionService",
    "com.google.firebase.messaging.FirebaseMessagingService",
    "com.google.firebase.components.ComponentDiscoveryService",
    "androidx.camera.core.impl.MetadataHolderService",
    "androidx.work.impl.background.systemjob.SystemJobService",
    "androidx.work.impl.foreground.SystemForegroundService",
    "androidx.room.MultiInstanceInvalidationService",
    "com.google.android.datatransport.runtime.backends.TransportBackendDiscovery",
    "com.google.android.datatransport.runtime.scheduling.jobscheduling.JobInfoSchedulerService",
}

ALLOWED_RECEIVERS = {
    "in.relaysms.v2.sender.SmsReceiver",
    "in.relaysms.v2.sender.PushReceiver",
    "in.relaysms.v2.sender.MmsReceiver",
    "in.relaysms.v2.sender.MmsSentReceiver",
    "in.relaysms.v2.sender.SmsStatusSentReceiver",
    "in.relaysms.v2.sender.SmsStatusDeliveredReceiver",
    "com.google.firebase.iid.FirebaseInstanceIdReceiver",
    "androidx.work.impl.utils.ForceStopRunnable$BroadcastReceiver",
    "androidx.work.impl.background.systemalarm.RescheduleReceiver",
    "androidx.work.impl.diagnostics.DiagnosticsReceiver",
    "com.google.android.datatransport.runtime.scheduling.jobscheduling.AlarmManagerSchedulerBroadcastReceiver",
    "androidx.profileinstaller.ProfileInstallReceiver",
}

ALLOWED_PROVIDERS = {
    "androidx.startup.InitializationProvider",
    "com.google.firebase.provider.FirebaseInitProvider",
    "com.klinker.android.send_message.MmsFileProvider",
}


def _normalize_component_name(name: str, pkg: str) -> str:
    if name.startswith(".") and pkg:
        return f"{pkg}{name}"
    return name


def inspect_manifest(path: Path) -> list[str]:
    errors: list[str] = []
    if not path.is_file():
        return [f"Merged release manifest missing: {path}"]

    try:
        tree = ET.parse(path)
    except ET.ParseError as exc:
        return [f"Failed to parse {path}: {exc}"]

    root = tree.getroot()
    pkg = root.attrib.get("package", "")
    if pkg != EXPECTED_PACKAGE:
        errors.append(f"Expected package '{EXPECTED_PACKAGE}', got '{pkg}'")

    uses_sdk = root.find("uses-sdk")
    if uses_sdk is None:
        errors.append("Missing <uses-sdk>")
    else:
        min_sdk = int(uses_sdk.attrib.get(f"{ANDROID_NS}minSdkVersion", "0"))
        if min_sdk < 34:
            errors.append(f"minSdkVersion must be >= 34, got {min_sdk}")

    perms = {
        el.attrib.get(f"{ANDROID_NS}name", "")
        for el in root.findall("uses-permission") + root.findall("uses-permission-sdk-23")
    }
    perms.discard("")
    unexpected_perms = sorted(perms - ALLOWED_PERMISSIONS)
    if unexpected_perms:
        errors.append(f"Unexpected permissions in merged release manifest: {unexpected_perms}")

    app = root.find("application")
    if app is None:
        errors.append("Missing <application>")
        return errors

    if app.attrib.get(f"{ANDROID_NS}allowBackup") != "false":
        errors.append("application android:allowBackup must be 'false'")
    if app.attrib.get(f"{ANDROID_NS}usesCleartextTraffic") != "false":
        errors.append("application android:usesCleartextTraffic must be 'false'")

    if app.findall("activity-alias"):
        errors.append("Unexpected <activity-alias> in release manifest")

    activities = {
        _normalize_component_name(c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"), pkg): c
        for c in app.findall("activity")
    }
    disallowed_acts = sorted(set(activities) & DISALLOWED_ACTIVITIES)
    if disallowed_acts:
        errors.append(f"Disallowed probe <activity> components in release manifest: {disallowed_acts}")
    unexpected_acts = sorted(set(activities) - ALLOWED_ACTIVITIES)
    if unexpected_acts:
        errors.append(f"Unexpected release <activity> components (probe or Fossify leak?): {unexpected_acts}")
    for req_act in ("in.relaysms.v2.MainActivity", "in.relaysms.v2.sender.ComposeSmsActivity"):
        if req_act not in activities:
            errors.append(f"Missing required <activity> {req_act}")

    services = {
        _normalize_component_name(c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"), pkg): c
        for c in app.findall("service")
    }
    unexpected_svcs = sorted(set(services) - ALLOWED_SERVICES)
    if unexpected_svcs:
        errors.append(f"Unexpected release <service> components: {unexpected_svcs}")

    wfs = services.get("in.relaysms.v2.receiver.WindowForegroundService")
    if wfs is None:
        errors.append("Missing WindowForegroundService")
    else:
        if wfs.attrib.get(f"{ANDROID_NS}exported") != "false":
            errors.append("WindowForegroundService must have android:exported='false'")
        if wfs.attrib.get(f"{ANDROID_NS}foregroundServiceType") != "remoteMessaging":
            errors.append("WindowForegroundService must have foregroundServiceType='remoteMessaging'")

    ms = services.get("in.relaysms.v2.MessagingService")
    if ms is None:
        errors.append("Missing MessagingService")
    elif ms.attrib.get(f"{ANDROID_NS}exported") != "false":
        errors.append("MessagingService must have android:exported='false'")

    hss = services.get("in.relaysms.v2.sender.HeadlessSmsSendService")
    if hss is None:
        errors.append("Missing HeadlessSmsSendService")
    else:
        if hss.attrib.get(f"{ANDROID_NS}exported") != "true":
            errors.append("HeadlessSmsSendService must have android:exported='true'")
        if hss.attrib.get(f"{ANDROID_NS}permission") != "android.permission.SEND_RESPOND_VIA_MESSAGE":
            errors.append("HeadlessSmsSendService must require SEND_RESPOND_VIA_MESSAGE")

    receivers = {
        _normalize_component_name(c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"), pkg): c
        for c in app.findall("receiver")
    }
    unexpected_recvs = sorted(set(receivers) - ALLOWED_RECEIVERS)
    if unexpected_recvs:
        errors.append(f"Unexpected release <receiver> components: {unexpected_recvs}")
    for req_recv, expected_exp in (
        ("in.relaysms.v2.sender.SmsReceiver", "true"),
        ("in.relaysms.v2.sender.PushReceiver", "true"),
        ("in.relaysms.v2.sender.MmsReceiver", "false"),
        ("in.relaysms.v2.sender.MmsSentReceiver", "false"),
        ("in.relaysms.v2.sender.SmsStatusSentReceiver", "false"),
        ("in.relaysms.v2.sender.SmsStatusDeliveredReceiver", "false"),
    ):
        el = receivers.get(req_recv)
        if el is None:
            errors.append(f"Missing required <receiver> {req_recv}")
        elif el.attrib.get(f"{ANDROID_NS}exported") != expected_exp:
            errors.append(f"{req_recv} must have android:exported='{expected_exp}'")

    providers = {
        _normalize_component_name(c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"), pkg): c
        for c in app.findall("provider")
    }
    unexpected_provs = sorted(set(providers) - ALLOWED_PROVIDERS)
    if unexpected_provs:
        errors.append(f"Unexpected release <provider> components: {unexpected_provs}")

    for comp_map in (activities, services, receivers, providers):
        for comp_name in comp_map:
            if "fossify" in comp_name.lower():
                errors.append(f"Forbidden Fossify component reference in release manifest: {comp_name}")

    return errors


def _valid_sample_manifest() -> str:
    return """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="in.relaysms.v2">
        <uses-sdk android:minSdkVersion="34" android:targetSdkVersion="36" />
        <uses-permission android:name="android.permission.INTERNET" />
        <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
        <uses-permission android:name="android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING" />
        <uses-permission android:name="android.permission.READ_SMS" />
        <uses-permission android:name="android.permission.RECEIVE_SMS" />
        <uses-permission android:name="android.permission.SEND_SMS" />
        <application android:allowBackup="false" android:usesCleartextTraffic="false">
            <activity android:name="in.relaysms.v2.MainActivity" android:exported="true" />
            <activity android:name="in.relaysms.v2.sender.ComposeSmsActivity" android:exported="true" />
            <service android:name="in.relaysms.v2.MessagingService" android:exported="false" />
            <service android:name="in.relaysms.v2.receiver.WindowForegroundService" android:exported="false" android:foregroundServiceType="remoteMessaging" />
            <service android:name="in.relaysms.v2.sender.HeadlessSmsSendService" android:exported="true" android:permission="android.permission.SEND_RESPOND_VIA_MESSAGE" />
            <service android:name="com.android.mms.transaction.TransactionService" android:exported="false" />
            <receiver android:name="in.relaysms.v2.sender.SmsReceiver" android:exported="true" android:permission="android.permission.BROADCAST_SMS" />
            <receiver android:name="in.relaysms.v2.sender.PushReceiver" android:exported="true" android:permission="android.permission.BROADCAST_WAP_PUSH" />
            <receiver android:name="in.relaysms.v2.sender.MmsReceiver" android:exported="false" />
            <receiver android:name="in.relaysms.v2.sender.MmsSentReceiver" android:exported="false" />
            <receiver android:name="in.relaysms.v2.sender.SmsStatusSentReceiver" android:exported="false" />
            <receiver android:name="in.relaysms.v2.sender.SmsStatusDeliveredReceiver" android:exported="false" />
            <provider android:name="com.klinker.android.send_message.MmsFileProvider" android:exported="false" />
        </application>
    </manifest>"""


def run_self_test() -> None:
    with tempfile.TemporaryDirectory() as tmpdir:
        tmp = Path(tmpdir)

        good_manifest = tmp / "GoodManifest.xml"
        good_manifest.write_text(_valid_sample_manifest(), encoding="utf-8")
        good_errs = inspect_manifest(good_manifest)
        assert not good_errs, f"Expected valid manifest to pass, got {good_errs}"

        bad_manifest = tmp / "BadManifest.xml"
        bad_manifest.write_text(
            """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="in.relaysms.v2">
            <uses-sdk android:minSdkVersion="33" android:targetSdkVersion="36" />
            <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
            <uses-permission android:name="org.fossify.android.permission.WRITE_GLOBAL_SETTINGS" />
            <application android:allowBackup="true" android:usesCleartextTraffic="true">
                <activity android:name="in.relaysms.v2.MainActivity" android:exported="true" />
                <activity android:name="in.relaysms.v2.RelayProbeActivity" android:exported="true" />
                <activity android:name="in.relaysms.v2.K1EnrollmentProbeActivity" android:exported="true" />
                <activity android:name="in.relaysms.v2.T2HostedProbeActivity" android:exported="true" />
                <activity android:name="org.fossify.messages.activities.MainActivity" android:exported="true" />
                <service android:name="in.relaysms.v2.MessagingService" android:exported="true" />
                <service android:name="in.relaysms.v2.receiver.WindowForegroundService" android:exported="false" android:foregroundServiceType="dataSync" />
                <service android:name="in.relaysms.v2.RogueService" android:exported="false" />
            </application>
            </manifest>""",
            encoding="utf-8",
        )
        errs = inspect_manifest(bad_manifest)
        assert any("minSdkVersion" in e for e in errs), f"Expected minSdk failure, got {errs}"
        assert any("ACCESS_FINE_LOCATION" in e for e in errs), f"Expected permission failure, got {errs}"
        assert any("allowBackup" in e for e in errs), f"Expected allowBackup failure, got {errs}"
        assert any("usesCleartextTraffic" in e for e in errs), f"Expected cleartext failure, got {errs}"
        assert any("RelayProbeActivity" in e for e in errs), f"Expected probe activity failure, got {errs}"
        assert any("K1EnrollmentProbeActivity" in e for e in errs), f"Expected K1 probe activity failure, got {errs}"
        assert any("T2HostedProbeActivity" in e for e in errs), f"Expected T2 probe activity failure, got {errs}"
        assert any("org.fossify.messages.activities.MainActivity" in e for e in errs), f"Expected Fossify activity failure, got {errs}"
        assert any("remoteMessaging" in e for e in errs), f"Expected foregroundServiceType failure, got {errs}"
        assert any("MessagingService must have android:exported='false'" in e for e in errs), f"Expected MessagingService failure, got {errs}"
        assert any("RogueService" in e for e in errs), f"Expected RogueService failure, got {errs}"
        assert any("SmsReceiver" in e for e in errs), f"Expected missing SmsReceiver failure, got {errs}"

        print(
            "check_merged_manifests self-test: PASS (validated unified in.relaysms.v2 release manifest; "
            "caught minSdk, disallowed permissions, allowBackup/cleartext, probe/Fossify leaks, "
            "foregroundServiceType, exported MessagingService, rogue service, and missing SmsReceiver)"
        )


def main() -> int:
    root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description="Validate merged release manifest for unified Relay SMS APK.")
    parser.add_argument(
        "--manifest",
        type=Path,
        default=root / "apps/relay/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml",
    )
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()

    if args.self_test:
        run_self_test()
        return 0

    errors = inspect_manifest(args.manifest)
    if errors:
        for err in errors:
            print(f"FAIL: {err}", file=sys.stderr)
        return 1

    print(f"Merged release manifest verification PASS: {args.manifest} (package={EXPECTED_PACKAGE}, strict allowlist)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
