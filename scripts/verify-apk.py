#!/usr/bin/env python3
"""Post-build APK verifier for Purple Prompt.

Validates merged AndroidManifest.xml, voice-interaction and security XML
resources, assistant role qualification, foreground service declarations,
WebRTC native libraries (ELF architecture, 16 KiB PT_LOAD page alignment for
64-bit ABIs, exported JNI entry points, and DEX JNI counterparts), and APK
signatures for debug vs signed production release builds.
"""
from __future__ import annotations

import argparse
from dataclasses import dataclass, field
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from typing import Any

ANDROID_NS = "http://schemas.android.com/apk/res/android"
BASE_PACKAGE = "dev.t3talk"
DEBUG_PACKAGE = "dev.t3talk.debug"
EXPECTED_MIN_SDK = 26
EXPECTED_TARGET_SDK = 36

# ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK (0x02) | MICROPHONE (0x80)
FGS_MEDIA_PLAYBACK = 0x02
FGS_MICROPHONE = 0x80
EXPECTED_CALL_FGS_TYPE = FGS_MEDIA_PLAYBACK | FGS_MICROPHONE

REQUIRED_PERMISSIONS: dict[str, int | None] = {
    "android.permission.INTERNET": None,
    "android.permission.ACCESS_NETWORK_STATE": None,
    "android.permission.RECORD_AUDIO": None,
    "android.permission.CAMERA": None,
    "android.permission.MODIFY_AUDIO_SETTINGS": None,
    "android.permission.FOREGROUND_SERVICE": None,
    "android.permission.FOREGROUND_SERVICE_MICROPHONE": None,
    "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK": None,
    "android.permission.POST_NOTIFICATIONS": None,
    "android.permission.BLUETOOTH": 30,
    "android.permission.BLUETOOTH_CONNECT": None,
    "android.permission.WAKE_LOCK": None,
    "android.permission.SYSTEM_ALERT_WINDOW": None,  # optional cross-app call panel
}

FORBIDDEN_PERMISSIONS = {
    "android.permission.FOREGROUND_SERVICE_CAMERA",
    "android.permission.DISABLE_KEYGUARD",
    "android.permission.READ_EXTERNAL_STORAGE",
    "android.permission.WRITE_EXTERNAL_STORAGE",
}

ALLOWED_EXPORTED_COMPONENTS = {
    "dev.t3talk.Launcher",
    "dev.t3talk.Assistant",
    "dev.t3talk.TalkAssistant",
    "dev.t3talk.TalkSessions",
    "dev.t3talk.LegacyRecognition",
}

LOOPBACK_DOMAINS = {"127.0.0.1", "localhost", "::1"}

# Android 15+/16 requires 16 KiB (0x4000) ELF PT_LOAD alignment on 64-bit ABIs;
# 32-bit ABIs remain 4 KiB (0x1000) page-aligned.
ABI_SPECS: dict[str, tuple[int, int, int]] = {
    # abi -> (ei_class, e_machine, min_p_align)
    "arm64-v8a": (2, 183, 0x4000),
    "x86_64": (2, 62, 0x4000),
    "armeabi-v7a": (1, 40, 0x1000),
    "x86": (1, 3, 0x1000),
}
DEFAULT_ABIS = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
WEBRTC_SO_NAME = "libjingle_peerconnection_so.so"
WEBRTC_LIB_TOKEN = b"jingle_peerconnection_so"

# JNI functions invoked by RtcPeer via org.webrtc.* Java wrappers.
REQUIRED_WEBRTC_JNI_SYMBOLS = (
    "JNI_OnLoad",
    "Java_org_webrtc_PeerConnectionFactory_nativeInitializeAndroidGlobals",
    "Java_org_webrtc_PeerConnectionFactory_nativeCreatePeerConnectionFactory",
    "Java_org_webrtc_PeerConnectionFactory_nativeCreatePeerConnection",
    "Java_org_webrtc_PeerConnectionFactory_nativeCreateAudioSource",
    "Java_org_webrtc_PeerConnectionFactory_nativeCreateAudioTrack",
    "Java_org_webrtc_PeerConnectionFactory_nativeCreateVideoSource",
    "Java_org_webrtc_PeerConnectionFactory_nativeCreateVideoTrack",
    "Java_org_webrtc_PeerConnection_nativeAddTransceiverOfType",
    "Java_org_webrtc_RtpSender_nativeSetTrack",
    "Java_org_webrtc_VideoTrack_nativeAddSink",
    "Java_org_webrtc_PeerConnection_nativeCreateDataChannel",
    "Java_org_webrtc_PeerConnection_nativeCreateOffer",
    "Java_org_webrtc_PeerConnection_nativeSetLocalDescription",
    "Java_org_webrtc_PeerConnection_nativeSetRemoteDescription",
    "Java_org_webrtc_PeerConnection_nativeSetAudioRecording",
    "Java_org_webrtc_PeerConnection_nativeSetAudioPlayout",
    "Java_org_webrtc_DataChannel_nativeRegisterObserver",
    "Java_org_webrtc_DataChannel_nativeSend",
    "Java_org_webrtc_DataChannel_nativeState",
    "Java_org_webrtc_DataChannel_nativeBufferedAmount",
    "Java_org_webrtc_DataChannel_nativeClose",
    "Java_org_webrtc_audio_JavaAudioDeviceModule_nativeCreateAudioDeviceModule",
)

REQUIRED_DEX_DESCRIPTORS = (
    "Ldev/t3talk/MainActivity;",
    "Ldev/t3talk/CallService;",
    "Ldev/t3talk/TalkAssistant;",
    "Ldev/t3talk/TalkSessions;",
    "Ldev/t3talk/LegacyRecognition;",
    "Lorg/webrtc/PeerConnectionFactory;",
    "Lorg/webrtc/Camera2Enumerator;",
    "Lorg/webrtc/SurfaceViewRenderer;",
    "Lorg/webrtc/VideoTrack;",
    "Lorg/webrtc/PeerConnection;",
    "Lorg/webrtc/DataChannel;",
    "Lorg/webrtc/audio/JavaAudioDeviceModule;",
)


class ToolError(RuntimeError):
    """Raised when required SDK tooling or input APK cannot be executed/read."""


@dataclass
class XmlNode:
    tag: str
    attrs: dict[str, Any] = field(default_factory=dict)
    children: list["XmlNode"] = field(default_factory=list)
    text: str = ""

    def find_all(self, tag: str) -> list["XmlNode"]:
        return [c for c in self.children if c.tag == tag]

    def find_one(self, tag: str) -> "XmlNode | None":
        for c in self.children:
            if c.tag == tag:
                return c
        return None


@dataclass
class Report:
    checks: int = 0
    errors: list[str] = field(default_factory=list)
    notes: list[str] = field(default_factory=list)

    def check(self, ok: bool, failure: str) -> bool:
        self.checks += 1
        if not ok:
            self.errors.append(failure)
        return ok

    def ok_note(self, message: str) -> None:
        self.notes.append(message)


