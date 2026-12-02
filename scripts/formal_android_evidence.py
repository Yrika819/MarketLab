#!/usr/bin/env python3
"""Validate and persist machine-readable evidence from host-driven Android tests."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


HOST_ONLY_METHODS = {
    "prepareProcessDeathSnapshot",
    "restoreAfterProcessDeathAndResumeSyntheticSession",
    "prepareInterruptedRecoverySnapshot",
    "pauseAfterRecoveryStartForHostProcessTermination",
    "resumeRecoveryAfterSecondProcessDeath",
}
REQUIRED_CONNECTED_METHODS = {
    "appIdIsMarketLab",
    "appShowsMarketLabAndVirtualOnlyNotice",
    "sqliteTransactionBoundariesRollbackBeforeCommitAndResolveLostResponseAfterCommit",
    "accountCreationAndStateChangingInputsShareOneDurableSequence",
    "missingUnifiedInputRowIsClassifiedAsCorruptAndCannotBeOverwritten",
    "syntheticInputAndExactJpyCheckpointSurviveDatabaseCloseAndReopen",
    "revisionCasRejectsStaleWriterAcrossRoomInstancesAndSeparatesMissingFromCorrupt",
    "roomCommitterRejectsUnmanagedSnapshotBeforeAnyDatabaseWrite",
    "operationSpecificSqliteCommitBoundariesAreAtomicAndIdempotent",
    "recoveryCancellationResumesAfterEverySqliteCommitBoundary",
    "isolatedMaxPageCountProducesSqliteFullForAccountCreationAndUpdate",
    "readOnlySqliteConnectionRejectsLedgerCommitWithoutMemoryOrDurableAdvance",
    "osFilePermissionsDenyWritesAndPreserveSyntheticLedger",
    "isolatedRoomForwardMigrationPreservesLedgerRows",
    "isolatedRoomMigrationMissingAndFailureProtectOriginalDatabase",
    "unsupportedLedgerMetadataAndFutureRoomVersionFailClosedWithoutReset",
    "sqliteCheckpointAndJournalCorruptionNeverBecomesMissingOrFreshAccount",
}


def validate_marker(path: Path, run_id: str, api: str, stage: str, account: str) -> dict:
    marker = json.loads(path.read_text(encoding="utf-8"))
    expected = {
        "testRunId": run_id,
        "apiLevel": api,
        "stage": stage,
        "accountId": account,
    }
    for key, value in expected.items():
        if marker.get(key) != value:
            raise ValueError(f"marker {key} mismatch: expected {value!r}, got {marker.get(key)!r}")
    required = (
        "githubRunId", "runAttempt", "headSha", "pid", "processStartTicks", "bootId",
        "commitRevision", "inputSequence", "executionGeneration", "cashBalanceJpy",
        "lots", "settlementEventIds", "pendingOrders", "halted",
    )
    missing = [key for key in required if key not in marker]
    if missing:
        raise ValueError(f"marker fields missing: {', '.join(missing)}")
    if int(marker["pid"]) <= 0 or not str(marker["processStartTicks"]) or not str(marker["bootId"]):
        raise ValueError("marker has invalid process identity")
    if int(marker["commitRevision"]) <= 0 or int(marker["inputSequence"]) <= 0:
        raise ValueError("marker has invalid persistence revision/sequence")
    if stage == "recovery-start-committed":
        if marker.get("inputPayloadType") != "RecoveryStarted":
            raise ValueError("committed-boundary marker does not identify RecoveryStarted")
        if int(marker["commitRevision"]) != int(marker["inputSequence"]):
            raise ValueError("RecoveryStarted sequence and commit revision disagree")
        if not marker.get("recoveryId") or int(marker.get("recoveryGeneration", 0)) <= 0:
            raise ValueError("RecoveryStarted marker lacks its recovery ID/generation")
    return marker


def classify_marker_probe(adb_state: str, command_status: int, stderr: str) -> str:
    if adb_state == "offline":
        return "emulator_offline"
    if adb_state != "device":
        return "adb_communication_failure"
    if command_status == 124:
        return "marker_query_timeout"
    output = stderr.lower()
    if any(token in output for token in ("permission denied", "operation not permitted")):
        return "marker_query_failure"
    # `adb exec-out` may return success when the remote `run-as cat` failed.
    # Treat its remote error text and an empty response as a not-yet-published marker.
    if any(token in output for token in ("no such file", "not found")):
        return "marker_missing"
    if command_status != 0:
        return "marker_query_failure"
    if not output.strip():
        return "marker_missing"
    return "marker_available"


def classify_instrumentation(adb_state: str, command_status: int, output: str) -> str:
    if command_status == 124 or command_status == 137:
        return "instrumentation_timeout"
    if adb_state == "offline":
        return "emulator_offline"
    if adb_state != "device":
        return "adb_communication_failure"
    if "FAILURES!!!" in output or "INSTRUMENTATION_FAILED" in output:
        return "instrumentation_failure"
    if command_status != 0:
        return "instrumentation_unexpected_exit"
    if "OK (1 test)" in output or "OK (1 tests)" in output:
        return "instrumentation_success"
    if "INSTRUMENTATION_STATUS" not in output and "INSTRUMENTATION_RESULT" not in output:
        return "instrumentation_marker_unreached"
    return "instrumentation_failure"


def process_list_contains_pid(process_list: str, pid: int) -> bool:
    lines = [line.split() for line in process_list.splitlines() if line.split()]
    if not lines:
        raise ValueError("Android process list is empty")
    try:
        pid_column = [column.upper() for column in lines[0]].index("PID")
    except ValueError as exc:
        raise ValueError("Android process list has no PID header") from exc
    expected = str(pid)
    return any(len(row) > pid_column and row[pid_column] == expected for row in lines[1:])


def summarize_xml(paths: list[Path]) -> dict:
    totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    executed: list[str] = []
    skipped: list[str] = []
    files = []
    for path in paths:
        root = ET.parse(path).getroot()
        files.append(str(path))
        totals["tests"] += int(root.get("tests", 0))
        totals["failures"] += int(root.get("failures", 0))
        totals["errors"] += int(root.get("errors", 0))
        totals["skipped"] += int(root.get("skipped", 0))
        for case in root.iter("testcase"):
            name = case.get("name", "").rsplit(".", 1)[-1]
            if case.find("skipped") is not None:
                skipped.append(name)
            else:
                executed.append(name)
    skipped_set = set(skipped)
    if skipped_set != HOST_ONLY_METHODS:
        raise ValueError(
            "connected suite skip set differs from host-only process stages: "
            f"expected={sorted(HOST_ONLY_METHODS)} actual={sorted(skipped_set)}"
        )
    if totals["tests"] <= 0 or totals["failures"] or totals["errors"]:
        raise ValueError(f"connected instrumentation failed: {totals}")
    if totals["tests"] == totals["skipped"]:
        raise ValueError("connected instrumentation executed no test cases")
    if len(executed) != len(set(executed)) or set(executed) != REQUIRED_CONNECTED_METHODS:
        raise ValueError(
            "connected instrumentation method set mismatch: "
            f"expected={sorted(REQUIRED_CONNECTED_METHODS)} actual={sorted(set(executed))}"
        )
    return {**totals, "testXmlFiles": files, "executedCases": executed, "hostOnlySkippedCases": sorted(skipped)}


def append_stage(path: Path, context: dict, marker: dict, status: str, host: dict | None = None) -> None:
    for key in ("testRunId", "githubRunId", "runAttempt", "headSha", "apiLevel"):
        if marker.get(key) != context.get(key):
            raise ValueError(f"stage evidence {key} differs from host run context")
    record = {**marker, "hostStatus": status, "host": host or {}}
    if path.exists():
        document = json.loads(path.read_text(encoding="utf-8"))
    else:
        document = {**context, "stages": []}
    if document.get("testRunId") != context.get("testRunId"):
        raise ValueError("existing stage summary belongs to a different run")
    if any(item.get("stage") == marker.get("stage") for item in document["stages"]):
        raise ValueError(f"duplicate stage evidence: {marker.get('stage')}")
    document["stages"].append(record)
    path.write_text(json.dumps(document, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="command", required=True)
    validate = sub.add_parser("validate-marker")
    validate.add_argument("path", type=Path)
    validate.add_argument("run_id")
    validate.add_argument("api")
    validate.add_argument("stage")
    validate.add_argument("account")
    summarize = sub.add_parser("summarize-xml")
    summarize.add_argument("output", type=Path)
    summarize.add_argument("paths", nargs="+", type=Path)
    append = sub.add_parser("append-stage")
    append.add_argument("summary", type=Path)
    append.add_argument("context", type=Path)
    append.add_argument("marker", type=Path)
    append.add_argument("status")
    append.add_argument("--host-json", default="{}")
    classify = sub.add_parser("classify-probe")
    classify.add_argument("adb_state")
    classify.add_argument("command_status", type=int)
    classify.add_argument("stderr", nargs="?", default="")
    stage = sub.add_parser("classify-stage")
    stage.add_argument("adb_state")
    stage.add_argument("command_status", type=int)
    stage.add_argument("output", type=Path)
    process = sub.add_parser("process-present")
    process.add_argument("pid", type=int)
    process.add_argument("process_list", type=Path)
    args = parser.parse_args()

    try:
        if args.command == "validate-marker":
            marker = validate_marker(args.path, args.run_id, args.api, args.stage, args.account)
            print(json.dumps(marker, sort_keys=True))
        elif args.command == "summarize-xml":
            summary = summarize_xml(args.paths)
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_text(json.dumps(summary, indent=2, sort_keys=True) + "\n", encoding="utf-8")
            print(json.dumps(summary, sort_keys=True))
        elif args.command == "classify-probe":
            print(classify_marker_probe(args.adb_state, args.command_status, args.stderr))
        elif args.command == "classify-stage":
            print(classify_instrumentation(args.adb_state, args.command_status, args.output.read_text(encoding="utf-8", errors="replace")))
        elif args.command == "process-present":
            try:
                found = process_list_contains_pid(args.process_list.read_text(encoding="utf-8"), args.pid)
            except ValueError as exc:
                print(f"formal process-list error: {exc}", file=sys.stderr)
                return 2
            print("present" if found else "absent")
            return 0 if found else 1
        else:
            context = json.loads(args.context.read_text(encoding="utf-8"))
            marker = json.loads(args.marker.read_text(encoding="utf-8"))
            append_stage(args.summary, context, marker, args.status, json.loads(args.host_json))
        return 0
    except (OSError, ValueError, json.JSONDecodeError, ET.ParseError) as exc:
        print(f"formal evidence error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
