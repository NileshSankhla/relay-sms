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

SPLASH_ALIAS_COLORS = (
    "Red",
    "Pink",
    "Purple",
    "Deep_purple",
    "Indigo",
    "Blue",
    "Light_blue",
    "Cyan",
    "Teal",
    "Green",
    "Light_green",
    "Lime",
    "Yellow",
    "Amber",
    "Orange",
    "Deep_orange",
    "Brown",
    "Blue_grey",
    "Grey_black",
)

ALLOWED_ACTIVITY_ALIASES = {
    f"org.fossify.messages.activities.SplashActivity.{color}"
    for color in SPLASH_ALIAS_COLORS
}

ALLOWED_PERMISSIONS = {
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.USE_BIOMETRIC",
    "android.permission.USE_FINGERPRINT",
    "android.permission.CAMERA",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING",
    "android.permission.WAKE_LOCK",
    "android.permission.SCHEDULE_EXACT_ALARM",
    "android.permission.RECEIVE_BOOT_COMPLETED",
    "android.permission.READ_SMS",
    "android.permission.WRITE_SMS",
    "android.permission.SEND_SMS",
    "android.permission.RECEIVE_SMS",
    "android.permission.RECEIVE_MMS",
    "android.permission.RECEIVE_WAP_PUSH",
    "android.provider.Telephony.SMS_RECEIVED",
    "android.permission.READ_PHONE_STATE",
    "android.permission.READ_CONTACTS",
    "android.permission.READ_SYNC_SETTINGS",
    "android.permission.CALL_PHONE",
    "org.fossify.android.permission.WRITE_GLOBAL_SETTINGS",
    "com.google.android.c2dm.permission.RECEIVE",
    "in.relaysms.v2.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
}

ALLOWED_ACTIVITIES = {
    "org.fossify.messages.activities.SplashActivity",
    "org.fossify.messages.activities.MainActivity",
    "org.fossify.messages.activities.RecycleBinConversationsActivity",
    "org.fossify.messages.activities.ArchivedConversationsActivity",
    "org.fossify.messages.activities.ThreadActivity",
    "org.fossify.messages.activities.NewConversationActivity",
    "org.fossify.messages.activities.SettingsActivity",
    "org.fossify.messages.activities.ManageBlockedKeywordsActivity",
    "org.fossify.messages.activities.VCardViewerActivity",
    "org.fossify.messages.activities.ConversationDetailsActivity",
    "in.relaysms.v2.ui.RelaySectionActivity",
    "in.relaysms.v2.ui.RelayPairActivity",
    "in.relaysms.v2.ui.RelayQrScannerActivity",
    "in.relaysms.v2.ui.RelayAboutActivity",
    "org.fossify.commons.activities.CustomizationActivity",
    "org.fossify.commons.activities.ManageBlockedNumbersActivity",
    "org.fossify.commons.activities.AppLockActivity",
    "com.google.android.gms.common.api.GoogleApiActivity",
}

DISALLOWED_ACTIVITIES = {
    "org.fossify.commons.activities.AboutActivity",
    "org.fossify.commons.activities.ContributorsActivity",
    "org.fossify.commons.activities.FAQActivity",
    "org.fossify.commons.activities.LicenseActivity",
    "org.fossify.commons.activities.DonationActivity",
    "in.relaysms.v2.RelayProbeActivity",
    "in.relaysms.v2.K1EnrollmentProbeActivity",
    "in.relaysms.v2.T2HostedProbeActivity",
}