def _version_key(name: str) -> tuple[int, ...]:
    return tuple(int(part) if part.isdigit() else -1 for part in re.split(r"[._-]", name))


def resolve_tool(name: str, explicit: str | None, env_var: str) -> Path:
    override = explicit or os.environ.get(env_var)
    if override:
        candidate = Path(override).expanduser()
        if candidate.is_file():
            return candidate
        found = shutil.which(str(candidate))
        if found:
            return Path(found)
        raise ToolError(f"{env_var} override not found: {override}")

    sdk_root = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    names = [f"{name}.exe", f"{name}.bat", name] if os.name == "nt" else [name]
    if sdk_root:
        bt_dir = Path(sdk_root).expanduser() / "build-tools"
        if bt_dir.is_dir():
            versions = sorted((d for d in bt_dir.iterdir() if d.is_dir()),
                              key=lambda d: _version_key(d.name), reverse=True)
            for ver_dir in versions:
                for fname in names:
                    tool = ver_dir / fname
                    if tool.is_file():
                        return tool

    for fname in names:
        found = shutil.which(fname)
        if found:
            return Path(found)

    raise ToolError(
        f"Cannot locate '{name}'. Set {env_var} or ANDROID_HOME with build-tools installed."
    )


def build_subprocess_env() -> dict[str, str]:
    env = dict(os.environ)
    java_home = env.get("JAVA_HOME")
    if java_home:
        java_bin = str(Path(java_home).expanduser() / "bin")
        path_entries = env.get("PATH", "").split(os.pathsep) if env.get("PATH") else []
        if java_bin not in path_entries:
            env["PATH"] = os.pathsep.join([java_bin, *path_entries]) if path_entries else java_bin
    return env


def run_tool(cmd: list[str], env: dict[str, str], tool_label: str, allow_fail: bool = False) -> subprocess.CompletedProcess[str]:
    try:
        proc = subprocess.run(cmd, env=env, capture_output=True, text=True, check=False)
    except OSError as exc:
        hint = " (set AAPT2 to a host-compatible binary/wrapper on non-x86_64 hosts)" if tool_label == "aapt2" else ""
        raise ToolError(f"Failed to execute {tool_label} ({cmd[0]}): {exc}{hint}") from exc
    if proc.returncode != 0 and not allow_fail:
        detail = (proc.stderr or proc.stdout).strip()
        raise ToolError(f"{tool_label} failed (exit {proc.returncode}): {detail}")
    return proc


def _unescape_aapt_quoted(raw: str) -> str:
    out: list[str] = []
    i = 1
    while i < len(raw):
        ch = raw[i]
        if ch == '"':
            break
        if ch == "\\" and i + 1 < len(raw):
            nxt = raw[i + 1]
            escapes = {"n": "\n", "t": "\t", "r": "\r", '"': '"', "\\": "\\"}
            out.append(escapes.get(nxt, nxt))
            i += 2
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _parse_aapt_value(val: str) -> Any:
    val = val.strip()
    if val.startswith('"'):
        return _unescape_aapt_quoted(val)
    if val == "true":
        return True
    if val == "false":
        return False
    if val.startswith("@0x"):
        return val.split()[0].lower()
    typed = re.match(r"^\(type\s+0x([0-9a-fA-F]+)\)\s*(0x[0-9a-fA-F]+|-?\d+)$", val)
    if typed:
        tcode = int(typed.group(1), 16)
        num = int(typed.group(2), 0)
        if tcode == 0x12:  # Res_value::TYPE_INT_BOOLEAN
            return num != 0
        if tcode == 0x01:  # Res_value::TYPE_REFERENCE
            return f"@0x{num:08x}"
        return num
    if re.fullmatch(r"0x[0-9a-fA-F]+", val):
        return int(val, 16)
    if re.fullmatch(r"-?\d+", val):
        return int(val, 10)
    return val


def parse_xmltree(output: str) -> XmlNode:
    root: XmlNode | None = None
    # Stack tracks (indent, XmlNode). Namespace lines ('N:') also open indentation
    # scopes in aapt2 xmltree output, so encountering 'N:' at indent <= top pops it.
    stack: list[tuple[int, XmlNode]] = []
    attr_re = re.compile(r"^([^\s=(]+)(?:\(0x[0-9a-fA-F]+\))?=(.*)$")

    for raw_line in output.splitlines():
        stripped = raw_line.lstrip(" ")
        if not stripped:
            continue
        indent = len(raw_line) - len(stripped)
        if stripped.startswith("N: "):
            while stack and stack[-1][0] >= indent:
                stack.pop()
        elif stripped.startswith("E: "):
            while stack and stack[-1][0] >= indent:
                stack.pop()
            tag = stripped[3:].split(" ", 1)[0].strip()
            node = XmlNode(tag=tag)
            if stack:
                stack[-1][1].children.append(node)
            elif root is None:
                root = node
            stack.append((indent, node))
        elif stripped.startswith("A: ") and stack:
            m = attr_re.match(stripped[3:])
            if m:
                key, raw_val = m.group(1), m.group(2)
                if key.startswith(ANDROID_NS + ":"):
                    key = "android:" + key[len(ANDROID_NS) + 1:]
                stack[-1][1].attrs[key] = _parse_aapt_value(raw_val)
        elif (stripped.startswith("T: ") or stripped.startswith("C: ")) and stack:
            txt = stripped[3:].strip()
            if len(txt) >= 2 and txt[0] == txt[-1] and txt[0] in ("'", '"'):
                txt = txt[1:-1]
            stack[-1][1].text += txt

    if root is None:
        raise ToolError("Empty xmltree output from aapt2")
    return root


def parse_resources_table(output: str) -> dict[str, dict[str, Any]]:
    table: dict[str, dict[str, Any]] = {}
    res_re = re.compile(r"^\s*resource\s+(0x[0-9a-fA-F]{8})\s+(\S+)")
    file_re = re.compile(r"\(file\)\s+(\S+)")
    current: dict[str, Any] | None = None
    for line in output.splitlines():
        m = res_re.match(line)
        if m:
            res_id = "@" + m.group(1).lower()
            current = table.setdefault(res_id, {"name": m.group(2), "files": []})
            continue
        if current is not None:
            fm = file_re.search(line)
            if fm:
                current["files"].append(fm.group(1))
    return table


def resolve_component_name(package_name: str, raw_name: Any) -> str:
    if not isinstance(raw_name, str) or not raw_name:
        return ""
    if raw_name.startswith("."):
        return package_name + raw_name
    if "." not in raw_name:
        return f"{package_name}.{raw_name}"
    return raw_name


def intent_filter_specs(component: XmlNode) -> list[tuple[set[str], set[str], list[dict[str, Any]]]]:
    specs: list[tuple[set[str], set[str], list[dict[str, Any]]]] = []
    for fnode in component.find_all("intent-filter"):
        actions = {str(a.attrs.get("android:name", "")) for a in fnode.find_all("action")}
        cats = {str(c.attrs.get("android:name", "")) for c in fnode.find_all("category")}
        data = [dict(d.attrs) for d in fnode.find_all("data")]
        specs.append((actions, cats, data))
    return specs


