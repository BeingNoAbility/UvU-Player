#!/usr/bin/env python3
"""Sandboxed 100%-Kill Curated Mutation Testing Suite for UvU-Player.

Covers all 9 high-stakes security & state-machine domains (74 non-equivalent
semantic mutants) inside an isolated temporary `git worktree` sandbox so the
main working tree is NEVER modified.

Usage:
    python3 scripts/mutation_test.py [--target <G1|M1-01,...>] [--list] [--dry-run] [--keep-worktree-on-fail]
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time
from typing import Iterable


@dataclass(frozen=True)
class Mutant:
    mutant_id: str
    group: str
    subgroup: str
    domain: str
    file_path: str
    description: str
    gradle_task: str
    test_filters: tuple[str, ...]
    old: str
    new: str

    def gradle_args(self) -> tuple[str, ...]:
        args: list[str] = [self.gradle_task]
        for tf in self.test_filters:
            args.extend(["--tests", tf])
        return tuple(args)


@dataclass(frozen=True)
class MutantResult:
    mutant: Mutant
    status: str  # "KILLED" | "SURVIVED" | "COMPILE_ERROR"
    elapsed_sec: float
    detail: str = ""


MUTANTS: tuple[Mutant, ...] = (
    # =========================================================================
    # G1: Encrypted Backup & Isolated WebDAV Sync (10 mutants, M1-01..M1-10)
    # =========================================================================
    Mutant(
        mutant_id="M1-01",
        group="G1",
        subgroup="G1",
        domain="Encrypted Backup",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/UvuBackupArchive.kt",
        description="minBackupPassphraseLength weakens includeSecrets minimum from 10 to 8",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old="const val UVU_BACKUP_MIN_SECRET_PASSPHRASE_LENGTH: Int = 10",
        new="const val UVU_BACKUP_MIN_SECRET_PASSPHRASE_LENGTH: Int = 8",
    ),
    Mutant(
        mutant_id="M1-02",
        group="G1",
        subgroup="G1",
        domain="Encrypted Backup",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/UvuBackupArchive.kt",
        description="encrypt bypasses passphrase minimum length guard",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old=(
            "        val minLen = minBackupPassphraseLength(payload.includeSecrets)\n"
            "        require(passphrase.size >= minLen) {"
        ),
        new=(
            "        val minLen = minBackupPassphraseLength(payload.includeSecrets)\n"
            "        require(passphrase.size >= 0 && minLen >= 0) {"
        ),
    ),
    Mutant(
        mutant_id="M1-03",
        group="G1",
        subgroup="G1",
        domain="Encrypted Backup",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/UvuBackupArchive.kt",
        description="encrypt skips GCM AAD binding (updateAAD)",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old="            cipher.updateAAD(buildAad(UVU_BACKUP_MAGIC, UVU_BACKUP_SCHEMA_VERSION, iterations))",
        new=(
            "            val aad = buildAad(UVU_BACKUP_MAGIC, UVU_BACKUP_SCHEMA_VERSION, iterations)\n"
            "            if (aad.isEmpty()) cipher.updateAAD(aad)"
        ),
    ),
    Mutant(
        mutant_id="M1-04",
        group="G1",
        subgroup="G1",
        domain="Encrypted Backup",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/UvuBackupArchive.kt",
        description="decrypt weakens MAX_ARCHIVE_BYTES size limit guard",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old="        if (archiveBytes.isEmpty() || archiveBytes.size > MAX_ARCHIVE_BYTES) {",
        new="        if (archiveBytes.isEmpty() || archiveBytes.size > MAX_ARCHIVE_BYTES * 64) {",
    ),
    Mutant(
        mutant_id="M1-05",
        group="G1",
        subgroup="G1",
        domain="Encrypted Backup",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/UvuBackupArchive.kt",
        description="decrypt weakens schemaVersion != UVU_BACKUP_SCHEMA_VERSION check",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old="        if (envelope.magic != UVU_BACKUP_MAGIC || envelope.schemaVersion != UVU_BACKUP_SCHEMA_VERSION) {",
        new="        if (envelope.magic != UVU_BACKUP_MAGIC || envelope.schemaVersion < 0) {",
    ),
    Mutant(
        mutant_id="M1-06",
        group="G1",
        subgroup="G1",
        domain="Encrypted Backup",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/UvuBackupArchive.kt",
        description="decrypt weakens PBKDF2 iterations range guard",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old="        if (envelope.kdf != PBKDF2_ALGORITHM || envelope.iterations !in 10_000..1_000_000) {",
        new="        if (envelope.kdf != PBKDF2_ALGORITHM || envelope.iterations !in 1..10_000_000) {",
    ),
    Mutant(
        mutant_id="M1-07",
        group="G1",
        subgroup="G1",
        domain="Encrypted Backup",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/UvuBackupArchive.kt",
        description="exportArchive bypasses includeSecrets secret-stripping gate for WebDAV password",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old=(
            "                    username = conn.username,\n"
            "                    password = if (includeSecrets && !conn.credentialUnavailable) conn.password else \"\",\n"
            "                    allowInsecureTls = conn.allowInsecureTls,"
        ),
        new=(
            "                    username = conn.username,\n"
            "                    password = if (!conn.credentialUnavailable) conn.password else \"\",\n"
            "                    allowInsecureTls = conn.allowInsecureTls,"
        ),
    ),
    Mutant(
        mutant_id="M1-08",
        group="G1",
        subgroup="G1",
        domain="Encrypted Backup",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/UvuBackupArchive.kt",
        description="importArchive skips recordPlaybackHistory == false incognito filter",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old="        val recordsToUpsert = if (!bs.recordPlaybackHistory) {",
        new="        val recordsToUpsert = if (!bs.recordPlaybackHistory && payload.playbackHistory.isEmpty()) {",
    ),
    Mutant(
        mutant_id="M1-09",
        group="G1",
        subgroup="G1_WEBDAV_SYNC",
        domain="Encrypted Backup & Isolated WebDAV Sync",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/webdav/WebDavBackupSyncClient.kt",
        description="WebDavBackupSyncClient pushSnapshot allows 3xx redirect instead of failing fast on PUT",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*WebDavBackupSyncTest",),
        old=(
            "                // CRITICAL: NEVER follow or replay PUT across ANY 3xx redirect\n"
            "                if (status in 300..399) {"
        ),
        new=(
            "                // CRITICAL: NEVER follow or replay PUT across ANY 3xx redirect\n"
            "                if (status < 0) {"
        ),
    ),
    Mutant(
        mutant_id="M1-10",
        group="G1",
        subgroup="G1_WEBDAV_SYNC",
        domain="Encrypted Backup & Isolated WebDAV Sync",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/webdav/WebDavSyncConfigRepository.kt",
        description="validateSyncRemoteFileName weakens leading-dot and '..' path traversal guard",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*WebDavBackupSyncTest",),
        old=(
            "    if (fileName.startsWith('.') || fileName.contains(\"..\")) {\n"
            "        return invalidTarget(SyncTargetValidationError.INVALID_FILE_NAME, \"Backup file name must not contain path traversal\")\n"
            "    }"
        ),
        new=(
            "    if (fileName.isEmpty() && fileName.contains(\"..\")) {\n"
            "        return invalidTarget(SyncTargetValidationError.INVALID_FILE_NAME, \"Backup file name must not contain path traversal\")\n"
            "    }"
        ),
    ),
    # =========================================================================
    # G2: Redaction & External Header Sanitizer (8 mutants, M2-01..M2-08)
    # =========================================================================
    Mutant(
        mutant_id="M2-01",
        group="G2",
        subgroup="G2",
        domain="Redaction & Header Sanitizer",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/security/SensitiveTextRedactor.kt",
        description="SensitiveTextRedactor bypasses Authorization Digest header redaction",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*redactSensitiveText*",
            "*ExternalInteropSecurityAndRoutingTest",
            "*BackupArchiveAndTvQrBridgeTest",
            "*MultiPluginIntegrationTest",
        ),
        old='    .replace(digestAuthorizationPattern, "$1<redacted>")',
        new='    .replace(digestAuthorizationPattern, "$0")',
    ),
    Mutant(
        mutant_id="M2-02",
        group="G2",
        subgroup="G2",
        domain="Redaction & Header Sanitizer",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/security/SensitiveTextRedactor.kt",
        description="SensitiveTextRedactor bypasses URL userinfo (user:pass@host) redaction",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*redactSensitiveText*",
            "*ExternalInteropSecurityAndRoutingTest",
            "*BackupArchiveAndTvQrBridgeTest",
            "*MultiPluginIntegrationTest",
        ),
        old='    .replace(urlUserInfoPattern, "$1<redacted>@")',
        new='    .replace(urlUserInfoPattern, "$0")',
    ),
    Mutant(
        mutant_id="M2-03",
        group="G2",
        subgroup="G2",
        domain="Redaction & Header Sanitizer",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/security/SensitiveTextRedactor.kt",
        description="SensitiveTextRedactor bypasses IPv6/CGNAT redaction in public diagnostics",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*redactSensitiveText*",
            "*ExternalInteropSecurityAndRoutingTest",
            "*BackupArchiveAndTvQrBridgeTest",
            "*MultiPluginIntegrationTest",
        ),
        old='    .replace(ipv6Pattern, "<ipv6>")',
        new='    .replace(ipv6Pattern, "$0")',
    ),
    Mutant(
        mutant_id="M2-04",
        group="G2",
        subgroup="G2",
        domain="Redaction & Header Sanitizer",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/security/SensitiveTextRedactor.kt",
        description="SensitiveTextRedactor bypasses filename hiding in redactForPublicDiagnostics",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*redactSensitiveText*",
            "*ExternalInteropSecurityAndRoutingTest",
            "*BackupArchiveAndTvQrBridgeTest",
            "*MultiPluginIntegrationTest",
        ),
        old='    return if (ext != null) "/<path>.$ext" else "/<path>"',
        new='    return if (ext != null) "/$lastSeg" else "/<path>"',
    ),
    Mutant(
        mutant_id="M2-05",
        group="G2",
        subgroup="G2",
        domain="Redaction & Header Sanitizer",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/ExternalHeaderSanitizer.kt",
        description="ExternalHeaderSanitizer raises MAX_HEADERS cap",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*redactSensitiveText*",
            "*ExternalInteropSecurityAndRoutingTest",
            "*BackupArchiveAndTvQrBridgeTest",
            "*MultiPluginIntegrationTest",
        ),
        old="            if (existing == null && deduped.size >= MAX_HEADERS) continue",
        new="            if (existing == null && deduped.size >= MAX_HEADERS * 4) continue",
    ),
    Mutant(
        mutant_id="M2-06",
        group="G2",
        subgroup="G2",
        domain="Redaction & Header Sanitizer",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/ExternalHeaderSanitizer.kt",
        description="ExternalHeaderSanitizer raises MAX_TOTAL_BYTES cap",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*redactSensitiveText*",
            "*ExternalInteropSecurityAndRoutingTest",
            "*BackupArchiveAndTvQrBridgeTest",
            "*MultiPluginIntegrationTest",
        ),
        old="            if (totalBytes - existingBytes + entryBytes > MAX_TOTAL_BYTES) continue",
        new="            if (totalBytes - existingBytes + entryBytes > MAX_TOTAL_BYTES * 16) continue",
    ),
    Mutant(
        mutant_id="M2-07",
        group="G2",
        subgroup="G2",
        domain="Redaction & Header Sanitizer",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/ExternalHeaderSanitizer.kt",
        description="ExternalHeaderSanitizer bypasses FORBIDDEN_EXACT_NAMES / proxy-* blocklist",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*redactSensitiveText*",
            "*ExternalInteropSecurityAndRoutingTest",
            "*BackupArchiveAndTvQrBridgeTest",
            "*MultiPluginIntegrationTest",
        ),
        old='        if (lower in FORBIDDEN_EXACT_NAMES || lower.startsWith("proxy-")) return false',
        new='        if (lower in FORBIDDEN_EXACT_NAMES || lower.startsWith("proxy-")) return true',
    ),
    Mutant(
        mutant_id="M2-08",
        group="G2",
        subgroup="G2",
        domain="Redaction & Header Sanitizer",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/ExternalHeaderSanitizer.kt",
        description="ExternalHeaderSanitizer bypasses CR/LF header value injection check",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*redactSensitiveText*",
            "*ExternalInteropSecurityAndRoutingTest",
            "*BackupArchiveAndTvQrBridgeTest",
            "*MultiPluginIntegrationTest",
        ),
        old=(
            "        return value.none { ch ->\n"
            "            ch == '\\r' || ch == '\\n' || ch == '\\u0000' || (ch.code < 0x20 && ch != '\\t') || ch.code == 0x7F\n"
            "        }"
        ),
        new=(
            "        return value.none { ch ->\n"
            "            ch == '\\u0000' || ch.code == 0x7F\n"
            "        }"
        ),
    ),
    # =========================================================================
    # G3: External Launch Anti-Confused-Deputy (10 mutants, M3-01..M3-10)
    # =========================================================================
    Mutant(
        mutant_id="M3-01",
        group="G3",
        subgroup="G3",
        domain="External Launch Anti-Confused-Deputy",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/ExternalUriSecurityPolicy.kt",
        description="ExternalUriSecurityPolicy bypasses /data/data/<pkg> private-dir blacklist",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*ExternalInteropSecurityAndRoutingTest",
            "*LocalContentSiblingBridgeTest",
        ),
        old='            if (normalized == legacyPrivateDir || normalized.startsWith("$legacyPrivateDir/")) {',
        new='            if (normalized == legacyPrivateDir && normalized.startsWith("$legacyPrivateDir/")) {',
    ),
    Mutant(
        mutant_id="M3-02",
        group="G3",
        subgroup="G3",
        domain="External Launch Anti-Confused-Deputy",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/ExternalUriSecurityPolicy.kt",
        description="ExternalUriSecurityPolicy weakens /data/user/0/<pkg> private-dir regex to exact match",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*ExternalInteropSecurityAndRoutingTest",
            "*LocalContentSiblingBridgeTest",
        ),
        old="            if (userAppRegex.containsMatchIn(normalized)) return true",
        new="            if (userAppRegex.matches(normalized)) return true",
    ),
    Mutant(
        mutant_id="M3-03",
        group="G3",
        subgroup="G3",
        domain="External Launch Anti-Confused-Deputy",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/ExternalUriSecurityPolicy.kt",
        description="ExternalUriSecurityPolicy sameOriginSchemeHostPort ignores port mismatch",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*ExternalInteropSecurityAndRoutingTest",
            "*LocalContentSiblingBridgeTest",
        ),
        old=(
            "        val a = parseOriginTuple(urlA) ?: return false\n"
            "        val b = parseOriginTuple(urlB) ?: return false\n"
            "        return a == b"
        ),
        new=(
            "        val a = parseOriginTuple(urlA) ?: return false\n"
            "        val b = parseOriginTuple(urlB) ?: return false\n"
            "        return a.scheme == b.scheme && a.host == b.host && a.port >= 0 && b.port >= 0"
        ),
    ),
    Mutant(
        mutant_id="M3-04",
        group="G3",
        subgroup="G3",
        domain="External Launch Anti-Confused-Deputy",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/DirectNetworkUriParser.kt",
        description="DirectNetworkUriParser bypasses hasControlChars guard in parse()",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*ExternalInteropSecurityAndRoutingTest",
            "*LocalContentSiblingBridgeTest",
        ),
        old="        if (trimmed.isEmpty() || hasControlChars(trimmed)) return null",
        new="        if (trimmed.isEmpty()) return null",
    ),
    Mutant(
        mutant_id="M3-05",
        group="G3",
        subgroup="G3",
        domain="External Launch Anti-Confused-Deputy",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/DirectNetworkUriParser.kt",
        description="DirectNetworkUriParser scheme dispatch allows forbidden schemes",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*ExternalInteropSecurityAndRoutingTest",
            "*LocalContentSiblingBridgeTest",
        ),
        old=(
            '            "http", "https" -> parseWebDavOrHttp(parts, httpScheme = parts.scheme, explicitWebDav = false)\n'
            "            else -> null"
        ),
        new=(
            '            "http", "https" -> parseWebDavOrHttp(parts, httpScheme = parts.scheme, explicitWebDav = false)\n'
            "            else -> parseWebDavOrHttp(parts, httpScheme = parts.scheme, explicitWebDav = false)"
        ),
    ),
    Mutant(
        mutant_id="M3-06",
        group="G3",
        subgroup="G3",
        domain="External Launch Anti-Confused-Deputy",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/ExternalLaunchSessionRegistry.kt",
        description="ExternalLaunchSessionRegistry matchesMainItem strips query string",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*ExternalInteropSecurityAndRoutingTest",
            "*LocalContentSiblingBridgeTest",
        ),
        old="        return playUrl == mainOriginUrl",
        new="        return playUrl.substringBefore('?') == mainOriginUrl.substringBefore('?')",
    ),
    Mutant(
        mutant_id="M3-07",
        group="G3",
        subgroup="G3",
        domain="External Launch Anti-Confused-Deputy",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/ExternalLaunchSessionRegistry.kt",
        description="ExternalLaunchSessionRegistry headersForUrl leaks session headers cross-origin",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*ExternalInteropSecurityAndRoutingTest",
            "*LocalContentSiblingBridgeTest",
        ),
        old=(
            "        return if (ExternalUriSecurityPolicy.sameOriginSchemeHostPort(mainOriginUrl, targetUrl)) {\n"
            "            headers\n"
            "        } else {\n"
            "            emptyMap()\n"
            "        }"
        ),
        new=(
            "        return if (ExternalUriSecurityPolicy.sameOriginSchemeHostPort(mainOriginUrl, targetUrl) || targetUrl.isNotEmpty()) {\n"
            "            headers\n"
            "        } else {\n"
            "            emptyMap()\n"
            "        }"
        ),
    ),
    Mutant(
        mutant_id="M3-08",
        group="G3",
        subgroup="G3",
        domain="External Launch Anti-Confused-Deputy",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/ExternalLaunchSessionRegistry.kt",
        description="ExternalLaunchSessionRegistry raises MAX_SESSIONS LRU eviction limit",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*ExternalInteropSecurityAndRoutingTest",
            "*LocalContentSiblingBridgeTest",
        ),
        old="            while (sessions.size > MAX_SESSIONS) {",
        new="            while (sessions.size > MAX_SESSIONS * 8) {",
    ),
    Mutant(
        mutant_id="M3-09",
        group="G3",
        subgroup="G3",
        domain="External Launch Anti-Confused-Deputy",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/local/LocalContentSiblingBridge.kt",
        description="LocalContentSiblingBridge bypasses 4 KiB header fingerprint byte-comparison check",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*ExternalInteropSecurityAndRoutingTest",
            "*LocalContentSiblingBridgeTest",
        ),
        old="        if (!targetFingerprint.contentEquals(callerFingerprint)) return null",
        new="        if (targetFingerprint.isEmpty() && callerFingerprint.isEmpty()) return null",
    ),
    Mutant(
        mutant_id="M3-10",
        group="G3",
        subgroup="G3",
        domain="External Launch Anti-Confused-Deputy",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/local/LocalContentSiblingBridge.kt",
        description="LocalContentSiblingBridge bypasses SAF tree cross-volume equality validation",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*ExternalInteropSecurityAndRoutingTest",
            "*LocalContentSiblingBridgeTest",
        ),
        old="        if (!treeVol.equals(candidate.volumeId, ignoreCase = true)) return null",
        new="        if (treeVol.isEmpty() && candidate.volumeId.isEmpty()) return null",
    ),
    # =========================================================================
    # G4: Network Redirect & Anti-Soft-404 (8 mutants, M4-01..M4-08)
    # =========================================================================
    Mutant(
        mutant_id="M4-01",
        group="G4",
        subgroup="G4",
        domain="Network Redirect & Anti-Soft-404",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/network/PlaybackOkHttpFactory.kt",
        description="PlaybackOkHttpFactory inverts cleartext HTTP preemptive Basic auth stripping",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*PlaybackOkHttpFactory*",
            "*WebDavDigestRedirectAndSmbPolicyTest",
            "*HttpSiblingResourceDiscoveryTest",
            "*SubtitleFormatSnifferTest",
        ),
        old="                if (!req.url.isHttps &&",
        new="                if (req.url.isHttps &&",
    ),
    Mutant(
        mutant_id="M4-02",
        group="G4",
        subgroup="G4",
        domain="Network Redirect & Anti-Soft-404",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/network/PlaybackOkHttpFactory.kt",
        description="PlaybackOkHttpFactory bypasses cross-origin redirect sensitive-header stripping",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*PlaybackOkHttpFactory*",
            "*WebDavDigestRedirectAndSmbPolicyTest",
            "*HttpSiblingResourceDiscoveryTest",
            "*SubtitleFormatSnifferTest",
        ),
        old="                            stripped.removeHeader(headerName)",
        new="                            if (headerName.isEmpty()) stripped.removeHeader(headerName)",
    ),
    Mutant(
        mutant_id="M4-03",
        group="G4",
        subgroup="G4",
        domain="Network Redirect & Anti-Soft-404",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/HttpSiblingLayer2Prober.kt",
        description="HttpSiblingLayer2Prober weakens ioFailureCount >= 2 circuit-break abort",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*PlaybackOkHttpFactory*",
            "*WebDavDigestRedirectAndSmbPolicyTest",
            "*HttpSiblingResourceDiscoveryTest",
            "*SubtitleFormatSnifferTest",
        ),
        old="            if (ioFailureCount.incrementAndGet() >= 2) abortAll.set(true)",
        new="            if (ioFailureCount.incrementAndGet() >= 99) abortAll.set(true)",
    ),
    Mutant(
        mutant_id="M4-04",
        group="G4",
        subgroup="G4",
        domain="Network Redirect & Anti-Soft-404",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/HttpSiblingLayer2Prober.kt",
        description="HttpSiblingLayer2Prober disables soft-404 canary abort so hits still return",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*PlaybackOkHttpFactory*",
            "*WebDavDigestRedirectAndSmbPolicyTest",
            "*HttpSiblingResourceDiscoveryTest",
            "*SubtitleFormatSnifferTest",
        ),
        old=(
            "            if (soft404) {\n"
            "                soft404Detected.set(true)\n"
            "                abortAll.set(true)\n"
            "            }\n"
            "            current.complete(soft404)\n"
            "            return soft404"
        ),
        new=(
            "            val effectiveSoft404 = soft404 && target.encodedStemUrl.isEmpty()\n"
            "            if (effectiveSoft404) {\n"
            "                soft404Detected.set(true)\n"
            "                abortAll.set(true)\n"
            "            }\n"
            "            current.complete(effectiveSoft404)\n"
            "            return effectiveSoft404"
        ),
    ),
    Mutant(
        mutant_id="M4-05",
        group="G4",
        subgroup="G4",
        domain="Network Redirect & Anti-Soft-404",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/HttpSiblingLayer2Prober.kt",
        description="HttpSiblingLayer2Prober removes public static direct-link !fullMode 2-probe cap",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*PlaybackOkHttpFactory*",
            "*WebDavDigestRedirectAndSmbPolicyTest",
            "*HttpSiblingResourceDiscoveryTest",
            "*SubtitleFormatSnifferTest",
        ),
        old=(
            "    internal fun buildLayer2SubtitleSuffixes(preference: String, fullMode: Boolean): List<String> {\n"
            "        if (!fullMode) {"
        ),
        new=(
            "    internal fun buildLayer2SubtitleSuffixes(preference: String, fullMode: Boolean): List<String> {\n"
            "        if (!fullMode && preference.isEmpty()) {"
        ),
    ),
    Mutant(
        mutant_id="M4-06",
        group="G4",
        subgroup="G4",
        domain="Network Redirect & Anti-Soft-404",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/SubtitleFormatSniffer.kt",
        description="SubtitleFormatSniffer skips PGS 0x50 0x47 magic bytes check",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*PlaybackOkHttpFactory*",
            "*WebDavDigestRedirectAndSmbPolicyTest",
            "*HttpSiblingResourceDiscoveryTest",
            "*SubtitleFormatSnifferTest",
        ),
        old="            return headBytes.size >= 2 && headBytes[0] == 0x50.toByte() && headBytes[1] == 0x47.toByte()",
        new="            return headBytes.size >= 2",
    ),
    Mutant(
        mutant_id="M4-07",
        group="G4",
        subgroup="G4",
        domain="Network Redirect & Anti-Soft-404",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/SubtitleFormatSniffer.kt",
        description="SubtitleFormatSniffer weakens looksLikeHtmlOrErrorJson JSON detection",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*PlaybackOkHttpFactory*",
            "*WebDavDigestRedirectAndSmbPolicyTest",
            "*HttpSiblingResourceDiscoveryTest",
            "*SubtitleFormatSnifferTest",
        ),
        old='        if (lead.startsWith("{") && !lead.contains("}{")) return true',
        new='        if (lead.startsWith("{") && lead.contains("}{")) return true',
    ),
    Mutant(
        mutant_id="M4-08",
        group="G4",
        subgroup="G4",
        domain="Network Redirect & Anti-Soft-404",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media/SubtitleFormatSniffer.kt",
        description="SubtitleFormatSniffer sniffSubtitleExtension fails to reject soft-404 HTML/JSON",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*Wave1HardeningRegressionTest.*PlaybackOkHttpFactory*",
            "*WebDavDigestRedirectAndSmbPolicyTest",
            "*HttpSiblingResourceDiscoveryTest",
            "*SubtitleFormatSnifferTest",
        ),
        old=(
            "        val text = decodeHeadText(headBytes)\n"
            "        if (looksLikeHtmlOrErrorJson(text)) return null"
        ),
        new=(
            "        val text = decodeHeadText(headBytes)\n"
            "        if (looksLikeHtmlOrErrorJson(text) && text.isEmpty()) return null"
        ),
    ),
    Mutant(
        mutant_id="M4-09",
        group="G4",
        subgroup="G4_MP4_CHAPTER",
        domain="Network Redirect, Anti-Soft-404 & Container Probe",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media3/Mp4ChapterProbe.kt",
        description="Mp4ChapterProbe relaxes MAX_CHAPTER_COUNT bomb cap from 128 to 1024",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*IntroOutroSkipAndMp4ChapterTest",),
        old="    internal const val MAX_CHAPTER_COUNT: Int = 128",
        new="    internal const val MAX_CHAPTER_COUNT: Int = 1024",
    ),
    # =========================================================================
    # G5: Circuit Breaker & Half-Open State Machine (8 mutants, M5-01..M5-08)
    # =========================================================================
    Mutant(
        mutant_id="M5-01",
        group="G5",
        subgroup="G5_BANGUMI",
        domain="Circuit Breaker & Half-Open State Machine",
        file_path="source-bangumi/src/main/kotlin/io/github/beingnoability/uvuplayer/source/bangumi/BangumiGatewayConfig.kt",
        description="BangumiGatewayRequestGate halfOpenProbeInFlight allows concurrent thundering herd",
        gradle_task=":source-bangumi:test",
        test_filters=("*BangumiFailoverAndTimeoutTest",),
        old="        if (halfOpenProbeInFlight) return@withLock GatewayRoutePermit.OPEN_SKIP",
        new="        if (halfOpenProbeInFlight && gatewayCircuitOpenUntil < 0L) return@withLock GatewayRoutePermit.OPEN_SKIP",
    ),
    Mutant(
        mutant_id="M5-02",
        group="G5",
        subgroup="G5_BANGUMI",
        domain="Circuit Breaker & Half-Open State Machine",
        file_path="source-bangumi/src/main/kotlin/io/github/beingnoability/uvuplayer/source/bangumi/BangumiGatewayConfig.kt",
        description="BangumiGatewayRequestGate 429 severe threshold fails to open circuit",
        gradle_task=":source-bangumi:test",
        test_filters=("*BangumiFailoverAndTimeoutTest",),
        old=(
            "            if (seconds >= SEVERE_RATE_LIMIT_OPEN_CIRCUIT_SEC) {\n"
            "                openGatewayCircuitLocked(now)\n"
            "            }"
        ),
        new=(
            "            if (seconds >= SEVERE_RATE_LIMIT_OPEN_CIRCUIT_SEC * 100L) {\n"
            "                openGatewayCircuitLocked(now)\n"
            "            }"
        ),
    ),
    Mutant(
        mutant_id="M5-03",
        group="G5",
        subgroup="G5_BANGUMI",
        domain="Circuit Breaker & Half-Open State Machine",
        file_path="source-bangumi/src/main/kotlin/io/github/beingnoability/uvuplayer/source/bangumi/BangumiGatewayConfig.kt",
        description="BangumiGatewayRequestGate EDGE_CACHED success wrongly resets dynamic origin failure count",
        gradle_task=":source-bangumi:test",
        test_filters=("*BangumiFailoverAndTimeoutTest",),
        old="            if (routeHealth == GatewayRouteHealth.DYNAMIC_ORIGIN) {",
        new="            if (routeHealth == GatewayRouteHealth.DYNAMIC_ORIGIN || routeHealth == GatewayRouteHealth.EDGE_CACHED) {",
    ),
    Mutant(
        mutant_id="M5-04",
        group="G5",
        subgroup="G5_BANGUMI",
        domain="Circuit Breaker & Half-Open State Machine",
        file_path="source-bangumi/src/main/kotlin/io/github/beingnoability/uvuplayer/source/bangumi/BangumiGatewayConfig.kt",
        description="BangumiGatewayRequestGate releaseHalfOpenProbe fails to clear in-flight flag",
        gradle_task=":source-bangumi:test",
        test_filters=("*BangumiFailoverAndTimeoutTest",),
        old=(
            "    suspend fun releaseHalfOpenProbe() {\n"
            "        mutex.withLock {\n"
            "            halfOpenProbeInFlight = false\n"
            "        }\n"
            "    }"
        ),
        new=(
            "    suspend fun releaseHalfOpenProbe() {\n"
            "        mutex.withLock {\n"
            "            halfOpenProbeInFlight = true\n"
            "        }\n"
            "    }"
        ),
    ),
    Mutant(
        mutant_id="M5-05",
        group="G5",
        subgroup="G5_DANDANPLAY",
        domain="Circuit Breaker & Half-Open State Machine",
        file_path="source-dandanplay/src/main/kotlin/io/github/beingnoability/uvuplayer/source/dandanplay/DandanplayApi.kt",
        description="DandanplaySourceCircuitGate half-open single-probe guard allows concurrent probes",
        gradle_task=":source-dandanplay:test",
        test_filters=("*DandanplayTimeoutAndBudgetTest",),
        old="        if (st.halfOpenProbeInFlight) return@withLock Permit.OPEN_SKIP",
        new="        if (st.halfOpenProbeInFlight && st.openUntilMs < 0L) return@withLock Permit.OPEN_SKIP",
    ),
    Mutant(
        mutant_id="M5-06",
        group="G5",
        subgroup="G5_DANDANPLAY",
        domain="Circuit Breaker & Half-Open State Machine",
        file_path="source-dandanplay/src/main/kotlin/io/github/beingnoability/uvuplayer/source/dandanplay/DandanplayApi.kt",
        description="DandanplaySourceCircuitGate half-open failure fails to immediately reopen circuit",
        gradle_task=":source-dandanplay:test",
        test_filters=("*DandanplayTimeoutAndBudgetTest",),
        old=(
            "        if (wasHalfOpenProbe) {\n"
            "            st.halfOpenProbeInFlight = false\n"
            "            openCircuitLocked(st, now)\n"
            "            return@withLock true\n"
            "        }"
        ),
        new=(
            "        if (wasHalfOpenProbe) {\n"
            "            st.halfOpenProbeInFlight = false\n"
            "            return@withLock false\n"
            "        }"
        ),
    ),
    Mutant(
        mutant_id="M5-07",
        group="G5",
        subgroup="G5_DANDANPLAY",
        domain="Circuit Breaker & Half-Open State Machine",
        file_path="source-dandanplay/src/main/kotlin/io/github/beingnoability/uvuplayer/source/dandanplay/DandanplayApi.kt",
        description="DandanplaySourceCircuitGate weakens >= FAILURE_THRESHOLD to >",
        gradle_task=":source-dandanplay:test",
        test_filters=("*DandanplayTimeoutAndBudgetTest",),
        old="        if (st.consecutiveFailures >= FAILURE_THRESHOLD) {",
        new="        if (st.consecutiveFailures > FAILURE_THRESHOLD) {",
    ),
    Mutant(
        mutant_id="M5-08",
        group="G5",
        subgroup="G5_DANDANPLAY",
        domain="Circuit Breaker & Half-Open State Machine",
        file_path="source-dandanplay/src/main/kotlin/io/github/beingnoability/uvuplayer/source/dandanplay/DandanplayApi.kt",
        description="DandanplayApi statusCode >= 500 widened to >= 400 (counts 4xx toward breaker)",
        gradle_task=":source-dandanplay:test",
        test_filters=("*DandanplayTimeoutAndBudgetTest",),
        old="            if (httpErr.statusCode >= 500) {",
        new="            if (httpErr.statusCode >= 400) {",
    ),
    # =========================================================================
    # G6: Dual-Engine Router & Subtitle Races (8 mutants, M6-01..M6-08)
    # =========================================================================
    Mutant(
        mutant_id="M6-01",
        group="G6",
        subgroup="G6",
        domain="Dual-Engine Router & Subtitle Races",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/player/PlaybackEngineRouter.kt",
        description="PlaybackEngineRouter inverts HLS/DASH adaptive stream routing away from Media3",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*PlaybackEngineRouterTest",
            "*ExternalInteropSecurityAndRoutingTest",
            "*DualEngineMultiSubtitleAndRaceTest",
            "*SubtitleTrackSelectionAndDelayTest",
            "*SubtitleRenderEncodingAndFontPolicyTest",
            "*UiUxPolishContractTest",
        ),
        old=(
            "        if (isAdaptiveStreamingMedia(urlOrPath, displayName)) {\n"
            "            return PlaybackRouteDecision(\n"
            "                engineKind = PlaybackEngineKind.MEDIA3,"
        ),
        new=(
            "        if (isAdaptiveStreamingMedia(urlOrPath, displayName)) {\n"
            "            return PlaybackRouteDecision(\n"
            "                engineKind = PlaybackEngineKind.MPV,"
        ),
    ),
    Mutant(
        mutant_id="M6-02",
        group="G6",
        subgroup="G6",
        domain="Dual-Engine Router & Subtitle Races",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/player/PlaybackEngineRouter.kt",
        description="PlaybackEngineRouter inverts non-DV device DV5 -> MPV fallback condition",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*PlaybackEngineRouterTest",
            "*ExternalInteropSecurityAndRoutingTest",
            "*DualEngineMultiSubtitleAndRaceTest",
            "*SubtitleTrackSelectionAndDelayTest",
            "*SubtitleRenderEncodingAndFontPolicyTest",
            "*UiUxPolishContractTest",
        ),
        old="        val needsDv5Tonemap = probe.dolbyVisionProfile == 5 && !hdrCaps.canDecodeDv5Hardware",
        new="        val needsDv5Tonemap = probe.dolbyVisionProfile == 5 && hdrCaps.canDecodeDv5Hardware",
    ),
    Mutant(
        mutant_id="M6-03",
        group="G6",
        subgroup="G6",
        domain="Dual-Engine Router & Subtitle Races",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/player/PlaybackEngineRouter.kt",
        description="PlaybackEngineRouter ignores EnginePreference.MPV user preference",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*PlaybackEngineRouterTest",
            "*ExternalInteropSecurityAndRoutingTest",
            "*DualEngineMultiSubtitleAndRaceTest",
            "*SubtitleTrackSelectionAndDelayTest",
            "*SubtitleRenderEncodingAndFontPolicyTest",
            "*UiUxPolishContractTest",
        ),
        old='                return PlaybackRouteDecision(PlaybackEngineKind.MPV, profile, "User preference forces compatibility engine (MPV)")',
        new='                return PlaybackRouteDecision(PlaybackEngineKind.MEDIA3, profile, "User preference forces compatibility engine (MPV)")',
    ),
    Mutant(
        mutant_id="M6-04",
        group="G6",
        subgroup="G6",
        domain="Dual-Engine Router & Subtitle Races",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/ui/player/SubtitleAndTrackCoordinator.kt",
        description="SubtitleAndTrackCoordinator allows bitmap .sup sidecar to override preferred embedded text track",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*PlaybackEngineRouterTest",
            "*ExternalInteropSecurityAndRoutingTest",
            "*DualEngineMultiSubtitleAndRaceTest",
            "*SubtitleTrackSelectionAndDelayTest",
            "*SubtitleRenderEncodingAndFontPolicyTest",
            "*UiUxPolishContractTest",
        ),
        old="        candidates.firstOrNull { !isGraphicsSubtitleFileName(it.displayName) }",
        new="        candidates.firstOrNull { it.displayName.isNotEmpty() }",
    ),
    Mutant(
        mutant_id="M6-05",
        group="G6",
        subgroup="G6",
        domain="Dual-Engine Router & Subtitle Races",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/ui/player/SubtitleAndTrackCoordinator.kt",
        description="SubtitleAndTrackCoordinator secondary subtitle wrongly allows bitmap formats",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*PlaybackEngineRouterTest",
            "*ExternalInteropSecurityAndRoutingTest",
            "*DualEngineMultiSubtitleAndRaceTest",
            "*SubtitleTrackSelectionAndDelayTest",
            "*SubtitleRenderEncodingAndFontPolicyTest",
            "*UiUxPolishContractTest",
        ),
        old='internal val SECONDARY_TEXT_SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa")',
        new='internal val SECONDARY_TEXT_SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "sup", "idx", "sub")',
    ),
    Mutant(
        mutant_id="M6-06",
        group="G6",
        subgroup="G6",
        domain="Dual-Engine Router & Subtitle Races",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/ui/player/SubtitleAndTrackCoordinator.kt",
        description="SubtitleAndTrackCoordinator skips VobSub (.idx/.sub) SAF warning guard",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*PlaybackEngineRouterTest",
            "*ExternalInteropSecurityAndRoutingTest",
            "*DualEngineMultiSubtitleAndRaceTest",
            "*SubtitleTrackSelectionAndDelayTest",
            "*SubtitleRenderEncodingAndFontPolicyTest",
            "*UiUxPolishContractTest",
        ),
        old='    if (ext == "idx" || ext == "sub") {',
        new='    if (ext == "vobsub_unsupported") {',
    ),
    Mutant(
        mutant_id="M6-07",
        group="G6",
        subgroup="G6",
        domain="Dual-Engine Router & Subtitle Races",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/subtitle/SubtitleEngine.kt",
        description="SubtitleEngine bypasses expectedMediaGeneration stale-generation guard",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*PlaybackEngineRouterTest",
            "*ExternalInteropSecurityAndRoutingTest",
            "*DualEngineMultiSubtitleAndRaceTest",
            "*SubtitleTrackSelectionAndDelayTest",
            "*SubtitleRenderEncodingAndFontPolicyTest",
            "*UiUxPolishContractTest",
        ),
        old=(
            "        if (expectedMediaGeneration != null && mediaGeneration.get() != expectedMediaGeneration) return null\n"
            "        val ext = resolveSourceExtension(source)\n"
            "        val entriesToRegister = buildExternalSubtitleTrackEntries(source, ext) { nextExternalTrackId.getAndIncrement() }\n"
            "\n"
            "        val registered = lock.withLock {\n"
            "            if (expectedMediaGeneration != null && mediaGeneration.get() != expectedMediaGeneration) {"
        ),
        new=(
            "        if (expectedMediaGeneration != null && expectedMediaGeneration < 0L) return null\n"
            "        val ext = resolveSourceExtension(source)\n"
            "        val entriesToRegister = buildExternalSubtitleTrackEntries(source, ext) { nextExternalTrackId.getAndIncrement() }\n"
            "\n"
            "        val registered = lock.withLock {\n"
            "            if (expectedMediaGeneration != null && expectedMediaGeneration < 0L) {"
        ),
    ),
    Mutant(
        mutant_id="M6-08",
        group="G6",
        subgroup="G6",
        domain="Dual-Engine Router & Subtitle Races",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/subtitle/SubtitleEngine.kt",
        description="SubtitleEngine resetForNewMedia fails to increment mediaGeneration",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=(
            "*PlaybackEngineRouterTest",
            "*ExternalInteropSecurityAndRoutingTest",
            "*DualEngineMultiSubtitleAndRaceTest",
            "*SubtitleTrackSelectionAndDelayTest",
            "*SubtitleRenderEncodingAndFontPolicyTest",
            "*UiUxPolishContractTest",
        ),
        old=(
            "        lock.withLock {\n"
            "            mediaGeneration.incrementAndGet()\n"
            "            externalTracks.clear()\n"
            "            selectedExternalTrackId = null"
        ),
        new=(
            "        lock.withLock {\n"
            "            if (mediaGeneration.get() < 0L) mediaGeneration.incrementAndGet()\n"
            "            externalTracks.clear()\n"
            "            selectedExternalTrackId = null"
        ),
    ),
    Mutant(
        mutant_id="M6-09",
        group="G6",
        subgroup="G6_SKIP_AUDIO",
        domain="Dual-Engine Router, Subtitle Races, Skip & Downmix",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/player/IntroOutroSkipPolicy.kt",
        description="SkipSegmentStateMachine disables anti-rewind autoSkippedIds edge latch",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*IntroOutroSkipAndMp4ChapterTest",),
        old=(
            "        if (canEvaluateAutoSkip) {\n"
            "            if (segment.id in autoSkippedIds) {\n"
            "                return SkipEvaluation(activePillSegment = null, autoSkipTarget = null)\n"
            "            }"
        ),
        new=(
            "        if (canEvaluateAutoSkip) {\n"
            "            if (segment.id in autoSkippedIds && segment.id.isEmpty()) {\n"
            "                return SkipEvaluation(activePillSegment = null, autoSkipTarget = null)\n"
            "            }"
        ),
    ),
    Mutant(
        mutant_id="M6-10",
        group="G6",
        subgroup="G6_SKIP_AUDIO",
        domain="Dual-Engine Router, Subtitle Races, Skip & Downmix",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media3/StereoDownmixAudioProcessor.kt",
        description="StereoDownmixAudioProcessor breaks <=2ch bypass guard in onConfigure",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*StereoDownmixAndMpvAudioTest",),
        old=(
            "        if (inputAudioFormat.channelCount <= 2 || inputAudioFormat.channelCount > MAX_SUPPORTED_CHANNELS) {\n"
            "            return AudioProcessor.AudioFormat.NOT_SET\n"
            "        }"
        ),
        new=(
            "        if (inputAudioFormat.channelCount < 1 || inputAudioFormat.channelCount > MAX_SUPPORTED_CHANNELS) {\n"
            "            return AudioProcessor.AudioFormat.NOT_SET\n"
            "        }"
        ),
    ),
    Mutant(
        mutant_id="M6-11",
        group="G6",
        subgroup="G6_ROUTING_AUDIO",
        domain="Dual-Engine Router, Subtitle Races, Skip & Downmix",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media3/Media3TrackAndStatsMapper.kt",
        description="detectRuntimeIncompatibleTrack breaks all-unsupported non-DRM audio fallback guard",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*DynamicRoutingAndPassthroughFallbackTest",),
        old=(
            "        if (nonDrmAudioCount > 0 && playableAudioCount == 0) {\n"
            "            return RuntimeIncompatibleTrack("
        ),
        new=(
            "        if (nonDrmAudioCount >= 0 && playableAudioCount < 0) {\n"
            "            return RuntimeIncompatibleTrack("
        ),
    ),
    Mutant(
        mutant_id="M6-12",
        group="G6",
        subgroup="G6_ROUTING_AUDIO",
        domain="Dual-Engine Router, Subtitle Races, Skip & Downmix",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media3/MediaContainerProbe.kt",
        description="MediaContainerProbe disables Matroska unsupported-audio-only detection",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*ContainerProbeDvAndEmbeddedSubtitleTest",),
        old="        return base.copy(hasUnsupportedAudioOnly = audioTrackCount > 0 && supportedAudioCount == 0)",
        new="        return base.copy(hasUnsupportedAudioOnly = false)",
    ),
    Mutant(
        mutant_id="M6-13",
        group="G6",
        subgroup="G6_ROUTING_AUDIO",
        domain="Dual-Engine Router, Subtitle Races, Skip & Downmix",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/core/media3/Media3MediaSourceFactory.kt",
        description="PassthroughFallbackTracker bypasses single-attempt anti-storm downgraded lock",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*DynamicRoutingAndPassthroughFallbackTest",),
        old=(
            "        if (!supportsFfmpegCodec(ffmpegCodec)) return null\n"
            "        if (!downgraded.compareAndSet(false, true)) return null"
        ),
        new=(
            "        if (!supportsFfmpegCodec(ffmpegCodec)) return null\n"
            "        downgraded.set(true)"
        ),
    ),
    # =========================================================================
    # G7: LAN QR Bridge Auth (6 mutants, M7-01..M7-06)
    # =========================================================================
    Mutant(
        mutant_id="M7-01",
        group="G7",
        subgroup="G7",
        domain="LAN QR Bridge Auth",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/bridge/TvLanQrBridgeServer.kt",
        description="isRfc1918Ipv4 allows public IPv4 addresses (8.x.x.x)",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old=(
            "    return o0 == 10 ||\n"
            "        (o0 == 172 && o1 in 16..31) ||\n"
            "        (o0 == 192 && o1 == 168)"
        ),
        new=(
            "    return o0 == 10 ||\n"
            "        o0 == 8 ||\n"
            "        (o0 == 172 && o1 in 16..31) ||\n"
            "        (o0 == 192 && o1 == 168)"
        ),
    ),
    Mutant(
        mutant_id="M7-02",
        group="G7",
        subgroup="G7",
        domain="LAN QR Bridge Auth",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/bridge/TvLanQrBridgeServer.kt",
        description="TvLanQrBridgeServer bypasses session expiresAtMs expiry check",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old="            if (closed.get() || System.currentTimeMillis() > expiresAtMs) {",
        new="            if (closed.get() || System.currentTimeMillis() > expiresAtMs + 86_400_000L) {",
    ),
    Mutant(
        mutant_id="M7-03",
        group="G7",
        subgroup="G7",
        domain="LAN QR Bridge Auth",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/bridge/TvLanQrBridgeServer.kt",
        description="TvLanQrBridgeServer bypasses !constantTimeEquals(reqToken, token) auth check",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old="            if (!constantTimeEquals(reqToken, token)) {",
        new="            if (reqToken.isNotEmpty() && !constantTimeEquals(reqToken, token)) {",
    ),
    Mutant(
        mutant_id="M7-04",
        group="G7",
        subgroup="G7",
        domain="LAN QR Bridge Auth",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/bridge/TvLanQrBridgeServer.kt",
        description="TvLanQrBridgeServer bypasses verifyPinOrLock PIN verification",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old="            if (!verifyPinOrLock(submittedPin)) {",
        new="            if (!verifyPinOrLock(submittedPin) && submittedPin.isEmpty()) {",
    ),
    Mutant(
        mutant_id="M7-05",
        group="G7",
        subgroup="G7",
        domain="LAN QR Bridge Auth",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/bridge/TvLanQrBridgeServer.kt",
        description="TvLanQrBridgeServer raises MAX_PIN_ATTEMPTS so 5 wrong PINs fail to lock with 423",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old="        const val MAX_PIN_ATTEMPTS: Int = 5",
        new="        const val MAX_PIN_ATTEMPTS: Int = 6",
    ),
    Mutant(
        mutant_id="M7-06",
        group="G7",
        subgroup="G7",
        domain="LAN QR Bridge Auth",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/bridge/TvLanQrBridgeServer.kt",
        description="TvLanQrBridgeServer weakens contentLength > maxBodyBytes 413 payload limit",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*BackupArchiveAndTvQrBridgeTest",),
        old="            if (contentLength < 0 || contentLength > maxBodyBytes) {",
        new="            if (contentLength < 0 || contentLength > maxBodyBytes * 16) {",
    ),
    # =========================================================================
    # G8: Multi-Source Attribution, Anti-Poisoning & Incognito (8 mutants, M8-01..M8-08)
    # =========================================================================
    Mutant(
        mutant_id="M8-01",
        group="G8",
        subgroup="G8_SPI",
        domain="Multi-Source Attribution, Anti-Poisoning & Incognito",
        file_path="ext-source-spi/src/main/kotlin/io/github/beingnoability/uvuplayer/ext/danmaku/DanmakuSourceContract.kt",
        description="canWriteFolderDanmakuBinding allows heterogeneous or generic folder",
        gradle_task=":ext-source-spi:test",
        test_filters=("*FolderBindingGuardTest",),
        old="    if (signals.isHeterogeneousFolder || signals.isGenericFolder) return false",
        new="    if (signals.isHeterogeneousFolder && signals.isGenericFolder) return false",
    ),
    Mutant(
        mutant_id="M8-02",
        group="G8",
        subgroup="G8_SPI",
        domain="Multi-Source Attribution, Anti-Poisoning & Incognito",
        file_path="ext-source-spi/src/main/kotlin/io/github/beingnoability/uvuplayer/ext/danmaku/DanmakuSourceContract.kt",
        description="canWriteFolderDanmakuBinding allows MOVIE form folder binding write",
        gradle_task=":ext-source-spi:test",
        test_filters=("*FolderBindingGuardTest",),
        old=(
            "    if (signals.mediaFormHint == MediaFormHint.MOVIE ||\n"
            "        signals.mediaFormHint == MediaFormHint.OVA ||\n"
            "        signals.mediaFormHint == MediaFormHint.SP\n"
            "    ) {"
        ),
        new=(
            "    if (signals.mediaFormHint == MediaFormHint.OVA ||\n"
            "        signals.mediaFormHint == MediaFormHint.SP\n"
            "    ) {"
        ),
    ),
    Mutant(
        mutant_id="M8-03",
        group="G8",
        subgroup="G8_SPI",
        domain="Multi-Source Attribution, Anti-Poisoning & Incognito",
        file_path="ext-source-spi/src/main/kotlin/io/github/beingnoability/uvuplayer/ext/danmaku/DanmakuSourceContract.kt",
        description="shouldUseFolderDanmakuBinding allows heterogeneous or generic folder",
        gradle_task=":ext-source-spi:test",
        test_filters=("*FolderBindingGuardTest",),
        old="    if (signals == null || signals.isGenericFolder || signals.isHeterogeneousFolder) return false",
        new="    if (signals == null || (signals.isGenericFolder && signals.isHeterogeneousFolder)) return false",
    ),
    Mutant(
        mutant_id="M8-04",
        group="G8",
        subgroup="G8_SPI",
        domain="Multi-Source Attribution, Anti-Poisoning & Incognito",
        file_path="ext-source-spi/src/main/kotlin/io/github/beingnoability/uvuplayer/ext/danmaku/DanmakuSourceContract.kt",
        description="shouldUseFolderDanmakuBinding allows cross-form movie cache reuse for TV season",
        gradle_task=":ext-source-spi:test",
        test_filters=("*FolderBindingGuardTest",),
        old="    if (cachedForm in setOf(MediaFormHint.MOVIE, MediaFormHint.OVA, MediaFormHint.SP) && curForm == MediaFormHint.TV) {",
        new="    if (cachedForm in setOf(MediaFormHint.OVA, MediaFormHint.SP) && curForm == MediaFormHint.TV) {",
    ),
    Mutant(
        mutant_id="M8-05",
        group="G8",
        subgroup="G8_BANGUMI",
        domain="Multi-Source Attribution, Anti-Poisoning & Incognito",
        file_path="source-bangumi/src/main/kotlin/io/github/beingnoability/uvuplayer/source/bangumi/BangumiAttributionResolver.kt",
        description="BangumiAttributionResolver HttpBudget.spend() returns true past budget",
        gradle_task=":source-bangumi:test",
        test_filters=("*BangumiGoldenAndSourceTest", "*BangumiFailoverAndTimeoutTest"),
        old=(
            "        fun spend(): Boolean {\n"
            "            if (!canSpend()) return false\n"
            "            used++\n"
            "            return true\n"
            "        }"
        ),
        new=(
            "        fun spend(): Boolean {\n"
            "            if (!canSpend() && used < 0) return false\n"
            "            used++\n"
            "            return true\n"
            "        }"
        ),
    ),
    Mutant(
        mutant_id="M8-06",
        group="G8",
        subgroup="G8_BANGUMI",
        domain="Multi-Source Attribution, Anti-Poisoning & Incognito",
        file_path="source-bangumi/src/main/kotlin/io/github/beingnoability/uvuplayer/source/bangumi/BangumiCandidateScoring.kt",
        description="BangumiCandidateScoring disables lowConfidenceSingle silence",
        gradle_task=":source-bangumi:test",
        test_filters=("*BangumiGoldenAndSourceTest",),
        old="        val lowConfidenceSingle = referenceTitles.isNotEmpty() && !hasDirectOverlap && !hasCorroboration && s < 10",
        new="        val lowConfidenceSingle = referenceTitles.isEmpty() && !hasDirectOverlap && !hasCorroboration && s < 10",
    ),
    Mutant(
        mutant_id="M8-07",
        group="G8",
        subgroup="G8_DANMAKU",
        domain="Multi-Source Attribution, Anti-Poisoning & Incognito",
        file_path="ext-danmaku/src/main/kotlin/io/github/beingnoability/uvuplayer/ext/danmaku/android/DanmakuFallbackMatcher.kt",
        description="DanmakuFallbackMatcher bypasses persistHistory=false incognito guard on manual binding",
        gradle_task=":ext-danmaku:testDebugUnitTest",
        test_filters=("*DanmakuHostAndThirdPartySourceTest",),
        old=(
            "    suspend fun persistManualBinding(\n"
            "        source: DanmakuSource,\n"
            "        candidate: DanmakuItemCandidate,\n"
            "        signals: MediaIdentitySignals,\n"
            "        metadataEpisodeNumber: Int?,\n"
            "        cleanedFileName: String,\n"
            "    ) {\n"
            "        if (!persistHistory) return"
        ),
        new=(
            "    suspend fun persistManualBinding(\n"
            "        source: DanmakuSource,\n"
            "        candidate: DanmakuItemCandidate,\n"
            "        signals: MediaIdentitySignals,\n"
            "        metadataEpisodeNumber: Int?,\n"
            "        cleanedFileName: String,\n"
            "    ) {\n"
            "        if (!persistHistory && cleanedFileName.isEmpty()) return"
        ),
    ),
    Mutant(
        mutant_id="M8-08",
        group="G8",
        subgroup="G8_COMMENT",
        domain="Multi-Source Attribution, Anti-Poisoning & Incognito",
        file_path="ext-comment/src/main/kotlin/io/github/beingnoability/uvuplayer/ext/comment/android/CommentSessionController.kt",
        description="CommentSessionController bypasses persistHistory=false incognito persistence guard",
        gradle_task=":ext-comment:testDebugUnitTest",
        test_filters=(
            "*CommentHostAndThirdPartySourceTest",
            "*CommentUiStateAndSessionTest",
        ),
        old=(
            "    private suspend fun persistEpisodeBinding(binding: CommentEpisodeBinding) {\n"
            "        if (!session.media.persistHistory) return"
        ),
        new=(
            "    private suspend fun persistEpisodeBinding(binding: CommentEpisodeBinding) {\n"
            "        if (!session.media.persistHistory && binding.subjectId.isEmpty()) return"
        ),
    ),
    Mutant(
        mutant_id="M8-09",
        group="G8",
        subgroup="G8_FOLDER_PREFS",
        domain="Multi-Source Attribution, Anti-Poisoning & Incognito",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/playback/FolderPlaybackPrefsRepository.kt",
        description="FolderPlaybackPrefsRepositoryImpl upsert bypasses historyEnabled=false incognito guard",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*FolderPlaybackPrefsAndReadOnlyGuardTest",),
        old=(
            "    override suspend fun upsert(prefs: FolderPlaybackPrefs, historyEnabled: Boolean) {\n"
            "        if (!historyEnabled) return"
        ),
        new=(
            "    override suspend fun upsert(prefs: FolderPlaybackPrefs, historyEnabled: Boolean) {\n"
            "        if (!historyEnabled && prefs.folderKey.isEmpty()) return"
        ),
    ),
    Mutant(
        mutant_id="M8-10",
        group="G8",
        subgroup="G8_DANMAKU_CACHE",
        domain="Multi-Source Attribution, Anti-Poisoning & Incognito",
        file_path="ext-danmaku/src/main/kotlin/io/github/beingnoability/uvuplayer/ext/danmaku/android/DanmakuPayloadCache.kt",
        description="DanmakuPayloadCache put bypasses persistHistory=false incognito guard",
        gradle_task=":ext-danmaku:testDebugUnitTest",
        test_filters=("*DanmakuPayloadCacheAndDensityTest",),
        old=(
            "    suspend fun put(\n"
            "        sourceId: String,\n"
            "        itemId: String,\n"
            "        items: List<DanmakuItem>,\n"
            "        persistHistory: Boolean,\n"
            "    ) {\n"
            "        if (!persistHistory) return"
        ),
        new=(
            "    suspend fun put(\n"
            "        sourceId: String,\n"
            "        itemId: String,\n"
            "        items: List<DanmakuItem>,\n"
            "        persistHistory: Boolean,\n"
            "    ) {\n"
            "        if (!persistHistory && itemId.isEmpty()) return"
        ),
    ),
    Mutant(
        mutant_id="M8-11",
        group="G8",
        subgroup="G8_DANMAKU_CACHE",
        domain="Multi-Source Attribution, Anti-Poisoning & Incognito",
        file_path="ext-danmaku/src/main/kotlin/io/github/beingnoability/uvuplayer/ext/danmaku/android/DanmakuPayloadCache.kt",
        description="DanmakuPayloadCache readGzipBoundedOrNull weakens 8 MiB decompressed bomb guard",
        gradle_task=":ext-danmaku:testDebugUnitTest",
        test_filters=("*DanmakuPayloadCacheAndDensityTest",),
        old=(
            "                    totalDecompressed += read\n"
            "                    if (totalDecompressed > maxDecompressedBytes) {"
        ),
        new=(
            "                    totalDecompressed += read\n"
            "                    if (totalDecompressed > maxDecompressedBytes * 64) {"
        ),
    ),
    # =========================================================================
    # G9: Read-Only Media Source Iron Rule & Source Connection Test (2 mutants, M9-01..M9-02)
    # =========================================================================
    Mutant(
        mutant_id="M9-01",
        group="G9",
        subgroup="G9_READONLY",
        domain="Read-Only Media Source Guard & Connection Test",
        file_path="player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/webdav/WebDavClient.kt",
        description="WebDavClient runtime read-only verb whitelist allows HTTP write methods",
        gradle_task=":player-core:testDebugUnitTest",
        test_filters=("*FolderPlaybackPrefsAndReadOnlyGuardTest",),
        old=(
            "internal fun assertReadOnlyMediaWebDavMethod(method: HttpMethod) {\n"
            "    require(method.value.uppercase() in READ_ONLY_MEDIA_WEBDAV_METHODS) {"
        ),
        new=(
            "internal fun assertReadOnlyMediaWebDavMethod(method: HttpMethod) {\n"
            "    require(method.value.isNotEmpty() || method.value.uppercase() in READ_ONLY_MEDIA_WEBDAV_METHODS) {"
        ),
    ),
    Mutant(
        mutant_id="M9-02",
        group="G9",
        subgroup="G9_DANDAN_TEST",
        domain="Read-Only Media Source Guard & Connection Test",
        file_path="source-dandanplay/src/main/kotlin/io/github/beingnoability/uvuplayer/source/dandanplay/DandanplayConnectionTester.kt",
        description="DandanplayConnectionTester misclassifies HTTP 401 as Success instead of AUTH_FAILED",
        gradle_task=":source-dandanplay:test",
        test_filters=("*DandanplayConnectionTesterTest",),
        old=(
            "        401 -> SourceConnectionTestResult.Failure(\n"
            "            message = LocalizedText(\n"
            "                en = \"Gateway authentication failed (HTTP 401). Check your API key.\",\n"
            "                zh = \"网关鉴权失败（HTTP 401），请检查网关 API Key。\",\n"
            "            ),\n"
            "            kind = SourceConnectionErrorKind.AUTH_FAILED,\n"
            "        )"
        ),
        new=(
            "        401 -> SourceConnectionTestResult.Success(\n"
            "            message = LocalizedText(\n"
            "                en = \"Gateway authentication failed (HTTP 401). Check your API key.\",\n"
            "                zh = \"网关鉴权失败（HTTP 401），请检查网关 API Key。\",\n"
            "            ),\n"
            "            latencyMs = latencyMs,\n"
            "        )"
        ),
    ),
)

SYNC_SKIP_DIR_PARTS = frozenset({"build", ".gradle", ".kotlin", "__pycache__"})

COMPILE_FAILURE_PATTERNS = (
    re.compile(r"Execution failed for task '[^']*:compile[^']*'"),
    re.compile(r"(?m)^e:\s+file://"),
    re.compile(r"Compilation error"),
    re.compile(r"warnings found and -Werror specified"),
    re.compile(r"No tests found for given includes"),
)


def resolve_repo_root() -> Path:
    script_dir = Path(__file__).resolve().parent
    candidate = script_dir.parent
    proc = subprocess.run(
        ["git", "rev-parse", "--show-toplevel"],
        cwd=candidate,
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode == 0 and proc.stdout.strip():
        return Path(proc.stdout.strip()).resolve()
    return candidate


def build_gradle_env() -> dict[str, str]:
    env = os.environ.copy()

    java_home = env.get("JAVA_HOME", "").strip()
    if not java_home or not (Path(java_home) / "bin" / "java").is_file():
        fallback_jdk = Path.home() / ".local" / "jdk21"
        if (fallback_jdk / "bin" / "java").is_file():
            java_home = str(fallback_jdk)
            env["JAVA_HOME"] = java_home
    if java_home:
        java_bin = str(Path(java_home) / "bin")
        current_path = env.get("PATH", "")
        path_entries = current_path.split(os.pathsep) if current_path else []
        if java_bin not in path_entries:
            env["PATH"] = f"{java_bin}{os.pathsep}{current_path}" if current_path else java_bin

    android_home = env.get("ANDROID_HOME", "").strip()
    if not android_home or not Path(android_home).is_dir():
        fallback_sdk = Path("/opt/android-sdk")
        if fallback_sdk.is_dir():
            android_home = str(fallback_sdk)
            env["ANDROID_HOME"] = android_home
    if android_home and not env.get("ANDROID_SDK_ROOT"):
        env["ANDROID_SDK_ROOT"] = android_home

    return env


def select_mutants(raw_targets: list[str] | None) -> list[Mutant]:
    if not raw_targets:
        return list(MUTANTS)

    tokens: list[str] = []
    for raw in raw_targets:
        for part in raw.split(","):
            tok = part.strip().upper()
            if tok:
                tokens.append(tok)
    if not tokens:
        return list(MUTANTS)

    valid_groups = {m.group.upper() for m in MUTANTS}
    valid_subgroups = {m.subgroup.upper() for m in MUTANTS}
    valid_ids = {m.mutant_id.upper() for m in MUTANTS}

    unknown = [t for t in tokens if t not in valid_groups and t not in valid_subgroups and t not in valid_ids]
    if unknown:
        raise ValueError(
            f"Unknown target(s): {', '.join(unknown)}. "
            f"Valid groups: {', '.join(sorted(valid_groups))}; "
            f"subgroups: {', '.join(sorted(valid_subgroups))}; "
            f"mutant IDs: M1-01..M8-08."
        )

    token_set = set(tokens)
    selected = [
        m
        for m in MUTANTS
        if m.group.upper() in token_set
        or m.subgroup.upper() in token_set
        or m.mutant_id.upper() in token_set
    ]
    return selected


def list_mutants(selected: list[Mutant]) -> None:
    print(f"Curated Mutation Suite: {len(selected)} / {len(MUTANTS)} mutants selected\n")
    current_group = None
    for m in selected:
        if m.group != current_group:
            current_group = m.group
            print(f"=== {m.group}: {m.domain} ===")
        filters = " ".join(f"--tests {f}" for f in m.test_filters)
        print(f"  {m.mutant_id:<6} [{m.subgroup:<13}] {m.file_path}")
        print(f"         desc : {m.description}")
        print(f"         cmd  : {m.gradle_task} {filters}")


def dry_run_verify(repo_root: Path, selected: list[Mutant]) -> bool:
    errors: list[str] = []
    seen_ids: set[str] = set()
    file_cache: dict[str, str] = {}

    for m in selected:
        if m.mutant_id in seen_ids:
            errors.append(f"{m.mutant_id}: duplicate mutant ID")
        seen_ids.add(m.mutant_id)

        if m.old == m.new:
            errors.append(f"{m.mutant_id}: old == new (no-op mutation)")

        target = repo_root / m.file_path
        if not target.is_file():
            errors.append(f"{m.mutant_id}: missing target file {m.file_path}")
            continue

        text = file_cache.get(m.file_path)
        if text is None:
            text = target.read_text(encoding="utf-8")
            file_cache[m.file_path] = text

        count = text.count(m.old)
        if count != 1:
            errors.append(
                f"{m.mutant_id}: anchor count={count} (expected EXACTLY 1) in {m.file_path}"
            )

    if errors:
        print(f"DRY-RUN FAILED ({len(errors)} error(s)):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return False

    print(
        f"DRY-RUN OK: {len(selected)}/{len(selected)} mutants verified "
        f"(all {len(file_cache)} target files exist, every anchor matches exactly once, old != new)."
    )
    return True


def _run_git_null_lines(repo_root: Path, args: list[str]) -> list[str]:
    proc = subprocess.run(
        ["git", *args],
        cwd=repo_root,
        capture_output=True,
        check=True,
    )
    raw = proc.stdout
    if not raw:
        return []
    return [entry.decode("utf-8", errors="surrogateescape") for entry in raw.split(b"\0") if entry]


def _should_skip_sync_path(rel_path: str) -> bool:
    parts = Path(rel_path).parts
    return any(part in SYNC_SKIP_DIR_PARTS for part in parts)


def _copy_entry(src: Path, dst: Path) -> None:
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.is_symlink() or dst.is_file():
        dst.unlink()
    elif dst.is_dir():
        shutil.rmtree(dst)

    if src.is_symlink():
        os.symlink(os.readlink(src), dst)
    else:
        shutil.copy2(src, dst)


def create_synced_worktree(repo_root: Path, selected: list[Mutant]) -> Path:
    sandbox = Path(tempfile.mkdtemp(prefix="uvu-mutation-")).resolve()
    try:
        subprocess.run(
            ["git", "worktree", "add", "--detach", str(sandbox), "HEAD"],
            cwd=repo_root,
            capture_output=True,
            text=True,
            check=True,
        )

        # 1. Remove tracked files deleted in working tree (using --no-renames so
        #    staged renames remove the old HEAD path cleanly).
        deleted = _run_git_null_lines(
            repo_root,
            ["diff", "--no-renames", "--name-only", "-z", "--diff-filter=D", "HEAD"],
        )
        for rel in deleted:
            if _should_skip_sync_path(rel):
                continue
            dst = sandbox / rel
            if dst.is_symlink() or dst.is_file():
                dst.unlink()
            elif dst.is_dir():
                shutil.rmtree(dst)

        # 2. Copy all staged + unstaged tracked modifications/additions vs HEAD.
        changed = _run_git_null_lines(
            repo_root,
            ["diff", "--no-renames", "--name-only", "-z", "--diff-filter=ACMTUXB", "HEAD"],
        )
        synced_count = 0
        for rel in changed:
            if _should_skip_sync_path(rel):
                continue
            src = repo_root / rel
            if src.exists() or src.is_symlink():
                _copy_entry(src, sandbox / rel)
                synced_count += 1

        # 3. Copy untracked non-ignored files (skipping build/, .gradle/, etc.).
        untracked = _run_git_null_lines(
            repo_root,
            ["ls-files", "--others", "--exclude-standard", "-z"],
        )
        untracked_count = 0
        for rel in untracked:
            if _should_skip_sync_path(rel):
                continue
            src = repo_root / rel
            if src.exists() or src.is_symlink():
                _copy_entry(src, sandbox / rel)
                untracked_count += 1

        # 4. Copy gitignored local.properties if present.
        local_props = repo_root / "local.properties"
        if local_props.is_file():
            _copy_entry(local_props, sandbox / "local.properties")

        # 5. Verify every target file in sandbox matches main working tree byte-for-byte.
        checked_targets: set[str] = set()
        for m in selected:
            if m.file_path in checked_targets:
                continue
            checked_targets.add(m.file_path)
            src_file = repo_root / m.file_path
            dst_file = sandbox / m.file_path
            if not dst_file.is_file():
                raise RuntimeError(f"Sandbox sync error: missing target file {m.file_path}")
            if src_file.read_bytes() != dst_file.read_bytes():
                raise RuntimeError(f"Sandbox sync mismatch for {m.file_path}")

        print(
            f"Sandbox ready: {sandbox} "
            f"(deleted={len(deleted)}, changed={synced_count}, untracked={untracked_count}, "
            f"verified_targets={len(checked_targets)})"
        )
        return sandbox
    except Exception:
        cleanup_worktree(repo_root, sandbox)
        raise


def cleanup_worktree(repo_root: Path, sandbox: Path) -> None:
    subprocess.run(
        ["git", "worktree", "remove", "--force", str(sandbox)],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    if sandbox.exists():
        shutil.rmtree(sandbox, ignore_errors=True)
    subprocess.run(
        ["git", "worktree", "prune"],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )


def run_gradle_tests(
    sandbox: Path,
    gradle_args: Iterable[str],
    env: dict[str, str],
) -> tuple[int, str, float]:
    cmd = [str(sandbox / "gradlew"), "--console=plain", *gradle_args]
    t0 = time.monotonic()
    proc = subprocess.run(
        cmd,
        cwd=sandbox,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    elapsed = time.monotonic() - t0
    return proc.returncode, proc.stdout, elapsed


def classify_mutant_run(
    returncode: int,
    output: str,
    gradle_task: str,
) -> tuple[str, str]:
    """Anti-compile-error fake-kill guard.

    Returns `(status, detail)` where status is one of:
    - `"KILLED"`: compilation succeeded AND targeted test task executed and failed.
    - `"SURVIVED"`: Gradle exited 0 (tests passed despite mutation).
    - `"COMPILE_ERROR"`: compilation failed OR targeted test task did not execute/fail cleanly.
    """
    if returncode == 0:
        task_header = f"> Task {gradle_task}"
        if f"{task_header} NO-SOURCE" in output:
            return "COMPILE_ERROR", f"{gradle_task} had NO-SOURCE"
        return "SURVIVED", "all targeted tests passed"

    for pat in COMPILE_FAILURE_PATTERNS:
        match = pat.search(output)
        if match:
            snippet = _extract_error_snippet(output)
            return "COMPILE_ERROR", f"compile/setup error ({match.group(0)}): {snippet}"

    task_header = f"> Task {gradle_task}"
    if task_header not in output or f"{task_header} NO-SOURCE" in output:
        snippet = _extract_error_snippet(output)
        return "COMPILE_ERROR", f"target test task {gradle_task} did not execute: {snippet}"

    task_failed = re.search(rf"Execution failed for task '{re.escape(gradle_task)}'", output) is not None
    has_failing_tests = (
        "There were failing tests" in output
        or re.search(r"(?m)^\S.*>\s+.+\s+FAILED\b", output) is not None
    )
    if task_failed and has_failing_tests:
        failing_case = _extract_first_failing_test(output)
        return "KILLED", failing_case

    snippet = _extract_error_snippet(output)
    return "COMPILE_ERROR", f"non-test Gradle failure: {snippet}"


def _extract_first_failing_test(output: str) -> str:
    m = re.search(r"(?m)^(\S[^\n]*>\s+[^\n]+\s+FAILED)\b", output)
    if m:
        return m.group(1).strip()
    return "test task failed"


def _extract_error_snippet(output: str) -> str:
    lines = [line.rstrip() for line in output.splitlines()]
    interesting: list[str] = []
    in_what_went_wrong = False
    for line in lines:
        stripped = line.strip()
        if not stripped:
            continue
        if stripped.startswith("* What went wrong:"):
            in_what_went_wrong = True
            continue
        if in_what_went_wrong:
            if stripped.startswith("* Try:") or stripped.startswith("* Get more help"):
                in_what_went_wrong = False
                continue
            interesting.append(stripped)
            continue
        if (
            stripped.startswith(("e:", "FAILURE:"))
            or "Execution failed for task" in stripped
            or "Compilation error" in stripped
            or "No tests found" in stripped
            or re.search(r">\s+.+\s+FAILED\b", stripped) is not None
        ):
            interesting.append(stripped)
    if interesting:
        return " | ".join(interesting[:5])[:400]
    tail = [line.strip() for line in lines if line.strip()][-5:]
    return " | ".join(tail)[:400]


def verify_baseline_output(returncode: int, output: str, gradle_task: str) -> str | None:
    if returncode != 0:
        return f"baseline exited {returncode}: {_extract_error_snippet(output)}"
    task_header = f"> Task {gradle_task}"
    if task_header not in output:
        return f"baseline did not invoke {gradle_task}"
    if f"{task_header} NO-SOURCE" in output:
        return f"baseline task {gradle_task} had NO-SOURCE"
    if "No tests found for given includes" in output:
        return "baseline matched zero tests"
    return None


def print_summary(results: list[MutantResult], total_elapsed: float) -> None:
    total = len(results)
    killed = sum(1 for r in results if r.status == "KILLED")
    survived = sum(1 for r in results if r.status == "SURVIVED")
    compile_errors = sum(1 for r in results if r.status == "COMPILE_ERROR")
    pct = (100.0 * killed / total) if total else 0.0

    print("\n" + "=" * 98)
    print("MUTATION TESTING SUMMARY BY GROUP")
    print("=" * 98)
    print(f"{'Group':<8} {'Domain':<54} {'Killed':>8} {'Survived':>10} {'CompileErr':>12}")
    print("-" * 98)

    groups_seen: list[str] = []
    for r in results:
        if r.mutant.group not in groups_seen:
            groups_seen.append(r.mutant.group)

    for g in groups_seen:
        g_res = [r for r in results if r.mutant.group == g]
        g_k = sum(1 for r in g_res if r.status == "KILLED")
        g_s = sum(1 for r in g_res if r.status == "SURVIVED")
        g_c = sum(1 for r in g_res if r.status == "COMPILE_ERROR")
        domain = g_res[0].mutant.domain
        print(f"{g:<8} {domain:<54} {f'{g_k}/{len(g_res)}':>8} {g_s:>10} {g_c:>12}")

    print("-" * 98)
    print(f"TOTAL: {killed} / {total} = {pct:.1f}% killed | {survived} survived | {compile_errors} compile errors | {total_elapsed:.1f}s")
    print("=" * 98)

    non_killed = [r for r in results if r.status != "KILLED"]
    if non_killed:
        print("\nNON-KILLED MUTANTS:")
        for r in non_killed:
            tag = "SURVIVED (COMPILE_ERROR)" if r.status == "COMPILE_ERROR" else "SURVIVED"
            print(f"  - [{tag}] {r.mutant.mutant_id} ({r.mutant.file_path})")
            print(f"      desc  : {r.mutant.description}")
            print(f"      detail: {r.detail}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Sandboxed 100%-Kill curated mutation testing suite for UvU-Player (9 domains, 74 mutants)."
    )
    parser.add_argument(
        "--target",
        action="append",
        help="Comma-separated or repeated group/subgroup/mutant IDs (e.g. G1, M1-01, G5_BANGUMI).",
    )
    parser.add_argument(
        "--list",
        action="store_true",
        help="List selected mutants and exit.",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Verify all target files exist and every anchor matches exactly once, then exit.",
    )
    parser.add_argument(
        "--keep-worktree-on-fail",
        action="store_true",
        help="Preserve temporary git worktree sandbox if baseline fails or any mutant survives/errors.",
    )
    args = parser.parse_args(argv)

    try:
        selected = select_mutants(args.target)
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    if args.list:
        list_mutants(selected)
        return 0

    repo_root = resolve_repo_root()
    if not dry_run_verify(repo_root, selected):
        return 1
    if args.dry_run:
        return 0

    env = build_gradle_env()
    print(
        f"Toolchain: JAVA_HOME={env.get('JAVA_HOME', '<unset>')} | "
        f"ANDROID_HOME={env.get('ANDROID_HOME', '<unset>')}"
    )

    sandbox = create_synced_worktree(repo_root, selected)
    keep_sandbox = False
    suite_start = time.monotonic()
    results: list[MutantResult] = []
    verified_baselines: set[tuple[str, tuple[str, ...]]] = set()

    try:
        for mutant in selected:
            gradle_args = mutant.gradle_args()
            baseline_key = (mutant.group, gradle_args)
            if baseline_key not in verified_baselines:
                print(
                    f"\n[BASELINE] {mutant.subgroup} -> ./gradlew {' '.join(gradle_args)}",
                    flush=True,
                )
                b_rc, b_out, b_sec = run_gradle_tests(sandbox, gradle_args, env)
                b_err = verify_baseline_output(b_rc, b_out, mutant.gradle_task)
                if b_err is not None:
                    print(
                        f"[BASELINE FAILED {b_sec:.1f}s] {mutant.subgroup}: {b_err}",
                        file=sys.stderr,
                        flush=True,
                    )
                    keep_sandbox = args.keep_worktree_on_fail
                    return 1
                print(f"[BASELINE OK {b_sec:.1f}s] {mutant.subgroup}", flush=True)
                verified_baselines.add(baseline_key)

            target_file = sandbox / mutant.file_path
            baseline_bytes = target_file.read_bytes()
            baseline_text = baseline_bytes.decode("utf-8")
            if baseline_text.count(mutant.old) != 1:
                raise RuntimeError(
                    f"{mutant.mutant_id}: anchor count={baseline_text.count(mutant.old)} in sandbox {mutant.file_path}"
                )
            mutated_text = baseline_text.replace(mutant.old, mutant.new, 1)

            try:
                target_file.write_bytes(mutated_text.encode("utf-8"))
                rc, out, elapsed = run_gradle_tests(sandbox, gradle_args, env)
            finally:
                target_file.write_bytes(baseline_bytes)

            status, detail = classify_mutant_run(rc, out, mutant.gradle_task)
            results.append(MutantResult(mutant=mutant, status=status, elapsed_sec=elapsed, detail=detail))
            if status == "KILLED":
                print(f"[KILLED {elapsed:.1f}s] {mutant.mutant_id} {mutant.description} -> {detail}", flush=True)
            elif status == "COMPILE_ERROR":
                print(
                    f"[COMPILE_ERROR {elapsed:.1f}s] {mutant.mutant_id} {mutant.description} :: {detail}",
                    flush=True,
                )
            else:
                print(
                    f"[SURVIVED {elapsed:.1f}s] {mutant.mutant_id} {mutant.description} :: {detail}",
                    flush=True,
                )

        total_elapsed = time.monotonic() - suite_start
        print_summary(results, total_elapsed)

        all_killed = (
            len(results) == len(selected)
            and all(r.status == "KILLED" for r in results)
        )
        if not all_killed:
            keep_sandbox = args.keep_worktree_on_fail
            return 1
        return 0
    finally:
        if keep_sandbox:
            print(f"\nKept worktree sandbox for inspection (--keep-worktree-on-fail): {sandbox}", file=sys.stderr)
        else:
            cleanup_worktree(repo_root, sandbox)


if __name__ == "__main__":
    sys.exit(main())
