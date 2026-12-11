#!/usr/bin/env python3
"""Verify merged release AndroidManifest.xml separation and allowlist rules for sender and receiver APKs."""

from __future__ import annotations

import argparse
from pathlib import Path
import sys
import tempfile
import xml.etree.ElementTree as ET

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

FORBIDDEN_RECEIVER_PERMISSIONS = {
    "android.permission.RECEIVE_SMS",
    "android.permission.READ_SMS",
    "android.permission.SEND_SMS",
    "android.permission.WRITE_SMS",
    "android.permission.RECEIVE_MMS",
    "android.permission.RECEIVE_WAP_PUSH",
    "android.permission.BROADCAST_SMS",
    "android.permission.BROADCAST_WAP_PUSH",
}

FORBIDDEN_RECEIVER_ACTIONS_OR_ROLES = {
    "android.provider.Telephony.SMS_RECEIVED",
    "android.provider.Telephony.SMS_DELIVER",
    "android.provider.Telephony.WAP_PUSH_DELIVER",
    "android.intent.action.RESPOND_VIA_MESSAGE",
    "android.app.role.SMS",
}

ALLOWED_SENDER_PERMISSIONS = {
    "android.permission.READ_SMS",
    "android.permission.WRITE_SMS",
    "android.permission.SEND_SMS",
    "android.permission.RECEIVE_SMS",
    "android.permission.RECEIVE_MMS",
    "android.provider.Telephony.SMS_RECEIVED",
    "android.permission.WAKE_LOCK",
    "android.permission.SCHEDULE_EXACT_ALARM",
    "android.permission.RECEIVE_BOOT_COMPLETED",
    "android.permission.READ_PHONE_STATE",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.READ_SYNC_SETTINGS",
    "android.permission.CALL_PHONE",
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.CAMERA",
    "android.permission.READ_CONTACTS",
    "org.fossify.android.permission.WRITE_GLOBAL_SETTINGS",
    "android.permission.USE_FINGERPRINT",
    "com.google.android.c2dm.permission.RECEIVE",
    "android.permission.FOREGROUND_SERVICE",
    "in.relaysms.v2.sender.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
}

ALLOWED_SENDER_ACTIVITIES = {
    "org.fossify.messages.activities.SplashActivity",
    "org.fossify.messages.activities.MainActivity",
    "org.fossify.messages.activities.RecycleBinConversationsActivity",
    "org.fossify.messages.activities.ArchivedConversationsActivity",
    "org.fossify.messages.activities.ThreadActivity",
    "org.fossify.messages.activities.NewConversationActivity",
    "org.fossify.messages.activities.SettingsActivity",
    "org.fossify.commons.activities.AboutActivity",
    "org.fossify.commons.activities.CustomizationActivity",
    "org.fossify.commons.activities.ManageBlockedNumbersActivity",
    "org.fossify.messages.activities.ManageBlockedKeywordsActivity",
    "org.fossify.messages.activities.VCardViewerActivity",
    "org.fossify.messages.activities.ConversationDetailsActivity",
    "org.fossify.commons.activities.ContributorsActivity",
    "org.fossify.commons.activities.FAQActivity",
    "org.fossify.commons.activities.LicenseActivity",
    "org.fossify.commons.activities.DonationActivity",
    "org.fossify.commons.activities.AppLockActivity",
    "in.relaysms.v2.sender.RelaySetupWizardActivity",
    "in.relaysms.v2.sender.RelayForwardingActivity",
    "in.relaysms.v2.sender.RelayPairActivity",
    "in.relaysms.v2.sender.RelayStatusActivity",
    "in.relaysms.v2.sender.RelayAboutActivity",
    "com.google.android.gms.common.api.GoogleApiActivity",
}

ALLOWED_SENDER_SERVICES = {
    "org.fossify.messages.services.HeadlessSmsSendService",
    "com.android.mms.transaction.TransactionService",
    "in.relaysms.v2.sender.SenderMessagingService",
    "com.google.firebase.messaging.FirebaseMessagingService",
    "com.google.firebase.components.ComponentDiscoveryService",
    "androidx.camera.core.impl.MetadataHolderService",
    "androidx.work.impl.background.systemjob.SystemJobService",
    "androidx.work.impl.foreground.SystemForegroundService",
    "androidx.room.MultiInstanceInvalidationService",
    "com.google.android.datatransport.runtime.backends.TransportBackendDiscovery",
    "com.google.android.datatransport.runtime.scheduling.jobscheduling.JobInfoSchedulerService",
}