def meta_data_map(component: XmlNode) -> dict[str, dict[str, Any]]:
    out: dict[str, dict[str, Any]] = {}
    for mnode in component.find_all("meta-data"):
        name = mnode.attrs.get("android:name")
        if isinstance(name, str):
            out[name] = dict(mnode.attrs)
    return out


def resolve_xml_resource(
    res_ref: Any,
    res_table: dict[str, dict[str, Any]],
    expected_entry: str,
    aapt2: Path,
    apk: Path,
    env: dict[str, str],
    rep: Report,
    context: str,
) -> XmlNode | None:
    if not isinstance(res_ref, str) or not res_ref.startswith("@0x"):
        rep.check(False, f"{context}: expected compiled XML resource ref, got {res_ref!r}")
        return None
    info = res_table.get(res_ref.lower())
    if not rep.check(info is not None, f"{context}: resource {res_ref} missing from resources.arsc"):
        return None
    assert info is not None
    rep.check(
        info["name"] == expected_entry,
        f"{context}: expected resource {expected_entry}, got {info['name']!r}",
    )
    xml_files = [f for f in info["files"] if f.endswith(".xml")]
    if not rep.check(bool(xml_files), f"{context}: resource {res_ref} ({info['name']}) has no XML file"):
        return None
    proc = run_tool([str(aapt2), "dump", "xmltree", str(apk), "--file", xml_files[0]], env, "aapt2")
    return parse_xmltree(proc.stdout)


def normalize_et_attrs(elem: ET.Element) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for k, v in elem.attrib.items():
        if k.startswith(f"{{{ANDROID_NS}}}"):
            k = "android:" + k[len(ANDROID_NS) + 2:]
        if v == "true":
            out[k] = True
        elif v == "false":
            out[k] = False
        elif re.fullmatch(r"-?\d+", v):
            out[k] = int(v, 10)
        else:
            out[k] = v
    return out