ALLOWED_SERVICES = {
    "org.fossify.messages.services.HeadlessSmsSendService",
    "com.android.mms.transaction.TransactionService",
    "in.relaysms.v2.receiver.WindowForegroundService",
    "in.relaysms.v2.MessagingService",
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
    "org.fossify.messages.receivers.SmsReceiver",
    "com.android.mms.transaction.PushReceiver",
    "org.fossify.messages.receivers.MmsReceiver",
    "org.fossify.messages.receivers.MmsSentReceiver",
    "org.fossify.messages.receivers.SmsStatusSentReceiver",
    "org.fossify.messages.receivers.SmsStatusDeliveredReceiver",
    "org.fossify.messages.receivers.MarkAsReadReceiver",
    "org.fossify.messages.receivers.DirectReplyReceiver",
    "org.fossify.messages.receivers.DeleteSmsReceiver",
    "in.relaysms.v2.receiver.CopyCodeReceiver",
    "org.fossify.messages.receivers.ScheduledMessageReceiver",
    "org.fossify.messages.receivers.RescheduleAlarmsReceiver",

    "org.fossify.commons.receivers.FossifyBroadcastReceiver",
    "com.google.firebase.iid.FirebaseInstanceIdReceiver",
    "androidx.work.impl.utils.ForceStopRunnable$BroadcastReceiver",
    "androidx.work.impl.background.systemalarm.RescheduleReceiver",
    "androidx.work.impl.diagnostics.DiagnosticsReceiver",
    "com.google.android.datatransport.runtime.scheduling.jobscheduling.AlarmManagerSchedulerBroadcastReceiver",
    "androidx.profileinstaller.ProfileInstallReceiver",
}