ALLOWED_SENDER_RECEIVERS = {
    "org.fossify.messages.receivers.SmsStatusSentReceiver",
    "org.fossify.messages.receivers.SmsStatusDeliveredReceiver",
    "org.fossify.messages.receivers.SmsReceiver",
    "com.android.mms.transaction.PushReceiver",
    "org.fossify.messages.receivers.MmsSentReceiver",
    "org.fossify.messages.receivers.MmsReceiver",
    "org.fossify.messages.receivers.MarkAsReadReceiver",
    "org.fossify.messages.receivers.DirectReplyReceiver",
    "org.fossify.messages.receivers.DeleteSmsReceiver",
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

ALLOWED_SENDER_PROVIDERS = {
    "androidx.core.content.FileProvider",
    "androidx.startup.InitializationProvider",
    "com.google.firebase.provider.FirebaseInitProvider",
    "com.klinker.android.send_message.MmsFileProvider",
}

ALLOWED_RECEIVER_PERMISSIONS = {
    "android.permission.INTERNET",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.USE_BIOMETRIC",
    "android.permission.CAMERA",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.WAKE_LOCK",
    "com.google.android.c2dm.permission.RECEIVE",
    "android.permission.RECEIVE_BOOT_COMPLETED",
    "in.relaysms.v2.receiver.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
}

ALLOWED_RECEIVER_ACTIVITIES = {
    "in.relaysms.v2.receiver.MainActivity",
    "com.google.android.gms.common.api.GoogleApiActivity",
}

ALLOWED_RECEIVER_SERVICES = {
    "in.relaysms.v2.receiver.WindowForegroundService",
    "in.relaysms.v2.receiver.RelayMessagingService",
    "com.google.firebase.messaging.FirebaseMessagingService",
    "com.google.firebase.components.ComponentDiscoveryService",
    "androidx.camera.core.impl.MetadataHolderService",
    "androidx.work.impl.background.systemjob.SystemJobService",
    "androidx.work.impl.foreground.SystemForegroundService",
    "androidx.room.MultiInstanceInvalidationService",
    "com.google.android.datatransport.runtime.backends.TransportBackendDiscovery",
    "com.google.android.datatransport.runtime.scheduling.jobscheduling.JobInfoSchedulerService",
}


def inspect_manifest(
    path: Path,
    role: str,
    expected_package: str,
    allowed_permissions: set[str],
) -> list[str]:
    errors: list[str] = []
    if not path.is_file():
        return [f"[{role}] Merged release manifest missing: {path}"]

    try:
        tree = ET.parse(path)
    except ET.ParseError as exc:
        return [f"[{role}] Failed to parse {path}: {exc}"]

    root = tree.getroot()
    pkg = root.attrib.get("package", "")
    if pkg != expected_package:
        errors.append(f"[{role}] Expected package '{expected_package}', got '{pkg}'")

    uses_sdk = root.find("uses-sdk")
    if uses_sdk is None:
        errors.append(f"[{role}] Missing <uses-sdk>")
    else:
        min_sdk = int(uses_sdk.attrib.get(f"{ANDROID_NS}minSdkVersion", "0"))
        if min_sdk < 34:
            errors.append(f"[{role}] minSdkVersion must be >= 34, got {min_sdk}")

    perms = {
        el.attrib.get(f"{ANDROID_NS}name", "")
        for el in root.findall("uses-permission") + root.findall("uses-permission-sdk-23")
    }
    perms.discard("")

    unexpected_perms = sorted(perms - allowed_permissions)
    if unexpected_perms:
        errors.append(f"[{role}] Unexpected permissions in merged release manifest: {unexpected_perms}")

    if role == "receiver":
        forbidden = sorted(perms & FORBIDDEN_RECEIVER_PERMISSIONS)
        if forbidden:
            errors.append(f"[{role}] Forbidden SMS/MMS permissions present: {forbidden}")

    app = root.find("application")
    if app is None:
        errors.append(f"[{role}] Missing <application>")
    else:
        if app.attrib.get(f"{ANDROID_NS}allowBackup") != "false":
            errors.append(f"[{role}] application android:allowBackup must be 'false'")
        if app.attrib.get(f"{ANDROID_NS}usesCleartextTraffic") != "false":
            errors.append(f"[{role}] application android:usesCleartextTraffic must be 'false'")

        if app.findall("activity-alias"):
            errors.append(f"[{role}] Unexpected <activity-alias> in release manifest")

        if role == "sender":
            activities = {c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"): c for c in app.findall("activity")}
            unexpected_acts = sorted(set(activities) - ALLOWED_SENDER_ACTIVITIES)
            if unexpected_acts:
                errors.append(f"[sender] Unexpected release <activity> components: {unexpected_acts}")
            for req_act in (
                "in.relaysms.v2.sender.RelaySetupWizardActivity",
                "in.relaysms.v2.sender.RelayForwardingActivity",
                "in.relaysms.v2.sender.RelayPairActivity",
                "in.relaysms.v2.sender.RelayStatusActivity",
                "in.relaysms.v2.sender.RelayAboutActivity",
            ):
                act = activities.get(req_act)
                if act is None:
                    errors.append(f"[sender] Missing Relay activity {req_act}")
                elif act.attrib.get(f"{ANDROID_NS}exported") != "false":
                    errors.append(f"[sender] {req_act} must have android:exported='false'")

            services = {c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"): c for c in app.findall("service")}
            unexpected_svcs = sorted(set(services) - ALLOWED_SENDER_SERVICES)
            if unexpected_svcs:
                errors.append(f"[sender] Unexpected release <service> components: {unexpected_svcs}")
            sms_svc = services.get("in.relaysms.v2.sender.SenderMessagingService")
            if sms_svc is None:
                errors.append("[sender] Missing SenderMessagingService")
            elif sms_svc.attrib.get(f"{ANDROID_NS}exported") != "false":
                errors.append("[sender] SenderMessagingService must have android:exported='false'")

            receivers = {c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"): c for c in app.findall("receiver")}
            unexpected_recvs = sorted(set(receivers) - ALLOWED_SENDER_RECEIVERS)
            if unexpected_recvs:
                errors.append(f"[sender] Unexpected release <receiver> components: {unexpected_recvs}")
            if "org.fossify.messages.receivers.SmsReceiver" not in receivers:
                errors.append("[sender] Missing SMS_DELIVER SmsReceiver")

            providers = {c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"): c for c in app.findall("provider")}
            unexpected_provs = sorted(set(providers) - ALLOWED_SENDER_PROVIDERS)
            if unexpected_provs:
                errors.append(f"[sender] Unexpected release <provider> components: {unexpected_provs}")

        if role == "receiver":
            activities = {c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"): c for c in app.findall("activity")}
            unexpected_acts = sorted(set(activities) - ALLOWED_RECEIVER_ACTIVITIES)
            if unexpected_acts:
                errors.append(f"[receiver] Unexpected release <activity> components (probe leak?): {unexpected_acts}")

            services = {c.attrib.get(f"{ANDROID_NS}name", "<unnamed>"): c for c in app.findall("service")}
            unexpected_svcs = sorted(set(services) - ALLOWED_RECEIVER_SERVICES)
            if unexpected_svcs:
                errors.append(f"[receiver] Unexpected release <service> components: {unexpected_svcs}")
            wfs = services.get("in.relaysms.v2.receiver.WindowForegroundService")
            if wfs is None:
                errors.append("[receiver] Missing WindowForegroundService")
            else:
                if wfs.attrib.get(f"{ANDROID_NS}exported") != "false":
                    errors.append("[receiver] WindowForegroundService must have android:exported='false'")
                if wfs.attrib.get(f"{ANDROID_NS}foregroundServiceType") != "remoteMessaging":
                    errors.append("[receiver] WindowForegroundService must have foregroundServiceType='remoteMessaging'")
            rms = services.get("in.relaysms.v2.receiver.RelayMessagingService")
            if rms is None:
                errors.append("[receiver] Missing RelayMessagingService")
            elif rms.attrib.get(f"{ANDROID_NS}exported") != "false":
                errors.append("[receiver] RelayMessagingService must have android:exported='false'")

            for comp_tag in ("activity", "activity-alias", "service", "receiver", "provider"):
                for comp in app.findall(comp_tag):
                    comp_name = comp.attrib.get(f"{ANDROID_NS}name", "<unnamed>")
                    comp_perm = comp.attrib.get(f"{ANDROID_NS}permission", "")
                    if "SMS" in comp_perm.upper():
                        errors.append(f"[{role}] Component {comp_name} references SMS permission '{comp_perm}'")
                    for filt in comp.findall("intent-filter"):
                        for act in filt.findall("action"):
                            act_name = act.attrib.get(f"{ANDROID_NS}name", "")
                            if act_name in FORBIDDEN_RECEIVER_ACTIONS_OR_ROLES or "SMS" in act_name.upper():
                                errors.append(f"[{role}] Forbidden SMS action '{act_name}' on {comp_name}")
                        for cat in filt.findall("category"):
                            cat_name = cat.attrib.get(f"{ANDROID_NS}name", "")
                            if "SMS" in cat_name.upper():
                                errors.append(f"[{role}] Forbidden SMS category '{cat_name}' on {comp_name}")
                        for data in filt.findall("data"):
                            scheme = data.attrib.get(f"{ANDROID_NS}scheme", "")
                            mime = data.attrib.get(f"{ANDROID_NS}mimeType", "")
                            if scheme.lower() in {"sms", "smsto", "mms", "mmsto"} or "sms" in mime.lower():
                                errors.append(
                                    f"[{role}] Forbidden SMS scheme/mime ({scheme}/{mime}) on {comp_name}"
                                )

    return errors


def check_pair(sender_manifest: Path, receiver_manifest: Path) -> list[str]:
    errors = []
    errors.extend(
        inspect_manifest(
            sender_manifest,
            role="sender",
            expected_package="in.relaysms.v2.sender",
            allowed_permissions=ALLOWED_SENDER_PERMISSIONS,
        )
    )
    errors.extend(
        inspect_manifest(
            receiver_manifest,
            role="receiver",
            expected_package="in.relaysms.v2.receiver",
            allowed_permissions=ALLOWED_RECEIVER_PERMISSIONS,
        )
    )
    return errors


def run_self_test() -> None:
    with tempfile.TemporaryDirectory() as tmpdir:
        tmp = Path(tmpdir)
        bad_receiver = tmp / "ReceiverManifest.xml"
        bad_receiver.write_text(
            """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="in.relaysms.v2.receiver">
            <uses-sdk android:minSdkVersion="34" android:targetSdkVersion="36" />
            <uses-permission android:name="android.permission.INTERNET" />
            <uses-permission android:name="android.permission.RECEIVE_SMS" />
            <application android:allowBackup="false" android:usesCleartextTraffic="false">
                <activity android:name="in.relaysms.v2.receiver.BiometricProbeActivity" android:exported="true" />
                <service android:name="in.relaysms.v2.receiver.WindowForegroundService" android:exported="false" android:foregroundServiceType="dataSync" />
                <receiver android:name=".SmsHook" android:exported="true">
                    <intent-filter><action android:name="android.provider.Telephony.SMS_RECEIVED"/></intent-filter>
                </receiver>
            </application>
            </manifest>""",
            encoding="utf-8",
        )
        errs = inspect_manifest(
            bad_receiver,
            role="receiver",
            expected_package="in.relaysms.v2.receiver",
            allowed_permissions=ALLOWED_RECEIVER_PERMISSIONS,
        )
        assert any("RECEIVE_SMS" in e for e in errs), f"Expected RECEIVE_SMS failure, got {errs}"
        assert any("SMS_RECEIVED" in e for e in errs), f"Expected SMS_RECEIVED failure, got {errs}"
        assert any("BiometricProbeActivity" in e for e in errs), f"Expected probe activity failure, got {errs}"
        assert any("remoteMessaging" in e for e in errs), f"Expected foregroundServiceType failure, got {errs}"

        bad_sender = tmp / "SenderManifest.xml"
        bad_sender.write_text(
            """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="in.relaysms.v2.sender">
            <uses-sdk android:minSdkVersion="34" android:targetSdkVersion="36" />
            <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
            <application android:allowBackup="false" android:usesCleartextTraffic="false">
                <activity android:name="in.relaysms.v2.sender.RelayForwardingActivity" android:exported="true" />
                <service android:name="in.relaysms.v2.sender.RogueService" android:exported="false" />
            </application>
            </manifest>""",
            encoding="utf-8",
        )
        serrs = inspect_manifest(
            bad_sender,
            role="sender",
            expected_package="in.relaysms.v2.sender",
            allowed_permissions=ALLOWED_SENDER_PERMISSIONS,
        )
        assert any("ACCESS_FINE_LOCATION" in e for e in serrs), f"Expected permission failure, got {serrs}"
        assert any("exported='false'" in e for e in serrs), f"Expected exported failure, got {serrs}"
        assert any("RogueService" in e for e in serrs), f"Expected RogueService failure, got {serrs}"
        print(
            "check_merged_manifests self-test: PASS (caught receiver SMS leaks & probe activity, "
            "plus sender disallowed permission, exported Relay activity, and rogue service)"
        )


def main() -> int:
    root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description="Validate merged release manifests for sender and receiver APKs.")
    parser.add_argument(
        "--sender",
        type=Path,
        default=root / "apps/sender/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml",
    )
    parser.add_argument(
        "--receiver",
        type=Path,
        default=root / "apps/receiver/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml",
    )
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()

    if args.self_test:
        run_self_test()
        return 0

    errors = check_pair(args.sender, args.receiver)
    if errors:
        for err in errors:
            print(f"FAIL: {err}", file=sys.stderr)
        return 1

    print(
        f"Merged release manifest verification PASS:\n"
        f"  sender:   {args.sender} (package=in.relaysms.v2.sender, strict allowlist)\n"
        f"  receiver: {args.receiver} (package=in.relaysms.v2.receiver, zero SMS permissions/components)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