def verify_manifest_and_xml(
    apk: Path,
    aapt2: Path,
    env: dict[str, str],
    require_release: bool,
    source_main: Path | None,
    rep: Report,
) -> tuple[str, bool]:
    errs_before = len(rep.errors)
    manifest_raw = run_tool(
        [str(aapt2), "dump", "xmltree", str(apk), "--file", "AndroidManifest.xml"], env, "aapt2"
    ).stdout
    res_raw = run_tool([str(aapt2), "dump", "resources", str(apk)], env, "aapt2").stdout
    manifest = parse_xmltree(manifest_raw)
    res_table = parse_resources_table(res_raw)

    rep.check(manifest.tag == "manifest", f"Root tag is {manifest.tag!r}, expected 'manifest'")
    pkg = str(manifest.attrs.get("package", ""))
    version_code = manifest.attrs.get("android:versionCode")
    version_name = str(manifest.attrs.get("android:versionName", ""))
    compile_sdk = manifest.attrs.get("android:compileSdkVersion")

    rep.check(isinstance(version_code, int) and version_code >= 1,
              f"manifest android:versionCode invalid: {version_code!r}")
    rep.check(bool(version_name), "manifest android:versionName is missing or empty")
    rep.check(compile_sdk == EXPECTED_TARGET_SDK,
              f"manifest compileSdkVersion={compile_sdk!r}, expected {EXPECTED_TARGET_SDK}")

    if require_release:
        rep.check(pkg == BASE_PACKAGE, f"--release requires package '{BASE_PACKAGE}', got {pkg!r}")
    else:
        rep.check(pkg in (BASE_PACKAGE, DEBUG_PACKAGE),
                  f"Unexpected package {pkg!r}; expected '{DEBUG_PACKAGE}' or '{BASE_PACKAGE}'")
    is_release_pkg = require_release or (pkg == BASE_PACKAGE)

    uses_sdk = manifest.find_one("uses-sdk")
    if rep.check(uses_sdk is not None, "Merged manifest missing <uses-sdk>"):
        assert uses_sdk is not None
        min_sdk = uses_sdk.attrs.get("android:minSdkVersion")
        target_sdk = uses_sdk.attrs.get("android:targetSdkVersion")
        rep.check(min_sdk == EXPECTED_MIN_SDK,
                  f"minSdkVersion={min_sdk!r}, expected {EXPECTED_MIN_SDK}")
        rep.check(target_sdk == EXPECTED_TARGET_SDK,
                  f"targetSdkVersion={target_sdk!r}, expected {EXPECTED_TARGET_SDK}")

    # Permissions, microphone hardware feature, and Android 11+ recognition package visibility.
    perms: dict[str, dict[str, Any]] = {}
    for pnode in manifest.find_all("uses-permission"):
        pname = pnode.attrs.get("android:name")
        if isinstance(pname, str):
            perms[pname] = dict(pnode.attrs)

    for req_perm, max_sdk in REQUIRED_PERMISSIONS.items():
        if rep.check(req_perm in perms, f"Missing required permission: {req_perm}"):
            actual_max = perms[req_perm].get("android:maxSdkVersion")
            rep.check(actual_max == max_sdk,
                      f"Permission {req_perm} maxSdkVersion={actual_max!r}, expected {max_sdk!r}")

    for bad_perm in sorted(FORBIDDEN_PERMISSIONS & perms.keys()):
        rep.check(False, f"Forbidden permission present in merged manifest: {bad_perm}")

    for feature in ("android.hardware.camera", "android.hardware.camera.front", "android.hardware.camera.autofocus"):
        entries = [f for f in manifest.find_all("uses-feature") if f.attrs.get("android:name") == feature]
        rep.check(len(entries) == 1 and entries[0].attrs.get("android:required") is False,
                  f"Camera hardware must stay optional: {feature}")

    mic_features = [
        f for f in manifest.find_all("uses-feature")
        if f.attrs.get("android:name") == "android.hardware.microphone"
    ]
    rep.check(
        len(mic_features) == 1 and mic_features[0].attrs.get("android:required") is True,
        "Expected <uses-feature android:name='android.hardware.microphone' android:required='true'/>",
    )

    query_actions = {
        str(act.attrs.get("android:name", ""))
        for q in manifest.find_all("queries")
        for intent in q.find_all("intent")
        for act in intent.find_all("action")
    }
    rep.check(
        "android.speech.RecognitionService" in query_actions,
        "Merged manifest <queries> must declare android.speech.RecognitionService for Android 11+ forwarding",
    )

    app = manifest.find_one("application")
    if not rep.check(app is not None, "Merged manifest missing <application>"):
        return pkg, True
    assert app is not None

    debuggable = bool(app.attrs.get("android:debuggable", False))
    extract_native_libs = bool(app.attrs.get("android:extractNativeLibs", True))
    if is_release_pkg:
        rep.check(not debuggable, "Release APK must not set android:debuggable=true")
        rep.check(not version_name.endswith("-dev"),
                  f"Release APK versionName must not have '-dev' suffix: {version_name!r}")
    else:
        rep.check(debuggable, "Debug APK must have android:debuggable=true")
        rep.check(version_name.endswith("-dev"),
                  f"Debug APK versionName expected '-dev' suffix, got {version_name!r}")

    rep.check(app.attrs.get("android:allowBackup") is False,
              f"application android:allowBackup={app.attrs.get('android:allowBackup')!r}, expected False")
    rep.check(app.attrs.get("android:usesCleartextTraffic") is False,
              f"application android:usesCleartextTraffic={app.attrs.get('android:usesCleartextTraffic')!r}, expected False")

    # Security & backup XML resources referenced from <application>.
    net_xml = resolve_xml_resource(
        app.attrs.get("android:networkSecurityConfig"),
        res_table, "xml/network", aapt2, apk, env, rep, "application networkSecurityConfig",
    )
    if net_xml is not None:
        rep.check(net_xml.tag == "network-security-config",
                  f"network.xml root tag={net_xml.tag!r}, expected 'network-security-config'")
        base_cfg = net_xml.find_one("base-config")
        rep.check(
            base_cfg is not None and base_cfg.attrs.get("cleartextTrafficPermitted") is False,
            "network.xml must contain <base-config cleartextTrafficPermitted='false'/>",
        )
        seen_domains: set[str] = set()
        for dcfg in net_xml.find_all("domain-config"):
            if dcfg.attrs.get("cleartextTrafficPermitted") is True:
                for dnode in dcfg.find_all("domain"):
                    host = dnode.text.strip()
                    seen_domains.add(host)
                    rep.check(host in LOOPBACK_DOMAINS,
                              f"network.xml permits cleartext on non-loopback domain {host!r}")
                    # Android's XmlConfigSource.parseDomain() throws ParserException at runtime
                    # if includeSubdomains is omitted on any <domain> tag.
                    rep.check(
                        dnode.attrs.get("includeSubdomains") is False,
                        f"network.xml <domain>{host}</domain> must set includeSubdomains='false' "
                        f"(got {dnode.attrs.get('includeSubdomains')!r})",
                    )
        rep.check(seen_domains == LOOPBACK_DOMAINS,
                  f"network.xml loopback cleartext domains={sorted(seen_domains)}, expected {sorted(LOOPBACK_DOMAINS)}")

    backup_xml = resolve_xml_resource(
        app.attrs.get("android:fullBackupContent"),
        res_table, "xml/backup", aapt2, apk, env, rep, "application fullBackupContent",
    )
    if backup_xml is not None:
        excludes = {(e.attrs.get("domain"), e.attrs.get("path")) for e in backup_xml.find_all("exclude")}
        rep.check(
            backup_xml.tag == "full-backup-content"
            and ("sharedpref", ".") in excludes
            and ("file", ".") in excludes,
            f"backup.xml must exclude sharedpref and file domains (got {sorted(excludes)})",
        )

    extraction_xml = resolve_xml_resource(
        app.attrs.get("android:dataExtractionRules"),
        res_table, "xml/extraction", aapt2, apk, env, rep, "application dataExtractionRules",
    )
    if extraction_xml is not None:
        rep.check(extraction_xml.tag == "data-extraction-rules",
                  f"extraction.xml root={extraction_xml.tag!r}, expected 'data-extraction-rules'")
        for section_name in ("cloud-backup", "device-transfer"):
            sec = extraction_xml.find_one(section_name)
            sec_ex = {(e.attrs.get("domain"), e.attrs.get("path")) for e in (sec.find_all("exclude") if sec else [])}
            rep.check(
                sec is not None and ("root", ".") in sec_ex and ("sharedpref", ".") in sec_ex,
                f"extraction.xml <{section_name}> must exclude root and sharedpref (got {sorted(sec_ex)})",
            )

    # Index merged application components using Android's package-relative name resolution.
    by_kind: dict[str, dict[str, XmlNode]] = {
        "activity": {},
        "activity-alias": {},
        "service": {},
        "receiver": {},
        "provider": {},
    }
    for kind in by_kind:
        for comp in app.find_all(kind):
            cname = resolve_component_name(pkg, comp.attrs.get("android:name"))
            by_kind[kind][cname] = comp
            is_exported = comp.attrs.get("android:exported")
            rep.check(isinstance(is_exported, bool),
                      f"{kind} {cname} must declare explicit android:exported for targetSdk 36")
            if is_exported is True:
                rep.check(cname in ALLOWED_EXPORTED_COMPONENTS,
                          f"Unexpected exported {kind} in merged manifest: {cname}")

    # MainActivity (private) + Launcher alias (public UI/deep-link) + Assistant alias (system-only).
    main_act = by_kind["activity"].get("dev.t3talk.MainActivity")
    if rep.check(main_act is not None, "Missing <activity android:name='dev.t3talk.MainActivity'/>"):
        assert main_act is not None
        rep.check(main_act.attrs.get("android:exported") is False,
                  "MainActivity must have android:exported=false (exposed only via aliases)")
        rep.check(main_act.attrs.get("android:launchMode") == 2,
                  f"MainActivity launchMode={main_act.attrs.get('android:launchMode')!r}, expected singleTask (2)")

    launcher = by_kind["activity-alias"].get("dev.t3talk.Launcher")
    if rep.check(launcher is not None, "Missing <activity-alias android:name='dev.t3talk.Launcher'/>"):
        assert launcher is not None
        target = resolve_component_name(pkg, launcher.attrs.get("android:targetActivity"))
        rep.check(target == "dev.t3talk.MainActivity",
                  f"Launcher targetActivity={target!r}, expected 'dev.t3talk.MainActivity'")
        rep.check(launcher.attrs.get("android:exported") is True, "Launcher alias must be exported")
        rep.check("android:permission" not in launcher.attrs,
                  "Launcher alias must not require a permission")
        lspecs = intent_filter_specs(launcher)
        has_main = any("android.intent.action.MAIN" in a and "android.intent.category.LAUNCHER" in c
                       for a, c, _ in lspecs)
        has_pair = any(
            "android.intent.action.VIEW" in a
            and {"android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"} <= c
            and any(d.get("android:scheme") == "t3talk" and d.get("android:host") == "pair" for d in data)
            for a, c, data in lspecs
        )
        assist_actions = {"android.intent.action.ASSIST", "android.intent.action.VOICE_ASSIST",
                          "android.intent.action.VOICE_COMMAND"}
        leaks_assist = any(bool(a & assist_actions) for a, _, _ in lspecs)
        rep.check(has_main, "Launcher alias missing MAIN/LAUNCHER intent-filter")
        rep.check(has_pair, "Launcher alias missing VIEW BROWSABLE t3talk://pair intent-filter")
        rep.check(not leaks_assist, "Public Launcher alias must not handle ASSIST/VOICE_* actions")

    assistant_alias = by_kind["activity-alias"].get("dev.t3talk.Assistant")
    if rep.check(assistant_alias is not None, "Missing <activity-alias android:name='dev.t3talk.Assistant'/>"):
        assert assistant_alias is not None
        target = resolve_component_name(pkg, assistant_alias.attrs.get("android:targetActivity"))
        rep.check(target == "dev.t3talk.MainActivity",
                  f"Assistant alias targetActivity={target!r}, expected 'dev.t3talk.MainActivity'")
        rep.check(assistant_alias.attrs.get("android:exported") is True,
                  "Assistant alias must be exported")
        # Prevents unprivileged apps from sending explicit ASSIST intents that auto-open the mic.
        rep.check(
            assistant_alias.attrs.get("android:permission") == "android.permission.BIND_VOICE_INTERACTION",
            f"Assistant alias must require BIND_VOICE_INTERACTION (got {assistant_alias.attrs.get('android:permission')!r})",
        )
        aspecs = intent_filter_specs(assistant_alias)
        expected_assist_actions = {
            "android.intent.action.ASSIST",
            "android.intent.action.VOICE_ASSIST",
            "android.intent.action.VOICE_COMMAND",
        }
        rep.check(
            any(expected_assist_actions <= a and "android.intent.category.DEFAULT" in c for a, c, _ in aspecs),
            "Assistant alias must handle ASSIST, VOICE_ASSIST, VOICE_COMMAND with CATEGORY_DEFAULT",
        )

    # Foreground voice call service.
    call_svc = by_kind["service"].get("dev.t3talk.CallService")
    if rep.check(call_svc is not None, "Missing <service android:name='dev.t3talk.CallService'/>"):
        assert call_svc is not None
        rep.check(call_svc.attrs.get("android:exported") is False,
                  "CallService must have android:exported=false")
        fgs_type = call_svc.attrs.get("android:foregroundServiceType")
        rep.check(
            fgs_type == EXPECTED_CALL_FGS_TYPE,
            f"CallService foregroundServiceType={fgs_type!r}, expected 0x{EXPECTED_CALL_FGS_TYPE:02x} (microphone|mediaPlayback)",
        )

    # Assistant RoleManager & VoiceInteractionServiceInfo qualification (Android 8-16).
    vis_svc = by_kind["service"].get("dev.t3talk.TalkAssistant")
    if rep.check(vis_svc is not None, "Missing <service android:name='dev.t3talk.TalkAssistant'/>"):
        assert vis_svc is not None
        rep.check(vis_svc.attrs.get("android:exported") is True, "TalkAssistant must be exported")
        rep.check(
            vis_svc.attrs.get("android:permission") == "android.permission.BIND_VOICE_INTERACTION",
            "TalkAssistant must require android.permission.BIND_VOICE_INTERACTION",
        )
        vspecs = intent_filter_specs(vis_svc)
        rep.check(
            any("android.service.voice.VoiceInteractionService" in a for a, _, _ in vspecs),
            "TalkAssistant missing android.service.voice.VoiceInteractionService action",
        )
        vmeta = meta_data_map(vis_svc).get("android.voice_interaction")
        vis_xml = resolve_xml_resource(
            vmeta.get("android:resource") if vmeta else None,
            res_table, "xml/assistant", aapt2, apk, env, rep, "TalkAssistant android.voice_interaction",
        )
        if vis_xml is not None:
            # VoiceInteractionServiceInfo rejects non-'voice-interaction-service' roots or missing
            # sessionService/recognitionService; RoleManager requires supportsAssist=true.
            rep.check(vis_xml.tag == "voice-interaction-service",
                      f"assistant.xml root={vis_xml.tag!r}, expected 'voice-interaction-service'")
            raw_session = vis_xml.attrs.get("android:sessionService")
            raw_recog = vis_xml.attrs.get("android:recognitionService")
            # Must be fully qualified so debug applicationIdSuffix (.debug) still resolves classes in dev.t3talk.
            rep.check(raw_session == "dev.t3talk.TalkSessions",
                      f"assistant.xml android:sessionService={raw_session!r}, expected 'dev.t3talk.TalkSessions'")
            rep.check(raw_recog == "dev.t3talk.LegacyRecognition",
                      f"assistant.xml android:recognitionService={raw_recog!r}, expected 'dev.t3talk.LegacyRecognition'")
            rep.check(resolve_component_name(pkg, raw_session) in by_kind["service"],
                      "assistant.xml sessionService does not resolve to a declared <service>")
            rep.check(resolve_component_name(pkg, raw_recog) in by_kind["service"],
                      "assistant.xml recognitionService does not resolve to a declared <service>")
            rep.check(vis_xml.attrs.get("android:supportsAssist") is True,
                      "assistant.xml must set android:supportsAssist=true for assistant role qualification")
            rep.check(vis_xml.attrs.get("android:supportsLaunchVoiceAssistFromKeyguard") is True,
                      "assistant.xml must set android:supportsLaunchVoiceAssistFromKeyguard=true")
            rep.check(vis_xml.attrs.get("android:supportsLocalInteraction") is False,
                      "assistant.xml must set android:supportsLocalInteraction=false")
            if source_main is not None and (source_main / "res/xml/assistant.xml").is_file():
                src_vis = normalize_et_attrs(ET.parse(source_main / "res/xml/assistant.xml").getroot())
                rep.check(vis_xml.attrs == src_vis,
                          f"APK assistant.xml attrs {vis_xml.attrs} differ from source {src_vis}")

    sess_svc = by_kind["service"].get("dev.t3talk.TalkSessions")
    if rep.check(sess_svc is not None, "Missing <service android:name='dev.t3talk.TalkSessions'/>"):
        assert sess_svc is not None
        rep.check(sess_svc.attrs.get("android:exported") is True, "TalkSessions must be exported")
        rep.check(
            sess_svc.attrs.get("android:permission") == "android.permission.BIND_VOICE_INTERACTION",
            "TalkSessions must require android.permission.BIND_VOICE_INTERACTION",
        )

    rec_svc = by_kind["service"].get("dev.t3talk.LegacyRecognition")
    if rep.check(rec_svc is not None, "Missing <service android:name='dev.t3talk.LegacyRecognition'/>"):
        assert rec_svc is not None
        rep.check(rec_svc.attrs.get("android:exported") is True, "LegacyRecognition must be exported")
        rep.check(
            rec_svc.attrs.get("android:permission") == "android.permission.BIND_SPEECH_RECOGNITION_SERVICE",
            "LegacyRecognition must require android.permission.BIND_SPEECH_RECOGNITION_SERVICE",
        )
        rspecs = intent_filter_specs(rec_svc)
        rep.check(
            any("android.speech.RecognitionService" in a for a, _, _ in rspecs),
            "LegacyRecognition missing android.speech.RecognitionService action",
        )
        rmeta = meta_data_map(rec_svc).get("android.speech")
        rec_xml = resolve_xml_resource(
            rmeta.get("android:resource") if rmeta else None,
            res_table, "xml/recognition", aapt2, apk, env, rep, "LegacyRecognition android.speech",
        )
        if rec_xml is not None:
            rep.check(rec_xml.tag == "recognition-service",
                      f"recognition.xml root={rec_xml.tag!r}, expected 'recognition-service'")
            rep.check(rec_xml.attrs.get("android:selectableAsDefault") is False,
                      "recognition.xml must set android:selectableAsDefault=false")
            if source_main is not None and (source_main / "res/xml/recognition.xml").is_file():
                src_rec = normalize_et_attrs(ET.parse(source_main / "res/xml/recognition.xml").getroot())
                rep.check(rec_xml.attrs == src_rec,
                          f"APK recognition.xml attrs {rec_xml.attrs} differ from source {src_rec}")

    # Cross-check merged manifest against source AndroidManifest.xml if available.
    if source_main is not None and (source_main / "AndroidManifest.xml").is_file():
        src_root = ET.parse(source_main / "AndroidManifest.xml").getroot()
        src_perms = {
            normalize_et_attrs(p)["android:name"]: normalize_et_attrs(p).get("android:maxSdkVersion")
            for p in src_root.findall("uses-permission")
        }
        for sp_name, sp_max in src_perms.items():
            rep.check(
                sp_name in perms and perms[sp_name].get("android:maxSdkVersion") == sp_max,
                f"Merged manifest diverges from source permission {sp_name} (maxSdk={sp_max!r})",
            )
        src_app = src_root.find("application")
        if src_app is not None:
            for kind in ("activity", "activity-alias", "service"):
                for sc in src_app.findall(kind):
                    sattrs = normalize_et_attrs(sc)
                    sc_name = resolve_component_name(BASE_PACKAGE, sattrs.get("android:name"))
                    merged = by_kind[kind].get(sc_name)
                    if rep.check(merged is not None, f"Source {kind} {sc_name} missing from merged APK"):
                        assert merged is not None
                        rep.check(
                            merged.attrs.get("android:exported") == sattrs.get("android:exported"),
                            f"{kind} {sc_name} exported mismatch vs source",
                        )
                        rep.check(
                            merged.attrs.get("android:permission") == sattrs.get("android:permission"),
                            f"{kind} {sc_name} permission mismatch vs source",
                        )
                        if kind == "activity-alias":
                            rep.check(
                                resolve_component_name(pkg, merged.attrs.get("android:targetActivity"))
                                == resolve_component_name(BASE_PACKAGE, sattrs.get("android:targetActivity")),
                                f"{kind} {sc_name} targetActivity mismatch vs source",
                            )

    if len(rep.errors) == errs_before:
        rep.ok_note(
            f"Manifest & XML: package={pkg} minSdk={EXPECTED_MIN_SDK} targetSdk={EXPECTED_TARGET_SDK} "
            f"debuggable={debuggable}"
        )
    return pkg, extract_native_libs