ALLOWED_PROVIDERS = {
    "androidx.core.content.FileProvider",
    "com.klinker.android.send_message.MmsFileProvider",
    "androidx.startup.InitializationProvider",
    "com.google.firebase.provider.FirebaseInitProvider",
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
        raw_min_sdk = uses_sdk.attrib.get(f"{ANDROID_NS}minSdkVersion", "0")
        try:
            min_sdk = int(raw_min_sdk)
        except ValueError:
            errors.append(f"Invalid minSdkVersion '{raw_min_sdk}'")
        else:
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
    if "android.permission.USE_BIOMETRIC" not in perms:
        errors.append("Missing required permission android.permission.USE_BIOMETRIC")

    app = root.find("application")
    if app is None:
        errors.append("Missing <application>")
        return errors

    if app.attrib.get(f"{ANDROID_NS}allowBackup") != "false":
        errors.append("application android:allowBackup must be 'false'")
    if app.attrib.get(f"{ANDROID_NS}usesCleartextTraffic") != "false":
        errors.append("application android:usesCleartextTraffic must be 'false'")
    if app.attrib.get(f"{ANDROID_NS}networkSecurityConfig") != "@xml/network_security_config":
        errors.append("application android:networkSecurityConfig must be '@xml/network_security_config'")
    if app.attrib.get(f"{ANDROID_NS}fullBackupContent") != "@xml/backup_rules":
        errors.append("application android:fullBackupContent must be '@xml/backup_rules'")
    if app.attrib.get(f"{ANDROID_NS}dataExtractionRules") != "@xml/data_extraction_rules":
        errors.append("application android:dataExtractionRules must be '@xml/data_extraction_rules'")

    aliases = {
        _normalize_component_name(c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"), pkg): c
        for c in app.findall("activity-alias")
    }
    unexpected_aliases = sorted(set(aliases) - ALLOWED_ACTIVITY_ALIASES)
    if unexpected_aliases:
        errors.append(f"Unexpected <activity-alias> in release manifest: {unexpected_aliases}")
    missing_aliases = sorted(ALLOWED_ACTIVITY_ALIASES - set(aliases))
    if missing_aliases:
        errors.append(f"Missing required SplashActivity <activity-alias> entries: {missing_aliases}")

    activities = {
        _normalize_component_name(c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"), pkg): c
        for c in app.findall("activity")
    }
    disallowed_acts = sorted(set(activities) & DISALLOWED_ACTIVITIES)
    if disallowed_acts:
        errors.append(f"Disallowed <activity> components in release manifest: {disallowed_acts}")
    unexpected_acts = sorted(set(activities) - ALLOWED_ACTIVITIES)
    if unexpected_acts:
        errors.append(f"Unexpected release <activity> components (probe or unallowlisted leak): {unexpected_acts}")
    for req_act, expected_exp in (
        ("org.fossify.messages.activities.SplashActivity", "false"),
        ("org.fossify.messages.activities.MainActivity", "true"),
        ("org.fossify.messages.activities.SettingsActivity", "true"),
        ("org.fossify.messages.activities.NewConversationActivity", "true"),
        ("org.fossify.messages.activities.ThreadActivity", "false"),
        ("in.relaysms.v2.ui.RelaySectionActivity", "true"),
        ("in.relaysms.v2.ui.RelayPairActivity", "false"),
        ("in.relaysms.v2.ui.RelayQrScannerActivity", "false"),
        ("in.relaysms.v2.ui.RelayAboutActivity", "false"),
        ("org.fossify.commons.activities.CustomizationActivity", "false"),
        ("org.fossify.commons.activities.ManageBlockedNumbersActivity", "false"),
        ("org.fossify.commons.activities.AppLockActivity", "false"),
    ):
        el = activities.get(req_act)
        if el is None:
            errors.append(f"Missing required <activity> {req_act}")
        elif el.attrib.get(f"{ANDROID_NS}exported") != expected_exp:
            errors.append(f"{req_act} must have android:exported='{expected_exp}'")
    for act_name, act_el in sorted(activities.items()):
        if act_name.startswith("org.fossify.commons.activities.") and act_el.attrib.get(f"{ANDROID_NS}exported") != "false":
            errors.append(f"{act_name} must have android:exported='false'")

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

    hss = services.get("org.fossify.messages.services.HeadlessSmsSendService")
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
    for req_recv, allowed_exp in (
        ("org.fossify.messages.receivers.SmsReceiver", ("true",)),
        ("com.android.mms.transaction.PushReceiver", ("true",)),
        ("org.fossify.messages.receivers.MmsReceiver", ("true",)),
        ("org.fossify.messages.receivers.MmsSentReceiver", ("false",)),
        ("org.fossify.messages.receivers.SmsStatusSentReceiver", (None, "false")),
        ("org.fossify.messages.receivers.SmsStatusDeliveredReceiver", (None, "false")),
    ):
        el = receivers.get(req_recv)
        if el is None:
            errors.append(f"Missing required <receiver> {req_recv}")
        elif el.attrib.get(f"{ANDROID_NS}exported") not in allowed_exp:
            errors.append(f"{req_recv} must have android:exported in {allowed_exp}")

    providers = {
        _normalize_component_name(c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"), pkg): c
        for c in app.findall("provider")
    }
    unexpected_provs = sorted(set(providers) - ALLOWED_PROVIDERS)
    if unexpected_provs:
        errors.append(f"Unexpected release <provider> components: {unexpected_provs}")
    fp = providers.get("androidx.core.content.FileProvider")
    if fp is None:
        errors.append("Missing required <provider> androidx.core.content.FileProvider")
    elif fp.attrib.get(f"{ANDROID_NS}exported") != "false":
        errors.append("androidx.core.content.FileProvider must have android:exported='false'")

    return errors


def _valid_sample_manifest() -> str:
    aliases_xml = "\n".join(
        f'            <activity-alias android:name="org.fossify.messages.activities.SplashActivity.{color}" '
        f'android:enabled="{"true" if color == "Green" else "false"}" '
        f'android:exported="true" '
        f'android:targetActivity="org.fossify.messages.activities.SplashActivity" />'
        for color in SPLASH_ALIAS_COLORS
    )
    return f"""<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="in.relaysms.v2">
        <uses-sdk android:minSdkVersion="34" android:targetSdkVersion="36" />
        <uses-permission android:name="android.permission.INTERNET" />
        <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
        <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
        <uses-permission android:name="android.permission.USE_BIOMETRIC" />
        <uses-permission android:name="android.permission.CAMERA" />
        <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
        <uses-permission android:name="android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING" />
        <uses-permission android:name="android.permission.READ_SMS" />
        <uses-permission android:name="android.permission.RECEIVE_SMS" />
        <uses-permission android:name="android.permission.SEND_SMS" />
        <application android:allowBackup="false" android:usesCleartextTraffic="false" android:networkSecurityConfig="@xml/network_security_config" android:fullBackupContent="@xml/backup_rules" android:dataExtractionRules="@xml/data_extraction_rules">
            <activity android:name="org.fossify.messages.activities.SplashActivity" android:exported="false" />
            <activity android:name="org.fossify.messages.activities.MainActivity" android:exported="true" />
            <activity android:name="org.fossify.messages.activities.SettingsActivity" android:exported="true" />
            <activity android:name="org.fossify.messages.activities.NewConversationActivity" android:exported="true" />
            <activity android:name="org.fossify.messages.activities.ThreadActivity" android:exported="false" />
            <activity android:name="org.fossify.commons.activities.CustomizationActivity" android:exported="false" />
            <activity android:name="org.fossify.commons.activities.ManageBlockedNumbersActivity" android:exported="false" />
            <activity android:name="org.fossify.commons.activities.AppLockActivity" android:exported="false" />
            <activity android:name="in.relaysms.v2.ui.RelaySectionActivity" android:exported="true" />
            <activity android:name="in.relaysms.v2.ui.RelayPairActivity" android:exported="false" />
            <activity android:name="in.relaysms.v2.ui.RelayQrScannerActivity" android:exported="false" />
            <activity android:name="in.relaysms.v2.ui.RelayAboutActivity" android:exported="false" />
            <service android:name="in.relaysms.v2.MessagingService" android:exported="false" />
            <service android:name="in.relaysms.v2.receiver.WindowForegroundService" android:exported="false" android:foregroundServiceType="remoteMessaging" />
            <service android:name="org.fossify.messages.services.HeadlessSmsSendService" android:exported="true" android:permission="android.permission.SEND_RESPOND_VIA_MESSAGE" />
            <service android:name="com.android.mms.transaction.TransactionService" />
            <receiver android:name="org.fossify.messages.receivers.SmsReceiver" android:exported="true" android:permission="android.permission.BROADCAST_SMS" />
            <receiver android:name="com.android.mms.transaction.PushReceiver" android:exported="true" android:permission="android.permission.BROADCAST_WAP_PUSH" />
            <receiver android:name="org.fossify.messages.receivers.MmsReceiver" android:exported="true" />
            <receiver android:name="org.fossify.messages.receivers.MmsSentReceiver" android:exported="false" />
            <receiver android:name="org.fossify.messages.receivers.SmsStatusSentReceiver" />
            <receiver android:name="org.fossify.messages.receivers.SmsStatusDeliveredReceiver" />
            <receiver android:name="in.relaysms.v2.receiver.CopyCodeReceiver" android:exported="false" />
            <provider android:name="androidx.core.content.FileProvider" android:exported="false" />
            <provider android:name="com.klinker.android.send_message.MmsFileProvider" android:exported="false" />
{aliases_xml}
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
            <application android:allowBackup="true" android:usesCleartextTraffic="true">
                <activity android:name="org.fossify.messages.activities.MainActivity" android:exported="true" />
                <activity android:name="org.fossify.commons.activities.AboutActivity" android:exported="false" />
                <activity android:name="org.fossify.commons.activities.ContributorsActivity" android:exported="false" />
                <activity android:name="org.fossify.commons.activities.FAQActivity" android:exported="false" />
                <activity android:name="org.fossify.commons.activities.LicenseActivity" android:exported="false" />
                <activity android:name="org.fossify.commons.activities.DonationActivity" android:exported="false" />
                <activity android:name="org.fossify.commons.activities.CustomizationActivity" android:exported="true" />
                <activity android:name="org.fossify.commons.activities.ManageBlockedNumbersActivity" android:exported="true" />
                <activity android:name="in.relaysms.v2.RelayProbeActivity" android:exported="true" />
                <activity android:name="in.relaysms.v2.K1EnrollmentProbeActivity" android:exported="true" />
                <activity android:name="in.relaysms.v2.T2HostedProbeActivity" android:exported="true" />
                <activity android:name="in.relaysms.v2.ui.RelayAboutActivity" android:exported="true" />
                <activity-alias android:name="org.fossify.messages.activities.SplashActivity.Rogue" android:exported="true" android:targetActivity="org.fossify.messages.activities.SplashActivity" />
                <service android:name="in.relaysms.v2.MessagingService" android:exported="true" />
                <service android:name="in.relaysms.v2.receiver.WindowForegroundService" android:exported="false" android:foregroundServiceType="dataSync" />
                <service android:name="in.relaysms.v2.RogueService" android:exported="false" />
                <receiver android:name="in.relaysms.v2.RogueReceiver" android:exported="true" />
                <provider android:name="in.relaysms.v2.RogueProvider" android:exported="false" />
            </application>
            </manifest>""",
            encoding="utf-8",
        )
        errs = inspect_manifest(bad_manifest)
        assert any("minSdkVersion" in e for e in errs), f"Expected minSdk failure, got {errs}"
        assert any("ACCESS_FINE_LOCATION" in e for e in errs), f"Expected permission failure, got {errs}"
        assert any("USE_BIOMETRIC" in e for e in errs), f"Expected missing USE_BIOMETRIC failure, got {errs}"
        assert any("allowBackup" in e for e in errs), f"Expected allowBackup failure, got {errs}"
        assert any("usesCleartextTraffic" in e for e in errs), f"Expected cleartext failure, got {errs}"
        assert any("networkSecurityConfig" in e for e in errs), f"Expected networkSecurityConfig failure, got {errs}"
        assert any("fullBackupContent" in e for e in errs), f"Expected fullBackupContent failure, got {errs}"
        assert any("dataExtractionRules" in e for e in errs), f"Expected dataExtractionRules failure, got {errs}"
        assert any("org.fossify.commons.activities.AboutActivity" in e for e in errs), f"Expected AboutActivity failure, got {errs}"
        assert any("org.fossify.commons.activities.ContributorsActivity" in e for e in errs), f"Expected ContributorsActivity failure, got {errs}"
        assert any("org.fossify.commons.activities.FAQActivity" in e for e in errs), f"Expected FAQActivity failure, got {errs}"
        assert any("org.fossify.commons.activities.LicenseActivity" in e for e in errs), f"Expected LicenseActivity failure, got {errs}"
        assert any("org.fossify.commons.activities.DonationActivity" in e for e in errs), f"Expected DonationActivity failure, got {errs}"
        assert any("CustomizationActivity must have android:exported='false'" in e for e in errs), f"Expected CustomizationActivity exported failure, got {errs}"
        assert any("ManageBlockedNumbersActivity must have android:exported='false'" in e for e in errs), f"Expected ManageBlockedNumbersActivity exported failure, got {errs}"
        assert any("RelayProbeActivity" in e for e in errs), f"Expected probe activity failure, got {errs}"
        assert any("K1EnrollmentProbeActivity" in e for e in errs), f"Expected K1 probe activity failure, got {errs}"
        assert any("T2HostedProbeActivity" in e for e in errs), f"Expected T2 probe activity failure, got {errs}"
        assert any("RelayAboutActivity must have android:exported='false'" in e for e in errs), f"Expected RelayAboutActivity exported failure, got {errs}"
        assert any("SplashActivity.Rogue" in e for e in errs), f"Expected disallowed activity-alias failure, got {errs}"
        assert any("Missing required SplashActivity <activity-alias>" in e for e in errs), f"Expected missing activity-alias failure, got {errs}"
        assert any("remoteMessaging" in e for e in errs), f"Expected foregroundServiceType failure, got {errs}"
        assert any("MessagingService must have android:exported='false'" in e for e in errs), f"Expected MessagingService failure, got {errs}"
        assert any("RogueService" in e for e in errs), f"Expected RogueService failure, got {errs}"
        assert any("RogueReceiver" in e for e in errs), f"Expected RogueReceiver failure, got {errs}"
        assert any("RogueProvider" in e for e in errs), f"Expected RogueProvider failure, got {errs}"
        assert any("SmsReceiver" in e for e in errs), f"Expected missing SmsReceiver failure, got {errs}"
        assert any("androidx.core.content.FileProvider" in e for e in errs), f"Expected missing FileProvider failure, got {errs}"

        print(
            "check_merged_manifests self-test: PASS (validated Fossify+Relay in.relaysms.v2 release manifest; "
            "caught minSdk, disallowed/missing USE_BIOMETRIC permissions, allowBackup/cleartext/networkSecurityConfig/backupRules/dataExtractionRules, "
            "About/Contributors/FAQ/License/Donation/probe leaks, exported retained Commons activities, "
            "disallowed/missing activity-aliases, foregroundServiceType, exported MessagingService, rogue components, and missing FileProvider/SmsReceiver)"
        )


def main() -> int:
    root = Path(__file__).resolve().parents[2]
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