def _extract_elf_exports(
    data: bytes,
    ei_class: int,
    endian: str,
    e_shoff: int,
    e_shentsize: int,
    e_shnum: int,
    loads: list[tuple[int, int, int, int]],
    dyn_seg: tuple[int, int] | None,
) -> set[str]:
    exports: set[str] = set()

    def parse_symtab(sym_off: int, sym_count: int, sym_entsize: int, str_off: int, str_size: int) -> None:
        if sym_entsize <= 0 or str_off < 0 or str_off + str_size > len(data):
            return
        strtab = data[str_off:str_off + str_size]
        limit = min(len(data), sym_off + sym_count * sym_entsize)
        for pos in range(sym_off, limit, sym_entsize):
            if ei_class == 2:
                if pos + 24 > len(data):
                    break
                st_name, st_info, _, st_shndx, _, _ = struct.unpack_from(endian + "IBBHQQ", data, pos)
            else:
                if pos + 16 > len(data):
                    break
                st_name, _, _, st_info, _, st_shndx = struct.unpack_from(endian + "IIIBBH", data, pos)
            st_bind = st_info >> 4
            # Defined (not SHN_UNDEF=0) and externally visible (STB_GLOBAL=1 or STB_WEAK=2).
            if st_shndx != 0 and st_bind in (1, 2) and st_name < len(strtab):
                end = strtab.find(b"\x00", st_name)
                if end != -1:
                    exports.add(strtab[st_name:end].decode("utf-8", "replace"))

    if e_shoff > 0 and e_shnum > 0 and e_shoff + e_shnum * e_shentsize <= len(data):
        sections: list[tuple[int, int, int, int, int]] = []
        for idx in range(e_shnum):
            soff = e_shoff + idx * e_shentsize
            if ei_class == 2:
                _, sh_type, _, _, sh_offset, sh_size, sh_link, _, _, sh_entsize = struct.unpack_from(
                    endian + "IIQQQQIIQQ", data, soff
                )
            else:
                _, sh_type, _, _, sh_offset, sh_size, sh_link, _, _, sh_entsize = struct.unpack_from(
                    endian + "IIIIIIIIII", data, soff
                )
            sections.append((sh_type, sh_offset, sh_size, sh_link, sh_entsize))
        for sh_type, sh_offset, sh_size, sh_link, sh_entsize in sections:
            if sh_type == 11 and sh_entsize > 0 and 0 <= sh_link < len(sections):  # SHT_DYNSYM
                _, str_off, str_size, _, _ = sections[sh_link]
                parse_symtab(sh_offset, sh_size // sh_entsize, sh_entsize, str_off, str_size)
        if exports:
            return exports

    # Fallback to PT_DYNAMIC when section headers are stripped.
    if dyn_seg is None:
        return exports

    def vaddr_to_off(vaddr: int) -> int | None:
        for p_offset, p_vaddr, p_filesz, _ in loads:
            if p_vaddr <= vaddr < p_vaddr + p_filesz:
                return p_offset + (vaddr - p_vaddr)
        return None

    dyn_off, dyn_sz = dyn_seg
    step = 16 if ei_class == 2 else 8
    fmt = endian + ("qQ" if ei_class == 2 else "iI")
    tags: dict[int, int] = {}
    for pos in range(dyn_off, min(len(data) - step + 1, dyn_off + dyn_sz), step):
        d_tag, d_val = struct.unpack_from(fmt, data, pos)
        if d_tag == 0:
            break
        tags[d_tag] = d_val

    sym_off = vaddr_to_off(tags[6]) if 6 in tags else None       # DT_SYMTAB
    str_off = vaddr_to_off(tags[5]) if 5 in tags else None       # DT_STRTAB
    str_size = tags.get(10, 0)                                   # DT_STRSZ
    sym_ent = tags.get(11, 24 if ei_class == 2 else 16)          # DT_SYMENT
    sym_count = 0
    if 4 in tags:                                                # DT_HASH
        hoff = vaddr_to_off(tags[4])
        if hoff is not None and hoff + 8 <= len(data):
            _, sym_count = struct.unpack_from(endian + "II", data, hoff)
    elif 0x6FFFFEF5 in tags:                                     # DT_GNU_HASH
        goff = vaddr_to_off(tags[0x6FFFFEF5])
        if goff is not None and goff + 16 <= len(data):
            nbuckets, symoffset, bloom_sz, _ = struct.unpack_from(endian + "IIII", data, goff)
            b_off = goff + 16 + bloom_sz * (8 if ei_class == 2 else 4)
            if nbuckets > 0 and b_off + nbuckets * 4 <= len(data):
                buckets = struct.unpack_from(f"{endian}{nbuckets}I", data, b_off)
                max_sym = max(buckets)
                if max_sym >= symoffset:
                    c_pos = b_off + nbuckets * 4 + (max_sym - symoffset) * 4
                    while c_pos + 4 <= len(data):
                        (c_val,) = struct.unpack_from(endian + "I", data, c_pos)
                        max_sym += 1
                        if c_val & 1:
                            break
                        c_pos += 4
                    sym_count = max_sym
                else:
                    sym_count = symoffset
    if sym_off is not None and str_off is not None and sym_count > 0:
        parse_symtab(sym_off, sym_count, sym_ent, str_off, str_size)
    return exports


def _zip_entry_data_offset(apk: Path, info: zipfile.ZipInfo) -> int:
    with apk.open("rb") as fh:
        fh.seek(info.header_offset)
        hdr = fh.read(30)
    if len(hdr) < 30 or hdr[:4] != b"PK\x03\x04":
        raise ToolError(f"Corrupt ZIP local header for {info.filename}")
    fname_len, extra_len = struct.unpack_from("<HH", hdr, 26)
    return info.header_offset + 30 + fname_len + extra_len


def verify_native_and_dex(
    apk: Path,
    expected_abis: tuple[str, ...],
    extract_native_libs: bool,
    rep: Report,
) -> None:
    errs_before = len(rep.errors)
    with zipfile.ZipFile(apk, "r") as zf:
        infos = zf.infolist()
        so_entries: dict[str, dict[str, zipfile.ZipInfo]] = {}
        dex_entries: list[zipfile.ZipInfo] = []
        for info in infos:
            if info.filename.startswith("lib/") and info.filename.endswith(".so"):
                parts = info.filename.split("/")
                if len(parts) == 3:
                    so_entries.setdefault(parts[1], {})[parts[2]] = info
            elif re.fullmatch(r"classes\d*\.dex", info.filename):
                dex_entries.append(info)

        present_abis = set(so_entries.keys())
        for abi in expected_abis:
            rep.check(
                abi in so_entries and WEBRTC_SO_NAME in so_entries[abi],
                f"Missing WebRTC native library lib/{abi}/{WEBRTC_SO_NAME}",
            )

        for abi in sorted(present_abis):
            if not rep.check(abi in ABI_SPECS, f"Unsupported ABI directory in APK: lib/{abi}/"):
                continue
            exp_class, exp_machine, min_align = ABI_SPECS[abi]
            for so_name, info in sorted(so_entries[abi].items()):
                path_label = info.filename
                if info.compress_type != zipfile.ZIP_STORED:
                    rep.check(
                        extract_native_libs,
                        f"{path_label} is compressed in APK while android:extractNativeLibs=false",
                    )
                elif not extract_native_libs:
                    data_off = _zip_entry_data_offset(apk, info)
                    rep.check(
                        data_off % min_align == 0,
                        f"{path_label} uncompressed ZIP offset 0x{data_off:x} is not 0x{min_align:x}-aligned",
                    )

                data = zf.read(info)
                if not rep.check(len(data) >= 64 and data[:4] == b"\x7fELF",
                                 f"{path_label} is not a valid ELF binary"):
                    continue
                ei_class, ei_data = data[4], data[5]
                rep.check(ei_class == exp_class and ei_data == 1,
                          f"{path_label} ELF class/endian=({ei_class},{ei_data}), expected ({exp_class},1)")
                endian = "<"
                if ei_class == 2:
                    (e_type, e_machine, _, _, e_phoff, e_shoff, _, _,
                     e_phentsize, e_phnum, e_shentsize, e_shnum, _) = struct.unpack_from("<HHIQQQIHHHHHH", data, 16)
                else:
                    (e_type, e_machine, _, _, e_phoff, e_shoff, _, _,
                     e_phentsize, e_phnum, e_shentsize, e_shnum, _) = struct.unpack_from("<HHIIIIIHHHHHH", data, 16)

                rep.check(e_type == 3, f"{path_label} ELF e_type={e_type}, expected ET_DYN (3)")
                rep.check(e_machine == exp_machine,
                          f"{path_label} ELF e_machine={e_machine}, expected {exp_machine} for {abi}")

                loads: list[tuple[int, int, int, int]] = []
                dyn_seg: tuple[int, int] | None = None
                for idx in range(e_phnum):
                    ph_pos = e_phoff + idx * e_phentsize
                    if ei_class == 2:
                        p_type, _, p_offset, p_vaddr, _, p_filesz, _, p_align = struct.unpack_from(
                            "<IIQQQQQQ", data, ph_pos
                        )
                    else:
                        p_type, p_offset, p_vaddr, _, p_filesz, _, _, p_align = struct.unpack_from(
                            "<IIIIIIII", data, ph_pos
                        )
                    if p_type == 1:  # PT_LOAD
                        loads.append((p_offset, p_vaddr, p_filesz, p_align))
                    elif p_type == 2:  # PT_DYNAMIC
                        dyn_seg = (p_offset, p_filesz)

                rep.check(bool(loads), f"{path_label} has no ELF PT_LOAD segments")
                for seg_idx, (p_offset, p_vaddr, _, p_align) in enumerate(loads):
                    is_pow2 = p_align > 0 and (p_align & (p_align - 1)) == 0
                    rep.check(
                        is_pow2 and p_align >= min_align,
                        f"{path_label} PT_LOAD[{seg_idx}] p_align=0x{p_align:x} < required 0x{min_align:x}",
                    )
                    if p_align > 0:
                        rep.check(
                            (p_vaddr - p_offset) % max(p_align, min_align) == 0,
                            f"{path_label} PT_LOAD[{seg_idx}] vaddr 0x{p_vaddr:x} / offset 0x{p_offset:x} "
                            f"incongruent mod 0x{max(p_align, min_align):x}",
                        )

                if so_name == WEBRTC_SO_NAME:
                    exports = _extract_elf_exports(
                        data, ei_class, endian, e_shoff, e_shentsize, e_shnum, loads, dyn_seg
                    )
                    missing_syms = [s for s in REQUIRED_WEBRTC_JNI_SYMBOLS if s not in exports]
                    rep.check(
                        not missing_syms,
                        f"{path_label} missing required WebRTC JNI exports: {', '.join(missing_syms[:5])}",
                    )

        # Verify DEX contains manifest component classes and un-obfuscated WebRTC JNI classes.
        rep.check(bool(dex_entries), "APK contains no classes*.dex files")
        dex_types: set[str] = set()
        found_lib_token = False
        for dinfo in dex_entries:
            dbytes = zf.read(dinfo)
            if not rep.check(len(dbytes) >= 112 and dbytes[:4] == b"dex\n",
                             f"{dinfo.filename} has invalid DEX header"):
                continue
            str_size, str_off, type_size, type_off = struct.unpack_from("<IIII", dbytes, 56)
            str_offsets = struct.unpack_from(f"<{str_size}I", dbytes, str_off)

            def read_dex_str(idx: int) -> bytes:
                p = str_offsets[idx]
                while dbytes[p] & 0x80:
                    p += 1
                p += 1
                end = dbytes.find(b"\x00", p)
                return dbytes[p:end]

            if not found_lib_token:
                for idx in range(str_size):
                    if read_dex_str(idx) == WEBRTC_LIB_TOKEN:
                        found_lib_token = True
                        break
            for (t_idx,) in struct.iter_unpack("<I", dbytes[type_off:type_off + type_size * 4]):
                dex_types.add(read_dex_str(t_idx).decode("utf-8", "replace"))

        for desc in REQUIRED_DEX_DESCRIPTORS:
            rep.check(desc in dex_types, f"Missing required class in classes*.dex: {desc}")
        rep.check(found_lib_token, "DEX string table missing native library name 'jingle_peerconnection_so'")

    if len(rep.errors) == errs_before:
        rep.ok_note(
            f"WebRTC & DEX: ABIs={sorted(present_abis)} 64-bit PT_LOAD>=16KiB "
            f"JNI={len(REQUIRED_WEBRTC_JNI_SYMBOLS)} symbols DEX={len(dex_entries)} files"
        )


def verify_signature(
    apk: Path,
    apksigner: Path,
    env: dict[str, str],
    is_release_pkg: bool,
    rep: Report,
) -> None:
    errs_before = len(rep.errors)
    if shutil.which("java", path=env.get("PATH")) is None:
        raise ToolError("Cannot find 'java' for apksigner. Set JAVA_HOME or add java to PATH.")

    proc = run_tool(
        [
            str(apksigner),
            "verify",
            "--verbose",
            "--print-certs",
            "--min-sdk-version",
            str(EXPECTED_MIN_SDK),
            str(apk),
        ],
        env,
        "apksigner",
        allow_fail=True,
    )
    out = (proc.stdout or "") + ("\n" + proc.stderr if proc.stderr else "")
    if not rep.check(proc.returncode == 0,
                     f"apksigner verify failed: {out.strip().splitlines()[0] if out.strip() else 'unsigned/invalid'}"):
        return

    v2_ok = bool(re.search(r"^Verified using v2 scheme\b.*:\s*true\s*$", out, re.MULTILINE))
    v3_ok = bool(re.search(r"^Verified using v3 scheme\b.*:\s*true\s*$", out, re.MULTILINE))
    rep.check(v2_ok or v3_ok, "APK must verify with APK Signature Scheme v2 or v3")

    signer_dns = re.findall(r"^Signer #\d+ certificate DN:\s*(.+)$", out, re.MULTILINE)
    rep.check(bool(signer_dns), "apksigner reported no signer certificate DN")
    is_debug_cert = any(
        re.search(r"(?:^|,\s*)CN\s*=\s*Android Debug(?:\s*,|$)", dn, re.IGNORECASE)
        for dn in signer_dns
    )
    if is_release_pkg:
        rep.check(
            not is_debug_cert,
            f"Release APK must not be signed with Android Debug certificate (got {signer_dns})",
        )

    schemes = [s for s, ok in (("v2", v2_ok), ("v3", v3_ok)) if ok]
    if len(rep.errors) == errs_before:
        rep.ok_note(
            f"Signature: verified ({'+'.join(schemes) or 'legacy'}) "
            f"signer={signer_dns[0] if signer_dns else 'n/a'}"
        )


def default_apk_path(repo_root: Path, release: bool) -> Path:
    variant = "release" if release else "debug"
    out_dir = repo_root / "android" / "app" / "build" / "outputs" / "apk" / variant
    preferred = out_dir / f"app-{variant}.apk"
    if preferred.is_file() or not release:
        return preferred
    unsigned = out_dir / "app-release-unsigned.apk"
    if unsigned.is_file():
        return unsigned
    return preferred


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser(description="Verify built Purple Prompt Android APK.")
    parser.add_argument("apk", nargs="?", type=Path, help="Path to APK (defaults to build output)")
    parser.add_argument("--release", action="store_true",
                        help="Enforce non-debuggable dev.t3talk package signed with a non-debug certificate")
    parser.add_argument("--aapt2", help="Override path to aapt2 (else $AAPT2 or $ANDROID_HOME/build-tools)")
    parser.add_argument("--apksigner",
                        help="Override path to apksigner (else $APKSIGNER or $ANDROID_HOME/build-tools)")
    parser.add_argument("--abis", default=",".join(DEFAULT_ABIS),
                        help=f"Comma-separated required ABIs (default: {','.join(DEFAULT_ABIS)})")
    parser.add_argument("--no-source-check", action="store_true",
                        help="Skip cross-checking against android/app/src/main XML sources")
    args = parser.parse_args(argv)

    apk = (args.apk or default_apk_path(repo_root, args.release)).expanduser()
    if not apk.is_file() or apk.stat().st_size == 0:
        print(f"FAIL: APK missing or empty at {apk} (build absent or failed)", file=sys.stderr)
        return 1
    if not zipfile.is_zipfile(apk):
        print(f"FAIL: {apk} is not a valid ZIP/APK archive", file=sys.stderr)
        return 1

    try:
        aapt2 = resolve_tool("aapt2", args.aapt2, "AAPT2")
        apksigner = resolve_tool("apksigner", args.apksigner, "APKSIGNER")
    except ToolError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1

    env = build_subprocess_env()
    expected_abis = tuple(a.strip() for a in args.abis.split(",") if a.strip())
    src_dir = repo_root / "android" / "app" / "src" / "main"
    source_main = None if args.no_source_check or not src_dir.is_dir() else src_dir

    rep = Report()
    try:
        pkg, extract_native = verify_manifest_and_xml(
            apk, aapt2, env, args.release, source_main, rep
        )
        verify_native_and_dex(apk, expected_abis, extract_native, rep)
        is_release_pkg = args.release or (pkg == BASE_PACKAGE)
        verify_signature(apk, apksigner, env, is_release_pkg, rep)
    except ToolError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1

    for note in rep.notes:
        print(f"[OK] {note}")

    if rep.errors:
        for err in rep.errors:
            print(f"[FAIL] {err}", file=sys.stderr)
        print(f"FAIL: {apk} failed {len(rep.errors)} of {rep.checks} checks", file=sys.stderr)
        return 1

    variant_label = "release" if (args.release or pkg == BASE_PACKAGE) else "debug"
    print(f"PASS: Verified {variant_label} APK {apk} ({rep.checks} checks)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
